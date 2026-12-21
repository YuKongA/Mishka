package main

import (
	"context"
	"encoding/json"
	"fmt"
	"net"
	"net/http"
	"net/http/httptest"
	"net/url"
	"sync/atomic"
	"testing"
	"time"

	mihomoHTTPTest "github.com/metacubex/http/httptest"
	"github.com/metacubex/mihomo/adapter/outboundgroup"
	"github.com/metacubex/mihomo/common/utils"
	C "github.com/metacubex/mihomo/constant"
	"github.com/metacubex/mihomo/hub/route"
	"github.com/metacubex/mihomo/listener/mixed"
	"github.com/metacubex/mihomo/tunnel"
	"mishka_core/embedctx"
)

func TestStartupLatencyUsesSavedProxyOnFirstRequest(t *testing.T) {
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	healthStarted := make(chan struct{})
	allowHealth := make(chan struct{})
	var proxied atomic.Int32
	origin := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Method != http.MethodConnect {
			w.WriteHeader(http.StatusNoContent)
			return
		}
		conn, rw, err := w.(http.Hijacker).Hijack()
		if err != nil {
			t.Error(err)
			return
		}
		defer conn.Close()
		_ = conn.SetDeadline(time.Now().Add(2 * time.Second))
		_, _ = rw.WriteString("HTTP/1.1 200 Connection Established\r\n\r\n")
		if err := rw.Flush(); err != nil {
			t.Error(err)
			return
		}
		request, err := http.ReadRequest(rw.Reader)
		if err != nil {
			t.Error(err)
			return
		}
		if request.URL.Path == "/health" {
			close(healthStarted)
			select {
			case <-allowHealth:
			case <-ctx.Done():
				return
			}
		} else {
			proxied.Add(1)
		}
		_, _ = conn.Write([]byte("HTTP/1.1 204 No Content\r\nConnection: close\r\n\r\n"))
	}))
	defer origin.Close()
	embedctx.Set(ctx)
	cfg := parseRuntimeConfig(t, []byte(fmt.Sprintf(`unified-delay: false
proxies:
  - {name: Egress, type: http, server: 127.0.0.1, port: %d}
proxy-providers:
  nodes:
    type: inline
    payload: [{name: ProviderEgress, type: http, server: 127.0.0.1, port: %d}]
proxy-groups:
  - {name: Outbound, type: select, proxies: [REJECT, Egress]}
  - {name: ProviderOutbound, type: select, proxies: [REJECT], use: [nodes]}
  - {name: Stale, type: select, proxies: [DIRECT, REJECT]}
  - {name: Auto, type: url-test, proxies: [REJECT, Egress], interval: 60, url: %q}
rules: ['DOMAIN,cloudflare.probe.invalid,Outbound', 'DOMAIN,google.probe.invalid,ProviderOutbound', 'DOMAIN,auto.probe.invalid,Auto', 'MATCH,Stale']
`, origin.Listener.Addr().(*net.TCPAddr).Port, origin.Listener.Addr().(*net.TCPAddr).Port, origin.URL+"/health")), "")
	s := &vpnSession{ctx: ctx, cancel: cancel, started: true, cfg: cfg}
	defer s.stop()
	if err := s.applyConfig(cfg, map[string]string{
		"Outbound":         "Egress",
		"ProviderOutbound": "ProviderEgress",
		"Stale":            "removed-node",
	}); err != nil {
		t.Fatal(err)
	}
	if got := cfg.Proxies["Auto"].Adapter().(*outboundgroup.URLTest).Now(); got != "REJECT" {
		t.Fatalf("expected to cache the untested first candidate, got %q", got)
	}
	select {
	case <-healthStarted:
	case <-ctx.Done():
		t.Fatal("automatic health check did not begin")
	}
	route.SetEmbedMode(true)
	handler := route.EmbeddedHandler("test", route.Cors{})
	awaitEgress := func(ctx context.Context, host string) int {
		request := mihomoHTTPTest.NewRequestWithContext(ctx, "GET", "/startup/egress?host="+host, nil)
		request.Header.Set("Authorization", "Bearer test")
		response := mihomoHTTPTest.NewRecorder()
		handler.ServeHTTP(response, request)
		return response.Code
	}
	if status := awaitEgress(ctx, "direct.probe.invalid"); status != http.StatusNoContent || ctx.Err() != nil {
		t.Fatalf("direct probe waited for an unrelated group: HTTP %d", status)
	}
	short, cancelShort := context.WithTimeout(ctx, 25*time.Millisecond)
	status := awaitEgress(short, "auto.probe.invalid")
	cancelShort()
	if status == http.StatusNoContent {
		t.Fatal("automatic route was ready before its first usable health result")
	}
	close(allowHealth)
	if status := awaitEgress(ctx, "auto.probe.invalid"); status != http.StatusNoContent || ctx.Err() != nil {
		t.Fatalf("automatic route did not become ready after a usable result: HTTP %d", status)
	}
	listener, err := mixed.New("127.0.0.1:0", tunnel.Tunnel)
	if err != nil {
		t.Fatal(err)
	}
	defer listener.Close()
	transport := &http.Transport{Proxy: http.ProxyURL(&url.URL{Scheme: "http", Host: listener.Address()}), DisableKeepAlives: true}
	defer transport.CloseIdleConnections()
	client := &http.Client{Transport: transport}
	for _, target := range []string{origin.URL, "http://cloudflare.probe.invalid/", "http://google.probe.invalid/", "http://auto.probe.invalid/"} {
		request, err := http.NewRequestWithContext(ctx, http.MethodGet, target, nil)
		if err != nil {
			t.Fatal(err)
		}
		response, err := client.Do(request)
		if err != nil {
			t.Error(err)
			continue
		}
		_ = response.Body.Close()
		if response.StatusCode != http.StatusNoContent {
			t.Errorf("first request to %s returned HTTP %d, want 204", target, response.StatusCode)
		}
	}
	if got := proxied.Load(); got != 3 {
		t.Errorf("first round used proxy %d times, want 3", got)
	}
}

