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
	"sync"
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
	profile := fmt.Sprintf("geodata-mode: true\ngeox-url: {geoip: %q}\nrules: ['GEOIP,CN,DIRECT']\n", server.URL)
	if err := os.WriteFile(filepath.Join(stage, "config.yaml"), []byte(profile), 0600); err != nil {
		t.Fatal(err)
	}
	if _, err := runFetchAndValid(context.Background(), 1, stage, "", false, "", ""); err != nil {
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
