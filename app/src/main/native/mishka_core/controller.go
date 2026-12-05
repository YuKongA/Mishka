package main

import (
	"context"
	"fmt"
	"net"
	stdhttp "net/http"
	"sync"
	"time"

	"github.com/metacubex/http"
	"github.com/metacubex/mihomo/hub/route"
)

// http.Server.Close intentionally excludes hijacked WebSockets. Track sockets
// from Accept onward, including half-read proxy handshakes and WS upgrades.
type ownedListener struct {
	net.Listener
	mu     sync.Mutex
	closed bool
	conns  map[*ownedConn]struct{}
}
type ownedConn struct {
	net.Conn
	owner *ownedListener
}

func ownListener(l net.Listener) *ownedListener {
	return &ownedListener{Listener: l, conns: make(map[*ownedConn]struct{})}
}
func (l *ownedListener) Accept() (net.Conn, error) {
	c, err := l.Listener.Accept()
	if err != nil {
		return nil, err
	}
	l.mu.Lock()
	defer l.mu.Unlock()
	if l.closed {
		_ = c.Close()
		return nil, net.ErrClosed
	}
	v := &ownedConn{Conn: c, owner: l}
	l.conns[v] = struct{}{}
	return v, nil
}
func (c *ownedConn) Close() error {
	c.owner.mu.Lock()
	delete(c.owner.conns, c)
	c.owner.mu.Unlock()
	return c.Conn.Close()
}
func (l *ownedListener) Close() error {
	l.mu.Lock()
	defer l.mu.Unlock()
	if l.closed {
		return nil
	}
	l.closed = true
	err := l.Listener.Close()
	for c := range l.conns {
		_ = c.Conn.Close()
		delete(l.conns, c)
	}
	return err
}

type vpnController struct {
	server   *http.Server
	listener *ownedListener
	done     chan struct{}
	mu       sync.Mutex
	closed   bool
	requests sync.WaitGroup
}

func serveController(ctx context.Context, l net.Listener, secret string, cors route.Cors) *vpnController {
	c := &vpnController{listener: ownListener(l), done: make(chan struct{})}
	h := route.EmbeddedHandler(secret, cors)
	c.server = &http.Server{BaseContext: func(net.Listener) context.Context { return ctx }, ReadHeaderTimeout: 10 * time.Second,
		Handler: http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			c.mu.Lock()
			if c.closed {
				c.mu.Unlock()
				return
			}
			c.requests.Add(1)
			c.mu.Unlock()
			defer c.requests.Done()
			h.ServeHTTP(w, r)
		})}
	go func() { defer close(c.done); _ = c.server.Serve(c.listener) }()
	return c
}
func (c *vpnController) authenticate(ctx context.Context, secret string) error {
	ctx, cancel := context.WithTimeout(ctx, 3*time.Second)
	defer cancel()
	req, err := stdhttp.NewRequestWithContext(ctx, "GET", "http://"+c.listener.Addr().String()+"/version", nil)
	if err != nil {
		return err
	}
	req.Header.Set("Authorization", "Bearer "+secret)
	client := stdhttp.Client{Transport: &stdhttp.Transport{DisableKeepAlives: true}}
	resp, err := client.Do(req)
	if err != nil {
		return err
	}
	defer resp.Body.Close()
	if resp.StatusCode != 200 {
		return fmt.Errorf("HTTP %d", resp.StatusCode)
	}
	return nil
}
func (c *vpnController) close() {
	c.mu.Lock()
	c.closed = true
	c.mu.Unlock()
	_ = c.listener.Close()
	_ = c.server.Close()
	<-c.done
	c.requests.Wait()
}
