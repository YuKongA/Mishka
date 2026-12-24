package main

import (
	"context"
	"encoding/json"
	"net/netip"
	"testing"

	"github.com/metacubex/tailscale/client/local"
	"github.com/metacubex/tailscale/ipn"
	"github.com/metacubex/tailscale/ipn/ipnstate"
	"github.com/metacubex/tailscale/tailcfg"
	"github.com/metacubex/tailscale/types/netmap"
)

func TestTailscaleDeviceSnapshot(t *testing.T) {
	var devices tailscaleDevices
	lc := new(local.Client)
	self := &tailcfg.Node{ID: 1, StableID: "self", Addresses: []netip.Prefix{netip.MustParsePrefix("100.64.0.1/32")}}
	onlineNow, offlineNow := true, false
	online := &tailcfg.Node{
		ID: 2, StableID: "online", Name: "online.tailnet.ts.net.",
		Hostinfo:  (&tailcfg.Hostinfo{Hostname: "设备🖥", OS: "android"}).View(),
		Addresses: []netip.Prefix{netip.MustParsePrefix("fd7a:115c:a1e0::2/128"), netip.MustParsePrefix("100.64.0.2/32")},
		Online:    &onlineNow,
	}
	unknown := &tailcfg.Node{ID: 9007199254740993, Name: "unknown.tailnet.ts.net.", Addresses: []netip.Prefix{netip.MustParsePrefix("fd7a:115c:a1e0::3/128")}}
	offline := &tailcfg.Node{ID: 4, StableID: "offline", ComputedName: "A", Online: &offlineNow}
	n := ipn.Notify{NetMap: &netmap.NetworkMap{
		SelfNode: self.View(),
		Peers:    []tailcfg.NodeView{offline.View(), self.View(), unknown.View(), online.View()},
	}}
	if got := devices.update(nil, false, n); got != nil {
		t.Fatalf("disconnected list: %v", got)
	}
	payload, err := json.Marshal(devices.update(lc, false, ipn.Notify{}))
	if err != nil {
		t.Fatal(err)
	}
	const want = `{"selfAddress":"100.64.0.1","devices":[{"id":"online","name":"设备🖥","address":"100.64.0.2","dnsName":"online.tailnet.ts.net","os":"android","online":true},{"id":"9007199254740993","name":"unknown","address":"fd7a:115c:a1e0::3","dnsName":"unknown.tailnet.ts.net","os":"","online":null},{"id":"offline","name":"A","address":"","dnsName":"","os":"","online":false}]}`
	if string(payload) != want {
		t.Fatalf("snapshot = %s, want %s", payload, want)
	}

	online.Online = &offlineNow
	got := devices.update(lc, false, ipn.Notify{PeersChanged: []*tailcfg.Node{online}, PeersRemoved: []tailcfg.NodeID{unknown.ID}})
	if got == nil || len(got.Devices) != 2 || got.Devices[0].ID != "offline" || got.Devices[1].ID != "online" || got.Devices[1].Online == nil || *got.Devices[1].Online {
		t.Fatalf("snapshot after peer delta = %+v", got)
	}
	if got := devices.update(lc, false, ipn.Notify{SelfChange: self}); got == nil || len(got.Devices) != 0 {
		t.Fatalf("complete empty netmap must replace old peers: %#v", got)
	}
	devices.update(nil, true, ipn.Notify{})
	if got := devices.update(lc, false, ipn.Notify{}); got != nil {
		t.Fatalf("reconnecting without a fresh netmap must leave the list unavailable: %+v", got)
	}
}

type probePeerFixture struct {
	peer   *tailcfg.Node
	pinged bool
}

func (f *probePeerFixture) PeerByID(context.Context, tailcfg.NodeID) (*tailcfg.Node, error) {
	return f.peer, nil
}

func (f *probePeerFixture) Ping(_ context.Context, addr netip.Addr, _ tailcfg.PingType) (*ipnstate.PingResult, error) {
	f.pinged = true
	return &ipnstate.PingResult{NodeIP: addr.String(), LatencySeconds: 0.125}, nil
}

func TestTailscaleExpiredPeerReportsUnreachableInsteadOfStale(t *testing.T) {
	addr := netip.MustParseAddr("100.64.0.2")
	active := tailcfg.Node{ID: 2, StableID: "device", Addresses: []netip.Prefix{netip.PrefixFrom(addr, 32)}}
	expired := active
	expired.Expired = true
	replaced := expired
	replaced.StableID = "another-device"
	moved := expired
	moved.Addresses = []netip.Prefix{netip.MustParsePrefix("100.64.0.3/32")}
	for _, tc := range []struct {
		name string
		peer *tailcfg.Node
		want int64
		ping bool
	}{
		{"reachable", &active, 125, true},
		{"expired", &expired, -1, false},
		{"replaced", &replaced, tailscaleProbeStale, false},
		{"moved", &moved, tailscaleProbeStale, false},
		{"removed", nil, tailscaleProbeStale, false},
	} {
		t.Run(tc.name, func(t *testing.T) {
			fixture := probePeerFixture{peer: tc.peer}
			got := probeTailscalePeer(t.Context(), &fixture, active.ID, string(active.StableID), addr)
			if got != tc.want || fixture.pinged != tc.ping {
				t.Fatalf("probe got %d (pinged %t), want %d (pinged %t)", got, fixture.pinged, tc.want, tc.ping)
			}
		})
	}
}