func TestStartupRestoresFallbackWithoutRecheckingUnhealthyNode(t *testing.T) {
	var requests atomic.Int32
	origin := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		if requests.Add(1) == 1 {
			w.WriteHeader(http.StatusServiceUnavailable)
			return
		}
		w.WriteHeader(http.StatusNoContent)
	}))
	defer origin.Close()
	ctx, cancel := context.WithTimeout(context.Background(), 3*time.Second)
	defer cancel()
	embedctx.Set(ctx)
	cfg := parseRuntimeConfig(t, []byte(fmt.Sprintf(`unified-delay: false
proxy-providers:
  nodes:
    type: inline
    health-check: {enable: false, url: %q}
    payload: [{name: Node, type: direct}]
proxy-groups:
  - {name: Backup, type: fallback, use: [nodes], expected-status: 204}
rules: ['MATCH,Backup']
`, origin.URL)), "")
	node := cfg.Providers["nodes"].Proxies()[0]
	expected, err := utils.NewUnsignedRanges[uint16]("204")
	if err != nil {
		t.Fatal(err)
	}
	if _, err := node.URLTest(ctx, origin.URL, expected); err == nil || node.AliveForTestUrl(origin.URL) {
		t.Fatalf("HTTP 503 did not mark the fallback node unhealthy: %v", err)
	}
	s := &vpnSession{ctx: ctx, cancel: cancel, started: true, cfg: cfg}
	defer s.stop()
	if err := s.applyConfig(cfg, map[string]string{"Backup": "Node"}); err != nil {
		t.Fatal(err)
	}
	if got := requests.Load(); got != 1 {
		t.Fatalf("restoring a fallback selection performed %d extra health probes", got-1)
	}
	if err := cfg.Proxies["Backup"].Adapter().(outboundgroup.SelectAble).Set("Node"); err != nil {
		t.Fatal(err)
	}
	if got := requests.Load(); got != 2 {
		t.Fatalf("manual selection did not recheck the unhealthy node: %d total probes", got)
	}
}

