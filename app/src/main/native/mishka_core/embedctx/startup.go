package embedctx

// Native stage IDs follow StartupStage in ProxyServiceState.kt.
const (
	ParsingConfig = iota + 3
	DownloadingGeo
	LoadingGeo
	ApplyingRules
	StartingDNS
	StartingListeners
	LoadingProxyProviders
	LoadingRuleProviders
)

type StartupReporter func(stage int, detail string, current, total int)

// StartReporting is called after Set, before startup enters mihomo. Closing
// the reporting window waits for an in-flight callback and leaves the session alive.
func StartReporting(report StartupReporter) func() {
	p := current.Load()
	p.startupMu.Lock()
	p.startup = report
	p.startupMu.Unlock()
	return func() {
		p.startupMu.Lock()
		p.startup = nil
		p.startupMu.Unlock()
	}
}

func ReportStartup(stage int, detail string, currentCount, total int) {
	p := current.Load()
	if p == nil {
		return
	}
	p.startupMu.Lock()
	defer p.startupMu.Unlock()
	if p.startup != nil && p.ctx.Err() == nil {
		p.startup(stage, detail, currentCount, total)
	}
}
