package main

/*
#include <stdlib.h>
*/
import "C"

import (
	"context"
	"crypto/tls"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"math"
	"mime"
	"net"
	"net/http"
	"net/url"
	"os"
	"path"
	"path/filepath"
	"runtime"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"github.com/metacubex/bbolt"
	proxyProvider "github.com/metacubex/mihomo/adapter/provider"
	"github.com/metacubex/mihomo/common/utils"
	"github.com/metacubex/mihomo/component/ca"
	"github.com/metacubex/mihomo/component/dialer"
	"github.com/metacubex/mihomo/component/profile/cachefile"
	"github.com/metacubex/mihomo/component/resolver"
	"github.com/metacubex/mihomo/component/resource"
	"github.com/metacubex/mihomo/config"
	Const "github.com/metacubex/mihomo/constant"
	P "github.com/metacubex/mihomo/constant/provider"
	"github.com/metacubex/mihomo/log"
	ruleProvider "github.com/metacubex/mihomo/rules/provider"
	"mishka_core/embedctx"
)

const fetchTimeout = 60 * time.Second

// provider 并发拉取上限，避免同时打开过多下载连接。
const prefetchConcurrency = 5

// JSON-序列化后跨 JNI 边界回 Kotlin，字段必须与 [data.bridge.CoreFetchProgress] 对齐。
type FetchProgress struct {
	Action      string   `json:"action"`
	Args        []string `json:"args"`
	Progress    int      `json:"progress"`
	MaxProgress int      `json:"max"`
}

type FetchResult struct {
	Upload               int64  `json:"upload"`
	Download             int64  `json:"download"`
	Total                int64  `json:"total"`
	Expire               int64  `json:"expire"`
	FileName             string `json:"fileName"`
	UpdateIntervalMillis int64  `json:"updateIntervalMillis"`
}

var preparedFetches sync.Map // int32 -> context.Context, consumed even for cancellation before fetch

//export mishkaPrepareFetch
func mishkaPrepareFetch(token C.int) {
	ctx, cancel := context.WithCancel(context.Background())
	cancelRegistry.Store(int32(token), func() { cancel() })
	preparedFetches.Store(int32(token), ctx)
}

// 成功返回 JSON FetchResult 的 C.CString；失败返回 "error: ..."；NULL 表示参数非法。
// 调用方必须 mishkaFreeString 释放返回值。进度由 mishkaQueryProgress 轮询。
// userAgent 留空时退回 mishkaCoreInit 设置的全局默认 UA。
//
//export mishkaFetchAndValid
func mishkaFetchAndValid(
	cWorkDir *C.char,
	cURL *C.char,
	force C.int,
	cProfileEgress *C.char,
	cUserAgent *C.char,
	token C.int,
) *C.char {
	return guardString(func() string {
		workDir := C.GoString(cWorkDir)
		rawURL := C.GoString(cURL)
		var profileEgress *string
		if cProfileEgress != nil {
			endpoint := C.GoString(cProfileEgress)
			profileEgress = &endpoint
		}
		userAgent := C.GoString(cUserAgent)

		key := int32(token)
		prepared, ok := preparedFetches.LoadAndDelete(key)
		if !ok {
			return "error: fetch was not prepared"
		}
		ctx := prepared.(context.Context)
		defer func() {
			if f, ok := cancelRegistry.LoadAndDelete(key); ok {
				f.(func())()
			}
		}()
		defer progressStore.Delete(int32(token))

		result, err := runFetchAndValid(ctx, int32(token), workDir, rawURL, force != 0, profileEgress, userAgent)
		if err != nil {
			return "error: " + err.Error()
		}
		payload, _ := json.Marshal(result)
		return string(payload)
	})
}

