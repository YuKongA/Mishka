package main

import (
	"bytes"
	"context"
	"fmt"
	"net"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"sync/atomic"
	"testing"

	"mishka_core/embedctx"

	"github.com/metacubex/mihomo/component/geodata"
	"github.com/metacubex/mihomo/component/geodata/router"
	"github.com/metacubex/mihomo/component/mmdb"
	"github.com/metacubex/mihomo/component/updater"
	"github.com/metacubex/mihomo/config"
	C "github.com/metacubex/mihomo/constant"
	"google.golang.org/protobuf/proto"
)

func TestGeoIPValidatedSnapshotStartsOffline(t *testing.T) {
	data, err := proto.Marshal(&router.GeoIPList{Entry: []*router.GeoIP{{CountryCode: "CN", Cidr: []*router.CIDR{{Ip: []byte{1, 2, 3, 0}, Prefix: 24}}}}})
	if err != nil {
		t.Fatal(err)
	}
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) { _, _ = w.Write(data) }))
	defer server.Close()
	stage := t.TempDir()
	profile := fmt.Sprintf("proxies: [{name: local, type: direct}]\ngeodata-mode: true\ngeox-url: {geoip: %q}\nrules: ['GEOIP,CN,DIRECT']\n", server.URL)
	if err := os.WriteFile(filepath.Join(stage, "config.yaml"), []byte(profile), 0600); err != nil {
		t.Fatal(err)
	}
	if _, err := runFetchAndValid(context.Background(), 1, stage, "", false, nil, ""); err != nil {
		t.Fatal(err)
	}
	server.Close()
	revision := t.TempDir()
	if err := os.Rename(filepath.Join(stage, ".geodata"), filepath.Join(revision, ".geodata")); err != nil {
		t.Fatal(err)
	}
	previous := C.Path.HomeDir()
	C.SetHomeDir(revision)
	t.Cleanup(func() { resetProfileCache(); C.SetHomeDir(previous) })
	raw, err := compileRaw([]byte(profile), nil, revision)
	if err != nil {
		t.Fatal(err)
	}
	cfg, err := config.ParseRawConfig(raw)
	if err != nil {
		t.Fatalf("offline parse: %v", err)
	}
	destroyProviders(cfg)
	geodata.SetGeodataMode(true)
	resetProfileCache()
	if config.DefaultRawConfig().GeodataMode {
		t.Fatal("next profile inherited geodata-mode")
	}
}

func geoSiteFixture(t *testing.T, domain string) []byte {
	t.Helper()
	data, err := proto.Marshal(&router.GeoSiteList{Entry: []*router.GeoSite{
		{CountryCode: "CN", Domain: []*router.Domain{{Type: router.Domain_Full, Value: "cn.example"}}},
		{CountryCode: "GEOLOCATION-!CN", Domain: []*router.Domain{{Type: router.Domain_Full, Value: domain}}},
	}})
	if err != nil {
		t.Fatal(err)
	}
	return data
}

func useSharedGeodata(t *testing.T) string {
	t.Helper()
	previousHome, previousBundle := C.Path.HomeDir(), C.BundledGeoDir
	C.BundledGeoDir = t.TempDir()
	t.Cleanup(func() {
		resetProfileCache()
		C.SetHomeDir(previousHome)
		C.BundledGeoDir = previousBundle
	})
	return filepath.Join(C.BundledGeoDir, "geosite.dat")
}

func geoSiteProfile(url string) string {
	return fmt.Sprintf("proxies: [{name: local, type: direct}]\ngeox-url: {geosite: %q}\nrules: ['AND,((GEOSITE,geolocation-!cn),(DST-PORT,443),(NETWORK,UDP)),REJECT']\n", url)
}

func validateGeoSiteProfile(t *testing.T, profile string) error {
	t.Helper()
	stage := t.TempDir()
	if err := os.WriteFile(filepath.Join(stage, "config.yaml"), []byte(profile), 0600); err != nil {
		t.Fatal(err)
	}
	_, err := runFetchAndValid(context.Background(), 1, stage, "", false, nil, "")
	return err
}

func TestGeoSiteImportAndVPNPreferSharedDatabase(t *testing.T) {
	database := useSharedGeodata(t)
	const domain = "outside.example"
	if err := os.WriteFile(database, geoSiteFixture(t, domain), 0600); err != nil {
		t.Fatal(err)
	}
	var connections atomic.Int32
	server := httptest.NewUnstartedServer(http.NotFoundHandler())
	server.Config.ConnState = func(_ net.Conn, state http.ConnState) {
		if state == http.StateNew {
			connections.Add(1)
		}
	}
	server.Start()
	defer server.Close()
	for _, url := range []string{server.URL + "/geosite.dat", "https://" + server.Listener.Addr().String() + "/geosite.metadb"} {
		profile := geoSiteProfile(url)
		if err := validateGeoSiteProfile(t, profile); err != nil {
			t.Fatalf("import with %s: %v", url, err)
		}
		revision := t.TempDir()
		C.SetHomeDir(revision)
		raw, err := compileRaw([]byte(profile), nil, revision)
		if err != nil {
			t.Fatal(err)
		}
		cfg, err := config.ParseRawConfig(raw)
		if err != nil {
			t.Fatalf("VPN parse with %s: %v", url, err)
		}
		metadata := &C.Metadata{Host: domain, DstPort: 443, NetWork: C.UDP}
		matched, action := cfg.Rules[0].Match(metadata, C.RuleMatchHelper{})
		destroyProviders(cfg)
		if !matched || action != "REJECT" {
			t.Fatalf("GeoSite rule for %s: matched=%v, action=%q", url, matched, action)
		}
	}
	if got := connections.Load(); got != 0 {
		t.Fatalf("opened %d mirror connections despite the local GeoSite database", got)
	}
}

