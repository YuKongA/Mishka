package main

import (
	"bytes"
	"context"
	"encoding/base64"
	"encoding/json"
	"errors"
	"fmt"
	"net"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"sync/atomic"
	"testing"
	"time"

	"mishka_core/embedctx"

	"github.com/metacubex/bbolt"
	"github.com/metacubex/mihomo/common/utils"
	"github.com/metacubex/mihomo/component/profile/cachefile"
	"github.com/metacubex/mihomo/config"
	C "github.com/metacubex/mihomo/constant"
	P "github.com/metacubex/mihomo/constant/provider"
	ruleProvider "github.com/metacubex/mihomo/rules/provider"
	"github.com/metacubex/mihomo/tunnel"
)

const testProxyBody = "proxies:\n  - {name: usable, type: direct}\n"

func writeProviderFixture(t *testing.T, dir, file, contents string) {
	t.Helper()
	if err := os.WriteFile(filepath.Join(dir, file), []byte(contents), 0600); err != nil {
		t.Fatal(err)
	}
}

func TestProviderRefreshKeepsUsableCacheAndQuota(t *testing.T) {
	const accepted = "Upload = 3.9; download=5; Total = 20.5; expire=12"
	for _, bad := range []struct{ name, body string }{
		{"empty", ""},
		{"invalid", "proxies: [{name: other, type: unknown}]"},
		{"oversize", testProxyBody + "#"},
	} {
		t.Run(bad.name, func(t *testing.T) {
			dir := t.TempDir()
			var attempt atomic.Int32
			mux := http.NewServeMux()
			s := httptest.NewServer(mux)
			defer s.Close()
			mux.HandleFunc("/config", func(w http.ResponseWriter, r *http.Request) {
				fmt.Fprintf(w, "proxy-providers:\n  managed:\n    type: http\n    url: %s/content\n    path: providers.yaml\n    size-limit: %d\n    header: {X-Token: [test]}\n    health-check: {enable: true, url: '%s/check', interval: 1, lazy: false}\n", s.URL, len(testProxyBody), s.URL)
			})
			mux.HandleFunc("/check", func(w http.ResponseWriter, r *http.Request) { t.Error("validation started a health check") })
			mux.HandleFunc("/content", func(w http.ResponseWriter, r *http.Request) {
				if r.UserAgent() != "fixture" || r.Header.Get("X-Token") != "test" {
					t.Error("provider request lost its headers")
				}
				if attempt.Add(1) == 1 {
					w.Header().Set("subscription-userinfo", accepted)
					fmt.Fprint(w, testProxyBody)
				} else {
					w.Header().Set("subscription-userinfo", "total=999")
					fmt.Fprint(w, bad.body)
				}
			})
			for pass := range 2 {
				r, err := runFetchAndValid(context.Background(), 51, dir, s.URL+"/config", true, nil, "fixture")
				if err != nil {
					t.Fatal(err)
				}
				if pass == 0 && (r.Total != 20 || r.Upload != 3 || r.Download != 5 || r.Expire != 12) {
					t.Fatalf("accepted quota: %+v", r)
				}
				if pass == 1 && r.Total != 0 {
					t.Fatalf("rejected quota: %+v", r)
				}
			}
			if _, err := runFetchAndValid(context.Background(), 51, dir, "", false, nil, "fixture"); err != nil {
				t.Fatal(err)
			}
			if n := attempt.Load(); n != 2 {
				t.Fatalf("provider requests = %d", n)
			}
			b, err := os.ReadFile(filepath.Join(dir, "providers.yaml"))
			if err != nil || string(b) != testProxyBody {
				t.Fatalf("cache = %q, %v", b, err)
			}
			db, err := bbolt.Open(filepath.Join(dir, "cache.db"), 0600, &bbolt.Options{ReadOnly: true, Timeout: time.Second})
			if err != nil {
				t.Fatal(err)
			}
			defer db.Close()
			if err := db.View(func(tx *bbolt.Tx) error {
				b := tx.Bucket([]byte("subscriptioninfo"))
				if b == nil || string(b.Get([]byte(cachefile.SubscriptionInfoKey("managed", s.URL+"/content")))) != accepted {
					t.Error("accepted provider quota missing or overwritten")
				}
				return nil
			}); err != nil {
				t.Fatal(err)
			}
		})
	}
}

