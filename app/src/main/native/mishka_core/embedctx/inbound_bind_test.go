package embedctx

import (
	"context"
	"errors"
	"io"
	"net"
	"testing"
	"time"
)

func TestProfileBindLANPolicy(t *testing.T) {
	for _, tt := range []struct {
		name, address, want string
		allow               bool
	}{
		{"omitted address with LAN enabled", ":0", "127.0.0.1", true},
		{"wildcard with LAN disabled", "0.0.0.0:0", "127.0.0.1", false},
		{"host name with LAN disabled", "not-resolved.invalid:0", "127.0.0.1", false},
		{"explicit wildcard with LAN enabled", "0.0.0.0:0", "0.0.0.0", true},
	} {
		t.Run(tt.name, func(t *testing.T) {
			bind := NewInboundBind(&net.ListenConfig{})
			bind.Start(context.Background(), tt.allow)
			defer bind.Close()
			ln, err := bind.Listen(context.Background(), "tcp4", tt.address)
			if err != nil {
				t.Fatal(err)
			}
			pc, err := bind.ListenPacket(context.Background(), "udp4", tt.address)
			if err != nil {
				t.Fatal(err)
			}
			for _, address := range []net.Addr{ln.Addr(), pc.LocalAddr()} {
				host, _, _ := net.SplitHostPort(address.String())
				if host != tt.want {
					t.Errorf("%s listener bound %q, want %q", address.Network(), host, tt.want)
				}
			}
		})
	}
}

func TestProfileBindClosesAcceptedConnectionBeforeHandshake(t *testing.T) {
	bind := NewInboundBind(&net.ListenConfig{})
	bind.Start(context.Background(), false)
	defer bind.Close()
	ln, err := bind.Listen(context.Background(), "tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	peer, err := net.DialTimeout("tcp", ln.Addr().String(), time.Second)
	if err != nil {
		t.Fatal(err)
	}
	defer peer.Close()
	accepted, err := ln.Accept()
	if err != nil {
		t.Fatal(err)
	}
	defer accepted.Close()
	if err := bind.Close(); err != nil {
		t.Fatal(err)
	}
	_ = peer.SetReadDeadline(time.Now().Add(time.Second))
	if _, err := peer.Read(make([]byte, 1)); !errors.Is(err, io.EOF) {
		t.Fatalf("pre-handshake socket remained open: %v", err)
	}
	if _, err := accepted.Read(make([]byte, 1)); !errors.Is(err, net.ErrClosed) {
		t.Fatalf("accepted socket remained open: %v", err)
	}
}
