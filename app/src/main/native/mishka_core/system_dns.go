package main

import (
	"errors"
	"fmt"
	"net/netip"
	"slices"
	"strings"
	"sync"

	"github.com/metacubex/mihomo/adapter/outbound"
)

var errSystemDNSUnsupported = errors.New("system DNS updates require Android with the cmfa build tag")

type physicalNetwork struct {
	handle        int64
	interfaceName string
	gateway       string // 逗号分隔；IPv6 网关变化也算物理路径切换。
}

var systemDNSState struct {
	sync.Mutex
	version        uint64
	initialized    bool
	servers        []string
	network        physicalNetwork
	networkUpdates chan struct{}
}

// DNS 服务器只能是数字地址；此处解析主机名会反过来依赖尚未初始化的系统 DNS。
func parseSystemDNS(servers []string) ([]string, error) {
	parsed := make([]string, len(servers))
	for i, server := range servers {
		addr, err := netip.ParseAddrPort(server)
		if err != nil || addr.Port() == 0 {
			return nil, fmt.Errorf("invalid system DNS socket address %q", server)
		}
		parsed[i] = addr.String()
	}
	return parsed, nil
}

func networkVersion() uint64 {
	systemDNSState.Lock()
	defer systemDNSState.Unlock()
	return systemDNSState.version
}

func updateNetwork(servers []string, network physicalNetwork, initialVersion *uint64) error {
	parsed, err := parseSystemDNS(servers)
	if err != nil {
		return err
	}

	// 串行发布，校验失败保留旧状态。
	systemDNSState.Lock()
	defer systemDNSState.Unlock()
	// prepare 在 Android 采样前记录版本；新回调一旦送达，延迟进入 JNI 的启动快照不能覆盖它。
	if initialVersion != nil && systemDNSState.version != *initialVersion {
		return nil
	}
	initialized := systemDNSState.initialized
	pathChanged := !initialized || systemDNSState.network != network
	if pathChanged || !slices.Equal(systemDNSState.servers, parsed) {
		if err := applySystemDNS(parsed); err != nil {
			return err
		}
		systemDNSState.servers = parsed
	}
	if pathChanged {
		applyPhysicalNetwork(network)
		systemDNSState.network = network
		// JNI 线程不能等待套接字重新绑定。
		select {
		case systemDNSState.networkUpdates <- struct{}{}:
		default:
		}
		if initialized {
			closeTrackedConnections()
		}
	}
	systemDNSState.initialized = true
	systemDNSState.version++
	return nil
}

func watchManagedNetwork(node *outbound.Tailscale) {
	updates := make(chan struct{}, 1)
	systemDNSState.Lock()
	systemDNSState.networkUpdates = updates
	systemDNSState.Unlock()
	node.SetManagedNetworkChanges(updates)
}

func updateSystemDNSCommaList(value string, network physicalNetwork) error {
	var servers []string
	if value != "" {
		servers = strings.Split(value, ",")
	}
	return updateNetwork(servers, network, nil)
}
