package main

import (
	"bufio"
	"bytes"
	"context"
	"crypto/tls"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/netip"
	"net/url"
	"os"
	"path/filepath"
	"strings"
	"sync/atomic"
	"time"

	"github.com/metacubex/mihomo/adapter"
	"github.com/metacubex/mihomo/adapter/outbound"
	"github.com/metacubex/mihomo/component/resolver"
	"github.com/metacubex/mihomo/config"
	C "github.com/metacubex/mihomo/constant"
	"github.com/metacubex/mihomo/dns"
	"github.com/metacubex/mihomo/tunnel"
	N "github.com/metacubex/sing/common/network"
	"github.com/metacubex/tailscale/client/local"
	"github.com/metacubex/tailscale/ipn"
	"github.com/metacubex/tailscale/ipn/ipnstate"
	D "github.com/miekg/dns"
)

var errExitUnavailable = fmt.Errorf("Tailscale exit node is unavailable: %w", tunnel.ErrManagedRouteUnavailable)

type exitPhase uint8

const (
	exitPending exitPhase = iota
	exitLogin
	exitActive
	exitError
)

type tailscaleExit struct {
	node      *outbound.Tailscale
	requested string
	allowLAN  bool
	enrolled  bool
	proxy     C.Proxy
	state     atomic.Pointer[exitRoute]
	stopDNS   func()
}

// 与 TailscaleIdentity.isSaved 一致：只有保存过已注册的 profile 时才写 _current-profile；
// 状态文件存在但损坏或不可读时按已注册处理，宁可阻断也不回退直连。
func tailscaleEnrolled(stateDir string) bool {
	if stateDir == "" {
		return false
	}
	path := filepath.Join(stateDir, "tailscaled.state")
	info, err := os.Lstat(path)
	if err != nil {
		return !errors.Is(err, os.ErrNotExist)
	}
	if !info.Mode().IsRegular() {
		return true
	}
	data, err := os.ReadFile(path)
	if err != nil {
		return true
	}
	var state struct {
		CurrentProfile string `json:"_current-profile"`
	}
	if err := json.Unmarshal(data, &state); err != nil {
		return true
	}
	return state.CurrentProfile != ""
}

type exitRoute struct {
	phase  exitPhase
	node   string
	peer   netip.AddrPort
	ctx    context.Context
	cancel context.CancelFunc
	proxy  *exitProxy
}

func (e *tailscaleExit) selectProxy() C.Proxy {
	return e.state.Load().proxy
}

func (e *tailscaleExit) configure(ctx context.Context, cfg *config.Config, name string) {
	e.publish(ctx, exitPending, "", netip.AddrPort{})
	e.stopDNS = dns.RegisterTailscaleDnsClient(name, &exitDNS{exit: e, name: name})
	cfg.DNS.NameServer = []dns.NameServer{{Net: "tailscale", Addr: name}}
}

func (e *tailscaleExit) close() {
	if e.stopDNS != nil {
		e.stopDNS()
	}
}

func (e *tailscaleExit) publish(ctx context.Context, phase exitPhase, node string, peer netip.AddrPort) {
	previous := e.state.Load()
	if previous != nil && previous.phase == phase && previous.node == node && previous.peer == peer {
		return
	}
	var p C.Proxy
	switch phase {
	case exitLogin:
		p = adapter.NewProxy(outbound.NewDirect())
	case exitActive:
		p = e.proxy
	default:
		p = adapter.NewProxy(outbound.NewRejectDrop())
	}
	lifetime, cancel := context.WithCancel(ctx)
	route := &exitRoute{phase: phase, node: node, peer: peer, ctx: lifetime, cancel: cancel}
	route.proxy = &exitProxy{Proxy: p, route: route}
	e.state.Store(route)
	if previous != nil {
		// NAT 键不区分出口；切换时取消旧路由，防止复用登录阶段的直连套接字。
		previous.cancel()
		resolver.WithConfigLock(func() {
			if r := resolver.DefaultResolver; r != nil {
				r.ClearCache()
			}
		})
	}
	label := "pending"
	switch phase {
	case exitActive:
		label = "active"
	case exitError:
		label = "error"
	}
	payload, _ := json.Marshal(struct {
		Phase string `json:"phase"`
		Node  string `json:"node"`
	}{label, node})
	reportTailscale(tailscaleExitStatus, string(payload))
}