func runFetchAndValid(
	ctx context.Context,
	token int32,
	workDir, rawURL string,
	force bool,
	profileEgress *string,
	userAgent string,
) (*FetchResult, error) {
	if err := ctx.Err(); err != nil {
		return nil, err
	}
	if err := checkWorkDir(workDir); err != nil {
		return nil, err
	}
	ctx, finish := context.WithCancel(ctx)
	if profileEgress != nil {
		endpoint := *profileEgress
		ctx = embedctx.WithHTTPDialer(ctx, func(ctx context.Context, _, addr string) (net.Conn, error) {
			return dialProfileEgress(ctx, endpoint, addr)
		})
	}
	embedctx.Set(ctx)
	previousHome, previousConfig := Const.Path.HomeDir(), Const.Path.Config()
	resetProfileCache()
	Const.SetHomeDir(workDir)
	configPath := filepath.Join(workDir, "config.yaml")
	Const.SetConfig(configPath)
	defer func() {
		finish()
		embedctx.Drain()
		ca.ResetCertificate()
		resetProfileCache()
		Const.SetHomeDir(previousHome)
		Const.SetConfig(previousConfig)
	}()
	if err := prepareProfileTrust(workDir, profileEgress != nil && *profileEgress != ""); err != nil {
		return nil, err
	}
	// 空 UA 退回 mishkaCoreInit 设置的全局默认 —— 用户没显式覆写时仍走 ClashMetaForAndroid
	effectiveUA := strings.TrimSpace(userAgent)
	if effectiveUA == "" {
		effectiveUA = currentUserAgent()
	}

	result := &FetchResult{}

	if force {
		_ = os.Remove(configPath)
	}
	if _, err := os.Stat(configPath); os.IsNotExist(err) {
		u, err := url.Parse(rawURL)
		if err != nil {
			return nil, fmt.Errorf("parse url: %w", err)
		}
		setProgress(token, FetchProgress{
			Action:      "FetchConfiguration",
			Args:        []string{u.Host},
			Progress:    -1,
			MaxProgress: -1,
		})
		if err := fetchURL(ctx, u, configPath, result, effectiveUA); err != nil {
			return nil, err
		}
	}

	raw, err := readProfileConfig(configPath, "")
	if err != nil {
		return nil, err
	}
	settings, err := os.ReadFile(filepath.Join(workDir, ".mishka", "override.json"))
	if err != nil && !os.IsNotExist(err) {
		return nil, err
	}
	rawCfg, err := compileRaw(raw, settings, workDir)
	if err != nil {
		return nil, fmt.Errorf("validate config: %w", err)
	}

	if ctx.Err() != nil {
		return nil, ctx.Err()
	}

	setProgress(token, FetchProgress{
		Action:      "Verifying",
		Args:        []string{},
		Progress:    0xffff,
		MaxProgress: 0xffff,
	})
	_, err = config.ParseRawConfigWithValidation(rawCfg, func(cfg *config.Config) error {
		defer destroyProviders(cfg)
		return prefetchProviders(ctx, token, cfg, effectiveUA, result, force)
	})
	if err != nil {
		return nil, fmt.Errorf("validate config: %w", err)
	}

	return result, nil
}

func setProgress(token int32, p FetchProgress) {
	if bytes, err := json.Marshal(p); err == nil {
		progressStore.Store(token, string(bytes))
	}
}

func newFetchClient(ctx context.Context) *http.Client {
	transport := &http.Transport{
		DisableKeepAlives:     runtime.GOOS == "android",
		MaxIdleConns:          100,
		TLSClientConfig:       &tls.Config{RootCAs: ca.GetCertPool()},
		IdleConnTimeout:       30 * time.Second,
		TLSHandshakeTimeout:   10 * time.Second,
		ExpectContinueTimeout: 1 * time.Second,
	}
	if dial := embedctx.HTTPDialer(ctx); dial != nil {
		transport.DialContext = dial
	} else if runtime.GOOS == "android" {
		systemDNS := dialer.WithResolver(resolver.SystemResolver)
		transport.DialContext = func(ctx context.Context, network, address string) (net.Conn, error) {
			return dialer.DialContext(ctx, network, address, systemDNS)
		}
	}
	return &http.Client{Transport: transport}
}

func newFetchRequest(ctx context.Context, u *url.URL, header http.Header) (*http.Request, error) {
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, u.String(), nil)
	if err != nil {
		return nil, err
	}
	for k, vs := range header {
		for _, v := range vs {
			req.Header.Add(k, v)
		}
	}
	if user := u.User; user != nil {
		password, _ := user.Password()
		req.SetBasicAuth(user.Username(), password)
	}
	return req, nil
}

