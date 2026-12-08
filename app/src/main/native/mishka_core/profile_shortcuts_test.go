package main

import (
	"bufio"
	"context"
	"crypto/x509"
	"encoding/pem"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"net/netip"
	"syscall"
	"testing"
	"time"

	"github.com/metacubex/mihomo/adapter"
	C "github.com/metacubex/mihomo/constant"
	"mishka_core/embedctx"
)

func TestVPNProfileShortcutInbounds(t *testing.T) {
	const id = "9d0cb9d0-964f-4ef6-897d-6c6b33fd739c"
	const password = "shortcut-fixture"
	origin := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		_, _ = io.WriteString(w, "through shortcut")
	}))
	defer origin.Close()
	target := origin.Listener.Addr().(*net.TCPAddr).AddrPort()
	udpOrigin, err := net.ListenPacket("udp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer udpOrigin.Close()
	udpTarget := udpOrigin.LocalAddr().(*net.UDPAddr).AddrPort()
	go func() {
		var buffer [128]byte
		for {
			n, from, err := udpOrigin.ReadFrom(buffer[:])
			if err != nil {
				return
			}
			_, _ = udpOrigin.WriteTo(buffer[:n], from)
		}
	}()

	tlsOrigin := httptest.NewTLSServer(nil)
	cert := tlsOrigin.TLS.Certificates[0]
	tlsOrigin.Close()
	der, err := x509.MarshalPKCS8PrivateKey(cert.PrivateKey)
	if err != nil {
		t.Fatal(err)
	}
	certPEM := pem.EncodeToMemory(&pem.Block{Type: "CERTIFICATE", Bytes: cert.Certificate[0]})
	keyPEM := pem.EncodeToMemory(&pem.Block{Type: "PRIVATE KEY", Bytes: der})

	var udpReservations []net.PacketConn
	reserve := func() net.Listener {
		t.Helper()
		for range 16 {
			ln, err := net.Listen("tcp4", "127.0.0.1:0")
			if err != nil {
				t.Fatal(err)
			}
			pc, err := net.ListenPacket("udp4", ln.Addr().String())
			if err == nil {
				t.Cleanup(func() {
					_ = ln.Close()
					_ = pc.Close()
				})
				udpReservations = append(udpReservations, pc)
				return ln
			}
			_ = ln.Close()
			if !errors.Is(err, syscall.EADDRINUSE) {
				t.Fatal(err)
			}
		}
		t.Fatal("could not reserve a shared TCP and UDP port")
		return nil
	}
	ss, vmess, tuic, occupied := reserve(), reserve(), reserve(), reserve()
	ssPort := ss.Addr().(*net.TCPAddr).Port
	vmessPort := vmess.Addr().(*net.TCPAddr).Port
	tuicPort := tuic.Addr().(*net.TCPAddr).Port
	profile := fmt.Sprintf(`proxies: [{name: local, type: direct}]
ss-config: 'ss://aes-128-gcm:%s@:%d'
vmess-config: 'vmess://fixture:%s@127.0.0.1:%d'
tuic-server:
  enable: true
  listen: %q
  users: {%q: %q}
  certificate: %q
  private-key: %q
rules: ['IN-NAME,DEFAULT-SHADOWSOCKS,local', 'IN-NAME,DEFAULT-VMESS,local', 'IN-NAME,DEFAULT-TUIC,local', 'MATCH,REJECT']
`, password, ssPort, id, vmessPort, tuic.Addr().String(), id, password, certPEM, keyPEM)
	for _, ln := range []net.Listener{ss, vmess, tuic} {
		_ = ln.Close()
	}
	for _, pc := range udpReservations {
		_ = pc.Close()
	}

	checkBind := func(t *testing.T, addr, network string) {
		t.Helper()
		var socket io.Closer
		var err error
		if network == "tcp" {
			socket, err = net.Listen("tcp4", addr)
		} else {
			socket, err = net.ListenPacket("udp4", addr)
		}
		if err != nil {
			t.Fatalf("%s socket not released: %v", network, err)
		}
		_ = socket.Close()
	}
	for _, phase := range []string{"start", "restart", "partial Shadowsocks bind failure"} {
		t.Run(phase, func(t *testing.T) {
			ctx, cancel := context.WithTimeout(context.Background(), 4*time.Second)
			defer cancel()
			embedctx.Set(ctx)
			var override string
			if phase == "partial Shadowsocks bind failure" {
				override = fmt.Sprintf(`{"ss-config": %q}`, "ss://aes-128-gcm:"+password+"@"+occupied.Addr().String())
			}
			cfg := parseRuntimeConfig(t, []byte(profile), override)
			s := &vpnSession{ctx: ctx, cancel: cancel, started: true, cfg: cfg}
			defer s.stop()
			if err := s.applyConfig(cfg, nil); err != nil {
				t.Fatal(err)
			}
			// The executor must leave these ports available until VPN-owned sockets are reserved.
			checkBind(t, ss.Addr().String(), "tcp")
			checkBind(t, vmess.Addr().String(), "tcp")
			checkBind(t, tuic.Addr().String(), "udp")
			s.startProfileInbounds(cfg, false)
			for _, tc := range []struct {
				kind string
				port int
				udp  bool
				opts map[string]any
			}{
				{"ss", ssPort, true, map[string]any{"cipher": "aes-128-gcm", "password": password, "udp": true}},
				{"vmess", vmessPort, false, map[string]any{"uuid": id, "alterId": 1, "cipher": "auto"}},
				{"tuic", tuicPort, true, map[string]any{"uuid": id, "password": password, "skip-cert-verify": true}},
			} {
				if tc.kind == "ss" && override != "" {
					checkBind(t, occupied.Addr().String(), "udp")
					continue
				}
				t.Run(tc.kind, func(t *testing.T) {
					opts := tc.opts
					opts["name"], opts["type"], opts["server"], opts["port"] = tc.kind, tc.kind, "127.0.0.1", tc.port
					proxy, err := adapter.ParseProxy(opts)
					if err != nil {
						t.Fatal(err)
					}
					defer proxy.Close()
					conn, err := proxy.DialContext(ctx, &C.Metadata{DstIP: target.Addr(), DstPort: target.Port()})
					if err != nil {
						t.Fatal(err)
					}
					defer conn.Close()
					deadline, _ := ctx.Deadline()
					_ = conn.SetDeadline(deadline)
					if _, err := fmt.Fprintf(conn, "GET / HTTP/1.1\r\nHost: %s\r\nConnection: close\r\n\r\n", target); err != nil {
						t.Fatal(err)
					}
					resp, err := http.ReadResponse(bufio.NewReader(conn), nil)
					if err != nil {
						t.Fatal(err)
					}
					defer resp.Body.Close()
					body, err := io.ReadAll(resp.Body)
					if err != nil || string(body) != "through shortcut" {
						t.Fatalf("TCP response = %q, %v", body, err)
					}
					if tc.udp {
						checkShortcutUDP(t, ctx, proxy, udpTarget)
					}
				})
			}
			s.stop()
			checkBind(t, ss.Addr().String(), "tcp")
			checkBind(t, ss.Addr().String(), "udp")
			checkBind(t, vmess.Addr().String(), "tcp")
			checkBind(t, tuic.Addr().String(), "udp")
		})
	}
}

func checkShortcutUDP(t *testing.T, ctx context.Context, proxy C.Proxy, target netip.AddrPort) {
	t.Helper()
	pc, err := proxy.ListenPacketContext(ctx, &C.Metadata{NetWork: C.UDP, DstIP: target.Addr(), DstPort: target.Port()})
	if err != nil {
		t.Fatal(err)
	}
	defer pc.Close()
	deadline, _ := ctx.Deadline()
	_ = pc.SetDeadline(deadline)
	const request = "through shortcut over UDP"
	if _, err := pc.WriteTo([]byte(request), net.UDPAddrFromAddrPort(target)); err != nil {
		t.Fatal(err)
	}
	var buffer [128]byte
	n, _, err := pc.ReadFrom(buffer[:])
	if err != nil || string(buffer[:n]) != request {
		t.Fatalf("UDP response = %q, %v", buffer[:n], err)
	}
}
