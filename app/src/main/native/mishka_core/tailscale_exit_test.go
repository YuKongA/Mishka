package main

import (
	"context"
	"errors"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"net/netip"
	"os"
	"path/filepath"
	"sync/atomic"
	"testing"
	"time"

	"github.com/metacubex/mihomo/adapter/outbound"
	"github.com/metacubex/mihomo/component/resolver"
	C "github.com/metacubex/mihomo/constant"
	"github.com/metacubex/mihomo/tunnel"
	"github.com/metacubex/tailscale/ipn"
	"github.com/metacubex/tailscale/ipn/ipnstate"
	"github.com/metacubex/tailscale/types/key"
	D "github.com/miekg/dns"

	"mishka_core/embedctx"
)

func TestTailscaleExitHalfCloseKeepsResponseReadable(t *testing.T) {
	listener, err := net.Listen("tcp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer listener.Close()
	client, err := net.DialTimeout("tcp", listener.Addr().String(), time.Second)
	if err != nil {
		t.Fatal(err)
	}
	defer client.Close()
	peer, err := listener.Accept()
	if err != nil {
		t.Fatal(err)
	}
	defer peer.Close()
	deadline := time.Now().Add(time.Second)
	_ = peer.SetDeadline(deadline)
	_ = client.SetDeadline(deadline)
	conn := &exitConn{Conn: outbound.NewConn(client, outbound.NewDirect())}
	if err := conn.CloseWrite(); err != nil {
		t.Fatal(err)
	}
	if _, err := peer.Read(make([]byte, 1)); !errors.Is(err, io.EOF) {
		t.Fatalf("upstream did not observe the half-close: %v", err)
	}
	if _, err := peer.Write([]byte("response")); err != nil {
		t.Fatal(err)
	}
	response := make([]byte, len("response"))
	if _, err := io.ReadFull(conn, response); err != nil || string(response) != "response" {
		t.Fatalf("response after half-close = %q, %v", response, err)
	}
}

func TestTailscaleExitFirstUDPDatagramReusesResolvedIP(t *testing.T) {
	const host = "exit-udp.test"
	receiver, err := net.ListenUDP("udp4", net.UDPAddrFromAddrPort(netip.MustParseAddrPort("127.0.0.1:0")))
	if err != nil {
		t.Fatal(err)
	}
	defer receiver.Close()
	peer := receiver.LocalAddr().(*net.UDPAddr).AddrPort()
	ctx, cancel := context.WithCancel(t.Context())
	embedctx.Set(ctx)
	oldStatus, oldResolver := tunnel.Status(), resolver.DefaultResolver
	t.Cleanup(func() {
		cancel()
		embedctx.Drain()
		embedctx.Set(context.Background())
		tunnel.SetVPNDestination(nil)
		resolver.DefaultResolver = oldResolver
		switch oldStatus {
		case tunnel.Inner:
			tunnel.OnInnerLoading()
		case tunnel.Running:
			tunnel.OnRunning()
		default:
			tunnel.OnSuspend()
		}
	})
	r := &exitUDPResolver{host: host, first: peer.Addr()}
	resolver.DefaultResolver = r
	upstream := &exitUDPTestProxy{peer: peer, resolver: r}
	proxy := &exitProxy{Proxy: upstream, route: &exitRoute{ctx: ctx, phase: exitActive}}
	tunnel.SetVPNDestination(func(*C.Metadata) C.Proxy { return proxy })
	tunnel.OnInnerLoading()
	metadata := &C.Metadata{NetWork: C.UDP, Type: C.INNER, Host: host, DstPort: peer.Port()}
	tunnel.Tunnel.HandleUDPPacket(exitUDPTestPacket{}, metadata)

	_ = receiver.SetReadDeadline(time.Now().Add(time.Second))
	var data [32]byte
	n, _, err := receiver.ReadFromUDP(data[:])
	if err != nil || string(data[:n]) != "first packet" {
		t.Fatalf("first UDP datagram = %q, err = %v; DNS lookups = %d", data[:n], err, r.lookups.Load())
	}
	if got := r.lookups.Load(); got != 1 {
		t.Fatalf("first UDP datagram made %d DNS lookups, want 1", got)
	}
}

type exitUDPResolver struct {
	resolver.Resolver
	host    string
	first   netip.Addr
	lookups atomic.Int32
}

func (*exitUDPResolver) Invalid() bool { return true }
func (r *exitUDPResolver) LookupIP(ctx context.Context, host string) ([]netip.Addr, error) {
	return r.LookupIPv4(ctx, host)
}
func (r *exitUDPResolver) LookupIPv4(_ context.Context, host string) ([]netip.Addr, error) {
	if host != r.host {
		return nil, resolver.ErrIPNotFound
	}
	if r.lookups.Add(1) == 1 {
		return []netip.Addr{r.first}, nil
	}
	return []netip.Addr{netip.MustParseAddr("127.0.0.2")}, nil
}

type exitUDPTestProxy struct {
	C.Proxy
	peer     netip.AddrPort
	resolver *exitUDPResolver
}

func (*exitUDPTestProxy) Name() string     { return "exit-udp-test" }
func (*exitUDPTestProxy) SupportUDP() bool { return true }
func (p *exitUDPTestProxy) ListenPacketContext(_ context.Context, m *C.Metadata) (C.PacketConn, error) {
	if m.Host != "" || m.AddrPort() != p.peer {
		return nil, errors.New("UDP socket was not opened for the resolved destination")
	}
	pc, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1)})
	if err != nil {
		return nil, err
	}
	return &exitUDPTestConn{outbound.NewPacketConn(pc, outbound.NewDirect()), p.resolver}, nil
}

