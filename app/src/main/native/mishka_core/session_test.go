package main

import (
	"context"
	"io"
	"net"
	"net/netip"
	"strconv"
	"testing"
	"time"

	"mishka_core/embedctx"

	"github.com/metacubex/http/httptest"
	"github.com/metacubex/mihomo/adapter"
	"github.com/metacubex/mihomo/adapter/outbound"
	"github.com/metacubex/mihomo/component/iface/anet"
	"github.com/metacubex/mihomo/component/profile/cachefile"
	C "github.com/metacubex/mihomo/constant"
	"github.com/metacubex/mihomo/hub/route"
	"github.com/metacubex/mihomo/listener/inner"
	"github.com/metacubex/mihomo/tunnel"
	"github.com/metacubex/mihomo/tunnel/statistic"
)

func TestCacheRetiresBetweenProfiles(t *testing.T) {
	old := C.Path.HomeDir()
	t.Cleanup(func() { resetProfileCache(); C.SetHomeDir(old) })
	a, b := t.TempDir(), t.TempDir()
	for _, step := range []struct{ dir, want, put string }{{a, "", "A"}, {b, "", "B"}, {a, "A", ""}} {
		resetProfileCache()
		C.SetHomeDir(step.dir)
		cache := cachefile.Cache()
		if cache.DB == nil {
			t.Fatal("open cache")
		}
		if got := string(cache.GetStorage("profile")); got != step.want {
			t.Fatalf("cache contained %q, want %q", got, step.want)
		}
		if step.put != "" {
			cache.SetStorage("profile", []byte(step.put))
		}
	}
}

func TestStopReleasesPendingReservation(t *testing.T) {
	if mishkaPrepareVPN() != 1 || mishkaPrepareVPN() != 0 {
		t.Fatal("overlapping VPN reservations")
	}
	mishkaStopVPN()
	mishkaStopVPN()
	if mishkaPrepareVPN() != 1 {
		t.Fatal("failed to reclaim cancelled reservation")
	}
	mishkaStopVPN()
}

func TestControllerReadinessAndRebind(t *testing.T) {
	addr := "127.0.0.1:0"
	route.SetEmbedMode(true)
	for _, secret := range []string{"error: profile A", "profile B"} {
		l, err := net.Listen("tcp", addr)
		if err != nil {
			t.Fatal(err)
		}
		addr = l.Addr().String()
		ctx, cancel := context.WithCancel(context.Background())
		c := serveController(ctx, l, secret, route.Cors{})
		if err := c.authenticate(ctx, "wrong"); err == nil {
			cancel()
			c.close()
			t.Fatal("controller accepted wrong secret")
		}
		err = c.authenticate(ctx, secret)
		cancel()
		c.close()
		if err != nil {
			t.Fatal(err)
		}
	}
}

type handshakeProxy struct {
	*outbound.Direct
	conn C.Conn
}

func (p *handshakeProxy) DialContext(ctx context.Context, _ *C.Metadata) (C.Conn, error) {
	if err := ctx.Err(); err != nil {
		return nil, err
	}
	return p.conn, nil
}

type stalledHandshake struct {
	C.Conn
	writing chan struct{}
}

func (*stalledHandshake) NeedHandshake() bool { return true }

func (c *stalledHandshake) Write(p []byte) (int, error) {
	close(c.writing)
	return c.Conn.Write(p)
}

