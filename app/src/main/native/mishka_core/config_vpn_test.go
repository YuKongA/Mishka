package main

import (
	"context"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"net/url"
	"os"
	"path/filepath"
	"slices"
	"strings"
	"testing"
	"time"

	"github.com/metacubex/mihomo/component/resolver"
	"github.com/metacubex/mihomo/listener"
	D "github.com/miekg/dns"
	"mishka_core/embedctx"
)

func TestProfileConfigurationOverridesAndDNSFallback(t *testing.T) {
	const profile = `proxies: [{name: local, type: direct}]
mode: global
external-controller: 0.0.0.0:9091
interface-name: wlan0
routing-mark: 42
profile: {store-selected: true, store-fake-ip: false}
dns: {enable: true, nameserver: ['9.9.9.9', 'system://']}
`
	for _, tt := range []struct {
		name, override, wantMode string
		servers                  []string
		defaultDNS               bool
	}{
		{"subscription DNS", "", "global", []string{"9.9.9.9", "system://"}, false},
		{"partial override with invalid field", `{"mode":"direct","port":"invalid","clash-for-android":{"append-system-dns":true}}`, "direct", []string{"9.9.9.9", "system://", "system://"}, false},
		{"disabled DNS uses mobile defaults", `{"dns":{"enable":false,"nameserver":["8.8.8.8"]}}`, "global", []string{"223.5.5.5", "119.29.29.29", "8.8.4.4", "1.0.0.1", "system://"}, true},
	} {
		t.Run(tt.name, func(t *testing.T) {
			raw, err := compileRaw([]byte(profile), []byte(tt.override), t.TempDir())
			if err != nil {
				t.Fatal(err)
			}
			if !raw.DNS.Enable || !slices.Equal(raw.DNS.NameServer, tt.servers) {
				t.Fatalf("DNS enabled=%t, servers=%v", raw.DNS.Enable, raw.DNS.NameServer)
			}
			if tt.defaultDNS && (raw.DNS.EnhancedMode.String() != "fake-ip" || raw.DNS.FakeIPRange != "28.0.0.0/8") {
				t.Fatalf("unexpected fake-IP defaults: mode %v, range %s", raw.DNS.EnhancedMode, raw.DNS.FakeIPRange)
			}
			if raw.Mode.String() != tt.wantMode || raw.Interface != "" || raw.RoutingMark != 0 || raw.ExternalController != "" || raw.Profile.StoreSelected || !raw.Profile.StoreFakeIP {
				t.Fatalf("unexpected merged mode or platform options: mode=%v interface=%q routing-mark=%d controller=%q profile=%+v", raw.Mode, raw.Interface, raw.RoutingMark, raw.ExternalController, raw.Profile)
			}
		})
	}
}

