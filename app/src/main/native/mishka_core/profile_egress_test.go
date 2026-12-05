package main

import (
	"context"
	"encoding/json"
	"encoding/pem"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"net/url"
	"os"
	"os/exec"
	"path/filepath"
	"sync/atomic"
	"syscall"
	"testing"
	"time"

	"mishka_core/embedctx"

	mihomoHTTP "github.com/metacubex/mihomo/component/http"
	"github.com/metacubex/mihomo/component/resource"
)

func TestProfileEgressBindFailureDoesNotPreventSession(t *testing.T) {
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	s := &vpnSession{ctx: ctx, cancel: cancel}
	name := fmt.Sprintf("@mishka-profile-busy-%d", os.Getpid())
	l, err := net.Listen("unix", name)
	if err != nil {
		t.Fatal(err)
	}
	defer l.Close()
	s.prepareProfileEgress(name)
	if s.profileEgress != "" || s.profileEgressDone != nil || ctx.Err() != nil {
		t.Fatal("failed bind published an endpoint or cancelled the session")
	}
}

func TestProfileEgressAcrossProcesses(t *testing.T) {
	if os.Getenv("MISHKA_TEST_PROFILE_WORKER") == "1" {
		dir, source, endpoint := os.Getenv("MISHKA_TEST_STAGE"), os.Getenv("MISHKA_TEST_SOURCE"), os.Getenv("MISHKA_TEST_EGRESS")
		if _, err := runFetchAndValid(context.Background(), 1, dir, source, true, &endpoint, "test"); err != nil {
			t.Fatal(err)
		}
		if _, err := runFetchAndValid(context.Background(), 2, dir, source, true, nil, "test"); err == nil {
			t.Fatal("direct request inherited the previous session's certificate")
		}
		return
	}
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	embedctx.Set(ctx)
	cfg := parseRuntimeConfig(t, []byte("proxies: [{name: local, type: direct}]\nrules: ['IN-TYPE,INNER,DIRECT', 'MATCH,REJECT']\n"), "")
	s := &vpnSession{ctx: ctx, cancel: cancel, started: true, cfg: cfg}
	defer s.stop()
	if err := s.applyConfig(cfg, nil); err != nil {
		t.Fatal(err)
	}
	name := fmt.Sprintf("@mishka-profile-process-%d", os.Getpid())
	s.prepareProfileEgress(name)
	if s.profileEgress == "" {
		t.Fatal("profile egress unavailable")
	}
	origin := httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		_, _ = io.WriteString(w, "proxies: [{name: local, type: direct}]\nrules: ['MATCH,DIRECT']\n")
	}))
	defer origin.Close()
	dir := t.TempDir()
	if err := os.Mkdir(filepath.Join(dir, ".mishka"), 0700); err != nil {
		t.Fatal(err)
	}
	cert := pem.EncodeToMemory(&pem.Block{Type: "CERTIFICATE", Bytes: origin.Certificate().Raw})
	data, err := json.Marshal([]string{string(cert)})
	if err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(dir, ".mishka", "trust.json"), data, 0600); err != nil {
		t.Fatal(err)
	}
	executable, err := os.Executable()
	if err != nil {
		t.Fatal(err)
	}
	cmd := exec.CommandContext(ctx, executable, "-test.run=^TestProfileEgressAcrossProcesses$")
	cmd.Env = append(os.Environ(), "MISHKA_TEST_PROFILE_WORKER=1", "MISHKA_TEST_STAGE="+dir, "MISHKA_TEST_SOURCE="+origin.URL, "MISHKA_TEST_EGRESS="+name)
	if output, err := cmd.CombinedOutput(); err != nil {
		t.Fatalf("worker process failed: %v\n%s", err, output)
	}
}

func TestProfileEgressUnavailableOnlyFailsWhenDownloadNeeded(t *testing.T) {
	const profile = "proxies: [{name: local, type: direct}]\nrules: ['MATCH,DIRECT']\n"
	var requests atomic.Int32
	origin := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		requests.Add(1)
		_, _ = io.WriteString(w, profile)
	}))
	defer origin.Close()
	ctx := context.Background()
	endpoint := ""
	dir := t.TempDir()
	writeProviderFixture(t, dir, "config.yaml", profile)
	if _, err := runFetchAndValid(ctx, 1, dir, "", false, &endpoint, "test"); err != nil {
		t.Fatalf("local config: %v", err)
	}
	assertEgressError := func(err error) {
		t.Helper()
		var egressErr *profileEgressError
		if !errors.As(err, &egressErr) {
			t.Fatalf("want unavailable egress error, got %v", err)
		}
	}
	_, err := runFetchAndValid(ctx, 2, dir, origin.URL, true, &endpoint, "test")
	assertEgressError(err)
	writeProviderFixture(t, dir, "config.yaml", fmt.Sprintf(`proxies: [{name: local, type: direct}]
rule-providers:
  remote: {type: http, url: '%s', path: remote.txt, behavior: domain, format: text}
rules: ['RULE-SET,remote,REJECT', 'MATCH,DIRECT']
`, origin.URL))
	_, err = runFetchAndValid(ctx, 3, dir, "", false, &endpoint, "test")
	assertEgressError(err)
	writeProviderFixture(t, dir, "remote.txt", "+.example.org\n")
	if _, err := runFetchAndValid(ctx, 4, dir, "", false, &endpoint, "test"); err != nil {
		t.Fatalf("cached rule provider: %v", err)
	}
	if n := requests.Load(); n != 0 {
		t.Fatalf("unavailable egress made %d direct requests", n)
	}
}

