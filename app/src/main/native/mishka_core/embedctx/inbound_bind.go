package embedctx

import (
	"context"
	"io"
	"net"
	"net/netip"
	"sync"
)

type socketBinder interface {
	Listen(context.Context, string, string) (net.Listener, error)
	ListenPacket(context.Context, string, string) (net.PacketConn, error)
}

// InboundBind owns every socket acquired by one profile inlet, even if its
// protocol constructor fails before returning a handle.
type InboundBind struct {
	underlying socketBinder
	mu         sync.Mutex
	ctx        context.Context
	cancel     context.CancelFunc
	allowLAN   bool
	sockets    []io.Closer
	clients    map[*inboundClient]struct{}
}

func NewInboundBind(underlying socketBinder) *InboundBind {
	return &InboundBind{underlying: underlying}
}

// Start arms the bind scope before the core invokes the protocol constructor.
// Until armed, the core can use the underlying configuration unmodified.
func (b *InboundBind) Start(session context.Context, allowLAN bool) context.Context {
	b.ctx, b.cancel = context.WithCancel(session)
	b.allowLAN = allowLAN
	return b.ctx
}

func (b *InboundBind) Listen(ctx context.Context, network, addr string) (net.Listener, error) {
	if b.ctx == nil {
		return b.underlying.Listen(ctx, network, addr)
	}
	ln, err := b.underlying.Listen(b.ctx, network, profileBindAddress(network, addr, b.allowLAN))
	if err != nil {
		return nil, err
	}
	if !b.addSocket(ln) {
		return nil, net.ErrClosed
	}
	return &inboundListener{Listener: ln, owner: b}, nil
}

func (b *InboundBind) ListenPacket(ctx context.Context, network, addr string) (net.PacketConn, error) {
	if b.ctx == nil {
		return b.underlying.ListenPacket(ctx, network, addr)
	}
	pc, err := b.underlying.ListenPacket(b.ctx, network, profileBindAddress(network, addr, b.allowLAN))
	if err != nil {
		return nil, err
	}
	if !b.addSocket(pc) {
		return nil, net.ErrClosed
	}
	// Preserve the concrete UDP socket for QUIC and packet buffer tuning.
	return pc, nil
}

func (b *InboundBind) addSocket(socket io.Closer) bool {
	b.mu.Lock()
	if b.ctx.Err() == nil {
		b.sockets = append(b.sockets, socket)
		b.mu.Unlock()
		return true
	}
	b.mu.Unlock()
	_ = socket.Close()
	return false
}

func (b *InboundBind) Close() error {
	b.cancel()
	b.mu.Lock()
	clients, sockets := b.clients, b.sockets
	b.clients, b.sockets = nil, nil
	b.mu.Unlock()
	for c := range clients {
		_ = c.Conn.Close()
	}
	for _, s := range sockets {
		_ = s.Close()
	}
	return nil
}

type inboundListener struct {
	net.Listener
	owner *InboundBind
}

func (l *inboundListener) Accept() (net.Conn, error) {
	c, err := l.Listener.Accept()
	if err != nil {
		return nil, err
	}
	b := l.owner
	b.mu.Lock()
	if b.ctx.Err() != nil {
		b.mu.Unlock()
		_ = c.Close()
		return nil, net.ErrClosed
	}
	client := &inboundClient{Conn: c, owner: b}
	if b.clients == nil {
		b.clients = make(map[*inboundClient]struct{})
	}
	b.clients[client] = struct{}{}
	b.mu.Unlock()
	return client, nil
}

type inboundClient struct {
	net.Conn
	owner *InboundBind
}

func (c *inboundClient) Close() error {
	err := c.Conn.Close()
	c.owner.mu.Lock()
	delete(c.owner.clients, c)
	c.owner.mu.Unlock()
	return err
}

func (c *inboundClient) CloseWrite() error {
	if conn, ok := c.Conn.(interface{ CloseWrite() error }); ok {
		return conn.CloseWrite()
	}
	return c.Close()
}

func profileBindAddress(network, addr string, allowLAN bool) string {
	host, port, err := net.SplitHostPort(addr)
	if err != nil || host == "localhost" {
		return addr
	}
	ip, err := netip.ParseAddr(host)
	if host != "" && (allowLAN || (err == nil && ip.Unmap().IsLoopback())) {
		return addr
	}
	if ip.Is6() && !ip.Is4In6() || network == "tcp6" || network == "udp6" {
		return net.JoinHostPort("::1", port)
	}
	return net.JoinHostPort("127.0.0.1", port)
}