func TestProviderRequiredContentsAndFallback(t *testing.T) {
	var mrs bytes.Buffer
	if err := ruleProvider.ConvertToMrs([]byte("+.example.org\n"), P.Domain, P.TextRule, &mrs); err != nil {
		t.Fatal(err)
	}
	for _, tc := range []struct {
		name, section, options, body string
		valid                        bool
	}{
		{"missing", "proxy", "", "", false},
		{"invalid-adapter", "proxy", "", "proxies: [{name: x, type: unsupported}]", false},
		{"filtered", "proxy", ", filter: unmatched", testProxyBody, false},
		{"proxy-fallback", "proxy", ", payload: [{name: x, type: direct}]", "broken", true},
		{"filtered-fallback", "proxy", ", filter: unmatched, payload: [{name: x, type: direct}]", "", false},
		{"yaml", "rule", ", behavior: domain", "payload:\n  - +.example.org\n", true},
		{"missing-yaml-payload", "rule", ", behavior: domain", "unrelated:\n  - +.example.org\n", false},
		{"text", "rule", ", behavior: classical, format: text", "DOMAIN,example.org\n", true},
		{"invalid-text", "rule", ", behavior: classical, format: text", "MATCH\n# comment\n", false},
		{"rule-fallback", "rule", ", behavior: ipcidr, payload: [127.0.0.0/8]", "", true},
		{"invalid-rule-fallback", "rule", ", behavior: classical, payload: [MATCH]", "", false},
		{"missing-bundle", "rule", ", behavior: domain, format: mrs, path-in-bundle: missing.mrs", "", false},
		{"mrs", "rule", ", behavior: domain, format: mrs", mrs.String(), true},
		{"mrs-truncated", "rule", ", behavior: domain, format: mrs", mrs.String()[:mrs.Len()/2], false},
		{"mrs-wrong-behavior", "rule", ", behavior: ipcidr, format: mrs", mrs.String(), false},
	} {
		t.Run(tc.name, func(t *testing.T) {
			dir := t.TempDir()
			profile := fmt.Sprintf("%s-providers:\n  required-by-name: {type: file, path: resource%s}\n", tc.section, tc.options)
			if tc.section == "rule" {
				profile = "proxies: [{name: local, type: direct}]\n" + profile
			}
			writeProviderFixture(t, dir, "config.yaml", profile)
			if tc.body != "" {
				writeProviderFixture(t, dir, "resource", tc.body)
			}
			_, err := runFetchAndValid(context.Background(), 52, dir, "", false, nil, "")
			if tc.valid && err != nil || !tc.valid && (err == nil || !strings.Contains(err.Error(), "required-by-name")) {
				t.Fatalf("valid=%v, err=%v", tc.valid, err)
			}
		})
	}
}