func TestVPNProfileDNSResolvesNodesAndReleasesListener(t *testing.T) {
	const hostname = "node.mishka.test."
	upstream, err := net.ListenPacket("udp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = upstream.Close() })
	// Use a real upstream so the proxy resolver cannot answer from a hosts entry.
	upstreamServer := &D.Server{
		PacketConn: upstream,
		Handler: D.HandlerFunc(func(w D.ResponseWriter, request *D.Msg) {
			reply := new(D.Msg).SetReply(request)
			if request.Question[0].Qtype == D.TypeA {
				reply.Answer = []D.RR{&D.A{
					Hdr: D.RR_Header{Name: hostname, Rrtype: D.TypeA, Class: D.ClassINET, Ttl: 60},
					A:   net.IPv4(192, 0, 2, 10),
				}}
			}
			_ = w.WriteMsg(reply)
		}),
	}
	go func() { _ = upstreamServer.ActivateAndServe() }()

	reserved, err := net.Listen("tcp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	addr := reserved.Addr().String()
	_ = reserved.Close()
	profile := fmt.Sprintf(`proxies: [{name: local, type: direct}]
dns:
  enable: true
  listen: %q
  enhanced-mode: fake-ip
  fake-ip-filter: ['+.mishka.test']
  nameserver: [%q]
  proxy-server-nameserver: [%q]
`, addr, upstream.LocalAddr().String(), addr)
	for _, phase := range []string{"start", "restart"} {
		t.Run(phase, func(t *testing.T) {
			ctx, cancel := context.WithTimeout(context.Background(), 2*time.Second)
			defer cancel()
			embedctx.Set(ctx)
			cfg := parseRuntimeConfig(t, []byte(profile), "")
			s := &vpnSession{ctx: ctx, cancel: cancel, started: true, cfg: cfg}
			defer s.stop()
			if err := s.applyConfig(cfg, nil); err != nil {
				t.Fatal(err)
			}
			ips, err := resolver.ProxyServerHostResolver.LookupIPv4(ctx, hostname)
			if err != nil || len(ips) != 1 || ips[0].String() != "192.0.2.10" {
				t.Fatalf("node address via profile DNS = %v, %v", ips, err)
			}
			request := new(D.Msg).SetQuestion(hostname, D.TypeA)
			reply, _, err := (&D.Client{Net: "tcp"}).ExchangeContext(ctx, request, addr)
			if err != nil || len(reply.Answer) != 1 || reply.Answer[0].(*D.A).A.String() != "192.0.2.10" {
				t.Fatalf("DNS over TCP = %v, %v", reply, err)
			}
			s.stop()
			tcp, err := net.Listen("tcp4", addr)
			if err != nil {
				t.Fatalf("DNS TCP port held after stop: %v", err)
			}
			_ = tcp.Close()
			udp, err := net.ListenPacket("udp4", addr)
			if err != nil {
				t.Fatalf("DNS UDP port held after stop: %v", err)
			}
			_ = udp.Close()
		})
	}
}

func TestProfileInboundValidation(t *testing.T) {
	for _, tt := range []struct {
		name, profile, override, wantError string
	}{
		{name: "ordinary subscription", profile: "proxies: [{name: local, type: direct}]\nrules: ['MATCH,local']"},
		{name: "unsupported listeners from override", profile: "proxies: [{name: local, type: direct}]", override: `{"listeners":[{"type":"tun","stack":"invalid"},{"type":"tproxy","listen":"invalid"},{"type":"redir","listen":"invalid"}]}`},
		{name: "mistyped listener", profile: "proxies: [{name: local, type: direct}]\nlisteners: [{name: bad, type: [mixed]}]", wantError: "missing type"},
		{name: "unknown listener", profile: "proxies: [{name: local, type: direct}]\nlisteners: [{name: bad, type: unknown}]", wantError: "unsupport proxy type: unknown"},
		{name: "duplicate listener name", profile: "proxies: [{name: local, type: direct}]\nlisteners: [{name: dup, type: mixed}, {name: dup, type: http}]", wantError: "duplicate name"},
		{name: "rules alone", profile: "rules: ['MATCH,DIRECT']", wantError: "profile does not contain"},
		{name: "invalid subtitle pattern", profile: "proxies: [{name: local, type: direct}]\nclash-for-android: {ui-subtitle-pattern: '('}", wantError: "compile ui-subtitle-pattern"},
		{name: "subtitle lookahead", profile: "proxies: [{name: local, type: direct}]\nclash-for-android: {ui-subtitle-pattern: 'foo(?=bar)'}"},
		{name: "overrides add proxy", profile: "rules: ['MATCH,local']", override: `{"proxies":[{"name":"local","type":"direct"}]}`},
		{name: "overrides remove proxy", profile: "proxies: [{name: local, type: direct}]", override: `{"proxies":[]}`, wantError: "profile does not contain"},
		{name: "malformed overrides fall back", profile: "proxies: [{name: local, type: direct}]", override: `{"dns":`},
	} {
		t.Run(tt.name, func(t *testing.T) {
			dir := t.TempDir()
			writeProviderFixture(t, dir, "config.yaml", tt.profile)
			if tt.override != "" {
				if err := os.Mkdir(filepath.Join(dir, ".mishka"), 0700); err != nil {
					t.Fatal(err)
				}
				writeProviderFixture(t, dir, ".mishka/override.json", tt.override)
			}
			_, err := runFetchAndValid(context.Background(), 1, dir, "", false, nil, "")
			if tt.wantError == "" {
				if err != nil {
					t.Fatal(err)
				}
			} else if err == nil || !strings.Contains(err.Error(), tt.wantError) {
				t.Fatalf("validation error = %v, want %q", err, tt.wantError)
			}
		})
	}
}

func TestSubscriptionInboundsFollowVPNSession(t *testing.T) {
	const host = "127.0.0.1"
	addresses := make([]string, 4)
	reservations := make([]net.Listener, len(addresses))
	for i := range addresses {
		l, err := net.Listen("tcp", host+":0")
		if err != nil {
			t.Fatal(err)
		}
		defer l.Close()
		addresses[i] = l.Addr().String()
		reservations[i] = l
	}
	ssAddr, mixedAddr, tunnelAddr, conflictAddr := addresses[0], addresses[1], addresses[2], addresses[3]
	port := func(addr string) string {
		_, p, _ := net.SplitHostPort(addr)
		return p
	}
	blocked, err := net.ListenPacket("udp", conflictAddr)
	if err != nil {
		t.Fatal(err)
	}
	defer blocked.Close()
	origin := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		_, _ = io.WriteString(w, "routed")
	}))
	defer origin.Close()
	data := fmt.Sprintf(`proxies: [{name: Local/Direct, type: direct}]
listeners:
  - {name: SS-IN, type: shadowsocks, listen: 127.0.0.1, port: %s, cipher: aes-128-gcm, password: fixture, udp: false}
  - {name: MIXED-US, type: mixed, listen: 127.0.0.1, port: %s, udp: false, Routing_Mark: 5}
  - {name: CONFLICT, type: mixed, listen: 127.0.0.1, port: %s, udp: true}
  - {name: unsupported-tun, type: tun, stack: invalid}
  - {name: unsupported-redir, type: redir, listen: invalid}
  - {name: unsupported-tproxy, type: tproxy, listen: invalid}
tunnels:
  - tcp/udp,%s,%s,Local/Direct
rules: ['IN-NAME,MIXED-US,Local/Direct', 'MATCH,REJECT']
`, port(ssAddr), port(mixedAddr), port(conflictAddr), tunnelAddr, origin.Listener.Addr())
	profile := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		_, _ = io.WriteString(w, data)
	}))
	defer profile.Close()
	dir := t.TempDir()
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	if _, err := runFetchAndValid(ctx, 1, dir, profile.URL, true, nil, ""); err != nil {
		t.Fatalf("download and validate: %v", err)
	}
	saved, err := os.ReadFile(filepath.Join(dir, "config.yaml"))
	if err != nil || string(saved) != data {
		t.Fatalf("import did not retain the original YAML: %v", err)
	}
	for _, l := range reservations {
		_ = l.Close()
	}
	assertCanBind := func(t *testing.T, network, addr string) {
		t.Helper()
		var l io.Closer
		var err error
		if network == "tcp" {
			l, err = net.Listen(network, addr)
		} else {
			l, err = net.ListenPacket(network, addr)
		}
		if err != nil {
			t.Fatalf("%s %s still held: %v", network, addr, err)
		}
		_ = l.Close()
	}
	for _, addr := range addresses {
		assertCanBind(t, "tcp", addr)
	}
	assertCanBind(t, "udp", tunnelAddr)
	for _, phase := range []string{"start", "restart"} {
		t.Run(phase, func(t *testing.T) {
			ctx, cancel := context.WithCancel(ctx)
			defer cancel()
			embedctx.Set(ctx)
			cfg := parseRuntimeConfig(t, saved, "")
			s := &vpnSession{ctx: ctx, cancel: cancel, started: true, cfg: cfg}
			defer s.stop()
			if err := s.applyConfig(cfg, nil); err != nil {
				t.Fatal(err)
			}
			s.startProfileInbounds(cfg, false)
			conn, err := net.DialTimeout("tcp", ssAddr, time.Second)
			if err != nil {
				t.Fatalf("Shadowsocks listener: %v", err)
			}
			_ = conn.Close()
			proxy := http.ProxyURL(&url.URL{Scheme: "http", Host: mixedAddr})
			for _, check := range []struct {
				name, endpoint string
				transport      *http.Transport
			}{
				{"mixed via IN-NAME", origin.URL, &http.Transport{Proxy: proxy}},
				{"forwarding tunnel", "http://" + tunnelAddr, &http.Transport{}},
			} {
				client := http.Client{Transport: check.transport, Timeout: time.Second}
				defer client.CloseIdleConnections()
				r, err := client.Get(check.endpoint)
				if err != nil {
					t.Fatalf("%s: %v", check.name, err)
				}
				body, err := io.ReadAll(r.Body)
				_ = r.Body.Close()
				if err != nil || r.StatusCode != http.StatusOK || string(body) != "routed" {
					t.Fatalf("%s: status %d, body %q, error %v", check.name, r.StatusCode, body, err)
				}
			}
			assertCanBind(t, "tcp", conflictAddr)
			s.stop()
			for _, addr := range addresses {
				assertCanBind(t, "tcp", addr)
			}
			assertCanBind(t, "udp", tunnelAddr)
		})
	}
}