func fetchURL(ctx context.Context, u *url.URL, dest string, result *FetchResult, userAgent string) error {
	scheme := strings.ToLower(u.Scheme)
	if scheme != "http" && scheme != "https" {
		return fmt.Errorf("unsupported scheme %s", u.Scheme)
	}

	subCtx, cancel := context.WithTimeout(ctx, fetchTimeout)
	defer cancel()

	client := newFetchClient(ctx)
	defer client.CloseIdleConnections()
	req, err := newFetchRequest(subCtx, u, http.Header{"User-Agent": []string{userAgent}})
	if err != nil {
		return err
	}
	resp, err := client.Do(req)
	if err != nil {
		return fmt.Errorf("http request: %w", err)
	}
	defer resp.Body.Close()

	if resp.StatusCode < 200 || resp.StatusCode >= 300 {
		return fmt.Errorf("http status %d", resp.StatusCode)
	}

	parseUserinfo(resp.Header.Get("subscription-userinfo"), result)
	result.FileName = dispositionFileName(resp.Header.Get("Content-Disposition"))
	const millisPerHour = int64(time.Hour / time.Millisecond)
	const maxUpdateIntervalHours = 30 * 24
	hours, err := strconv.ParseInt(strings.TrimSpace(resp.Header.Get("Profile-Update-Interval")), 10, 64)
	if err == nil && hours > 0 && hours <= maxUpdateIntervalHours {
		result.UpdateIntervalMillis = hours * millisPerHour
	}

	if err := os.MkdirAll(filepath.Dir(dest), 0700); err != nil {
		return err
	}
	tmp, err := stageDownload(dest, resp.Body, 0)
	if err != nil {
		return err
	}
	defer os.Remove(tmp)
	return os.Rename(tmp, dest)
}

// Content-Disposition 的 filename 常携带订阅名（subconverter / 机场面板惯例）。
// mime.ParseMediaType 原生解码 RFC 5987 的 filename*=UTF-8”<name> 扩展参数。
func dispositionFileName(header string) string {
	if header == "" {
		return ""
	}
	_, params, err := mime.ParseMediaType(header)
	if err != nil {
		return ""
	}
	name := strings.TrimSpace(params["filename"])
	if name == "" {
		return ""
	}
	// 非标准但常见：普通 filename 也被百分号编码；PathUnescape 不动 '+'（QueryUnescape 会转成空格）
	if strings.Contains(name, "%") {
		if decoded, err := url.PathUnescape(name); err == nil && strings.TrimSpace(decoded) != "" {
			name = strings.TrimSpace(decoded)
		}
	}
	// 防路径注入
	name = path.Base(strings.ReplaceAll(name, "\\", "/"))
	if name == "." || name == ".." || name == "/" {
		return ""
	}
	lower := strings.ToLower(name)
	for _, ext := range []string{".yaml", ".yml"} {
		if strings.HasSuffix(lower, ext) {
			name = name[:len(name)-len(ext)]
			break
		}
	}
	return strings.TrimSpace(name)
}

// subscription-userinfo 头格式：upload=xxx;download=yyy;total=zzz;expire=aaa
func parseUserinfo(header string, result *FetchResult) {
	if header == "" {
		return
	}
	for _, segment := range strings.Split(header, ";") {
		kv := strings.SplitN(strings.TrimSpace(segment), "=", 2)
		if len(kv) != 2 {
			continue
		}
		v, err := strconv.ParseInt(kv[1], 10, 64)
		if err != nil {
			continue
		}
		switch strings.ToLower(kv[0]) {
		case "upload":
			result.Upload = v
		case "download":
			result.Download = v
		case "total":
			result.Total = v
		case "expire":
			result.Expire = v
		}
	}
}

// Paths have already passed compileRaw's confinement and reserved-name checks.
func patchProvidersPath(cfg *config.RawConfig, workDir string) {
	forEachProviders(cfg, func(_, _ int, _ string, provider map[string]any, kind string) {
		urlStr, _ := provider["url"].(string)
		pathStr, _ := provider["path"].(string)
		if urlStr == "" && pathStr == "" {
			return
		}
		var fullPath string
		if pathStr != "" {
			if filepath.IsAbs(pathStr) {
				fullPath = pathStr
			} else {
				fullPath = filepath.Join(workDir, pathStr)
			}
		} else {
			fileName := utils.MakeHash([]byte(urlStr)).String()
			fullPath = filepath.Join(workDir, kind, fileName)
		}
		provider["path"] = fullPath
	})
}