func TestGeoSiteSharedDatabaseRepairAndUpdate(t *testing.T) {
	database := useSharedGeodata(t)
	repaired := geoSiteFixture(t, "outside.example")
	updated := geoSiteFixture(t, "updated.example")
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch r.URL.Path {
		case "/repair":
			_, _ = w.Write(repaired)
		case "/update":
			_, _ = w.Write(updated)
		case "/invalid":
			_, _ = w.Write([]byte("not a GeoSite database"))
		default:
			http.NotFound(w, r)
		}
	}))
	defer server.Close()
	missing := geoSiteProfile(server.URL + "/missing")
	if err := validateGeoSiteProfile(t, missing); err == nil || !strings.Contains(err.Error(), "404 Not Found") {
		t.Fatalf("missing GeoSite and unavailable source: %v", err)
	}
	if _, err := os.Stat(database); !os.IsNotExist(err) {
		t.Fatalf("failed download published a GeoSite file: %v", err)
	}
	if err := os.WriteFile(database, []byte("corrupt"), 0600); err != nil {
		t.Fatal(err)
	}
	if err := validateGeoSiteProfile(t, geoSiteProfile(server.URL+"/repair")); err != nil {
		t.Fatalf("repair GeoSite: %v", err)
	}
	if err := validateGeoSiteProfile(t, missing); err != nil {
		t.Fatalf("import with repaired GeoSite: %v", err)
	}
	C.SetHomeDir(t.TempDir())
	embedctx.Set(context.Background())
	previousURL := geodata.GeoSiteUrl()
	t.Cleanup(func() { geodata.SetGeoSiteUrl(previousURL) })
	geodata.SetGeoSiteUrl(server.URL + "/invalid")
	if err := updater.UpdateGeoSite(); err == nil || !strings.Contains(err.Error(), "invalid GeoSite database") {
		t.Fatalf("invalid update: %v", err)
	}
	if got, err := os.ReadFile(database); err != nil || !bytes.Equal(got, repaired) {
		t.Fatalf("invalid update replaced repaired GeoSite: %v", err)
	}
	geodata.SetGeoSiteUrl(server.URL + "/update")
	if err := updater.UpdateGeoSite(); err != nil {
		t.Fatal(err)
	}
	if got, err := os.ReadFile(database); err != nil || !bytes.Equal(got, updated) {
		t.Fatalf("update did not replace shared GeoSite: %v", err)
	}
}

// 单节点、24 位指针的 sing-geoip 数据库。两个分支都指向同一条记录。
func tinyGeoMMDB(country string) []byte {
	var b bytes.Buffer
	str := func(s string) { b.WriteByte(0x40 + byte(len(s))); b.WriteString(s) }
	b.Write([]byte{0, 0, 17, 0, 0, 17})
	b.Write(make([]byte, 16))
	str(country)
	b.WriteString("\xab\xcd\xefMaxMind.com")
	b.WriteByte(0xe4)
	str("database_type")
	str("sing-geoip")
	str("record_size")
	b.Write([]byte{0xa1, 24})
	str("node_count")
	b.Write([]byte{0xc1, 1})
	str("ip_version")
	b.Write([]byte{0xa1, 4})
	return b.Bytes()
}

func TestMMDBUpdateRefreshesReadersAndPreservesBundledSeed(t *testing.T) {
	dir := t.TempDir()
	previous := C.Path.HomeDir()
	C.SetHomeDir(dir)
	previousBundle := C.BundledGeoDir
	C.BundledGeoDir = t.TempDir()
	embedctx.Set(context.Background())
	t.Cleanup(func() {
		resetProfileCache()
		C.SetHomeDir(previous)
		C.BundledGeoDir = previousBundle
	})
	urls := config.DefaultRawConfig().GeoXUrl
	if err := selectGeoSources(dir, urls); err != nil {
		t.Fatal(err)
	}
	seed := filepath.Join(C.BundledGeoDir, "geoip.metadb")
	original := tinyGeoMMDB("us")
	if err := os.WriteFile(seed, original, 0600); err != nil {
		t.Fatal(err)
	}
	ip := net.IPv4(1, 2, 3, 4)
	check := func(want string) {
		t.Helper()
		if got := mmdb.LookupCode(ip); len(got) != 1 || got[0] != want {
			t.Fatalf("lookup = %v, want %s", got, want)
		}
	}
	check("us")
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) { _, _ = w.Write(tinyGeoMMDB("cn")) }))
	defer server.Close()
	prevURL := geodata.MmdbUrl()
	geodata.SetMmdbUrl(server.URL)
	defer geodata.SetMmdbUrl(prevURL)
	var wg sync.WaitGroup
	stop := make(chan struct{})
	wg.Add(1)
	go func() {
		defer wg.Done()
		for {
			select {
			case <-stop:
				return
			default:
				if got := mmdb.LookupCode(ip); len(got) != 1 || (got[0] != "us" && got[0] != "cn") {
					t.Errorf("lookup during update = %v", got)
					return
				}
			}
		}
	}()
	err := updater.UpdateMMDB()
	close(stop)
	wg.Wait()
	if err != nil {
		t.Fatal(err)
	}
	check("cn")
	mmdb.Retire()
	check("cn")
	if got, err := os.ReadFile(seed); err != nil || !bytes.Equal(got, original) {
		t.Fatalf("bundle changed: %v", err)
	}
	urls.Mmdb = "https://example.invalid/custom"
	if err := selectGeoSources(dir, urls); err != nil {
		t.Fatal(err)
	}
	if _, err := os.Stat(C.Path.MMDB()); !os.IsNotExist(err) {
		t.Fatal("custom source inherited another database")
	}
}
