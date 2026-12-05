package embedctx

import (
	"context"
	"net"
	"sync"
	"sync/atomic"
)

type scope struct {
	ctx       context.Context
	mu        sync.Mutex
	closed    bool
	wg        sync.WaitGroup
	startupMu sync.Mutex
	startup   StartupReporter

	healthMu      sync.Mutex
	healthChanged map[string]chan struct{}
}

var current atomic.Pointer[scope]

func Set(ctx context.Context) { current.Store(&scope{ctx: ctx}) }
func Current() context.Context {
	if p := current.Load(); p != nil {
		return p.ctx
	}
	return context.Background()
}

type httpDialerKey struct{}
type HTTPDialFunc func(context.Context, string, string) (net.Conn, error)

func WithHTTPDialer(ctx context.Context, dial HTTPDialFunc) context.Context {
	return context.WithValue(ctx, httpDialerKey{}, dial)
}

func HTTPDialer(ctx context.Context) HTTPDialFunc {
	dial, _ := ctx.Value(httpDialerKey{}).(HTTPDialFunc)
	return dial
}

// Admission is synchronized with Drain; children must register before dispatch.
func Enter() (func(), bool) {
	p := current.Load()
	if p == nil {
		return func() {}, true
	}
	return p.enter()
}
func (p *scope) enter() (func(), bool) {
	p.mu.Lock()
	defer p.mu.Unlock()
	if p.closed || p.ctx.Err() != nil {
		return nil, false
	}
	p.wg.Add(1)
	return p.wg.Done, true
}
func Drain() {
	if p := current.Load(); p != nil {
		p.mu.Lock()
		p.closed = true
		p.mu.Unlock()
		p.wg.Wait()
	}
}