type exitUDPTestConn struct {
	C.PacketConn
	resolver *exitUDPResolver
}

func (c *exitUDPTestConn) ResolveUDP(ctx context.Context, m *C.Metadata) error {
	ip, err := resolver.ResolveIPWithResolver(ctx, m.Host, c.resolver)
	if err == nil {
		m.DstIP = ip
	}
	return err
}

type exitUDPTestPacket struct{}

func (exitUDPTestPacket) Data() []byte { return []byte("first packet") }
func (exitUDPTestPacket) Drop()        {}
func (exitUDPTestPacket) LocalAddr() net.Addr {
	return net.UDPAddrFromAddrPort(netip.MustParseAddrPort("192.0.2.10:46000"))
}
func (exitUDPTestPacket) WriteBack([]byte, net.Addr) (int, error) { return 0, net.ErrClosed }

// The simulated tailnet peer speaks the real Peer API over a TCP socket.
// Physical DNS cannot produce the address asserted below.
func TestTailscaleExitDNSQueriesOnlyTheSelectedPeer(t *testing.T) {
	const name = "controlled-exit.test."
	peer := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Method != http.MethodPost || r.URL.Path != "/dns-query" || r.Header.Get("Content-Type") != "application/dns-message" {
			http.Error(w, "wrong request", http.StatusBadRequest)
			return
		}
		wire, err := io.ReadAll(r.Body)
		query := new(D.Msg)
		if err != nil || query.Unpack(wire) != nil || len(query.Question) != 1 || query.Question[0].Name != name {
			http.Error(w, "wrong DNS query", http.StatusBadRequest)
			return
		}
		answer := new(D.Msg).SetReply(query)
		answer.Answer = []D.RR{&D.A{Hdr: D.RR_Header{Name: name, Rrtype: D.TypeA, Class: D.ClassINET, Ttl: 5}, A: net.IPv4(192, 0, 2, 23)}}
		answer.Id = 0
		response, err := answer.Pack()
		if err != nil {
			http.Error(w, "invalid DNS response", http.StatusInternalServerError)
			return
		}
		w.Header().Set("Content-Type", "application/dns-message")
		_, _ = w.Write(response)
	}))
	defer peer.Close()
	wantedPeer := netip.MustParseAddrPort("100.64.0.2:58436")
	exit := &tailscaleExit{proxy: exitDNSTestProxy{want: wantedPeer, listener: peer.Listener.Addr()}}
	client := exitDNS{exit: exit}
	query := new(D.Msg).SetQuestion(name, D.TypeA)
	exit.publish(t.Context(), exitActive, "fixture", wantedPeer)
	answer, err := client.ExchangeContext(t.Context(), query)
	if err != nil || answer.Id != query.Id || len(answer.Answer) != 1 || answer.Answer[0].(*D.A).A.String() != "192.0.2.23" {
		t.Fatalf("exit DNS response = %v, %v", answer, err)
	}
	exit.publish(t.Context(), exitError, "", netip.AddrPort{})
	if response, err := client.ExchangeContext(t.Context(), query); response != nil || !errors.Is(err, errExitUnavailable) {
		t.Fatalf("unavailable exit DNS did not fail closed: %v, %v", response, err)
	}
}

type exitDNSTestProxy struct {
	C.Proxy
	want     netip.AddrPort
	listener net.Addr
}

func (p exitDNSTestProxy) DialContext(ctx context.Context, metadata *C.Metadata) (C.Conn, error) {
	if metadata.AddrPort() != p.want || metadata.Host != "" || metadata.NetWork != C.TCP {
		return nil, errors.New("DNS was not sent to the selected tailnet peer")
	}
	var dialer net.Dialer
	conn, err := dialer.DialContext(ctx, "tcp", p.listener.String())
	if err != nil {
		return nil, err
	}
	return outbound.NewConn(conn, outbound.NewDirect()), nil
}