func TestProviderSharedBundleAndRemoteRefresh(t *testing.T) {
	// 7z archive containing domains.txt with a single domain rule: +.example.org
	archive, err := base64.StdEncoding.DecodeString("N3q8ryccAAMYLeMVGQAAAAAAAABuAAAAAAAAAPdo59wAFYuJKFlJbuJWqAXwquVRtbz2f//y/AAAAQQGAAEJGQAHCwEAASMDAQEFXQAAgAAMDgAICgE8K7FFAAAFAREZAGQAbwBtAGEAaQBuAHMALgB0AHgAdAAAABQKAQD++M2VRIrdARIKAQD++M2VRIrdARMKAQBcz82VRIrdARUGAQAggKSBAAA=")
	if err != nil {
		t.Fatal(err)
	}
	shared, previousShared := t.TempDir(), C.BundledGeoDir
	writeProviderFixture(t, shared, "BundleMRS.7z", string(archive))
	C.BundledGeoDir = shared
	defer func() { C.BundledGeoDir = previousShared }()

	for _, tc := range []struct {
		name, entry, cache, domain string
		downloads                  int32
	}{
		{"use-bundle", "domains.txt", "", "www.example.org", 0},
		{"missing-entry", "missing.txt", "", "www.remote.test", 1},
		{"refresh-existing-cache", "domains.txt", "+.cached.test\n", "www.remote.test", 1},
	} {
		t.Run(tc.name, func(t *testing.T) {
			dir := t.TempDir()
			var requests atomic.Int32
			mux := http.NewServeMux()
			server := httptest.NewServer(mux)
			defer server.Close()
			ruleURL := server.URL + "/rules"
			profile := fmt.Sprintf("proxies: [{name: local, type: direct}]\nrule-providers:\n  rules: {type: http, url: '%s', behavior: domain, format: text, path-in-bundle: %s}\n", ruleURL, tc.entry)
			mux.HandleFunc("/config", func(w http.ResponseWriter, _ *http.Request) { fmt.Fprint(w, profile) })
			mux.HandleFunc("/rules", func(w http.ResponseWriter, _ *http.Request) {
				requests.Add(1)
				fmt.Fprintln(w, "+.remote.test")
			})
			if tc.cache != "" {
				if err := os.Mkdir(filepath.Join(dir, "rules"), 0700); err != nil {
					t.Fatal(err)
				}
				writeProviderFixture(t, dir, filepath.Join("rules", utils.MakeHash([]byte(ruleURL)).String()), tc.cache)
			}
			if _, err := runFetchAndValid(context.Background(), 52, dir, server.URL+"/config", true, nil, ""); err != nil {
				t.Fatal(err)
			}
			if n := requests.Load(); n != tc.downloads {
				t.Fatalf("import made %d rule downloads, want %d", n, tc.downloads)
			}

			previous := C.Path.HomeDir()
			C.SetHomeDir(dir)
			defer func() { resetProfileCache(); C.SetHomeDir(previous) }()
			embedctx.Set(context.Background())
			raw, err := compileRaw([]byte(profile), nil, dir)
			if err != nil {
				t.Fatal(err)
			}
			cfg, err := config.ParseRawConfig(raw)
			if err != nil {
				t.Fatal(err)
			}
			defer destroyProviders(cfg)
			p := cfg.RuleProviders["rules"]
			if err := p.Initial(); err != nil {
				t.Fatal(err)
			}
			if !p.Match(&C.Metadata{Host: tc.domain}, C.RuleMatchHelper{}) {
				t.Fatalf("runtime rules did not match %s", tc.domain)
			}
		})
	}
}