func TestGroupHealthCheckSharesStartupProbeAndPreservesSelection(t *testing.T) {
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	started := make(chan struct{})
	release := make(chan struct{})
	var requests atomic.Int32
	origin := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if requests.Add(1) == 1 {
			close(started)
		}
		select {
		case <-release:
			w.WriteHeader(http.StatusNoContent)
		case <-r.Context().Done():
		}
	}))
	defer origin.Close()
	embedctx.Set(ctx)
	cfg := parseRuntimeConfig(t, []byte(fmt.Sprintf(`unified-delay: false
proxies: [{name: local, type: direct}]
proxy-groups:
  - {name: Auto, type: url-test, proxies: [DIRECT], url: %q, expected-status: 204, interval: 60}
rules: ['MATCH,DIRECT']
`, origin.URL)), "")
	s := &vpnSession{ctx: ctx, cancel: cancel, started: true, cfg: cfg}
	defer s.stop()
	if err := s.applyConfig(cfg, nil); err != nil {
		t.Fatal(err)
	}
	cfg.Proxies["Auto"].Adapter().(outboundgroup.SelectAble).ForceSet("DIRECT")

	select {
	case <-started:
	case <-ctx.Done():
		t.Fatal("startup health check did not reach the configured URL")
	}

	route.SetEmbedMode(true)
	handler := route.EmbeddedHandler("test", route.Cors{})
	probe := mihomoHTTPTest.NewRequestWithContext(ctx, "GET", "/group/Auto/healthcheck", nil)
	probe.Header.Set("Authorization", "Bearer test")
	response := mihomoHTTPTest.NewRecorder()
	finished := make(chan struct{})
	go func() {
		defer close(finished)
		handler.ServeHTTP(response, probe)
	}()
	defer func() { cancel(); <-finished }()
	close(release)
	select {
	case <-finished:
	case <-ctx.Done():
		t.Fatal("group health check did not return")
	}
	if response.Code != http.StatusNoContent || requests.Load() != 1 {
		t.Fatalf("group check returned HTTP %d after %d upstream probes", response.Code, requests.Load())
	}
	if got := cfg.Proxies["DIRECT"].LastDelayForTestUrl(origin.URL); got == 0 || got == 0xffff {
		t.Fatalf("configured URL did not record a valid delay: %d", got)
	}
	data, err := cfg.Proxies["Auto"].MarshalJSON()
	if err != nil {
		t.Fatal(err)
	}
	var group struct{ Fixed string }
	if err := json.Unmarshal(data, &group); err != nil || group.Fixed != "DIRECT" {
		t.Fatalf("group pin after health check = %q, error = %v", group.Fixed, err)
	}
}

func TestGroupHealthCheckProbesProviderWithoutHealthURL(t *testing.T) {
	var requests atomic.Int32
	origin := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		requests.Add(1)
		w.WriteHeader(http.StatusNoContent)
	}))
	defer origin.Close()
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	embedctx.Set(ctx)
	cfg := parseRuntimeConfig(t, []byte(fmt.Sprintf(`unified-delay: false
proxy-providers:
  unconfigured:
    type: inline
    payload: [{name: unconfigured-node, type: direct}]
  configured:
    type: inline
    health-check: {enable: false, url: %q}
    payload: [{name: configured-node, type: direct}]
proxy-groups:
  - {name: Probe, type: select, use: [unconfigured, configured]}
  - {name: Filtered, type: select, use: [unconfigured], url: %q, filter: '^other-node$'}
rules: ['MATCH,DIRECT']
`, origin.URL, origin.URL)), "")
	s := &vpnSession{ctx: ctx, cancel: cancel, started: true, cfg: cfg}
	defer s.stop()
	if err := s.applyConfig(cfg, nil); err != nil {
		t.Fatal(err)
	}
	if requests.Load() != 0 {
		t.Fatal("manual health check unexpectedly ran during startup")
	}
	route.SetEmbedMode(true)
	handler := route.EmbeddedHandler("test", route.Cors{})
	probe := mihomoHTTPTest.NewRequestWithContext(ctx, "GET", "/group/Probe/healthcheck", nil)
	probe.Header.Set("Authorization", "Bearer test")
	response := mihomoHTTPTest.NewRecorder()
	handler.ServeHTTP(response, probe)
	if response.Code != http.StatusNoContent || requests.Load() != 2 {
		t.Fatalf("group check returned HTTP %d after %d upstream probes; want two probes", response.Code, requests.Load())
	}
	node := cfg.Providers["unconfigured"].Proxies()[0]
	if delay := node.LastDelayForTestUrl(origin.URL); delay == 0 || delay == 0xffff {
		t.Fatalf("provider did not record latency for the group's inherited URL: %d", delay)
	}
}

