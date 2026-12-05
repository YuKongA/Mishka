package main

import (
	"crypto/sha256"
	"fmt"
	"os"
	"path/filepath"

	"github.com/metacubex/mihomo/config"
	C "github.com/metacubex/mihomo/constant"
)

var defaultGeoURLs = config.DefaultRawConfig().GeoXUrl

// GeoSite 使用共用库；其他 Geo 数据按来源隔离在订阅修订内。
func selectGeoSources(dir string, urls config.RawGeoXUrl) error {
	const cache = ".geodata"
	if err := os.MkdirAll(filepath.Join(dir, cache), 0700); err != nil {
		return err
	}
	name := func(base, url, bundledURL string) string {
		if url != bundledURL {
			base = fmt.Sprintf("%s-%x", base, sha256.Sum256([]byte(url)))
		}
		return filepath.Join(cache, base)
	}
	C.GeoipName = name("GeoIP.dat", urls.GeoIp, defaultGeoURLs.GeoIp)
	C.MMDBName = name("geoip.metadb", urls.Mmdb, defaultGeoURLs.Mmdb)
	C.ASNName = name("ASN.mmdb", urls.ASN, defaultGeoURLs.ASN)
	// URL 轮换后不保留已停用的数据库。
	entries, err := os.ReadDir(filepath.Join(dir, cache))
	if err != nil {
		return err
	}
	for _, entry := range entries {
		path := filepath.Join(cache, entry.Name())
		switch path {
		case C.GeoipName, C.MMDBName, C.ASNName:
			continue
		}
		if err := os.Remove(filepath.Join(dir, path)); err != nil {
			return err
		}
	}
	return nil
}
