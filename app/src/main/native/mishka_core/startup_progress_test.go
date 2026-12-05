package main

import (
	"context"
	"fmt"
	"net/http"
	"net/http/httptest"
	"testing"
	"time"

	"mishka_core/embedctx"
)

func TestStartupProgressReportsGeoAndProviders(t *testing.T) {
	useSharedGeodata(t)
	data := geoSiteFixture(t, "outside.example")
	origin := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) { _, _ = w.Write(data) }))
	defer origin.Close()
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	embedctx.Set(ctx)
	type phase struct {
		stage          int
		detail         string
		current, total int
	}
	var events []phase
	end := embedctx.StartReporting(func(stage int, detail string, current, total int) {
		events = append(events, phase{stage, detail, current, total})
	})
	defer end()
	cfg := parseRuntimeConfig(t, []byte(fmt.Sprintf(`log-level: silent
geox-url: {geosite: %q}
proxy-providers:
  local-nodes: {type: inline, payload: [{name: local, type: direct}]}
rule-providers:
  local-rules: {type: inline, behavior: domain, payload: [+.example.org]}
rules: ['GEOSITE,geolocation-!cn,REJECT', 'RULE-SET,local-rules,REJECT', 'MATCH,DIRECT']
`, origin.URL)), "")
	s := &vpnSession{ctx: ctx, cancel: cancel, started: true, cfg: cfg}
	defer s.stop()
	if err := s.applyConfig(cfg, nil); err != nil {
		t.Fatal(err)
	}
	end()
	embedctx.ReportStartup(embedctx.LoadingGeo, "late event", 0, 0)
	want := []phase{
		{embedctx.DownloadingGeo, "GeoSite", 0, 0},
		{embedctx.LoadingGeo, "GeoSite: geolocation-!cn", 1, 0},
		{embedctx.ApplyingRules, "", 0, 0},
		{embedctx.StartingDNS, "", 0, 0},
		{embedctx.StartingListeners, "", 0, 0},
		{embedctx.LoadingProxyProviders, "local-nodes", 0, 1},
		{embedctx.LoadingProxyProviders, "", 1, 1},
		{embedctx.LoadingRuleProviders, "local-rules", 0, 1},
		{embedctx.LoadingRuleProviders, "", 1, 1},
	}
	for _, event := range events {
		if event.detail == "late event" {
			t.Fatal("startup progress escaped its reporting window")
		}
		if len(want) == 0 {
			continue
		}
		if event == want[0] {
			want = want[1:]
		}
	}
	if len(want) != 0 {
		t.Fatalf("missing startup stages %v in %v", want, events)
	}
}

func TestStartupProgressTracksPendingProviders(t *testing.T) {
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	entered := make(chan string, 2)
	fast, slow := make(chan struct{}), make(chan struct{})
	origin := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		entered <- r.URL.Path
		release := slow
		if r.URL.Path == "/fast" {
			release = fast
		}
		select {
		case <-release:
			_, _ = fmt.Fprintln(w, "+.example.org")
		case <-r.Context().Done():
		}
	}))
	defer origin.Close()
	data := fmt.Sprintf(`proxies: [{name: local, type: direct}]
rule-providers:
  fast: {type: http, url: %q, behavior: domain, format: text}
  slow: {type: http, url: %q, behavior: domain, format: text}
rules: ['RULE-SET,fast,REJECT', 'RULE-SET,slow,REJECT', 'MATCH,DIRECT']
`, origin.URL+"/fast", origin.URL+"/slow")
	embedctx.Set(ctx)
	cfg := parseRuntimeConfig(t, []byte(data), "")
	type progress struct {
		name string
		done int
	}
	events := make(chan progress, 8)
	end := embedctx.StartReporting(func(stage int, name string, done, _ int) {
		if stage == embedctx.LoadingRuleProviders {
			events <- progress{name, done}
		}
	})
	defer end()
	s := &vpnSession{ctx: ctx, cancel: cancel, started: true, cfg: cfg}
	defer s.stop()
	applied := make(chan error, 1)
	go func() { applied <- s.applyConfig(cfg, nil); close(applied) }()
	defer func() { cancel(); <-applied }()
	for range 2 {
		select {
		case <-entered:
		case <-ctx.Done():
			t.Fatal("both downloads did not begin")
		}
	}
	for len(events) > 0 {
		if event := <-events; event.done != 0 {
			t.Fatalf("reported %d completed providers while both downloads were blocked", event.done)
		}
	}
	close(fast)
	select {
	case event := <-events:
		if event != (progress{"slow", 1}) {
			t.Fatalf("after fast completes, want only slow pending at 1/2, got %+v", event)
		}
	case <-ctx.Done():
		t.Fatal("no progress update after the first download completed")
	}
	close(slow)
	select {
	case err := <-applied:
		if err != nil {
			t.Fatal(err)
		}
	case <-ctx.Done():
		t.Fatal("configuration did not finish applying")
	}
	select {
	case event := <-events:
		if event != (progress{"", 2}) {
			t.Fatalf("after both downloads finish, want 2/2 without an active name, got %+v", event)
		}
	default:
		t.Fatal("no progress update after both downloads completed")
	}
}

func TestStartupProgressStopsOnCancellation(t *testing.T) {
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	embedctx.Set(ctx)
	var stages []int
	end := embedctx.StartReporting(func(stage int, _ string, _, _ int) { stages = append(stages, stage) })
	defer end()
	embedctx.ReportStartup(embedctx.ParsingConfig, "", 0, 0)
	cancel()
	embedctx.ReportStartup(embedctx.LoadingGeo, "GeoSite", 0, 0)
	if len(stages) != 1 || stages[0] != embedctx.ParsingConfig {
		t.Fatalf("unexpected stages after cancellation: %v", stages)
	}
}