func TestGroupHealthCheckUsesDefaultWhenNoURLConfigured(t *testing.T) {
	target := make(chan string, 1)
	outbound := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Method == http.MethodConnect {
			select {
			case target <- r.Host:
			default:
			}
		}
		w.WriteHeader(http.StatusBadGateway)
	}))
	defer outbound.Close()
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	embedctx.Set(ctx)
	cfg := parseRuntimeConfig(t, []byte(fmt.Sprintf(`proxy-providers:
  nodes:
    type: inline
    payload: [{name: node, type: http, server: 127.0.0.1, port: %d}]
proxy-groups:
  - {name: Probe, type: select, use: [nodes]}
rules: ['MATCH,DIRECT']
`, outbound.Listener.Addr().(*net.TCPAddr).Port)), "")
	s := &vpnSession{ctx: ctx, cancel: cancel, started: true, cfg: cfg}
	defer s.stop()
	if err := s.applyConfig(cfg, nil); err != nil {
		t.Fatal(err)
	}
	route.SetEmbedMode(true)
	handler := route.EmbeddedHandler("test", route.Cors{})
	probe := mihomoHTTPTest.NewRequestWithContext(ctx, "GET", "/group/Probe/healthcheck", nil)
	probe.Header.Set("Authorization", "Bearer test")
	response := mihomoHTTPTest.NewRecorder()
	handler.ServeHTTP(response, probe)
	if response.Code != http.StatusNoContent {
		t.Fatalf("group check returned HTTP %d", response.Code)
	}
	select {
	case got := <-target:
		if got != "www.gstatic.com:443" {
			t.Fatalf("default probe destination = %q", got)
		}
	default:
		t.Fatal("group check did not dial the default URL")
	}
}

func TestProxyDelayReportsUnexpectedStatusAndDeadlineSeparately(t *testing.T) {
	origin := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path == "/slow" {
			<-r.Context().Done()
			return
		}
		w.WriteHeader(http.StatusOK)
	}))
	defer origin.Close()
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	embedctx.Set(ctx)
	cfg := parseRuntimeConfig(t, []byte("proxies: [{name: local, type: direct}]\nunified-delay: false\nrules: ['MATCH,DIRECT']\n"), "")
	s := &vpnSession{ctx: ctx, cancel: cancel, started: true, cfg: cfg}
	defer s.stop()
	if err := s.applyConfig(cfg, nil); err != nil {
		t.Fatal(err)
	}
	if got := cfg.Providers["default"].HealthCheckURL(); got != C.DefaultTestURL {
		t.Fatalf("implicit GLOBAL probe URL = %q, want %q", got, C.DefaultTestURL)
	}
	route.SetEmbedMode(true)
	handler := route.EmbeddedHandler("test", route.Cors{})
	for _, tc := range []struct {
		path, expected, timeout string
		status                  int
	}{
		{"/ok", "200", "1000", http.StatusOK},
		{"/ok", "204", "1000", http.StatusServiceUnavailable},
		{"/slow", "204", "50", http.StatusGatewayTimeout},
	} {
		query := url.Values{"url": {origin.URL + tc.path}, "expected": {tc.expected}, "timeout": {tc.timeout}}
		request := mihomoHTTPTest.NewRequestWithContext(ctx, "GET", "/proxies/DIRECT/delay?"+query.Encode(), nil)
		request.Header.Set("Authorization", "Bearer test")
		response := mihomoHTTPTest.NewRecorder()
		handler.ServeHTTP(response, request)
		if response.Code != tc.status {
			t.Errorf("%s expected=%s: HTTP %d, want %d", tc.path, tc.expected, response.Code, tc.status)
		}
	}
}

