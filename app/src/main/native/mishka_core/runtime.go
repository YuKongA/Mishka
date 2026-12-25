package main

/*
#include <stdint.h>
*/
import "C"

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"net/netip"
	"path/filepath"
	"sync"

	"github.com/metacubex/mihomo/component/age"
	"github.com/metacubex/mihomo/component/geodata"
	"github.com/metacubex/mihomo/component/profile/cachefile"
	"github.com/metacubex/mihomo/component/resolver"
	"github.com/metacubex/mihomo/component/updater"
	"github.com/metacubex/mihomo/config"
	Const "github.com/metacubex/mihomo/constant"
	"github.com/metacubex/mihomo/dns"
	"github.com/metacubex/mihomo/hub/executor"
	"github.com/metacubex/mihomo/hub/route"
	"github.com/metacubex/mihomo/listener"
	"github.com/metacubex/mihomo/listener/inner"
	"github.com/metacubex/mihomo/listener/sing_tun"
	"github.com/metacubex/mihomo/log"
	"github.com/metacubex/mihomo/ntp/ntp"
	"github.com/metacubex/mihomo/tunnel"
	"github.com/metacubex/mihomo/tunnel/statistic"
	"golang.org/x/sys/unix"
	"mishka_core/embedctx"
)

type vpnRequest struct {
	WorkDir            string                  `json:"workDir"`
	Override           json.RawMessage         `json:"override"`
	AgeSecretKey       string                  `json:"ageSecretKey"`
	ExternalController string                  `json:"externalController"`
	FallbackSecret     string                  `json:"fallbackSecret"`
	ProfileEgress      string                  `json:"profileEgress"`
	AllowProfileLAN    bool                    `json:"allowProfileLan"`
	Tun                vpnTunRequest           `json:"tun"`
	SystemDNS          []string                `json:"systemDns"`
	NetworkHandle      int64                   `json:"networkHandle"`
	NetworkInterface   string                  `json:"networkInterface"`
	NetworkGateway     string                  `json:"networkGateway"`
	Selections         map[string]string       `json:"selections"`
	Tailscale          *tailscaleSessionConfig `json:"tailscale"`
	Standalone         bool                    `json:"standalone"`
}

type vpnSession struct {
	ctx               context.Context
	cancel            context.CancelFunc
	networkVersion    uint64
	started           bool
	ready             bool
	starting          sync.WaitGroup
	once              sync.Once
	cfg               *config.Config
	applied           bool
	tun, http         io.Closer
	systemListener    *ownedListener
	inbounds          []profileInbound
	controller        *vpnController
	profileEgressDone <-chan struct{}
	profileEgress     string
	geo               sync.WaitGroup
	tailscale         *tailscaleSession
	tailscaleProbe    *tailscaleProbe // 由 sessions 锁保护
}

var sessions struct {
	sync.Mutex
	current *vpnSession
}

// Reserve before queuing work: Stop can invalidate a reservation before the
// start thread reaches JNI. Kotlin waits for that thread before reserving again.
//
//export mishkaPrepareVPN
func mishkaPrepareVPN() C.int {
	sessions.Lock()
	defer sessions.Unlock()
	if sessions.current != nil {
		return 0
	}
	ctx, cancel := context.WithCancel(context.Background())
	sessions.current = &vpnSession{ctx: ctx, cancel: cancel, networkVersion: networkVersion()}
	return 1
}

//export mishkaStartVPN
func mishkaStartVPN(request *C.char, tunFD C.int, httpFD C.int, callbacks C.uintptr_t) *C.char {
	return guardString(func() string {
		sessions.Lock()
		s := sessions.current
		if s == nil || s.started || s.ctx.Err() != nil {
			sessions.Unlock()
			return "error: no pending VPN start"
		}
		s.started = true
		s.starting.Add(1)
		sessions.Unlock()
		defer func() {
			s.starting.Done()
			sessions.Lock()
			ready := s.ready
			sessions.Unlock()
			if !ready {
				s.stop()
			}
		}()
		var r vpnRequest
		if err := json.Unmarshal([]byte(C.GoString(request)), &r); err != nil {
			return "error: request: " + err.Error()
		}
		secret, err := s.start(r, int(tunFD), int(httpFD), uintptr(callbacks))
		if err != nil {
			return "error: " + err.Error()
		}
		sessions.Lock()
		defer sessions.Unlock()
		if s.ctx.Err() != nil {
			return "error: start cancelled"
		}
		result, _ := json.Marshal(struct {
			Secret            string   `json:"secret"`
			ProfileEgress     string   `json:"profileEgress,omitempty"`
			TrustCertificates []string `json:"trustCertificates,omitempty"`
		}{secret, s.profileEgress, s.cfg.TLS.CustomTrustCert})
		s.ready = true
		return string(result)
	})
}

//export mishkaStopVPN
func mishkaStopVPN() {
	sessions.Lock()
	s := sessions.current
	if s != nil {
		s.cancel()
	}
	sessions.Unlock()
	if s != nil {
		s.stop()
	}
}

