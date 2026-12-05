package main

import (
	"fmt"
	"net"
	"slices"
	"strings"
	"testing"
	"time"

	"github.com/metacubex/mihomo/adapter/inbound"
	"github.com/metacubex/mihomo/component/nat"
	C "github.com/metacubex/mihomo/constant"
	"github.com/metacubex/mihomo/listener"
	LT "github.com/metacubex/mihomo/listener/tunnel"
)

func TestTopLevelTunnelTransportValidation(t *testing.T) {
	const profile = "proxies: [{name: local, type: direct}]\n"
	const mapping = `{"network":["tcp",%q],"address":"127.0.0.1:0","target":"127.0.0.1:12345"}`
	for _, source := range []string{"YAML", "JSON override"} {
		t.Run(source, func(t *testing.T) {
			for _, network := range []string{"udp", "quic", "UDP", " udp", ""} {
				t.Run(fmt.Sprintf("%q", network), func(t *testing.T) {
					entry := fmt.Sprintf(mapping, network)
					data, override := profile, ""
					if source == "YAML" {
						data += "tunnels: [" + entry + "]\n"
					} else {
						override = `{"tunnels":[` + entry + `]}`
					}
					raw, err := compileRaw([]byte(data), []byte(override), t.TempDir())
					if network != "udp" {
						want := fmt.Sprintf("invalid tunnel network %q", network)
						if err == nil || !strings.Contains(err.Error(), want) {
							t.Fatalf("transport validation error = %v, want %q", err, want)
						}
						return
					}
					if err != nil {
						t.Fatal(err)
					}
					if len(raw.Tunnels) != 1 || !slices.Equal(raw.Tunnels[0].Network, []string{"tcp", "udp"}) {
						t.Fatalf("valid forwarding config was changed: %+v", raw.Tunnels)
					}
				})
			}
		})
	}
}

func TestNamedTunnelRejectsUnknownTransport(t *testing.T) {
	_, err := listener.ParseListener(map[string]any{
		"type": "tunnel", "name": "named", "listen": "127.0.0.1",
		"network": []any{"udp", "quic"}, "target": "127.0.0.1:12345",
	})
	if err == nil || !strings.Contains(err.Error(), `invalid tunnel network "quic"`) {
		t.Fatalf("named forwarding transport validation error = %v", err)
	}
}

type tunnelPacketCapture struct {
	C.Tunnel
	packets chan C.UDPPacket
}

func (c tunnelPacketCapture) HandleUDPPacket(packet C.UDPPacket, _ *C.Metadata) {
	select {
	case c.packets <- packet:
	default:
		packet.Drop()
	}
}

func TestTunnelUDPNATKeyUsesIngressSocket(t *testing.T) {
	const target = "127.0.0.1:12345"
	const ephemeral = "127.0.0.1:0"
	capture := tunnelPacketCapture{packets: make(chan C.UDPPacket, 1)}
	client, err := net.ListenPacket("udp4", ephemeral)
	if err != nil {
		t.Fatal(err)
	}
	defer client.Close()

	named, err := listener.ParseListener(map[string]any{
		"type": "tunnel", "name": "named", "listen": "127.0.0.1",
		"network": []any{"udp"}, "target": target,
	})
	if err != nil {
		t.Fatal(err)
	}
	if err := named.Listen(capture); err != nil {
		t.Fatal(err)
	}
	defer named.Close()
	namedAddr := strings.TrimPrefix(named.Address(), "udp://")

	openTopLevel := func(address string) *LT.PacketConn {
		t.Helper()
		socket, err := LT.NewUDP(address, target, "", inbound.NewListenConfig(), capture)
		if err != nil {
			t.Fatal(err)
		}
		return socket
	}
	send := func(client net.PacketConn, address string) C.UDPPacket {
		t.Helper()
		addr, err := net.ResolveUDPAddr("udp4", address)
		if err != nil {
			t.Fatal(err)
		}
		if _, err := client.WriteTo([]byte("request"), addr); err != nil {
			t.Fatal(err)
		}
		select {
		case packet := <-capture.packets:
			t.Cleanup(packet.Drop)
			return packet
		case <-time.After(time.Second):
			t.Fatalf("no packet received on %s", address)
			return nil
		}
	}
	key := func(packet C.UDPPacket) string {
		return C.NewPacketAdapter(packet, &C.Metadata{}).Key()
	}

	first := send(client, namedAddr)
	top := openTopLevel(ephemeral)
	defer func() {
		if top != nil {
			_ = top.Close()
		}
	}()
	topAddr := top.Address()
	second := send(client, topAddr)
	repeat := send(client, namedAddr)
	firstKey, secondKey, repeatKey := key(first), key(second), key(repeat)
	if firstKey == secondKey || firstKey != repeatKey {
		t.Fatalf("same sender: named=%q, top-level=%q, named again=%q", firstKey, secondKey, repeatKey)
	}
	otherClient, err := net.ListenPacket("udp4", ephemeral)
	if err != nil {
		t.Fatal(err)
	}
	defer otherClient.Close()
	if otherKey := key(send(otherClient, namedAddr)); otherKey == firstKey {
		t.Fatalf("different senders on the same socket shared NAT key %q", otherKey)
	}

	// 有入口地址但未参与分流的包仍沿用原先的发送端键。
	unspecialized := struct {
		C.UDPPacket
		C.UDPPacketInAddr
	}{first, first.(C.UDPPacketInAddr)}
	if got := key(unspecialized); got != client.LocalAddr().String() {
		t.Fatalf("unrelated UDP ingress key changed to %q", got)
	}

	assertReply := func(writeBack C.WriteBack, address, payload string) {
		t.Helper()
		if _, err := writeBack.WriteBack([]byte(payload), nil); err != nil {
			t.Fatal(err)
		}
		if err := client.SetReadDeadline(time.Now().Add(time.Second)); err != nil {
			t.Fatal(err)
		}
		var buf [32]byte
		n, from, err := client.ReadFrom(buf[:])
		if err != nil {
			t.Fatal(err)
		}
		if from.String() != address || string(buf[:n]) != payload {
			t.Fatalf("reply from %s with payload %q, want %s with %q", from, buf[:n], address, payload)
		}
	}
	wb := nat.NewWriteBackProxy(first)
	wb.UpdateWriteBack(repeat)
	assertReply(wb, namedAddr, "named reply")
	assertReply(nat.NewWriteBackProxy(second), topAddr, "top-level reply")

	if err := top.Close(); err != nil {
		t.Fatal(err)
	}
	top = nil
	rebound := openTopLevel(topAddr)
	defer rebound.Close()
	if replacementKey := key(send(client, topAddr)); replacementKey == secondKey {
		t.Fatalf("replacement socket reused old NAT key %q", replacementKey)
	}
}