func TestGroupHealthCheckRefreshesURLTestSelectionImmediately(t *testing.T) {
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	slow := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Method != http.MethodConnect {
			w.WriteHeader(http.StatusBadGateway)
			return
		}
		w.WriteHeader(http.StatusBadGateway)
	}))
	defer slow.Close()
	fast := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Method != http.MethodConnect {
			w.WriteHeader(http.StatusNoContent)
			return
		}
		conn, rw, err := w.(http.Hijacker).Hijack()
		if err != nil {
			t.Error(err)
			return
		}
		defer conn.Close()
		_ = conn.SetDeadline(time.Now().Add(2 * time.Second))
		_, _ = rw.WriteString("HTTP/1.1 200 Connection Established\r\n\r\n")
		if err := rw.Flush(); err != nil {
			return
		}
		if _, err := http.ReadRequest(rw.Reader); err != nil {
			return
		}
		_, _ = conn.Write([]byte("HTTP/1.1 204 No Content\r\nConnection: close\r\n\r\n"))
	}))
	defer fast.Close()
	embedctx.Set(ctx)
	cfg := parseRuntimeConfig(t, []byte(fmt.Sprintf(`unified-delay: false
proxy-providers:
  nodes:
    type: inline
    health-check: {enable: false, url: %q}
    payload:
      - {name: Broken, type: http, server: 127.0.0.1, port: %d}
      - {name: Healthy, type: http, server: 127.0.0.1, port: %d}
proxy-groups:
  - {name: Auto, type: url-test, use: [nodes], url: %q, expected-status: 204}
rules: ['MATCH,Auto']
`, fast.URL+"/health", slow.Listener.Addr().(*net.TCPAddr).Port, fast.Listener.Addr().(*net.TCPAddr).Port, fast.URL+"/health")), "")
	s := &vpnSession{ctx: ctx, cancel: cancel, started: true, cfg: cfg}
	defer s.stop()
	if err := s.applyConfig(cfg, nil); err != nil {
		t.Fatal(err)
	}
	route.SetEmbedMode(true)
	handler := route.EmbeddedHandler("test", route.Cors{})

	readNow := func() string {
		req := mihomoHTTPTest.NewRequestWithContext(ctx, "GET", "/group/Auto", nil)
		req.Header.Set("Authorization", "Bearer test")
		rec := mihomoHTTPTest.NewRecorder()
		handler.ServeHTTP(rec, req)
		if rec.Code != http.StatusOK {
			t.Fatalf("GET /group/Auto returned HTTP %d", rec.Code)
		}
		var group struct{ Now string }
		if err := json.Unmarshal(rec.Body.Bytes(), &group); err != nil {
			t.Fatal(err)
		}
		return group.Now
	}

	// 先读取一次以填满 URLTest 10s 的 fastSingle 缓存。
	if got := readNow(); got != "Broken" {
		t.Fatalf("initial cached now = %q, want Broken", got)
	}

	probe := mihomoHTTPTest.NewRequestWithContext(ctx, "GET", "/group/Auto/healthcheck", nil)
	probe.Header.Set("Authorization", "Bearer test")
	rec := mihomoHTTPTest.NewRecorder()
	handler.ServeHTTP(rec, probe)
	if rec.Code != http.StatusNoContent {
		t.Fatalf("group healthcheck returned HTTP %d", rec.Code)
	}

	// 测速完成后无需等待 10s 缓存过期，立即切换到 Healthy。
	if got := readNow(); got != "Healthy" {
		t.Fatalf("now after healthcheck = %q, want Healthy", got)
	}
}

func TestGroupHealthCheckReturnsOnRequestCancel(t *testing.T) {
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	started := make(chan struct{})
	release := make(chan struct{})
	origin := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		select {
		case <-started:
		default:
			close(started)
		}
		select {
		case <-release:
			w.WriteHeader(http.StatusNoContent)
		case <-r.Context().Done():
		}
	}))
	defer func() { close(release); origin.Close() }()
	embedctx.Set(ctx)
	cfg := parseRuntimeConfig(t, []byte(fmt.Sprintf(`unified-delay: false
proxies: [{name: local, type: direct}]
proxy-groups:
  - {name: Probe, type: select, proxies: [DIRECT], url: %q}
rules: ['MATCH,DIRECT']
`, origin.URL)), "")
	s := &vpnSession{ctx: ctx, cancel: cancel, started: true, cfg: cfg}
	defer s.stop()
	if err := s.applyConfig(cfg, nil); err != nil {
		t.Fatal(err)
	}
	route.SetEmbedMode(true)
	handler := route.EmbeddedHandler("test", route.Cors{})

	reqCtx, reqCancel := context.WithCancel(ctx)
	defer reqCancel()
	probe := mihomoHTTPTest.NewRequestWithContext(reqCtx, "GET", "/group/Probe/healthcheck", nil)
	probe.Header.Set("Authorization", "Bearer test")
	rec := mihomoHTTPTest.NewRecorder()
	finished := make(chan struct{})
	go func() {
		defer close(finished)
		handler.ServeHTTP(rec, probe)
	}()

	select {
	case <-started:
	case <-ctx.Done():
		t.Fatal("probe did not start")
	}
	reqCancel()
	select {
	case <-finished:
	case <-time.After(time.Second):
		t.Fatal("healthcheck handler did not return promptly after request cancel")
	}
}