func (s *vpnSession) stop() {
	s.cancel()
	s.once.Do(func() {
		// 启动中的 provider 也可能在等内层连接，必须先断开再等启动返回。
		closeTrackedConnections()
		s.starting.Wait()
		if s.profileEgressDone != nil {
			<-s.profileEgressDone
		}
		if s.started {
			setCallbacks(nil, 0)
			tunnel.OnSuspend()
			if s.controller != nil {
				s.controller.close()
			}
			if s.http != nil {
				_ = s.http.Close()
			}
			if s.systemListener != nil {
				_ = s.systemListener.Close()
			}
			if s.tun != nil {
				_ = s.tun.Close()
			}
			for _, ingress := range s.inbounds {
				ingress.close()
			}
			if s.applied {
				dns.ReCreateServer("", nil, nil)
				listener.ReCreateMixed(0, tunnel.Tunnel)
				listener.ReCreateHTTP(0, tunnel.Tunnel)
				listener.ReCreateSocks(0, tunnel.Tunnel)
				ntp.ReCreateNTPService("", 0, "", nil, false)
			}
			s.geo.Wait()
			if s.cfg != nil {
				destroyProviders(s.cfg)
			}
			if s.tailscale != nil && s.tailscale.exit != nil {
				s.tailscale.exit.close()
			}
			embedctx.Drain()
			if s.tailscale != nil {
				tunnel.SetVPNDestination(nil)
				_ = s.tailscale.node.Close()
				s.tailscale.work.Wait()
			}
			inner.New(nil)
			statistic.DefaultManager.ResetStatistic()
			if s.cfg != nil {
				seen := make(map[Const.Proxy]struct{})
				closeProxy := func(p Const.Proxy) {
					if _, ok := seen[p]; !ok {
						seen[p] = struct{}{}
						_ = p.Close()
					}
				}
				for _, p := range s.cfg.Proxies {
					closeProxy(p)
				}
				for _, provider := range s.cfg.Providers {
					for _, p := range provider.Proxies() {
						closeProxy(p)
					}
				}
			}
			systemDNSState.Lock()
			if s.applied {
				resolver.StoreFakePoolState()
				resolver.ResetConnection()
			}
			resolver.WithConfigLock(func() {
				resolver.DefaultHostMapper, resolver.DefaultResolver, resolver.DirectHostResolver, resolver.ProxyServerHostResolver, resolver.DefaultService = nil, nil, nil, nil, nil
			})
			systemDNSState.initialized = false
			systemDNSState.networkUpdates = nil
			systemDNSState.Unlock()
			tunnel.UpdateRules(nil, nil, nil)
			tunnel.UpdateProxies(nil, nil)
			age.SetGlobalSecretKeys()
			resetProfileCache()
		}
		sessions.Lock()
		sessions.current = nil
		sessions.Unlock()
	})
}

func closeTrackedConnections() {
	statistic.DefaultManager.Range(func(c statistic.Tracker) bool { _ = c.Close(); return true })
}

func resetProfileCache() { cachefile.Retire(); geodata.Retire() }

