package main

import (
	"os"
	"path/filepath"
	"testing"

	"github.com/metacubex/bbolt"
	"github.com/metacubex/mihomo/component/profile/cachefile"
	C "github.com/metacubex/mihomo/constant"
)

func TestRevisionCacheRetainsRuntimeStateAndFreshQuota(t *testing.T) {
	open := func(path string) *cachefile.CacheFile {
		t.Helper()
		db, err := bbolt.Open(path, 0600, nil)
		if err != nil {
			t.Fatal(err)
		}
		return &cachefile.CacheFile{DB: db}
	}
	dir := t.TempDir()
	seed, target := filepath.Join(dir, "seed.db"), filepath.Join(dir, "cache.db")
	cache := open(seed)
	cache.SetSubscriptionInfo("nodes", "total=200")
	cache.Close()
	cache = open(target)
	cache.SetSubscriptionInfo("nodes", "total=100")
	cache.SetStorage("session", []byte("saved"))
	cache.Close()
	if err := mergeSubscriptionInfo(seed, target); err != nil {
		t.Fatal(err)
	}
	cache = open(target)
	if got := cache.GetSubscriptionInfo("nodes"); got != "total=200" {
		t.Errorf("inherited stale quota %q", got)
	}
	if got := string(cache.GetStorage("session")); got != "saved" {
		t.Errorf("lost runtime state %q", got)
	}
	cache.Close()
	if err := os.WriteFile(target, []byte("damaged"), 0600); err != nil {
		t.Fatal(err)
	}
	if err := mergeSubscriptionInfo(seed, target); err != nil {
		t.Fatal(err)
	}
	cache = open(target)
	defer cache.Close()
	if got := cache.GetSubscriptionInfo("nodes"); got != "total=200" {
		t.Errorf("failed to recover quota from imported seed: %q", got)
	}
}

func TestCorruptRevisionCacheReopensForVPN(t *testing.T) {
	previous := C.Path.HomeDir()
	cachefile.Retire()
	t.Cleanup(func() { cachefile.Retire(); C.SetHomeDir(previous) })
	C.SetHomeDir(t.TempDir())
	if err := os.WriteFile(C.Path.Cache(), []byte("damaged"), 0600); err != nil {
		t.Fatal(err)
	}
	cachefile.Cache().SetSubscriptionInfo("nodes", "total=500")
	cachefile.Retire()
	if got := cachefile.Cache().GetSubscriptionInfo("nodes"); got != "total=500" {
		t.Fatalf("recovered cache is not durable: %q", got)
	}
}