func TestProviderUnavailableRemoteRuleSetLoadsAtRuntime(t *testing.T) {
	var mrs bytes.Buffer
	if err := ruleProvider.ConvertToMrs([]byte("+.example.org\n"), P.Domain, P.TextRule, &mrs); err != nil {
		t.Fatal(err)
	}
	for _, failure := range []string{"interrupted-body", "http-unavailable", "corrupt-bundle", "invalid-mrs", "empty", "oversize"} {
		t.Run(failure, func(t *testing.T) {
			var requests atomic.Int32
			server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
				if requests.Add(1) == 1 {
					switch failure {
					case "interrupted-body":
						w.Header().Set("Content-Length", fmt.Sprint(mrs.Len()))
						_, _ = w.Write(mrs.Bytes()[:1])
					case "http-unavailable", "corrupt-bundle":
						w.WriteHeader(http.StatusServiceUnavailable)
					case "invalid-mrs":
						_, _ = w.Write(mrs.Bytes()[:1])
					case "oversize":
						_, _ = w.Write(mrs.Bytes())
					}
					return
				}
				_, _ = w.Write(mrs.Bytes())
			}))
			defer server.Close()
			dir := t.TempDir()
			options := ""
			switch failure {
			case "oversize":
				options = ", size-limit: 1"
			case "corrupt-bundle":
				previousShared := C.BundledGeoDir
				C.BundledGeoDir = t.TempDir()
				defer func() { C.BundledGeoDir = previousShared }()
				writeProviderFixture(t, C.BundledGeoDir, "BundleMRS.7z", "corrupt archive")
				options = ", path-in-bundle: domains.mrs"
			}
			profile := fmt.Sprintf("proxies: [{name: local, type: direct}]\nrule-providers:\n  remote: {type: http, url: '%s', path: remote.mrs, behavior: domain, format: mrs%s}\nrules: ['RULE-SET,remote,REJECT', 'MATCH,DIRECT']\n", server.URL, options)
			writeProviderFixture(t, dir, "config.yaml", profile)
			_, err := runFetchAndValid(context.Background(), 52, dir, "", false, nil, "")
			if failure == "invalid-mrs" || failure == "empty" || failure == "oversize" {
				if err == nil || !strings.Contains(err.Error(), "remote") {
					t.Fatalf("invalid content must fail validation: %v", err)
				}
				return
			}
			if err != nil {
				t.Fatal(err)
			}
			if _, err := os.Stat(filepath.Join(dir, "remote.mrs")); !errors.Is(err, os.ErrNotExist) {
				t.Fatalf("failed prefetch published a file: %v", err)
			}
			previous := C.Path.HomeDir()
			C.SetHomeDir(dir)
			defer func() { resetProfileCache(); C.SetHomeDir(previous) }()
			embedctx.Set(context.Background())
			raw, err := compileRaw([]byte(profile), nil, dir)
			if err != nil {
				t.Fatal(err)
			}
			cfg, err := config.ParseRawConfig(raw)
			if err != nil {
				t.Fatal(err)
			}
			defer destroyProviders(cfg)
			provider := cfg.RuleProviders["remote"]
			if err := provider.Initial(); err != nil {
				t.Fatal(err)
			}
			if !provider.Match(&C.Metadata{Host: "www.example.org"}, C.RuleMatchHelper{}) {
				t.Fatal("rule set did not match after runtime download")
			}
		})
	}
}

func TestProviderMissingRulesBlockVPNStartup(t *testing.T) {
	for _, withFallback := range []bool{false, true} {
		t.Run(fmt.Sprintf("fallback=%t", withFallback), func(t *testing.T) {
			var downloads atomic.Int32
			origin := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
				downloads.Add(1)
				http.NotFound(w, r)
			}))
			defer origin.Close()
			fallback := ""
			if withFallback {
				fallback = ", payload: [+.example.org]"
			}
			data := fmt.Sprintf(`proxies: [{name: local, type: direct}]
rule-providers:
  required: {type: http, url: %q, behavior: domain, format: text%s}
rules: ['RULE-SET,required,REJECT', 'MATCH,DIRECT']
`, origin.URL, fallback)
			stage := t.TempDir()
			writeProviderFixture(t, stage, "config.yaml", data)
			ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
			defer cancel()
			if _, err := runFetchAndValid(ctx, 52, stage, "", false, nil, ""); err != nil {
				t.Fatalf("import should defer the missing remote rules: %v", err)
			}
			embedctx.Set(ctx)
			cfg := parseRuntimeConfig(t, []byte(data), "")
			s := &vpnSession{ctx: ctx, cancel: cancel, started: true, cfg: cfg}
			defer s.stop()
			err := s.applyConfig(cfg, nil)
			if withFallback && err != nil || !withFallback && (err == nil || !strings.Contains(err.Error(), `rule provider "required"`)) {
				t.Errorf("startup error = %v, fallback = %t", err, withFallback)
			}
			if got := tunnel.Status() == tunnel.Running; got != withFallback {
				t.Errorf("tunnel accepted external traffic = %t, want %t", got, withFallback)
			}
			if withFallback && !cfg.RuleProviders["required"].Match(&C.Metadata{Host: "www.example.org"}, C.RuleMatchHelper{}) {
				t.Error("inline fallback stopped matching after the remote load failed")
			}
			if got := downloads.Load(); got != 2 {
				t.Errorf("rule downloads = %d, want one at import and one at startup", got)
			}
		})
	}
}