func (s *vpnSession) start(r vpnRequest, tunFD, httpFD int, callbacks uintptr) (string, error) {
	if tunFD < 0 || callbacks == 0 {
		return "", errors.New("missing VPN descriptor or callbacks")
	}
	// sing-tun reserves fd zero for creating a device. Normalize a valid zero
	// descriptor without touching the caller's copy.
	if tunFD == 0 {
		fd, err := unix.FcntlInt(0, unix.F_DUPFD_CLOEXEC, 3)
		if err != nil {
			return "", fmt.Errorf("duplicate TUN fd: %w", err)
		}
		defer unix.Close(fd)
		tunFD = fd
	}
	var st unix.Stat_t
	if err := unix.Fstat(tunFD, &st); err != nil || st.Mode&unix.S_IFMT != unix.S_IFCHR {
		return "", errors.New("invalid VPN TUN descriptor")
	}
	controller, err := netip.ParseAddrPort(r.ExternalController)
	if err != nil || controller.Port() == 0 || !controller.Addr().IsLoopback() {
		return "", errors.New("controller must be a numeric loopback address and port")
	}
	tunOptions, err := r.Tun.options()
	if err != nil {
		return "", err
	}
	if err := checkWorkDir(r.WorkDir); err != nil {
		return "", err
	}
	if httpFD >= 0 {
		if accepting, err := unix.GetsockoptInt(httpFD, unix.SOL_SOCKET, unix.SO_ACCEPTCONN); err != nil || accepting == 0 {
			return "", errors.New("system HTTP fd is not listening")
		}
		dup, err := unix.FcntlInt(uintptr(httpFD), unix.F_DUPFD_CLOEXEC, 3)
		if err != nil {
			return "", fmt.Errorf("duplicate system HTTP fd: %w", err)
		}
		l, err := takeVPNHTTPListener(dup)
		if err != nil {
			return "", err
		}
		s.systemListener = ownListener(l)
	}
	installPlatformHooks()
	setCallbacks(s.ctx, callbacks)
	embedctx.Set(s.ctx)
	defer embedctx.StartReporting(reportStartup)()
	physical := physicalNetwork{handle: r.NetworkHandle, interfaceName: r.NetworkInterface, gateway: r.NetworkGateway}
	if err := updateNetwork(r.SystemDNS, physical, &s.networkVersion); err != nil {
		return "", err
	}
	Const.SetHomeDir(r.WorkDir)
	configPath := filepath.Join(r.WorkDir, "config.yaml")
	Const.SetConfig(configPath)
	if r.AgeSecretKey != "" {
		age.SetGlobalSecretKeys(r.AgeSecretKey)
	}
	embedctx.ReportStartup(embedctx.ParsingConfig, "", 0, 0)
	var data []byte
	if !r.Standalone {
		data, err = readProfileConfig(configPath, r.AgeSecretKey)
		if err != nil {
			return "", err
		}
	} else if r.Tailscale == nil {
		return "", errors.New("standalone VPN requires Tailscale")
	}
	raw, err := compileSessionRaw(data, r.Override, r.WorkDir, r.Standalone)
	if err != nil {
		return "", fmt.Errorf("compile: %w", err)
	}
	raw.ExternalController = controller.String()
	if raw.Secret == "" {
		raw.Secret = r.FallbackSecret
	}
	if raw.Secret == "" {
		return "", errors.New("empty controller secret")
	}
	if err = s.ctx.Err(); err != nil {
		return "", err
	}
	if cachefile.Cache().DB == nil {
		return "", errors.New("open profile cache.db failed")
	}
	cfg, err := config.ParseRawConfig(raw)
	if err != nil {
		return "", fmt.Errorf("parse config: %w", err)
	}
	s.cfg = cfg
	tunOptions(cfg)
	if r.Tailscale != nil {
		s.tailscale, err = newTailscaleSession(s.ctx, r.Tailscale, r.Standalone)
		if err != nil {
			return "", err
		}
		watchManagedNetwork(s.tailscale.node)
		if s.tailscale.suffix != "" && len(cfg.General.Tun.Inet6Address) != 0 {
			s.tailscale.node.SetManagedIPv6Domains(s.tailscale.suffix)
		}
		if r.Standalone {
			cfg.DNS.IPv6 = true
		}
		s.tailscale.configureDNS(s.ctx, cfg)
		tunnel.SetVPNDestination(s.tailscale.selectProxy)
	}
	if err = s.ctx.Err(); err != nil {
		return "", err
	}
	if err = s.applyConfig(cfg, r.Selections); err != nil {
		return "", err
	}
	if err = s.ctx.Err(); err != nil {
		return "", err
	}
	ports := listener.GetPorts()
	if ports.MixedPort != raw.MixedPort || ports.Port != raw.Port || ports.SocksPort != raw.SocksPort {
		return "", errors.New("bind configured proxy port failed")
	}
	embedctx.ReportStartup(embedctx.StartingListeners, "", 0, 0)
	opts := cfg.General.Tun
	opts.Enable, opts.FileDescriptor = true, tunFD
	tun, err := sing_tun.New(opts, tunnel.Tunnel)
	if err != nil {
		return "", fmt.Errorf("start TUN: %w", err)
	}
	s.tun = tun
	if s.systemListener != nil {
		h, err := startVPNHTTPListener(s.systemListener, tunnel.Tunnel)
		if err != nil {
			return "", err
		}
		s.http = h
	}
	l, err := net.Listen("tcp", controller.String())
	if err != nil {
		return "", fmt.Errorf("bind controller: %w", err)
	}
	route.SetEmbedMode(true)
	s.controller = serveController(s.ctx, l, raw.Secret, route.Cors(cfg.Controller.Cors))
	if err := s.controller.authenticate(s.ctx, raw.Secret); err != nil {
		return "", fmt.Errorf("controller readiness: %w", err)
	}
	// Reserve all host-owned ports before any optional profile listener can bind.
	s.startProfileInbounds(cfg, r.AllowProfileLAN)
	s.prepareProfileEgress(r.ProfileEgress)
	if s.tailscale != nil {
		if exit := s.tailscale.exit; exit != nil {
			s.tailscale.work.Go(func() { exit.observe(s.ctx) })
		}
		s.tailscale.observe(s.ctx)
	}
	if updater.GeoAutoUpdate() {
		s.geo.Add(1)
		go func() { defer s.geo.Done(); updater.RunGeoUpdater(s.ctx) }()
	}
	return raw.Secret, nil
}

func (s *vpnSession) applyConfig(cfg *config.Config, selections map[string]string) error {
	s.applied = true
	var ipv6Domains Const.DomainMatcher
	if s.tailscale != nil && s.tailscale.suffix != "" && len(cfg.General.Tun.Inet6Address) != 0 {
		ipv6Domains = s.tailscale.suffix
	}
	return executor.ApplyConfigForVPN(cfg, true, selections, ipv6Domains)
}

func (s *vpnSession) prepareProfileEgress(name string) {
	if err := s.startProfileEgress(name); err != nil {
		log.Warnln("Profile egress unavailable: %v", err)
		return
	}
	s.profileEgress = name
}
