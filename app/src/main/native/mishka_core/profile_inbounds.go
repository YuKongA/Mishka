package main

import (
	"context"
	"fmt"
	"net"

	"github.com/metacubex/mihomo/adapter/inbound"
	"github.com/metacubex/mihomo/config"
	C "github.com/metacubex/mihomo/constant"
	LC "github.com/metacubex/mihomo/listener/config"
	portForward "github.com/metacubex/mihomo/listener/tunnel"
	"github.com/metacubex/mihomo/log"
	"github.com/metacubex/mihomo/tunnel"
	"mishka_core/embedctx"
)

type profileInbound struct {
	bind    *embedctx.InboundBind
	servers []C.Listener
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
		s.inbounds = append(s.inbounds, profileInbound{bind: bind, servers: []C.Listener{ln}})
	}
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