func TestStopInterruptsUntrackedHandshake(t *testing.T) {
	ctx, cancel := context.WithCancel(context.Background())
	s := &vpnSession{ctx: ctx, cancel: cancel, started: true}
	embedctx.Set(ctx)
	direct := outbound.NewDirect()
	remote, silentPeer := net.Pipe()
	defer silentPeer.Close()
	handshake := &stalledHandshake{outbound.NewConn(remote, direct), make(chan struct{})}
	proxy := &handshakeProxy{direct, handshake}
	tunnel.UpdateProxies(map[string]C.Proxy{"test": adapter.NewProxy(proxy)}, nil)
	tunnel.OnInnerLoading()
	inner.New(tunnel.Tunnel)
	in, app := net.Pipe()
	defer app.Close()
	go tunnel.Tunnel.HandleTCPConn(in, &C.Metadata{Type: C.INNER, NetWork: C.TCP, DstIP: netip.MustParseAddr("127.0.0.1"), DstPort: 443, SpecialProxy: "test"})
	go func() { _, _ = app.Write([]byte("hello")) }()
	defer s.stop()
	select {
	case <-handshake.writing:
	case <-time.After(3 * time.Second):
		silentPeer.Close()
		t.Fatal("outbound handshake did not start")
	}
	statistic.DefaultManager.PushUploaded(19)
	statistic.DefaultManager.PushDownloaded(37)
	stopped := make(chan struct{})
	go func() { s.stop(); close(stopped) }()
	select {
	case <-stopped:
	case <-time.After(3 * time.Second):
		silentPeer.Close()
		t.Fatal("stop waited for the silent peer")
	}
	if inner.GetTunnel() != nil {
		t.Fatal("bootstrap still points at the suspended tunnel")
	}
	if up, down := statistic.DefaultManager.Total(); up != 0 || down != 0 {
		t.Fatalf("retired session still accounts for %d up and %d down", up, down)
	}
}

func TestTrackerJoiningAfterStopSweepCloses(t *testing.T) {
	ctx, cancel := context.WithCancel(context.Background())
	embedctx.Set(ctx)
	cancel()
	closeTrackedConnections()
	c, peer := net.Pipe()
	defer peer.Close()
	tracker := statistic.NewTCPTracker(outbound.NewConn(c, outbound.NewDirect()), statistic.DefaultManager, &C.Metadata{}, nil, 0, 0, false)
	defer tracker.Close()
	if statistic.DefaultManager.Get(tracker.ID()) != nil {
		t.Fatal("late tracker survived cancellation")
	}
	peer.SetReadDeadline(time.Now().Add(time.Second))
	if _, err := peer.Read(make([]byte, 1)); err != io.EOF {
		t.Fatalf("peer read after late registration = %v, want EOF", err)
	}
}

func TestControllerMetricStreamsHonorCancellation(t *testing.T) {
	h := route.EmbeddedHandler("test", route.Cors{})
	for _, path := range []string{"/traffic", "/memory"} {
		t.Run(path, func(t *testing.T) {
			ctx, cancel := context.WithCancel(context.Background())
			cancel()
			req := httptest.NewRequest("GET", path, nil).WithContext(ctx)
			req.Header.Set("Authorization", "Bearer test")
			w := httptest.NewRecorder()
			finished := make(chan struct{})
			go func() { h.ServeHTTP(w, req); close(finished) }()
			select {
			case <-finished:
				if w.Code != 200 || w.Body.Len() != 0 {
					t.Fatalf("cancelled stream returned %d %q", w.Code, w.Body.String())
				}
			case <-time.After(500 * time.Millisecond):
				t.Fatal("cancelled stream waited for a sample")
			}
		})
	}
}

func TestOwnerEndpointUsesNumericScope(t *testing.T) {
	ifaces, err := anet.Interfaces()
	if err != nil || len(ifaces) == 0 {
		t.Fatalf("enumerate interfaces: %v", err)
	}
	ip := net.ParseIP("fe80::1")
	zone := strconv.Itoa(ifaces[0].Index)
	for _, scope := range []string{ifaces[0].Name, zone} {
		got, err := ownerEndpoint(&net.UDPAddr{IP: ip, Port: 443, Zone: scope})
		if err != nil || got != "[fe80::1%"+zone+"]:443" {
			t.Fatalf("owner endpoint for %q = %q, %v", scope, got, err)
		}
	}
}
