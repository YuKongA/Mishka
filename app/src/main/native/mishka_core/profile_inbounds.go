package main

import (
	"context"
	"fmt"
	"io"
	"net"

	"github.com/metacubex/mihomo/adapter/inbound"
	"github.com/metacubex/mihomo/config"
	C "github.com/metacubex/mihomo/constant"
	LC "github.com/metacubex/mihomo/listener/config"
	"github.com/metacubex/mihomo/listener/shadowsocks"
	"github.com/metacubex/mihomo/listener/sing_shadowsocks"
	"github.com/metacubex/mihomo/listener/sing_vmess"
	"github.com/metacubex/mihomo/listener/tuic"
	portForward "github.com/metacubex/mihomo/listener/tunnel"
	"github.com/metacubex/mihomo/log"
	"github.com/metacubex/mihomo/tunnel"
	"mishka_core/embedctx"
)

type profileInbound struct {
	bind    *embedctx.InboundBind
	servers []io.Closer
}

func (p profileInbound) close() {
	_ = p.bind.Close()
	for _, server := range p.servers {
		_ = server.Close()
	}
}

func (s *vpnSession) startProfileInbounds(cfg *config.Config, allowLAN bool) {
	for name, ln := range cfg.Listeners {
		if s.ctx.Err() != nil {
			return
		}
		bind := ln.(interface{ VPNBind() *embedctx.InboundBind }).VPNBind()
		ingress := profileInboundTunnel{Tunnel: tunnel.Tunnel, ctx: bind.Start(s.ctx, allowLAN)}
		if err := ln.Listen(ingress); err != nil {
			_ = bind.Close()
			log.Errorln("Profile listener %q: %s", name, err)
			continue
		}
		s.inbounds = append(s.inbounds, profileInbound{bind: bind, servers: []io.Closer{ln}})
	}
	s.startShortcutInbounds(cfg.General, allowLAN)
	for _, forward := range cfg.Tunnels {
		if s.ctx.Err() != nil {
			return
		}
		if len(forward.Network) == 0 {
			continue
		}
		if err := s.startPortForward(forward, allowLAN); err != nil {
			log.Errorln("Profile tunnel %q: %s", forward.Address, err)
		}
	}
}

func (s *vpnSession) startShortcutInbounds(general *config.General, allowLAN bool) {
	if value := general.ShadowSocksConfig; value != "" {
		addr, cipher, password, err := shadowsocks.ParseSSURL(value)
		if err != nil {
			log.Errorln("Profile ss-config: invalid URL")
		} else {
			cfg := LC.ShadowsocksServer{Enable: true, Listen: addr, Cipher: cipher, Password: password, Udp: true}
			s.startShortcutInbound("ss-config", allowLAN, func(bind C.InboundListenConfig, ingress C.Tunnel) (io.Closer, error) {
				return sing_shadowsocks.New(cfg, bind, ingress, inbound.WithInName("DEFAULT-SHADOWSOCKS"))
			})
		}
	}
	if value := general.VmessConfig; value != "" {
		addr, username, id, err := sing_vmess.ParseVmessURL(value)
		if err != nil {
			log.Errorln("Profile vmess-config: invalid URL")
		} else {
			cfg := LC.VmessServer{Enable: true, Listen: addr, Users: []LC.VmessUser{{Username: username, UUID: id, AlterID: 1}}}
			s.startShortcutInbound("vmess-config", allowLAN, func(bind C.InboundListenConfig, ingress C.Tunnel) (io.Closer, error) {
				return sing_vmess.New(cfg, bind, ingress, inbound.WithInName("DEFAULT-VMESS"))
			})
		}
	}
	if cfg := general.TuicServer; cfg.Enable {
		s.startShortcutInbound("tuic-server", allowLAN, func(bind C.InboundListenConfig, ingress C.Tunnel) (io.Closer, error) {
			return tuic.New(cfg, bind, ingress)
		})
	}
}

func (s *vpnSession) startShortcutInbound(name string, allowLAN bool, listen func(C.InboundListenConfig, C.Tunnel) (io.Closer, error)) {
	if s.ctx.Err() != nil {
		return
	}
	bind := embedctx.NewInboundBind(inbound.NewListenConfig())
	ingress := profileInboundTunnel{Tunnel: tunnel.Tunnel, ctx: bind.Start(s.ctx, allowLAN)}
	server, err := listen(bind, ingress)
	if err != nil {
		_ = bind.Close()
		log.Errorln("Profile %s: %s", name, err)
		return
	}
	s.inbounds = append(s.inbounds, profileInbound{bind: bind, servers: []io.Closer{server}})
}

func (s *vpnSession) startPortForward(forward LC.Tunnel, allowLAN bool) error {
	bind := embedctx.NewInboundBind(inbound.NewListenConfig())
	result := profileInbound{bind: bind}
	ingress := profileInboundTunnel{Tunnel: tunnel.Tunnel, ctx: bind.Start(s.ctx, allowLAN)}
	var tcp, udp bool
	for _, network := range forward.Network {
		var server C.Listener
		var err error
		switch network {
		case "tcp":
			if tcp {
				continue
			}
			tcp = true
			server, err = portForward.New(forward.Address, forward.Target, forward.Proxy, bind, ingress)
		case "udp":
			if udp {
				continue
			}
			udp = true
			server, err = portForward.NewUDP(forward.Address, forward.Target, forward.Proxy, bind, ingress)
		default:
			continue
		}
		if err != nil {
			result.close()
			return fmt.Errorf("%s: %w", network, err)
		}
		result.servers = append(result.servers, server)
	}
	s.inbounds = append(s.inbounds, result)
	return nil
}

// A protocol handler may outlive socket closure. It must never submit work to
// the next session's core after cancellation, even if it finishes a handshake.
type profileInboundTunnel struct {
	C.Tunnel
	ctx context.Context
}

func (t profileInboundTunnel) HandleTCPConn(conn net.Conn, metadata *C.Metadata) {
	done, ok := embedctx.Enter()
	if !ok || t.ctx.Err() != nil {
		_ = conn.Close()
		if ok {
			done()
		}
		return
	}
	defer done()
	t.Tunnel.HandleTCPConn(conn, metadata)
}

func (t profileInboundTunnel) HandleUDPPacket(packet C.UDPPacket, metadata *C.Metadata) {
	done, ok := embedctx.Enter()
	if !ok || t.ctx.Err() != nil {
		packet.Drop()
		if ok {
			done()
		}
		return
	}
	defer done()
	t.Tunnel.HandleUDPPacket(packet, metadata)
}
