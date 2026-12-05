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

// 校验与启动使用相同的变换后 URL；文件名不泄露订阅中的凭据。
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
	C.GeositeName = name("geosite.dat", urls.GeoSite, defaultGeoURLs.GeoSite)
	C.MMDBName = name("geoip.metadb", urls.Mmdb, defaultGeoURLs.Mmdb)
	C.ASNName = name("ASN.mmdb", urls.ASN, defaultGeoURLs.ASN)
	// 每个修订最多保留当前四个来源，避免 URL 轮换让已停用的大库一直占用空间。
	entries, err := os.ReadDir(filepath.Join(dir, cache))
	if err != nil {
		return err
	}
	for _, entry := range entries {
		path := filepath.Join(cache, entry.Name())
		switch path {
		case C.GeoipName, C.GeositeName, C.MMDBName, C.ASNName:
			continue
		}
		if err := os.Remove(filepath.Join(dir, path)); err != nil {
			return err
		}
	}
	return nil
}
