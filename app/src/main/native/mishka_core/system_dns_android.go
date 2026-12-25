//go:build android && cmfa

package main

import (
	"net/netip"
	"strings"

	"github.com/metacubex/mihomo/dns"
	"github.com/metacubex/tailscale/net/netmon"
)

func applySystemDNS(servers []string) error {
	dns.UpdateSystemDNS(servers)
	dns.FlushCacheWithDefaultResolver()
	return nil
}

func applyPhysicalNetwork(network physicalNetwork) {
	// 网关 hook 只供 IPv4 端口映射；IPv6 网关仍参与物理路径比较。
	gateway := ""
	for candidate := range strings.SplitSeq(network.gateway, ",") {
		if ip, err := netip.ParseAddr(candidate); err == nil && ip.Is4() {
			gateway = candidate
			break
		}
	}
	netmon.UpdateLastKnownDefaultGateway(gateway)
	netmon.UpdateLastKnownDefaultRouteInterface(network.interfaceName)
}