func (e *tailscaleExit) observe(ctx context.Context) {
	client, err := e.node.ManagedLocalClient(ctx)
	if err != nil {
		e.publish(ctx, exitError, "", netip.AddrPort{})
		return
	}
	_, automatic := ipn.ParseAutoExitNodeString(e.requested)
	authenticated := false
	var requestedIP netip.Addr
	for ctx.Err() == nil {
		watcher, err := client.WatchIPNBus(ctx, ipn.NotifyInitialState|ipn.NotifyInitialPrefs|ipn.NotifyInitialNetMap|ipn.NotifyPeerChanges|ipn.NotifyNoPrivateKeys)
		if err == nil {
			for ctx.Err() == nil {
				if _, err := watcher.Next(); err != nil {
					break
				}
				st, err := client.Status(ctx)
				if err != nil {
					e.publish(ctx, exitError, "", netip.AddrPort{})
					continue
				}
				authenticated = authenticated || st.BackendState == ipn.Running.String() || len(st.TailscaleIPs) != 0
				phase, node := exitStatus(st, e.requested, automatic, e.enrolled, authenticated)
				if phase == exitError && !automatic && st.BackendState == ipn.Running.String() {
					e.selectRequestedNode(ctx, client, st, &requestedIP)
				}
				var peer netip.AddrPort
				if phase == exitActive {
					peer = exitPeerDNS(st)
				}
				e.publish(ctx, phase, node, peer)
			}
			_ = watcher.Close()
		}
		if ctx.Err() != nil {
			return
		}
		e.publish(ctx, exitError, "", netip.AddrPort{})
		timer := time.NewTimer(time.Second)
		select {
		case <-ctx.Done():
			timer.Stop()
			return
		case <-timer.C:
		}
	}
}

func (e *tailscaleExit) selectRequestedNode(ctx context.Context, client *local.Client, st *ipnstate.Status, attempted *netip.Addr) {
	prefs := &ipn.MaskedPrefs{
		ExitNodeIPSet:             true,
		ExitNodeAllowLANAccessSet: true,
		Prefs:                     ipn.Prefs{ExitNodeAllowLANAccess: e.allowLAN},
	}
	if prefs.SetExitNodeIP(e.requested, st) == nil && prefs.ExitNodeIP != *attempted {
		if _, err := client.EditPrefs(ctx, prefs); err == nil {
			*attempted = prefs.ExitNodeIP
		}
	}
}

func exitStatus(st *ipnstate.Status, requested string, automatic, enrolled, authenticated bool) (exitPhase, string) {
	if st.BackendState != ipn.Running.String() {
		if st.BackendState == ipn.NeedsLogin.String() {
			if !enrolled && !authenticated {
				return exitLogin, ""
			}
			return exitError, ""
		}
		if authenticated {
			return exitError, ""
		}
		return exitPending, ""
	}
	exit := st.ExitNodeStatus
	if exit == nil || !exit.Online {
		return exitError, ""
	}
	var prefs ipn.Prefs
	if !automatic && prefs.SetExitNodeIP(requested, st) != nil {
		return exitError, ""
	}
	for _, peer := range st.Peer {
		if peer.ID != exit.ID || !peer.ExitNodeOption {
			continue
		}
		if !automatic {
			matched := false
			for _, ip := range peer.TailscaleIPs {
				matched = matched || ip == prefs.ExitNodeIP
			}
			if !matched {
				return exitError, ""
			}
		}
		if name := strings.TrimSuffix(peer.DNSName, "."); name != "" {
			return exitActive, name
		}
		if len(peer.TailscaleIPs) != 0 {
			return exitActive, peer.TailscaleIPs[0].String()
		}
	}
	return exitError, ""
}

func exitPeerDNS(st *ipnstate.Status) netip.AddrPort {
	for _, peer := range st.Peer {
		if peer.ID != st.ExitNodeStatus.ID {
			continue
		}
		for _, raw := range peer.PeerAPIURL {
			u, err := url.Parse(raw)
			if err != nil || u.Scheme != "http" {
				continue
			}
			address, err := netip.ParseAddrPort(u.Host)
			if err != nil || address.Port() == 0 {
				continue
			}
			for _, ip := range peer.TailscaleIPs {
				if ip == address.Addr() {
					return address
				}
			}
		}
	}
	return netip.AddrPort{}
}