func TestProviderLocalStagingFailureIsNotRemote(t *testing.T) {
	var failure *remoteDownloadError
	_, err := stageDownload(filepath.Join(t.TempDir(), "missing", "rule.mrs"), remoteBody{strings.NewReader("data")}, 0)
	if err == nil || errors.As(err, &failure) {
		t.Fatalf("local staging error classified as remote: %v", err)
	}
}

func TestProviderFetchRepairsOrRejectsInvalidCache(t *testing.T) {
	for _, body := range []string{testProxyBody, "proxies: []"} {
		dir := t.TempDir()
		s := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) { fmt.Fprint(w, body) }))
		writeProviderFixture(t, dir, "config.yaml", fmt.Sprintf("proxy-providers:\n  remote: {type: http, url: '%s', path: resource}\n", s.URL))
		writeProviderFixture(t, dir, "resource", "invalid")
		_, err := runFetchAndValid(context.Background(), 53, dir, "", false, nil, "")
		s.Close()
		if body == testProxyBody && err != nil || body != testProxyBody && (err == nil || !strings.Contains(err.Error(), "remote")) {
			t.Fatalf("candidate=%q, err=%v", body, err)
		}
	}
}

func TestProviderCancellationDrainsPrefetch(t *testing.T) {
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	started := make(chan struct{})
	s := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		fmt.Fprint(w, testProxyBody)
		w.(http.Flusher).Flush()
		close(started)
		<-r.Context().Done()
	}))
	defer s.Close()
	dir := t.TempDir()
	writeProviderFixture(t, dir, "config.yaml", fmt.Sprintf("proxy-providers:\n  remote: {type: http, url: '%s', path: resource, payload: [{name: fallback, type: direct}]}\n", s.URL))
	done := make(chan error, 1)
	go func() { _, err := runFetchAndValid(ctx, 54, dir, "", false, nil, ""); done <- err }()
	select {
	case <-started:
	case err := <-done:
		t.Fatalf("ended before request: %v", err)
	case <-time.After(2 * time.Second):
		cancel()
		t.Fatal("no provider request")
	}
	cancel()
	select {
	case err := <-done:
		if !errors.Is(err, context.Canceled) {
			t.Fatal(err)
		}
	case <-time.After(2 * time.Second):
		t.Fatal("provider fetch did not stop")
	}
	if _, err := os.Stat(filepath.Join(dir, "resource")); !errors.Is(err, os.ErrNotExist) {
		t.Fatal("partial file published")
	}
	temps, err := filepath.Glob(filepath.Join(dir, ".download-*"))
	if err != nil || len(temps) > 0 {
		t.Fatalf("staging files: %v, %v", temps, err)
	}
}

func TestProviderRuleRefreshPreservesMRS(t *testing.T) {
	var good bytes.Buffer
	if err := ruleProvider.ConvertToMrs([]byte("192.0.2.0/24\n"), P.IPCIDR, P.TextRule, &good); err != nil {
		t.Fatal(err)
	}
	dir := t.TempDir()
	var attempts atomic.Int32
	mux := http.NewServeMux()
	s := httptest.NewServer(mux)
	defer s.Close()
	mux.HandleFunc("/config", func(w http.ResponseWriter, r *http.Request) {
		fmt.Fprintf(w, "proxies: [{name: local, type: direct}]\nrule-providers:\n  network: {type: http, url: '%s/content', path: rules.mrs, behavior: ipcidr, format: mrs}\n", s.URL)
	})
	mux.HandleFunc("/content", func(w http.ResponseWriter, r *http.Request) {
		if attempts.Add(1) == 1 {
			_, _ = w.Write(good.Bytes())
			return
		}
		fmt.Fprint(w, "maintenance")
	})
	for range 2 {
		if _, err := runFetchAndValid(context.Background(), 55, dir, s.URL+"/config", true, nil, ""); err != nil {
			t.Fatal(err)
		}
	}
	b, err := os.ReadFile(filepath.Join(dir, "rules.mrs"))
	if err != nil || !bytes.Equal(b, good.Bytes()) {
		t.Fatalf("cached MRS was replaced: %v", err)
	}
}

