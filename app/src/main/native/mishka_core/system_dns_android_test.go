//go:build android && cmfa

package main

import (
	"context"
	"errors"
	"fmt"
	"net"
	"net/netip"
	"slices"
	"testing"
	"time"

	"github.com/metacubex/mihomo/component/resolver"
	"github.com/metacubex/mihomo/config"
	C "github.com/metacubex/mihomo/constant"
	P "github.com/metacubex/mihomo/constant/provider"
	"github.com/metacubex/mihomo/dns"
	D "github.com/miekg/dns"
	"mishka_core/embedctx"
)

// 正 TTL 让缺失缓存失效的错误可观测；查询走真实 loopback UDP，而非替换 resolver。
func startLocalSystemDNSServer(t *testing.T, answer string) string {
	t.Helper()
	conn, err := net.ListenPacket("udp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	address := conn.LocalAddr().String()
	done := make(chan error, 1)
	go func() {
		buffer := make([]byte, 4096)
		for {
			n, peer, err := conn.ReadFrom(buffer)
			if err != nil {
				if errors.Is(err, net.ErrClosed) {
					err = nil
				}
				done <- err
				return
			}
			var request D.Msg
			if err := request.Unpack(buffer[:n]); err != nil {
				done <- err
				return
			}
			response := new(D.Msg)
			response.SetReply(&request)
			response.RecursionAvailable = true
			for _, question := range request.Question {
				if question.Qtype == D.TypeA {
					response.Answer = append(response.Answer, &D.A{
						Hdr: D.RR_Header{Name: question.Name, Rrtype: D.TypeA, Class: D.ClassINET, Ttl: 600},
						A:   net.ParseIP(answer),
					})
				}
			}
			packet, err := response.Pack()
			if err == nil {
				_, err = conn.WriteTo(packet, peer)
			}
			if err != nil {
				done <- err
				return
			}
		}
	}()
	t.Cleanup(func() {
		_ = conn.Close()
		if err := <-done; err != nil {
			t.Errorf("local DNS server: %v", err)
		}
	})
	return address
}

func TestAndroidSystemDNSLifecycle(t *testing.T) {
	ctx, cancel := context.WithCancel(context.Background())
	embedctx.Set(ctx)
	defer func() { cancel(); embedctx.Drain() }()
	first := startLocalSystemDNSServer(t, "192.0.2.10")
	second := startLocalSystemDNSServer(t, "192.0.2.20")

	previousDefault := resolver.DefaultResolver
	previousDirect := resolver.DirectHostResolver
	previousProxy := resolver.ProxyServerHostResolver
	previousSystem := resolver.SystemResolver
	systemDNSState.Lock()
	previousServers := slices.Clone(systemDNSState.servers)
	previousNetwork := systemDNSState.network
	previousInitialized := systemDNSState.initialized
	systemDNSState.Unlock()
	t.Cleanup(func() {
		systemDNSState.Lock()
		dns.UpdateSystemDNS(previousServers)
		dns.FlushCacheWithDefaultResolver()
		systemDNSState.servers = previousServers
		applyPhysicalNetwork(previousNetwork)
		systemDNSState.network = previousNetwork
		systemDNSState.initialized = previousInitialized
		systemDNSState.Unlock()
		resolver.DefaultResolver = previousDefault
		resolver.DirectHostResolver = previousDirect
		resolver.ProxyServerHostResolver = previousProxy
		resolver.SystemResolver = previousSystem
	})

	rs := dns.NewResolver(dns.Config{
		Main:         []dns.NameServer{{Net: "system"}},
		DirectServer: []dns.NameServer{{Net: "system"}},
		ProxyServer:  []dns.NameServer{{Net: "system"}},
	})
	resolver.DefaultResolver = rs
	resolver.DirectHostResolver = rs.DirectResolver
	resolver.ProxyServerHostResolver = rs.ProxyResolver
	// 独立全局实例有公共 DNS 兜底，测试必须隔离掉它。
	resolver.SystemResolver = dns.NewResolver(dns.Config{Main: []dns.NameServer{{Net: "system"}}}).Resolver
	consumers := []struct {
		name string
		r    resolver.Resolver
	}{
		{"normal", resolver.DefaultResolver},
		{"direct", resolver.DirectHostResolver},
		{"proxy", resolver.ProxyServerHostResolver},
		{"system", resolver.SystemResolver},
	}
	lookup := func(r resolver.Resolver, host string) ([]netip.Addr, error) {
		ctx, cancel := context.WithTimeout(context.Background(), 2*time.Second)
		defer cancel()
		return r.LookupIPv4(ctx, host)
	}
	assertAnswer := func(host, want string) {
		t.Helper()
		for _, consumer := range consumers {
			got, err := lookup(consumer.r, host)
			if err != nil || len(got) != 1 || got[0].String() != want {
				t.Fatalf("%s lookup(%q) = %v, %v; want %s", consumer.name, host, got, err, want)
			}
		}
	}
	assertEmpty := func(host string) {
		t.Helper()
		for _, consumer := range consumers {
			if got, err := lookup(consumer.r, host); err == nil || len(got) != 0 {
				t.Fatalf("%s lookup after clear = %v, %v; want failure", consumer.name, got, err)
			}
		}
	}
	if err := updateSystemDNSCommaList("", physicalNetwork{handle: 1}); err != nil {
		t.Fatal(err)
	}
	assertEmpty("empty.mishka.invalid")
	if err := updateSystemDNSCommaList(first, physicalNetwork{handle: 1}); err != nil {
		t.Fatal(err)
	}
	const cached = "cached.mishka.invalid"
	assertAnswer(cached, "192.0.2.10")

	for i, malformed := range []string{"dns.example:53", "127.0.0.1:0", first + ",not-an-address"} {
		if err := updateSystemDNSCommaList(malformed, physicalNetwork{handle: 2}); err == nil {
			t.Fatal("malformed network snapshot accepted")
		}
		assertAnswer(fmt.Sprintf("malformed-%d.mishka.invalid", i), "192.0.2.10")
	}
	if err := updateSystemDNSCommaList(first+",bad", physicalNetwork{handle: 1}); err == nil {
		t.Fatal("malformed comma list was accepted")
	}
	assertAnswer("malformed-comma.mishka.invalid", "192.0.2.10")

	initialVersion := networkVersion()
	if err := updateSystemDNSCommaList(second, physicalNetwork{handle: 2}); err != nil {
		t.Fatal(err)
	}
	if err := updateNetwork([]string{first}, physicalNetwork{handle: 1}, &initialVersion); err != nil {
		t.Fatal(err)
	}
	// 四类消费者复用相同域名，独立直连缓存也必须立刻读到新网络的答案。
	assertAnswer(cached, "192.0.2.20")
	if err := updateSystemDNSCommaList("", physicalNetwork{handle: 3}); err != nil {
		t.Fatal(err)
	}
	assertEmpty(cached)
}

type waitingRuleProvider struct {
	P.RuleProvider
	entered chan struct{}
	release chan struct{}
}

func (p waitingRuleProvider) Initial() error {
	close(p.entered)
	<-p.release
	return p.RuleProvider.Initial()
}

func TestNetworkUpdateWhileProviderInitializes(t *testing.T) {
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	embedctx.Set(ctx)
	home := C.Path.HomeDir()
	dir := t.TempDir()
	C.SetHomeDir(dir)
	defer C.SetHomeDir(home)
	raw, err := compileRaw([]byte(`
proxies: [{name: local, type: direct}]
dns:
  enable: true
  nameserver: ['system://']
rule-providers:
  waiting: {type: inline, behavior: domain, payload: [example.com]}
rules: ['MATCH,DIRECT']
`), nil, dir)
	if err != nil {
		t.Fatal(err)
	}
	cfg, err := config.ParseRawConfig(raw)
	if err != nil {
		t.Fatal(err)
	}
	s := &vpnSession{ctx: ctx, cancel: cancel, started: true, cfg: cfg}
	defer s.stop()
	gate := waitingRuleProvider{cfg.RuleProviders["waiting"], make(chan struct{}), make(chan struct{})}
	cfg.RuleProviders["waiting"] = gate
	applied := make(chan error, 1)
	go func() { applied <- s.applyConfig(cfg, nil); close(applied) }()
	defer func() {
		close(gate.release)
		if err := <-applied; err != nil {
			t.Error(err)
		}
	}()
	select {
	case <-gate.entered:
	case <-time.After(3 * time.Second):
		t.Fatal("provider did not start")
	}
	server := startLocalSystemDNSServer(t, "192.0.2.42")
	updated := make(chan error, 1)
	go func() { updated <- updateSystemDNSCommaList(server, physicalNetwork{handle: 42}) }()
	select {
	case err := <-updated:
		if err != nil {
			t.Fatal(err)
		}
	case <-time.After(2 * time.Second):
		t.Fatal("DNS update blocked on provider initialization")
	}
	query, stop := context.WithTimeout(ctx, 2*time.Second)
	defer stop()
	ips, err := resolver.LookupIPv4(query, "during-provider.mishka.invalid")
	if err != nil || len(ips) != 1 || ips[0].String() != "192.0.2.42" {
		t.Fatalf("startup DNS lookup = %v, %v", ips, err)
	}
}