type exitProxy struct {
	C.Proxy
	route *exitRoute
}

func (p *exitProxy) DialContext(ctx context.Context, metadata *C.Metadata) (C.Conn, error) {
	return dialWithExitRoute(ctx, p.route, func(ctx context.Context) (C.Conn, error) {
		metadata, err := p.destination(ctx, metadata)
		if err != nil {
			return nil, err
		}
		return p.Proxy.DialContext(ctx, metadata)
	}, func(c C.Conn, stop func() bool) C.Conn { return &exitConn{Conn: c, stop: stop} })
}

func (p *exitProxy) ListenPacketContext(ctx context.Context, metadata *C.Metadata) (C.PacketConn, error) {
	return dialWithExitRoute(ctx, p.route, func(ctx context.Context) (C.PacketConn, error) {
		destination, err := p.destination(ctx, metadata)
		if err != nil {
			return nil, err
		}
		pc, err := p.Proxy.ListenPacketContext(ctx, destination)
		if err == nil {
			// The tunnel uses this IP for its first-packet mapping and writes.
			metadata.DstIP = destination.DstIP
		}
		return pc, err
	}, func(c C.PacketConn, stop func() bool) C.PacketConn {
		return &exitPacketConn{PacketConn: c, route: p.route.ctx, stop: stop}
	})
}

func (p *exitProxy) destination(ctx context.Context, metadata *C.Metadata) (*C.Metadata, error) {
	if metadata.Host == "" {
		return metadata, nil
	}
	// 绕过节点默认解析器，使拨号解析与应用 DNS 使用同一个出口。
	r := resolver.DefaultResolver
	if p.route.phase == exitLogin {
		r = resolver.SystemResolver
	}
	ip, err := resolver.ResolveIPWithResolver(ctx, metadata.Host, r)
	if err != nil {
		return nil, err
	}
	metadata = metadata.Clone()
	metadata.Host, metadata.DstIP = "", ip
	return metadata, nil
}

func dialWithExitRoute[T io.Closer](ctx context.Context, route *exitRoute, dial func(context.Context) (T, error), wrap func(T, func() bool) T) (T, error) {
	var zero T
	if route.ctx.Err() != nil || (route.phase != exitLogin && route.phase != exitActive) {
		return zero, errExitUnavailable
	}
	ctx, cancel := context.WithCancel(ctx)
	stop := context.AfterFunc(route.ctx, cancel)
	c, err := dial(ctx)
	stop()
	cancel()
	if err != nil {
		return zero, err
	}
	closeOnChange := context.AfterFunc(route.ctx, func() { _ = c.Close() })
	if route.ctx.Err() != nil {
		if closeOnChange() {
			_ = c.Close()
		}
		return zero, errExitUnavailable
	}
	return wrap(c, closeOnChange), nil
}

type exitConn struct {
	C.Conn
	stop func() bool
}

func (c *exitConn) Close() error { c.stop(); return c.Conn.Close() }

// 嵌入的 Conn 不暴露 CloseWrite；显式转发才能保留读取方向。
func (c *exitConn) CloseWrite() error { return N.CloseWrite(c.Conn) }

type exitPacketConn struct {
	C.PacketConn
	route context.Context
	stop  func() bool
}

func (c *exitPacketConn) Close() error { c.stop(); return c.PacketConn.Close() }

func (c *exitPacketConn) WriteTo(b []byte, addr net.Addr) (int, error) {
	if c.route.Err() != nil {
		return 0, errExitUnavailable
	}
	return c.PacketConn.WriteTo(b, addr)
}

var exitDNSResolvers = [...]struct{ address, serverName string }{
	{"1.1.1.1", "cloudflare-dns.com"},
	{"8.8.8.8", "dns.google"},
}

type exitDNS struct {
	exit *tailscaleExit
	name string
}

func (d *exitDNS) Address() string { return "tailscale://" + d.name }
func (*exitDNS) ResetConnection()  {}