func TestTailscaleExitReadiness(t *testing.T) {
	ip := netip.MustParseAddr("100.64.0.2")
	st := &ipnstate.Status{BackendState: ipn.Starting.String()}
	assert := func(request string, automatic, enrolled, authenticated bool, want exitPhase, wantName string) {
		t.Helper()
		if phase, name := exitStatus(st, request, automatic, enrolled, authenticated); phase != want || name != wantName {
			t.Fatalf("%s (enrolled=%t, authenticated=%t): got (%d, %q), want (%d, %q)",
				st.BackendState, enrolled, authenticated, phase, name, want, wantName)
		}
	}
	// 已注册节点正常重启启动中应停留在 pending（仍 RejectDrop），不提前报错。
	assert(ip.String(), false, false, false, exitPending, "")
	assert(ip.String(), false, true, false, exitPending, "")
	assert(ip.String(), false, true, true, exitError, "")

	st.BackendState = ipn.NeedsLogin.String()
	st.AuthURL = "https://example.test/login"
	assert(ip.String(), false, false, false, exitLogin, "")
	// 已注册节点重启后若需要重新认证，不得回退到 exitLogin（DIRECT）。
	assert(ip.String(), false, true, false, exitError, "")
	assert(ip.String(), false, false, true, exitError, "")
	assert(ip.String(), false, true, true, exitError, "")

	st.BackendState = ipn.Running.String()
	assert(ip.String(), false, true, true, exitError, "")
	st.ExitNodeStatus = &ipnstate.ExitNodeStatus{ID: "exit", Online: true}
	st.Peer = map[key.NodePublic]*ipnstate.PeerStatus{{}: {
		ID: "exit", DNSName: "router.example.test.", TailscaleIPs: []netip.Addr{ip}, ExitNodeOption: true,
	}}
	assert(ip.String(), false, true, true, exitActive, "router.example.test")
	assert("auto", true, true, true, exitActive, "router.example.test")
	assert("100.64.0.9", false, true, true, exitError, "")
	st.ExitNodeStatus.Online = false
	assert("auto", true, true, true, exitError, "")
}

func TestTailscaleEnrolledDetection(t *testing.T) {
	dir := t.TempDir()
	if tailscaleEnrolled(filepath.Join(dir, "missing")) {
		t.Fatal("missing directory reported as enrolled")
	}
	if tailscaleEnrolled(dir) {
		t.Fatal("empty directory reported as enrolled")
	}
	statePath := filepath.Join(dir, "tailscaled.state")
	for _, tc := range []struct {
		name string
		body string
		want bool
	}{
		{"machine key only", `{"_machinekey":"fixture-machine"}`, false},
		{"null current profile", `{"_current-profile":null}`, false},
		{"empty current profile", `{"_current-profile":""}`, false},
		{"saved profile", `{"_current-profile":"cHJvZmlsZS1hYmNk","profile-abcd":"e30="}`, true},
		{"corrupted json fails closed", `{broken`, true},
	} {
		t.Run(tc.name, func(t *testing.T) {
			if err := os.WriteFile(statePath, []byte(tc.body), 0o600); err != nil {
				t.Fatal(err)
			}
			if got := tailscaleEnrolled(dir); got != tc.want {
				t.Fatalf("tailscaleEnrolled(%s) = %t, want %t", tc.name, got, tc.want)
			}
		})
	}
	linkDir := t.TempDir()
	if err := os.Symlink(statePath, filepath.Join(linkDir, "tailscaled.state")); err != nil {
		t.Fatal(err)
	}
	if !tailscaleEnrolled(linkDir) {
		t.Fatal("symlinked state file must fail closed")
	}
}

type observedExitConn struct{ closed chan struct{} }

func (c *observedExitConn) Close() error { close(c.closed); return nil }

func TestTailscaleExitClosesBootstrapFlows(t *testing.T) {
	e := &tailscaleExit{}
	e.publish(t.Context(), exitLogin, "", netip.AddrPort{})
	old := e.state.Load()
	conn := &observedExitConn{closed: make(chan struct{})}
	wrapped, err := dialWithExitRoute(t.Context(), old, func(context.Context) (io.Closer, error) { return conn, nil },
		func(c io.Closer, _ func() bool) io.Closer { return c })
	if err != nil || wrapped != conn {
		t.Fatalf("bootstrap dial failed: %v", err)
	}
	// If the exit cannot be applied, old bootstrap sockets must close too.
	e.publish(t.Context(), exitError, "", netip.AddrPort{})
	select {
	case <-conn.closed:
	case <-t.Context().Done():
		t.Fatal("bootstrap socket survived exit activation")
	}
	_, err = dialWithExitRoute(t.Context(), old, func(context.Context) (io.Closer, error) {
		t.Fatal("obsolete route was allowed to dial")
		return nil, nil
	}, nil)
	if !errors.Is(err, errExitUnavailable) {
		t.Fatalf("obsolete route returned %v", err)
	}
	if !errors.Is(err, tunnel.ErrManagedRouteUnavailable) {
		t.Fatalf("errExitUnavailable must wrap ErrManagedRouteUnavailable to stop tunnel retry: %v", err)
	}
}
