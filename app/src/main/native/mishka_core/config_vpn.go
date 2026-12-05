package main

import (
	"bytes"
	"crypto/sha256"
	"encoding/json"
	"errors"
	"fmt"
	"maps"
	"os"
	"path/filepath"
	"slices"
	"strings"

	"github.com/metacubex/mihomo/common/utils"
	"github.com/metacubex/mihomo/component/age"
	"github.com/metacubex/mihomo/config"
	C "github.com/metacubex/mihomo/constant"
)

const providerSourcesFile = ".provider-sources.json"

// Work directories are private, exclusively leased revisions. Refuse symlinks
// even to currently safe files: a later provider refresh must use the same path.
func checkWorkDir(dir string) error {
	if !filepath.IsAbs(dir) || dir != filepath.Clean(dir) {
		return errors.New("workDir must be an absolute, clean path")
	}
	actual, err := filepath.EvalSymlinks(dir)
	if err != nil {
		return err
	}
	if actual != dir {
		return errors.New("workDir traverses a symlink")
	}
	return filepath.WalkDir(dir, func(path string, e os.DirEntry, err error) error {
		if err != nil {
			return err
		}
		if !e.IsDir() && !e.Type().IsRegular() {
			return fmt.Errorf("unsupported profile entry: %s", path)
		}
		return nil
	})
}

func checkProviderPath(dir, path string) error {
	if !filepath.IsAbs(path) {
		path = filepath.Join(dir, path)
	}
	rel, err := filepath.Rel(dir, path)
	if err != nil || !filepath.IsLocal(rel) || rel == "." {
		return fmt.Errorf("unsafe provider path: %q", path)
	}
	first, _, _ := strings.Cut(strings.ToLower(rel), string(filepath.Separator))
	switch first {
	case ".mishka", ".geodata", ".revision", providerSourcesFile, "config.yaml", "cache.db", ".cache", "geoip.metadb", "geoip.db", "country.mmdb", "geoip.dat", "geosite.dat", "asn.mmdb", "bundlemrs.7z":
		return fmt.Errorf("reserved provider path: %s", rel)
	}
	return nil
}

// 保留配置里的文件位置，同时阻止旧来源的数据在同一路径复用。
func reconcileProviderSources(cfg *config.RawConfig, dir string) error {
	type source struct {
		Fingerprint string `json:"fingerprint"`
		DefaultPath bool   `json:"defaultPath"`
	}
	var sources map[string]source
	var conflict string
	forEachProviders(cfg, func(_, _ int, _ string, provider map[string]any, kind string) {
		url, _ := provider["url"].(string)
		path, _ := provider["path"].(string)
		if provider["type"] != "http" || url == "" || path == "" {
			return
		}
		fingerprint := fmt.Sprintf("%x", sha256.Sum256([]byte(url)))
		rel, _ := filepath.Rel(dir, path)
		previous, ok := sources[rel]
		if ok && previous.Fingerprint != fingerprint {
			conflict = rel
			return
		}
		if sources == nil {
			sources = make(map[string]source)
		}
		defaultPath := filepath.Join(kind, utils.MakeHash([]byte(url)).String())
		sources[rel] = source{fingerprint, rel == defaultPath && (!ok || previous.DefaultPath)}
	})
	if conflict != "" {
		return fmt.Errorf("different HTTP provider sources share path %q", conflict)
	}
	manifest := filepath.Join(dir, providerSourcesFile)
	var recorded map[string]source
	if data, err := os.ReadFile(manifest); err == nil {
		if err := json.Unmarshal(data, &recorded); err != nil {
			return fmt.Errorf("read provider sources: %w", err)
		}
	} else if !os.IsNotExist(err) {
		return err
	}
	if maps.Equal(recorded, sources) {
		return nil
	}
	for rel, current := range sources {
		previous, exists := recorded[rel]
		if previous.Fingerprint == current.Fingerprint || !exists && current.DefaultPath {
			continue
		}
		// 先清除来源不明或已变更的旧文件，再发布新来源。中断时下次仍会执行清除。
		if err := os.Remove(filepath.Join(dir, rel)); err != nil && !os.IsNotExist(err) {
			return err
		}
	}
	if len(sources) == 0 {
		return os.Remove(manifest)
	}
	data, err := json.Marshal(sources)
	if err != nil {
		return err
	}
	temp, err := stageDownload(manifest, bytes.NewReader(data), 0)
	if err != nil {
		return err
	}
	defer os.Remove(temp)
	return os.Rename(temp, manifest)
}

// age 订阅在磁盘上保持密文，只在读取配置时解密。
func readProfileConfig(path, ageSecretKey string) ([]byte, error) {
	raw, err := os.ReadFile(path)
	if err != nil {
		return nil, fmt.Errorf("read config: %w", err)
	}
	plain, err := age.DecryptBytes(raw, strings.TrimSpace(ageSecretKey))
	if err != nil {
		return nil, fmt.Errorf("decrypt config: %w", err)
	}
	return plain, nil
}