func TestProviderSharedPathKeepsBothConsumersUsable(t *testing.T) {
	dir := t.TempDir()
	const old = "proxies: [{name: A, type: direct}, {name: B, type: direct}]\n"
	var attempts atomic.Int32
	mux := http.NewServeMux()
	s := httptest.NewServer(mux)
	defer s.Close()
	mux.HandleFunc("/config", func(w http.ResponseWriter, r *http.Request) {
		fmt.Fprintf(w, "proxy-providers:\n  reader: {type: file, path: shared, filter: A}\n  writer: {type: http, url: '%s/content', path: shared, filter: B}\n", s.URL)
	})
	mux.HandleFunc("/content", func(w http.ResponseWriter, r *http.Request) {
		if attempts.Add(1) == 1 {
			fmt.Fprint(w, old)
			return
		}
		fmt.Fprint(w, "proxies: [{name: B, type: direct}]")
	})
	for range 2 {
		if _, err := runFetchAndValid(context.Background(), 56, dir, s.URL+"/config", true, nil, ""); err != nil {
			t.Fatal(err)
		}
	}
	if b, err := os.ReadFile(filepath.Join(dir, "shared")); err != nil || string(b) != old {
		t.Fatalf("shared cache = %q, %v", b, err)
	}
}

func TestProviderURLChangeRejectsOldExplicitCache(t *testing.T) {
	for _, refresh := range []bool{false, true} {
		t.Run(fmt.Sprintf("refresh=%t", refresh), func(t *testing.T) {
			dir := t.TempDir()
			var target atomic.Bool
			var available atomic.Bool
			var requests atomic.Int32
			const path = "proxies/0123456789abcdef0123456789abcdef"
			profile := func(url, name string) string {
				if name == "new" {
					return fmt.Sprintf("proxy-providers:\n  remote: {TYPE: http, URL: '%s/%s', path: %s}\n", url, name, path)
				}
				return fmt.Sprintf("proxy-providers:\n  remote: {type: http, url: '%s/%s', path: %s}\n", url, name, path)
			}
			s := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
				switch r.URL.Path {
				case "/config":
					name := "old"
					if target.Load() {
						name = "new"
					}
					fmt.Fprint(w, profile("http://"+r.Host, name))
				case "/old":
					w.Header().Set("subscription-userinfo", "total=42")
					fmt.Fprint(w, testProxyBody)
				case "/new":
					requests.Add(1)
					if available.Load() {
						fmt.Fprint(w, "proxies: [{name: new, type: direct}]")
						return
					}
					w.WriteHeader(http.StatusServiceUnavailable)
				}
			}))
			defer s.Close()
			if _, err := runFetchAndValid(context.Background(), 57, dir, s.URL+"/config", true, nil, ""); err != nil {
				t.Fatal(err)
			}
			target.Store(true)
			if !refresh {
				writeProviderFixture(t, dir, "config.yaml", profile(s.URL, "new"))
			}
			if _, err := runFetchAndValid(context.Background(), 57, dir, s.URL+"/config", refresh, nil, ""); err == nil {
				t.Fatal("a new source was accepted with old cached nodes")
			}
			if requests.Load() != 1 {
				t.Fatal("validation did not try the new source")
			}
			available.Store(true)
			if _, err := runFetchAndValid(context.Background(), 57, dir, s.URL+"/config", refresh, nil, ""); err != nil {
				t.Fatal(err)
			}
			if b, err := os.ReadFile(filepath.Join(dir, path)); err != nil || !bytes.Contains(b, []byte("name: new")) {
				t.Fatalf("unexpected provider cache %q: %v", b, err)
			}
			previous := C.Path.HomeDir()
			C.SetHomeDir(dir)
			defer func() { resetProfileCache(); C.SetHomeDir(previous) }()
			raw, err := compileRaw([]byte(profile(s.URL, "new")), nil, dir)
			if err != nil {
				t.Fatal(err)
			}
			cfg, err := config.ParseRawConfig(raw)
			if err != nil {
				t.Fatal(err)
			}
			defer destroyProviders(cfg)
			provider := cfg.Providers["remote"]
			if err := provider.Initial(); err != nil {
				t.Fatal(err)
			}
			if b, err := json.Marshal(provider); err != nil || bytes.Contains(b, []byte(`"subscriptionInfo"`)) {
				t.Fatalf("new provider inherited old quota: %s, %v", b, err)
			}
		})
	}
}