func TestProfileEgressRoutesThroughVPNWithoutMixedPort(t *testing.T) {
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	embedctx.Set(ctx)
	cfg := parseRuntimeConfig(t, []byte(`mixed-port: 0
proxies: [{name: local, type: direct}]
hosts: {profile.test: 127.0.0.1, blocked.test: 127.0.0.1}
rules: ['AND,((IN-TYPE,INNER),(DOMAIN,profile.test)),DIRECT', 'MATCH,REJECT']
`), "")
	s := &vpnSession{ctx: ctx, cancel: cancel, started: true, cfg: cfg}
	defer s.stop()
	if err := s.applyConfig(cfg, nil); err != nil {
		t.Fatal(err)
	}
	name := fmt.Sprintf("@mishka-profile-test-%d", os.Getpid())
	if err := s.startProfileEgress(name); err != nil {
		t.Fatal(err)
	}

	var requests atomic.Int32
	origin := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		requests.Add(1)
		_, _ = io.WriteString(w, r.URL.Path)
	}))
	defer origin.Close()
	port := origin.Listener.Addr().(*net.TCPAddr).Port
	base := fmt.Sprintf("http://profile.test:%d", port)
	proxyCtx := embedctx.WithHTTPDialer(ctx, func(ctx context.Context, _, address string) (net.Conn, error) {
		return dialProfileEgress(ctx, name, address)
	})

	assertFile := func(path, want string) {
		t.Helper()
		if b, err := os.ReadFile(path); err != nil || string(b) != want {
			t.Fatalf("download = %q, %v; want %q", b, err, want)
		}
	}
	dir := t.TempDir()
	configURL, err := url.Parse(base + "/config.yaml")
	if err != nil {
		t.Fatal(err)
	}
	dest := filepath.Join(dir, "config.yaml")
	if err := fetchURL(proxyCtx, configURL, dest, &FetchResult{}, "test"); err != nil {
		t.Fatal(err)
	}
	assertFile(dest, "/config.yaml")
	vehicle := resource.NewHTTPVehicle(base+"/rules.mrs", filepath.Join(dir, "rules.mrs"), "", nil, time.Second, 0)
	candidate, _, err := fetchProvider(proxyCtx, vehicle, "test")
	if err != nil {
		t.Fatal(err)
	}
	assertFile(candidate, "/rules.mrs")
	resp, err := mihomoHTTP.HttpRequest(proxyCtx, base+"/geosite.dat", http.MethodGet, nil, nil)
	if err != nil {
		t.Fatal(err)
	}
	body, err := io.ReadAll(resp.Body)
	resp.Body.Close()
	if err != nil || string(body) != "/geosite.dat" {
		t.Fatalf("geodata download = %q, %v", body, err)
	}

	client := newFetchClient(proxyCtx)
	defer client.CloseIdleConnections()
	request, err := http.NewRequestWithContext(ctx, http.MethodGet, fmt.Sprintf("http://blocked.test:%d/rejected", port), nil)
	if err != nil {
		t.Fatal(err)
	}
	if resp, err := client.Do(request); err == nil {
		resp.Body.Close()
		t.Fatal("the profile route bypassed the VPN REJECT rule")
	}
	if got := requests.Load(); got != 3 {
		t.Fatalf("origin received %d requests, want 3", got)
	}
}

func TestProfileEgressStopsExistingConnectionsWithoutDirectFallback(t *testing.T) {
	ctx, cancel := context.WithCancel(context.Background())
	s := &vpnSession{ctx: ctx, cancel: cancel}
	defer s.stop()
	name := fmt.Sprintf("@mishka-profile-stop-test-%d", os.Getpid())
	if err := s.startProfileEgress(name); err != nil {
		t.Fatal(err)
	}
	// Leave a client waiting before sending its destination, as when a worker dies during setup.
	conn, err := net.Dial("unix", name)
	if err != nil {
		t.Fatal(err)
	}
	defer conn.Close()
	s.stop()
	_ = conn.SetReadDeadline(time.Now().Add(time.Second))
	var b [1]byte
	if _, err := conn.Read(b[:]); !errors.Is(err, io.EOF) && !errors.Is(err, syscall.ECONNRESET) {
		t.Fatalf("stopped session left the connection open: %v", err)
	}

	origin := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		_, _ = io.WriteString(w, "direct")
	}))
	defer origin.Close()
	proxyCtx := embedctx.WithHTTPDialer(context.Background(), func(ctx context.Context, _, address string) (net.Conn, error) {
		return dialProfileEgress(ctx, name, address)
	})
	if resp, err := newFetchClient(proxyCtx).Get(origin.URL); err == nil {
		resp.Body.Close()
		t.Fatal("stopped session silently retried directly")
	}
	client := newFetchClient(context.Background())
	defer client.CloseIdleConnections()
	resp, err := client.Get(origin.URL)
	if err != nil {
		t.Fatal(err)
	}
	defer resp.Body.Close()
	if b, err := io.ReadAll(resp.Body); err != nil || string(b) != "direct" {
		t.Fatalf("direct download = %q, %v", b, err)
	}
}
