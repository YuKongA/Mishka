package embedctx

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