// Shared by :profiles before prefetch and by the VPN before ParseRawConfig.
func compileRaw(data []byte, override json.RawMessage, dir string) (*config.RawConfig, error) {
	if err := checkWorkDir(dir); err != nil {
		return nil, err
	}
	r, err := config.UnmarshalRawConfig(data)
	if err != nil {
		return nil, err
	}
	if len(override) != 0 {
		object := bytes.TrimSpace(override)
		if len(object) == 0 || object[0] != '{' {
			return nil, errors.New("override must be a JSON object")
		}
		if err := json.Unmarshal(override, r); err != nil {
			return nil, fmt.Errorf("decode user override: %w", err)
		}
	}
	for _, providers := range []map[string]map[string]any{r.ProxyProvider, r.RuleProvider} {
		for name, provider := range providers {
			// 与 mihomo 解码一致，优先使用精确键名，其次匹配大小写别名。
			for _, field := range []string{"type", "url"} {
				if _, exists := provider[field]; exists {
					continue
				}
				var alias string
				for key := range provider {
					if strings.EqualFold(key, field) {
						if alias != "" {
							return nil, fmt.Errorf("ambiguous %s in provider %q", field, name)
						}
						alias = key
					}
				}
				if alias != "" {
					provider[field] = provider[alias]
					delete(provider, alias)
				}
			}
			for k, v := range provider {
				if strings.EqualFold(k, "path") {
					path, ok := v.(string)
					if k != "path" || !ok {
						return nil, fmt.Errorf("invalid path in provider %q", name)
					}
					if path != "" {
						if err := checkProviderPath(dir, path); err != nil {
							return nil, err
						}
					}
				}
			}
		}
	}
	patchProvidersPath(r, dir)
	if !r.DNS.Enable {
		r.DNS = config.DefaultRawConfig().DNS
		r.DNS.Enable = true
		r.DNS.EnhancedMode = C.DNSFakeIP
		r.DNS.FakeIPRange = "28.0.0.0/8"
		r.DNS.NameServer = []string{"223.5.5.5", "119.29.29.29", "8.8.4.4", "1.0.0.1"}
		r.DNS.FakeIPFilter = []string{"+.stun.*.*", "+.stun.*.*.*", "+.stun.*.*.*.*", "+.stun.*.*.*.*.*", "lens.l.google.com", "*.n.n.srv.nintendo.net", "+.stun.playstation.net", "xbox.*.*.microsoft.com", "*.*.xboxlive.com", "*.msftncsi.com", "*.msftconnecttest.com", "*.mcdn.bilivideo.cn", "WORKGROUP"}
		r.ClashForAndroid.AppendSystemDNS = true
	}
	if r.ClashForAndroid.AppendSystemDNS && !slices.Contains(r.DNS.NameServer, "system") && !slices.Contains(r.DNS.NameServer, "system://") {
		r.DNS.NameServer = append(r.DNS.NameServer, "system://")
	}
	// The executor cannot be allowed to instantiate an alternative TUN or
	// change system routing. Only the platform supplies the actual descriptor.
	r.Tun = config.RawTun{Device: r.Tun.Device, Stack: r.Tun.Stack, MTU: r.Tun.MTU, DNSHijack: r.Tun.DNSHijack, Inet6Address: r.Tun.Inet6Address}
	r.RedirPort, r.TProxyPort, r.RoutingMark, r.ExternalControllerRoutingMark, r.DNS.ListenRoutingMark = 0, 0, 0, 0, 0
	r.Interface, r.DNS.Listen, r.ShadowSocksConfig, r.VmessConfig = "", "", "", ""
	if len(r.Listeners)+len(r.Tunnels) != 0 {
		entries := make([]string, 0, len(r.Listeners)+len(r.Tunnels))
		for i, listener := range r.Listeners {
			entry := fmt.Sprintf("listeners[%d]", i)
			if name, ok := listener["name"].(string); ok && name != "" {
				entry += fmt.Sprintf(" (%q)", name)
			}
			entries = append(entries, entry)
		}
		for i, tunnel := range r.Tunnels {
			entries = append(entries, fmt.Sprintf("tunnels[%d] (%s -> %s)", i, tunnel.Address, tunnel.Target))
		}
		return nil, fmt.Errorf("Android VPN does not support custom listeners or tunnels; remove %s", strings.Join(entries, ", "))
	}
	r.IPTables.Enable, r.NTP.WriteToSystem, r.TuicServer.Enable = false, false, false
	r.ExternalControllerTLS, r.ExternalControllerUnix, r.ExternalControllerPipe = "", "", ""
	r.ExternalDohServer, r.ExternalUI, r.ExternalUIURL, r.ExternalUIName = "", "", "", ""
	r.Profile.StoreSelected, r.Profile.StoreFakeIP = false, true
	if err := selectGeoSources(dir, r.GeoXUrl); err != nil {
		return nil, err
	}
	if err := reconcileProviderSources(r, dir); err != nil {
		return nil, err
	}
	return r, nil
}