func TestProfileInboundsYieldToAppPortsAndRollback(t *testing.T) {
	reserve := func() net.Listener {
		t.Helper()
		l, err := net.Listen("tcp4", "127.0.0.1:0")
		if err != nil {
			t.Fatal(err)
		}
		t.Cleanup(func() { _ = l.Close() })
		return l
	}
	port := func(l net.Listener) int { return l.Addr().(*net.TCPAddr).Port }
	controller, app := reserve(), reserve()
	first, second := reserve(), reserve()
	if port(first) > port(second) {
		first, second = second, first
	}
	data := fmt.Sprintf(`proxies: [{name: local, type: direct}]
port: %d
listeners:
  - {name: overlaps-app-proxy, type: http, port: %d}
  - {name: overlaps-controller, type: mixed, port: %d}
  - name: partial
    type: vless
    port: '%d/%d'
    allow-insecure: true
    users: [{uuid: 'e5ccee36-a57c-4574-b50c-290d755c781d'}]
`, port(app), port(app), port(controller), port(first), port(second))
	cfg := parseRuntimeConfig(t, []byte(data), "")
	ctx, cancel := context.WithCancel(context.Background())
	embedctx.Set(ctx)
	s := &vpnSession{ctx: ctx, cancel: cancel, started: true, cfg: cfg}
	defer s.stop()
	_ = app.Close()
	if err := s.applyConfig(cfg, nil); err != nil {
		t.Fatal(err)
	}
	if got := listener.GetPorts().Port; got != port(app) {
		t.Fatalf("application HTTP port did not bind: %d", got)
	}
	_ = first.Close()
	s.startProfileInbounds(cfg, false)
	if len(s.inbounds) != 0 {
		t.Fatal("a profile listener survived a bind conflict")
	}
	rebound, err := net.Listen("tcp4", first.Addr().String())
	if err != nil {
		t.Fatalf("partially bound VLESS retained its first socket: %v", err)
	}
	_ = rebound.Close()
}