type profileProvider struct {
	name     string
	vehicle  P.Vehicle
	validate func([]byte) error
	bundle   resource.BundleFile
	fallback bool
	proxy    bool

	tmp, userinfo string
	downloadErr   error
}

func (p *profileProvider) validateFile(path string) error {
	buf, err := os.ReadFile(path)
	if err != nil {
		return err
	}
	return p.validate(buf)
}

func (p *profileProvider) validateBundle() error {
	f, err := p.bundle()
	if err != nil {
		return err
	}
	defer f.Close()
	buf, err := io.ReadAll(f)
	if err != nil {
		return err
	}
	return p.validate(buf)
}

func profileProviders(cfg *config.Config) ([]*profileProvider, error) {
	var providers []*profileProvider
	for name, provider := range cfg.Providers {
		p, ok := provider.(*proxyProvider.ProxySetProvider)
		if !ok { // 内联和代理组的节点在构造时已解析。
			continue
		}
		providers = append(providers, &profileProvider{
			name: name, vehicle: p.Vehicle(), fallback: p.Count() > 0, proxy: true,
			validate: func(buf []byte) error {
				proxies, err := p.ParseContents(buf)
				for _, proxy := range proxies {
					_ = proxy.Close()
				}
				return err
			},
		})
	}
	for name, provider := range cfg.RuleProviders {
		p, ok := provider.(*ruleProvider.RuleSetProvider)
		if !ok {
			if provider.Count() == 0 {
				return nil, fmt.Errorf("rule provider %q has no usable rules", name)
			}
			continue
		}
		providers = append(providers, &profileProvider{
			name: name, vehicle: p.Vehicle(), fallback: p.Count() > 0, bundle: p.BundleFile(),
			validate: func(buf []byte) error {
				_, err := p.ParseContents(buf)
				return err
			},
		})
	}
	return providers, nil
}

func prefetchProviders(ctx context.Context, token int32, cfg *config.Config, userAgent string, result *FetchResult, refresh bool) error {
	providers, err := profileProviders(cfg)
	if err != nil {
		return err
	}

	consumers := make(map[string][]*profileProvider)
	var downloads []*profileProvider
	var required []*profileProvider
	for _, p := range providers {
		dest := p.vehicle.Path()
		consumers[dest] = append(consumers[dest], p)
		if err := ctx.Err(); err != nil {
			return err
		}
		if p.vehicle.Type() != P.HTTP {
			required = append(required, p)
			continue
		}
		// 指定出站的下载由 mihomo 在代理图就绪后发起。
		if p.vehicle.Proxy() != "" {
			continue
		}
		if !refresh && p.validateFile(p.vehicle.Path()) == nil {
			continue
		}
		downloads = append(downloads, p)
	}
	defer func() {
		for _, p := range downloads {
			if p.tmp != "" {
				_ = os.Remove(p.tmp)
			}
		}
	}()
	downloadProviders(ctx, token, downloads, userAgent)
	rawUserinfos := make(map[string]string)
	for _, p := range downloads {
		if err := ctx.Err(); err != nil {
			return err
		}
		if p.downloadErr == nil {
			p.downloadErr = p.publish(ctx, consumers[p.vehicle.Path()])
		}
		if p.downloadErr != nil {
			required = append(required, p)
		} else if p.proxy && p.userinfo != "" {
			rawUserinfos[cachefile.SubscriptionInfoKey(p.name, p.vehicle.Url())] = p.userinfo
		}
	}
	for _, p := range required {
		if err := ctx.Err(); err != nil {
			return err
		}
		if err := p.validateFallback(); err != nil {
			return fmt.Errorf("provider %q: %w", p.name, errors.Join(p.downloadErr, err))
		}
	}
	if err := ctx.Err(); err != nil {
		return err
	}
	if err := saveSubscriptionInfoToCache(rawUserinfos); err != nil {
		return err
	}
	aggregateProviderInfo(result, rawUserinfos)
	return nil
}

