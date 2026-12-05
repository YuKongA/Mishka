package main

import (
	"bufio"
	"context"
	"errors"
	"io"
	"net"
	"os"
	"sync"
	"time"

	N "github.com/metacubex/mihomo/common/net"
	"github.com/metacubex/mihomo/listener/inner"
	"github.com/metacubex/mihomo/tunnel"
	"golang.org/x/sys/unix"
)

const profileHandshakeTimeout = 5 * time.Second

// 抽象 Unix socket 随会话销毁，不占 TCP 端口。两端都验证 UID，避免旧会话地址被其他应用接管。
func checkProfilePeer(conn *net.UnixConn) error {
	raw, err := conn.SyscallConn()
	if err != nil {
		return err
	}
	var peer *unix.Ucred
	if err = raw.Control(func(fd uintptr) { peer, _ = unix.GetsockoptUcred(int(fd), unix.SOL_SOCKET, unix.SO_PEERCRED) }); err != nil {
		return err
	}
	if peer == nil || peer.Uid != uint32(os.Getuid()) {
		return errors.New("profile egress peer is not this application")
	}
	return nil
}

func (s *vpnSession) startProfileEgress(name string) error {
	l, err := net.ListenUnix("unix", &net.UnixAddr{Name: name, Net: "unix"})
	if err != nil {
		return err
	}
	done := make(chan struct{})
	s.profileEgressDone = done
	context.AfterFunc(s.ctx, func() { _ = l.Close() })
	go func() {
		defer close(done)
		var active sync.WaitGroup
		defer active.Wait()
		for {
			conn, err := l.AcceptUnix()
			if err != nil {
				return
			}
			active.Go(func() { relayProfileConnection(s.ctx, conn) })
		}
	}()
	return nil
}

func relayProfileConnection(ctx context.Context, conn *net.UnixConn) {
	defer conn.Close()
	defer N.SetupContextForConn(ctx, conn)(nil)
	if err := checkProfilePeer(conn); err != nil {
		return
	}
	_ = conn.SetDeadline(time.Now().Add(profileHandshakeTimeout))
	line, err := bufio.NewReaderSize(conn, 512).ReadSlice('\n')
	if err != nil {
		return
	}
	upstream, err := inner.HandleTcp(tunnel.Tunnel, string(line[:len(line)-1]), "")
	if err != nil {
		return
	}
	defer upstream.Close()
	if _, err := conn.Write([]byte{1}); err != nil {
		return
	}
	_ = conn.SetDeadline(time.Time{})
	_ = N.RelayContext(ctx, conn, upstream)
}

type profileEgressError struct{ err error }

func (e *profileEgressError) Error() string { return "profile egress: " + e.err.Error() }
func (e *profileEgressError) Unwrap() error { return e.err }

func dialProfileEgress(ctx context.Context, name, address string) (_ net.Conn, err error) {
	if name == "" {
		return nil, &profileEgressError{errors.New("unavailable")}
	}
	ctx, cancel := context.WithTimeout(ctx, profileHandshakeTimeout)
	defer cancel()
	defer func() {
		if err != nil {
			err = &profileEgressError{err}
		}
	}()
	var dialer net.Dialer
	conn, err := dialer.DialContext(ctx, "unix", name)
	if err != nil {
		return nil, err
	}
	defer func() {
		if err != nil {
			_ = conn.Close()
		}
	}()
	defer N.SetupContextForConn(ctx, conn)(&err)
	if err := checkProfilePeer(conn.(*net.UnixConn)); err != nil {
		return nil, err
	}
	if _, err := io.WriteString(conn, address+"\n"); err != nil {
		return nil, err
	}
	var ack [1]byte
	if _, err := io.ReadFull(conn, ack[:]); err != nil {
		return nil, err
	}
	if ack[0] != 1 {
		return nil, errors.New("invalid profile egress handshake")
	}
	return conn, nil
}