func (d *exitDNS) ExchangeContext(ctx context.Context, msg *D.Msg) (*D.Msg, error) {
	route := d.exit.state.Load()
	if route.ctx.Err() != nil {
		return nil, errExitUnavailable
	}
	ctx, cancel := context.WithCancel(ctx)
	defer cancel()
	stop := context.AfterFunc(route.ctx, cancel)
	defer stop()
	if route.phase == exitLogin {
		answer, err := resolver.SystemResolver.ExchangeContext(ctx, msg)
		if route.ctx.Err() != nil {
			return nil, errExitUnavailable
		}
		return answer, err
	}
	if route.phase != exitActive {
		return nil, errExitUnavailable
	}
	if route.peer.IsValid() {
		answer, err := exchangeExitPeerDNS(ctx, d.exit.proxy, route.peer, msg)
		if route.ctx.Err() != nil {
			return nil, errExitUnavailable
		}
		if err == nil && exitDNSAnswered(answer) {
			return answer, nil
		}
	}
	// 固定回退解析器的 IP，避免引导解析走物理网络；MagicDNS 优先匹配。
	var err error
	for _, upstream := range exitDNSResolvers {
		var answer *D.Msg
		answer, err = exchangeExitDNS(ctx, d.exit.proxy, upstream.address, upstream.serverName, msg)
		if route.ctx.Err() != nil {
			return nil, errExitUnavailable
		}
		if err == nil {
			if exitDNSAnswered(answer) {
				return answer, nil
			}
			err = errExitUnavailable
		}
	}
	return nil, err
}

func exitDNSAnswered(msg *D.Msg) bool {
	return msg.Rcode == D.RcodeSuccess || msg.Rcode == D.RcodeNameError
}

func exchangeExitPeerDNS(ctx context.Context, proxy C.Proxy, peer netip.AddrPort, msg *D.Msg) (*D.Msg, error) {
	ctx, cancel := context.WithTimeout(ctx, 2*time.Second)
	defer cancel()
	query, err := msg.Pack()
	if err != nil {
		return nil, err
	}
	// HTTP 请求沿现有 WireGuard 会话发送，不走物理网络。
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, "http://"+peer.String()+"/dns-query", bytes.NewReader(query))
	if err != nil {
		return nil, err
	}
	req.Close = true
	req.Header.Set("Content-Type", "application/dns-message")
	conn, err := proxy.DialContext(ctx, &C.Metadata{NetWork: C.TCP, DstIP: peer.Addr(), DstPort: peer.Port()})
	if err != nil {
		return nil, err
	}
	defer conn.Close()
	stop := context.AfterFunc(ctx, func() { _ = conn.Close() })
	defer stop()
	if err := req.Write(conn); err != nil {
		return nil, err
	}
	resp, err := http.ReadResponse(bufio.NewReader(conn), req)
	if err != nil {
		return nil, err
	}
	if resp.StatusCode != http.StatusOK {
		return nil, errExitUnavailable
	}
	wire, err := io.ReadAll(io.LimitReader(resp.Body, D.MaxMsgSize+1))
	if err != nil || len(wire) > D.MaxMsgSize {
		return nil, errExitUnavailable
	}
	answer := new(D.Msg)
	if err := answer.Unpack(wire); err != nil {
		return nil, err
	}
	answer.Id = msg.Id
	return answer, nil
}

func exchangeExitDNS(ctx context.Context, proxy C.Proxy, addr, serverName string, msg *D.Msg) (*D.Msg, error) {
	ctx, cancel := context.WithTimeout(ctx, 2*time.Second)
	defer cancel()
	c, err := proxy.DialContext(ctx, &C.Metadata{NetWork: C.TCP, DstIP: netip.MustParseAddr(addr), DstPort: 853})
	if err != nil {
		return nil, err
	}
	defer c.Close()
	stop := context.AfterFunc(ctx, func() { _ = c.Close() })
	defer stop()
	conn := tls.Client(c, &tls.Config{ServerName: serverName, MinVersion: tls.VersionTLS12})
	d := D.Client{}
	answer, _, err := d.ExchangeWithConnContext(ctx, msg, &D.Conn{Conn: conn})
	return answer, err
}