func downloadProviders(ctx context.Context, token int32, downloads []*profileProvider, userAgent string) {
	if len(downloads) == 0 {
		return
	}
	// 只并发下载；在 JNI 调用协程串行解析，避免同时构建多个大型规则集。
	setProgress(token, FetchProgress{Action: "FetchProviders", Args: []string{downloads[0].name}, MaxProgress: len(downloads)})
	var workers sync.WaitGroup
	sem := make(chan struct{}, prefetchConcurrency)
	var done atomic.Int32
	for _, p := range downloads {
		if ctx.Err() != nil {
			break
		}
		sem <- struct{}{}
		workers.Go(func() {
			defer func() { <-sem }()
			p.tmp, p.userinfo, p.downloadErr = fetchProvider(ctx, p.vehicle.(*resource.HTTPVehicle), userAgent)
			setProgress(token, FetchProgress{
				Action: "FetchProviders", Args: []string{p.name}, Progress: int(done.Add(1)), MaxProgress: len(downloads),
			})
		})
	}
	workers.Wait()
}

func (p *profileProvider) publish(ctx context.Context, consumers []*profileProvider) error {
	buf, err := os.ReadFile(p.tmp)
	if err != nil {
		return err
	}
	// 多个 provider 可共享同一路径；换入的字节也必须适用于其余读取方。
	for _, consumer := range consumers {
		if err := consumer.validate(buf); err != nil {
			return fmt.Errorf("provider %q: %w", consumer.name, err)
		}
	}
	if err := ctx.Err(); err != nil {
		return err
	}
	return os.Rename(p.tmp, p.vehicle.Path())
}

func (p *profileProvider) validateFallback() error {
	if p.fallback {
		return nil
	}
	err := p.validateFile(p.vehicle.Path())
	if err == nil {
		return nil
	}
	// 远程规则集预下载失败且没有缓存时，留给内核启动时加载；仍校验收到的候选内容。
	var failure *remoteDownloadError
	deferMissing := !p.proxy && p.vehicle.Type() == P.HTTP && errors.As(p.downloadErr, &failure) && errors.Is(err, os.ErrNotExist)
	if p.bundle != nil {
		bundleErr := p.validateBundle()
		if bundleErr == nil || deferMissing && errors.Is(bundleErr, os.ErrNotExist) {
			return nil
		}
		return errors.Join(err, bundleErr)
	}
	if deferMissing {
		return nil
	}
	return err
}

func aggregateProviderInfo(result *FetchResult, rawUserinfos map[string]string) {
	if result.Total == 0 {
		var aggregate FetchResult
		for _, header := range rawUserinfos {
			var info FetchResult
			parseUserinfo(header, &info)
			if info.Total > 0 {
				aggregate.Upload += info.Upload
				aggregate.Download += info.Download
				aggregate.Total += info.Total
				if info.Expire > 0 && (aggregate.Expire == 0 || info.Expire < aggregate.Expire) {
					aggregate.Expire = info.Expire
				}
			}
		}
		if aggregate.Total > 0 {
			result.Upload, result.Download = aggregate.Upload, aggregate.Download
			result.Total, result.Expire = aggregate.Total, aggregate.Expire
		}
	}
}

func saveSubscriptionInfoToCache(rawUserinfos map[string]string) error {
	if len(rawUserinfos) == 0 {
		return nil
	}
	// 配置解析可能已经打开当前订阅的 DB；再次打开会与自己的 bbolt 文件锁冲突。
	db := cachefile.Cache().DB
	if db == nil {
		return errors.New("provider subscription cache unavailable")
	}
	return db.Update(func(t *bbolt.Tx) error {
		bucket, err := t.CreateBucketIfNotExists([]byte("subscriptioninfo"))
		if err != nil {
			return err
		}
		for name, userInfo := range rawUserinfos {
			if err := bucket.Put([]byte(name), []byte(userInfo)); err != nil {
				return err
			}
		}
		return nil
	})
}

// 只有 HTTP 请求或响应读取失败才允许延迟加载；本地 I/O 与内容限制仍是校验错误。
type remoteDownloadError struct{ err error }

func (e *remoteDownloadError) Error() string { return e.err.Error() }
func (e *remoteDownloadError) Unwrap() error { return e.err }

