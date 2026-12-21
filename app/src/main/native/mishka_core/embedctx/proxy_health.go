package embedctx

import "sync/atomic"

// healthRevision 在任意节点测速落盘后递增，供 URLTest 使 10s fastSingle 缓存即时失效。
var healthRevision atomic.Uint64

func BumpProxyHealthRevision() {
	healthRevision.Add(1)
}

func ProxyHealthRevision() uint64 {
	return healthRevision.Load()
}

// ProxyHealthChanges wakes startup probes to recheck the actual group's candidates.
func ProxyHealthChanges(url string) <-chan struct{} {
	p := current.Load()
	p.healthMu.Lock()
	defer p.healthMu.Unlock()
	changed := p.healthChanged[url]
	if changed == nil {
		changed = make(chan struct{})
		if p.healthChanged == nil {
			p.healthChanged = make(map[string]chan struct{})
		}
		p.healthChanged[url] = changed
	}
	return changed
}

func NotifyProxyHealthChanged(url string) {
	p := current.Load()
	if p == nil {
		return
	}
	p.healthMu.Lock()
	defer p.healthMu.Unlock()
	if changed := p.healthChanged[url]; changed != nil {
		close(changed)
		delete(p.healthChanged, url)
	}
}
