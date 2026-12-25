package main

/*
#include <stdint.h>
#include <stdlib.h>
typedef struct {
    uintptr_t instance;
    int (*protect)(uintptr_t, int);
    int (*lookup)(uintptr_t, int, const char *, const char *, char *, int);
    void (*startup)(uintptr_t, int, const char *, int, int, int);
    void (*tailscale)(uintptr_t, int, const char *, int);
} mishka_platform_table;
static inline int call_protect(uintptr_t table, int fd) {
    mishka_platform_table *p = (mishka_platform_table *)table;
    return p->protect(p->instance, fd);
}
static inline int call_lookup(uintptr_t table, int protocol, const char *src, const char *dst, char *name, int len) {
    mishka_platform_table *p = (mishka_platform_table *)table;
    return p->lookup(p->instance, protocol, src, dst, name, len);
}
static inline void call_startup(uintptr_t table, int stage, const char *detail, int size, int current, int total) {
    mishka_platform_table *p = (mishka_platform_table *)table;
    p->startup(p->instance, stage, detail, size, current, total);
}
static inline void call_tailscale(uintptr_t table, int phase, const char *detail, int size) {
    mishka_platform_table *p = (mishka_platform_table *)table;
    p->tailscale(p->instance, phase, detail, size);
}
*/
import "C"

import (
	"context"
	"errors"
	"net"
	"net/netip"
	"strconv"
	"strings"
	"sync"
	"syscall"
	"unsafe"

	"github.com/metacubex/mihomo/component/dialer"
	"github.com/metacubex/mihomo/component/iface/anet"
	"github.com/metacubex/mihomo/component/process"
	Const "github.com/metacubex/mihomo/constant"
)

var platform struct {
	sync.RWMutex
	table uintptr
	ctx   context.Context
}
var hooksOnce sync.Once
var errProtect = errors.New("VPN socket protection failed")

func setCallbacks(ctx context.Context, table uintptr) {
	platform.Lock()
	platform.ctx, platform.table = ctx, table
	platform.Unlock()
}

func reportStartup(stage int, detail string, current, total int) {
	platform.RLock()
	defer platform.RUnlock()
	if platform.table == 0 || platform.ctx.Err() != nil {
		return
	}
	// JNI copies the display text before returning; no C allocation or retained Go pointer.
	detail = detail[:min(len(detail), 512)]
	C.call_startup(C.uintptr_t(platform.table), C.int(stage), (*C.char)(unsafe.Pointer(unsafe.StringData(detail))), C.int(len(detail)), C.int(current), C.int(total))
}

const (
	tailscaleConnecting = iota + 1
	tailscaleNeedsLogin
	tailscaleConnected
	tailscaleError
	tailscaleDeviceSnapshot
	tailscaleExitStatus
)

func reportTailscale(phase int, detail string) {
	platform.RLock()
	defer platform.RUnlock()
	if platform.table == 0 || platform.ctx.Err() != nil {
		return
	}
	C.call_tailscale(C.uintptr_t(platform.table), C.int(phase), (*C.char)(unsafe.Pointer(unsafe.StringData(detail))), C.int(len(detail)))
}

func ownerEndpoint(addr net.Addr) (string, error) {
	text := addr.String()
	if !strings.Contains(text, "%") {
		return text, nil
	}
	ep, err := netip.ParseAddrPort(text)
	if err != nil {
		return "", err
	}
	zone := ep.Addr().Zone()
	if _, err := strconv.ParseUint(zone, 10, 31); err == nil {
		return text, nil
	}
	// Go 的套接字地址可能带接口名，Android 的 UID 查询只接受数字 scope。
	interfaces, err := anet.Interfaces()
	if err != nil {
		return "", err
	}
	for _, iface := range interfaces {
		if iface.Name == zone {
			return netip.AddrPortFrom(ep.Addr().WithZone(strconv.Itoa(iface.Index)), ep.Port()).String(), nil
		}
	}
	return "", process.ErrNotFound
}

// Install only in the VPN process, before starting any core traffic. Function
// pointers never change afterwards. Revocation takes the write lock, so JNI
// can release the global reference as soon as Stop returns.
func installPlatformHooks() {
	hooksOnce.Do(func() {
		dialer.DefaultSocketHook = func(_, _ string, c syscall.RawConn) error {
			platform.RLock()
			defer platform.RUnlock()
			if platform.table == 0 || platform.ctx.Err() != nil {
				return errProtect
			}
			ok := false
			err := c.Control(func(fd uintptr) { ok = C.call_protect(C.uintptr_t(platform.table), C.int(fd)) != 0 })
			if err != nil {
				return err
			}
			if !ok {
				return errProtect
			}
			return nil
		}
		process.DefaultPackageNameResolver = func(m *Const.Metadata) (string, error) {
			if m == nil || m.RawSrcAddr == nil || m.RawDstAddr == nil {
				return "", process.ErrNotFound
			}
			var protocol C.int
			switch m.NetWork {
			case Const.TCP:
				protocol = syscall.IPPROTO_TCP
			case Const.UDP:
				protocol = syscall.IPPROTO_UDP
			default:
				return "", process.ErrInvalidNetwork
			}
			platform.RLock()
			defer platform.RUnlock()
			if platform.table == 0 || platform.ctx.Err() != nil {
				return "", process.ErrNotFound
			}
			source, err := ownerEndpoint(m.RawSrcAddr)
			if err != nil {
				return "", process.ErrNotFound
			}
			target, err := ownerEndpoint(m.RawDstAddr)
			if err != nil {
				return "", process.ErrNotFound
			}
			src, dst := C.CString(source), C.CString(target)
			defer C.free(unsafe.Pointer(src))
			defer C.free(unsafe.Pointer(dst))
			var name [1024]C.char
			uid := C.call_lookup(C.uintptr_t(platform.table), protocol, src, dst, &name[0], C.int(len(name)))
			name[len(name)-1] = 0
			if uid < 0 || name[0] == 0 {
				return "", process.ErrNotFound
			}
			m.Uid = uint32(uid)
			return C.GoString(&name[0]), nil
		}
	})
}