type remoteBody struct{ io.Reader }

func (r remoteBody) Read(p []byte) (int, error) {
	n, err := r.Reader.Read(p)
	if err != nil && err != io.EOF {
		err = &remoteDownloadError{err}
	}
	return n, err
}

func prepareProfileTrust(dir string, viaVPN bool) error {
	ca.ResetCertificate()
	if !viaVPN {
		return nil
	}
	data, err := os.ReadFile(filepath.Join(dir, ".mishka", "trust.json"))
	if os.IsNotExist(err) {
		return nil
	}
	if err != nil {
		return err
	}
	var certs []string
	if err := json.Unmarshal(data, &certs); err != nil {
		return err
	}
	for _, cert := range certs {
		if err := ca.AddCertificate(cert); err != nil {
			log.Warnln("Apply profile trust certificate: %v", err)
		}
	}
	return nil
}

// 候选文件必须与目标同目录；校验和完整写入都成功后，调用方才能原子换入。
func stageDownload(dest string, src io.Reader, sizeLimit int64) (tmp string, err error) {
	f, err := os.CreateTemp(filepath.Dir(dest), ".download-*")
	if err != nil {
		return "", err
	}
	defer func() {
		if e := f.Close(); err == nil {
			err = e
		}
		if err != nil {
			os.Remove(f.Name())
			tmp = ""
		}
	}()
	if sizeLimit > 0 && sizeLimit < math.MaxInt64 {
		src = io.LimitReader(src, sizeLimit+1)
	}
	n, err := io.Copy(f, src)
	if err != nil {
		return "", err
	}
	if n == 0 {
		return "", errors.New("empty response body")
	}
	if sizeLimit > 0 && n > sizeLimit {
		return "", fmt.Errorf("provider exceeds size-limit %d", sizeLimit)
	}
	return f.Name(), f.Sync()
}

func fetchProvider(ctx context.Context, v *resource.HTTPVehicle, userAgent string) (tmp, userinfo string, err error) {
	subCtx, cancel := context.WithTimeout(ctx, fetchTimeout)
	defer cancel()
	u, err := url.Parse(v.Url())
	if err != nil {
		return "", "", err
	}
	customHeader, limit := v.DownloadOptions()
	client := newFetchClient(ctx)
	defer client.CloseIdleConnections()
	req, err := newFetchRequest(subCtx, u, http.Header(customHeader))
	if err != nil {
		return "", "", err
	}
	if req.Header.Get("User-Agent") == "" {
		req.Header.Set("User-Agent", userAgent)
	}
	resp, err := client.Do(req)
	if err != nil {
		var egressErr *profileEgressError
		if errors.As(err, &egressErr) {
			return "", "", err
		}
		return "", "", &remoteDownloadError{err}
	}
	defer resp.Body.Close()
	if resp.StatusCode < 200 || resp.StatusCode >= 300 {
		return "", "", &remoteDownloadError{fmt.Errorf("status %d", resp.StatusCode)}
	}
	if err := os.MkdirAll(filepath.Dir(v.Path()), 0700); err != nil {
		return "", "", err
	}
	tmp, err = stageDownload(v.Path(), remoteBody{resp.Body}, limit)
	return tmp, resp.Header.Get("subscription-userinfo"), err
}

func forEachProviders(cfg *config.RawConfig, fn func(index, total int, key string, provider map[string]any, kind string)) {
	total := len(cfg.ProxyProvider) + len(cfg.RuleProvider)
	idx := 0
	for k, v := range cfg.ProxyProvider {
		fn(idx, total, k, v, "proxies")
		idx++
	}
	for k, v := range cfg.RuleProvider {
		fn(idx, total, k, v, "rules")
		idx++
	}
}

func destroyProviders(cfg *config.Config) {
	for _, p := range cfg.Providers {
		if c, ok := any(p).(io.Closer); ok {
			_ = c.Close()
		}
	}
	for _, p := range cfg.RuleProviders {
		if c, ok := any(p).(io.Closer); ok {
			_ = c.Close()
		}
	}
}

func currentUserAgent() string {
	v := mishkaUserAgent.Load()
	if s, ok := v.(string); ok && s != "" {
		return s
	}
	return "Mishka/dev"
}
