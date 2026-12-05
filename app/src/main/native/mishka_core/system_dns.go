package main

import (
	"errors"
	"fmt"
	"net/netip"
	"slices"
	"strings"
	"sync"
)

var errSystemDNSUnsupported = errors.New("system DNS updates require Android with the cmfa build tag")

var systemDNSState struct {
	sync.Mutex
	version       uint64
	initialized   bool
	servers       []string
	networkHandle int64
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

func updateNetwork(servers []string, networkHandle int64, initialVersion *uint64) error {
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
	if systemDNSState.initialized && systemDNSState.networkHandle == networkHandle && slices.Equal(systemDNSState.servers, parsed) {
		systemDNSState.version++
		return nil
	}
	if err := applySystemDNS(parsed); err != nil {
		return err
	}
	if systemDNSState.initialized && systemDNSState.networkHandle != networkHandle {
		closeTrackedConnections()
	}
	systemDNSState.networkHandle = networkHandle
	systemDNSState.servers = parsed
	systemDNSState.initialized = true
	systemDNSState.version++
	return nil
}

func updateSystemDNSCommaList(value string, handle int64) error {
	if value == "" {
		return updateNetwork(nil, handle, nil)
	}
	return updateNetwork(strings.Split(value, ","), handle, nil)
}
