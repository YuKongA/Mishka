package main

import (
	"context"
	"crypto/rand"
	"fmt"
	"net/netip"
	"regexp"
	"slices"
	"strings"
	"sync"

	"github.com/metacubex/mihomo/adapter"
	"github.com/metacubex/mihomo/adapter/outbound"
	"github.com/metacubex/mihomo/component/fakeip"
	"github.com/metacubex/mihomo/config"
	C "github.com/metacubex/mihomo/constant"
	"github.com/metacubex/mihomo/dns"
	"github.com/metacubex/mihomo/rules/common"
)

type tailscaleSessionConfig struct {
	Hostname               string   `json:"hostname"`
	AuthKey                string   `json:"authKey"`
	ControlURL             string   `json:"controlUrl"`
	StateDir               string   `json:"stateDir"`
	AcceptRoutes           bool     `json:"acceptRoutes"`
	ExitNode               string   `json:"exitNode"`
	ExitNodeAllowLANAccess bool     `json:"exitNodeAllowLanAccess"`
	UDP                    bool     `json:"udp"`
	Routes                 []string `json:"routes"`
	MagicDNSSuffix         string   `json:"magicDnsSuffix"`
}

type tailscaleSession struct {
	node    *outbound.Tailscale
	proxy   C.Proxy
	dnsName string
	suffix  dnsSuffixMatcher
	routes  []netip.Prefix
	exit    *tailscaleExit
	work    sync.WaitGroup
	devices tailscaleDevices
}

func newTailscaleSession(ctx context.Context, settings *tailscaleSessionConfig, standalone bool) (*tailscaleSession, error) {
	// 托管身份不在订阅沙箱内，须单独校验目录。
	if err := checkWorkDir(settings.StateDir); err != nil {
		return nil, fmt.Errorf("Tailscale state directory: %w", err)
	}
	// 必须在启动 tsnet 前检查磁盘身份，避免已注册节点重启遇 NeedsLogin 时误入登录直连。
	enrolled := tailscaleEnrolled(settings.StateDir)
	dnsName := "mishka-" + rand.Text()
	var exitNode string
	if standalone {
		exitNode = strings.TrimSpace(settings.ExitNode)
	}
	node, err := outbound.NewManagedTailscale(ctx, outbound.TailscaleOption{
		Name:                   "Tailscale",
		Hostname:               settings.Hostname,
		AuthKey:                settings.AuthKey,
		ControlURL:             settings.ControlURL,
		StateDir:               settings.StateDir,
		AcceptRoutes:           &settings.AcceptRoutes,
		ExitNode:               exitNode,
		ExitNodeAllowLANAccess: &settings.ExitNodeAllowLANAccess,
		UDP:                    settings.UDP,
	}, dnsName)
	if err != nil {
		return nil, err
	}
	session := &tailscaleSession{
		node: node, proxy: adapter.NewProxy(node), dnsName: dnsName,
		suffix: dnsSuffixMatcher(normalizeDNSSuffix(settings.MagicDNSSuffix)),
		routes: parseTailnetRoutes(settings.Routes),
	}
	if exitNode != "" {
		session.exit = &tailscaleExit{
			node:      node,
			requested: exitNode,
			allowLAN:  settings.ExitNodeAllowLANAccess,
			enrolled:  enrolled,
			proxy:     session.proxy,
		}
	}
	return session, nil
}

func parseTailnetRoutes(routes []string) []netip.Prefix {
	prefixes := make([]netip.Prefix, 0, len(routes))
	for _, route := range routes {
		prefix, err := netip.ParsePrefix(strings.TrimSpace(route))
		if err == nil && !prefix.Addr().Is4In6() && prefix.Bits() > 0 {
			prefix = prefix.Masked()
			if !slices.Contains(prefixes, prefix) {
				prefixes = append(prefixes, prefix)
			}
		}
	}
	return prefixes
}

func (t *tailscaleSession) selectProxy(metadata *C.Metadata) C.Proxy {
	if t.suffix.MatchDomain(metadata.Host) {
		return t.proxy
	}
	ip := metadata.DstIP.Unmap()
	for _, prefix := range t.routes {
		if prefix.Contains(ip) {
			return t.proxy
		}
	}
	if t.exit != nil {
		return t.exit.selectProxy()
	}
	return nil
}

var dnsLabel = regexp.MustCompile(`^[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?$`)

func normalizeDNSSuffix(value string) string {
	suffix := strings.ToLower(strings.TrimSpace(value))
	suffix = strings.TrimSuffix(strings.TrimPrefix(suffix, "."), ".")
	if len(suffix) > 253 {
		return ""
	}
	for label := range strings.SplitSeq(suffix, ".") {
		if !dnsLabel.MatchString(label) {
			return ""
		}
	}
	return suffix
}

type dnsSuffixMatcher string

func (suffix dnsSuffixMatcher) MatchDomain(domain string) bool {
	if suffix == "" {
		return false
	}
	domain = strings.ToLower(strings.TrimSuffix(domain, "."))
	prefix, found := strings.CutSuffix(domain, string(suffix))
	return found && (prefix == "" || strings.HasSuffix(prefix, "."))
}

type excludeDNSFromFakeIP struct {
	suffix dnsSuffixMatcher
	hosts  []C.DomainMatcher
}

func (m excludeDNSFromFakeIP) MatchDomain(domain string) bool {
	return !m.suffix.MatchDomain(domain) && slices.ContainsFunc(m.hosts, func(host C.DomainMatcher) bool {
		return host.MatchDomain(domain)
	})
}

func (t *tailscaleSession) configureDNS(ctx context.Context, cfg *config.Config) {
	if t.suffix != "" {
		policy := dns.Policy{Matcher: t.suffix, NameServers: []dns.NameServer{{Net: "tailscale", Addr: t.dnsName}}}
		cfg.DNS.NameServerPolicy = append([]dns.Policy{policy}, cfg.DNS.NameServerPolicy...)
	}
	if t.exit != nil {
		t.exit.configure(ctx, cfg, t.dnsName+"-exit")
	}
	if t.suffix == "" {
		return
	}
	if skipper := cfg.DNS.FakeIPSkipper; skipper != nil {
		switch skipper.Mode {
		case C.FilterRule:
			skipper.Rules = append([]C.Rule{common.NewDomainSuffix(string(t.suffix), fakeip.UseRealIP)}, skipper.Rules...)
		case C.FilterWhiteList:
			skipper.Host = []C.DomainMatcher{excludeDNSFromFakeIP{suffix: t.suffix, hosts: skipper.Host}}
		default:
			skipper.Host = append(skipper.Host, t.suffix)
		}
	}
}