func TestNamedProviderRouteLoadsAfterProxyGraphIsReady(t *testing.T) {
	const destination = "provider-route.invalid:80"
	proxy := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Method != http.MethodConnect || r.URL.Host != destination {
			t.Errorf("unexpected outbound request %s %s", r.Method, r.URL)
			w.WriteHeader(http.StatusBadRequest)
			return
		}
		conn, rw, err := w.(http.Hijacker).Hijack()
		if err != nil {
			t.Error(err)
			return
		}
		defer conn.Close()
		_ = conn.SetDeadline(time.Now().Add(3 * time.Second))
		if _, err = rw.WriteString("HTTP/1.1 200 Connection Established\r\n\r\n"); err == nil {
			err = rw.Flush()
		}
		if err != nil {
			t.Error(err)
			return
		}
		req, err := http.ReadRequest(rw.Reader)
		if err != nil {
			t.Error(err)
			return
		}
		defer req.Body.Close()
		if req.URL.Path != "/provider" {
			t.Errorf("provider path = %s", req.URL.Path)
		}
		fmt.Fprintf(rw, "HTTP/1.1 200 OK\r\nContent-Length: %d\r\nConnection: close\r\n\r\n%s", len(testProxyBody), testProxyBody)
		if err := rw.Flush(); err != nil {
			t.Error(err)
		}
	}))
	defer proxy.Close()
	dir := t.TempDir()
	data := fmt.Sprintf(`proxies:
  - {name: provider-egress, type: http, server: 127.0.0.1, port: %d}
proxy-providers:
  remote: {type: http, url: 'http://%s/provider', path: provider.yaml, proxy: provider-egress}
rules: ['MATCH,DIRECT']
`, proxy.Listener.Addr().(*net.TCPAddr).Port, destination)
	writeProviderFixture(t, dir, "config.yaml", data)
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	if _, err := runFetchAndValid(ctx, 58, dir, "", false, nil, ""); err != nil {
		t.Fatal(err)
	}
	if _, err := os.Stat(filepath.Join(dir, "provider.yaml")); !os.IsNotExist(err) {
		t.Fatalf("worker should leave routed provider uncached: %v", err)
	}
	previous := C.Path.HomeDir()
	C.SetHomeDir(dir)
	defer C.SetHomeDir(previous)
	embedctx.Set(ctx)
	raw, err := compileRaw([]byte(data), nil, dir)
	if err != nil {
		t.Fatal(err)
	}
	cfg, err := config.ParseRawConfig(raw)
	if err != nil {
		t.Fatal(err)
	}
	s := &vpnSession{ctx: ctx, cancel: cancel, started: true, cfg: cfg}
	defer s.stop()
	if err := s.applyConfig(cfg, nil); err != nil {
		t.Fatal(err)
	}
	proxies := cfg.Providers["remote"].Proxies()
	if len(proxies) != 1 || proxies[0].Name() != "usable" {
		t.Fatalf("provider did not load through its named route: %v", proxies)
	}
}
