package main

/*
#include <stdint.h>
*/
import "C"

import (
	"context"
	"encoding/json"
	"net/netip"
	"slices"
	"strconv"
	"strings"
	"sync"
	"time"

	"github.com/metacubex/tailscale/client/local"
	"github.com/metacubex/tailscale/ipn"
	"github.com/metacubex/tailscale/ipn/ipnstate"
	"github.com/metacubex/tailscale/tailcfg"
)

type tailscaleDevice struct {
	ID      string     `json:"id"`
	Name    string     `json:"name"`
	Address netip.Addr `json:"address"`
	DNSName string     `json:"dnsName"`
	OS      string     `json:"os"`
	Online  *bool      `json:"online"`
}

type tailscaleSnapshot struct {
	SelfAddress string            `json:"selfAddress"`
	Devices     []tailscaleDevice `json:"devices"`
}

type tailscaleDevices struct {
	mu          sync.Mutex
	client      *local.Client // 非 nil 表示已连接，可以拨测
	generation  uint64
	self        tailcfg.NodeID
	selfAddress netip.Addr
	peers       map[tailcfg.NodeID]tailscaleDevice // nil 表示尚未收到完整列表
}

func (t *tailscaleSession) observe(ctx context.Context) {
	t.work.Go(func() {
		reportTailscale(tailscaleConnecting, "")
		lc, err := t.node.ManagedLocalClient(ctx)
		if err == nil {
			err = t.devices.watchDevices(ctx, lc)
		}
		if err != nil && ctx.Err() == nil {
			reportTailscale(tailscaleError, "")
		}
	})
}

func (d *tailscaleDevices) watchDevices(ctx context.Context, lc *local.Client) error {
	const (
		initialBackoff = 100 * time.Millisecond
		maxBackoff     = 2 * time.Second
		mask           = ipn.NotifyInitialState | ipn.NotifyInitialNetMap | ipn.NotifyPeerChanges | ipn.NotifyNoPrivateKeys
	)
	defer d.update(nil, true, ipn.Notify{})
	recovering := false
	for backoff := initialBackoff; ctx.Err() == nil; backoff = min(2*backoff, maxBackoff) {
		watcher, err := lc.WatchIPNBus(ctx, mask)
		if err != nil && !recovering {
			return err
		}
		if err == nil {
			started := time.Now()
			d.readDevices(lc, watcher)
			_ = watcher.Close()
			if ctx.Err() != nil {
				break
			}
			// 丢失的增量无法补齐；下一次订阅必须从完整快照开始。
			d.update(nil, true, ipn.Notify{})
			reportTailscale(tailscaleConnecting, "")
			recovering = true
			if time.Since(started) >= maxBackoff {
				backoff = initialBackoff
			}
		}
		timer := time.NewTimer(backoff)
		select {
		case <-ctx.Done():
			timer.Stop()
			return ctx.Err()
		case <-timer.C:
		}
	}
	return ctx.Err()
}

func (d *tailscaleDevices) readDevices(lc *local.Client, watcher *local.IPNBusWatcher) {
	var state ipn.State
	var loginURL string
	phase := tailscaleConnecting
	for {
		n, err := watcher.Next()
		if err != nil {
			return
		}
		if n.BrowseToURL != nil {
			loginURL = *n.BrowseToURL
		}
		if n.State != nil {
			state = *n.State
		}
		var phaseChanged bool
		switch {
		case n.ErrMessage != nil && *n.ErrMessage != "":
			phase, phaseChanged = tailscaleError, true
		case n.State != nil || n.BrowseToURL != nil || n.ErrMessage != nil:
			phaseChanged = true
			switch {
			case state == ipn.Running:
				phase, loginURL = tailscaleConnected, ""
			case state == ipn.NeedsLogin && loginURL != "":
				phase = tailscaleNeedsLogin
			default:
				phase = tailscaleConnecting
			}
		}
		var connectedClient *local.Client
		if phase == tailscaleConnected {
			connectedClient = lc
		}
		reset := n.State != nil && (state == ipn.NeedsLogin || state == ipn.Stopped || state == ipn.InUseOtherUser)
		snapshot := d.update(connectedClient, reset, n)
		if phaseChanged {
			detail := ""
			if phase == tailscaleNeedsLogin {
				detail = loginURL
			}
			reportTailscale(phase, detail)
		}
		if snapshot != nil {
			payload, _ := json.Marshal(snapshot)
			reportTailscale(tailscaleDeviceSnapshot, string(payload))
		}
	}
}

func (d *tailscaleDevices) update(client *local.Client, reset bool, n ipn.Notify) *tailscaleSnapshot {
	d.mu.Lock()
	defer d.mu.Unlock()
	reconnected := d.client == nil && client != nil
	if d.client != client || reset {
		d.generation++
	}
	d.client = client
	if reset {
		d.peers, d.self, d.selfAddress = nil, 0, netip.Addr{}
	}
	var changed bool
	switch {
	case n.NetMap != nil && n.NetMap.SelfNode.Valid():
		d.self = n.NetMap.SelfNode.ID()
		d.selfAddress = tailscaleDeviceAddress(n.NetMap.SelfNode)
		d.peers = make(map[tailcfg.NodeID]tailscaleDevice, len(n.NetMap.Peers))
		for _, node := range n.NetMap.Peers {
			d.put(node)
		}
		changed = true
	case n.SelfChange != nil:
		// 当前 IPN 生产者在安装完整 netmap 时同时发送 SelfChange 和全量 PeersChanged。
		d.self = n.SelfChange.ID
		d.selfAddress = tailscaleDeviceAddress(n.SelfChange.View())
		d.peers = make(map[tailcfg.NodeID]tailscaleDevice, len(n.PeersChanged))
		for _, node := range n.PeersChanged {
			d.put(node.View())
		}
		changed = true
	case d.peers != nil:
		for _, id := range n.PeersRemoved {
			if _, ok := d.peers[id]; ok {
				delete(d.peers, id)
				changed = true
			}
		}
		for _, node := range n.PeersChanged {
			changed = d.put(node.View()) || changed
		}
	}
	if client == nil || d.peers == nil || !(changed || reconnected) {
		return nil
	}
	devices := make([]tailscaleDevice, 0, len(d.peers))
	for _, device := range d.peers {
		devices = append(devices, device)
	}
	slices.SortFunc(devices, func(a, b tailscaleDevice) int {
		if rank := deviceOnlineRank(a.Online) - deviceOnlineRank(b.Online); rank != 0 {
			return rank
		}
		if name := strings.Compare(a.Name, b.Name); name != 0 {
			return name
		}
		return strings.Compare(a.ID, b.ID)
	})
	selfAddress := ""
	if d.selfAddress.IsValid() {
		selfAddress = d.selfAddress.String()
	}
	return &tailscaleSnapshot{SelfAddress: selfAddress, Devices: devices}
}

func deviceOnlineRank(online *bool) int {
	if online == nil {
		return 1
	}
	if *online {
		return 0
	}
	return 2
}

var deviceOnline, deviceOffline = true, false

func (d *tailscaleDevices) put(node tailcfg.NodeView) bool {
	if !node.Valid() || node.ID().IsZero() || node.ID() == d.self {
		return false
	}
	dnsName := strings.TrimSuffix(node.Name(), ".")
	address := tailscaleDeviceAddress(node)
	device := tailscaleDevice{ID: tailscaleDeviceID(node), Name: node.ComputedName(), Address: address, DNSName: dnsName}
	if info := node.Hostinfo(); info.Valid() {
		device.OS = info.OS()
		if device.Name == "" {
			device.Name = info.Hostname()
		}
	}
	if device.Name == "" {
		device.Name, _, _ = strings.Cut(dnsName, ".")
	}
	if device.Name == "" && address.IsValid() {
		device.Name = address.String()
	}
	if online, known := node.Online().GetOk(); known {
		device.Online = &deviceOffline
		if online {
			device.Online = &deviceOnline
		}
	}
	id := node.ID()
	if device == d.peers[id] {
		return false
	}
	d.peers[id] = device
	return true
}

func tailscaleDeviceID(node tailcfg.NodeView) string {
	if stable := node.StableID(); stable != "" {
		return string(stable)
	}
	return strconv.FormatInt(int64(node.ID()), 10)
}

func tailscaleDeviceAddress(node tailcfg.NodeView) netip.Addr {
	var addr netip.Addr
	for _, prefix := range node.Addresses().All() {
		ip := prefix.Addr()
		if !prefix.IsSingleIP() || !ip.IsGlobalUnicast() {
			continue
		}
		if ip.Is4() {
			return ip
		}
		if !addr.IsValid() {
			addr = ip
		}
	}
	return addr
}

const tailscaleProbeStale = -2

func (d *tailscaleDevices) probe(ctx context.Context, id string, addr netip.Addr) (delay int64) {
	if !addr.IsValid() {
		return tailscaleProbeStale
	}
	d.mu.Lock()
	lc, generation := d.client, d.generation
	var nodeID tailcfg.NodeID
	for key, device := range d.peers {
		if device.ID == id && device.Address == addr {
			nodeID = key
			break
		}
	}
	d.mu.Unlock()
	if lc == nil || nodeID.IsZero() {
		return tailscaleProbeStale
	}
	defer func() {
		d.mu.Lock()
		defer d.mu.Unlock()
		peer := d.peers[nodeID]
		if d.generation != generation || peer.ID != id || peer.Address != addr {
			delay = tailscaleProbeStale
		}
	}()
	return probeTailscalePeer(ctx, lc, nodeID, id, addr)
}

type tailscaleProbeClient interface {
	PeerByID(context.Context, tailcfg.NodeID) (*tailcfg.Node, error)
	Ping(context.Context, netip.Addr, tailcfg.PingType) (*ipnstate.PingResult, error)
}

func probeTailscalePeer(ctx context.Context, lc tailscaleProbeClient, nodeID tailcfg.NodeID, id string, addr netip.Addr) int64 {
	// 列表的增量可能尚未到达，先确认拨测目标仍是同一节点和地址。
	peer, err := lc.PeerByID(ctx, nodeID)
	if err != nil {
		return -1
	}
	if peer == nil {
		return tailscaleProbeStale
	}
	view := peer.View()
	if tailscaleDeviceID(view) != id || tailscaleDeviceAddress(view) != addr {
		return tailscaleProbeStale
	}
	if peer.Expired {
		return -1
	}
	result, err := lc.Ping(ctx, addr, tailcfg.PingTSMP)
	if err != nil || result == nil || result.Err != "" || result.NodeIP != addr.String() || result.LatencySeconds < 0 || ctx.Err() != nil {
		return -1
	}
	return int64(result.LatencySeconds * 1000)
}

type tailscaleProbe struct {
	token   int64
	ctx     context.Context
	cancel  context.CancelFunc
	running bool
}

//export mishkaPrepareTailscaleProbe
func mishkaPrepareTailscaleProbe(token C.int64_t) C.int {
	sessions.Lock()
	defer sessions.Unlock()
	s := sessions.current
	if s == nil || !s.ready || s.ctx.Err() != nil || s.tailscale == nil || s.tailscaleProbe != nil {
		return 0
	}
	ctx, cancel := context.WithTimeout(s.ctx, 5*time.Second)
	s.tailscaleProbe = &tailscaleProbe{token: int64(token), ctx: ctx, cancel: cancel}
	return 1
}

//export mishkaRunTailscaleProbe
func mishkaRunTailscaleProbe(token C.int64_t, deviceID *C.char, idSize C.int, address *C.char, addressSize C.int) C.int64_t {
	sessions.Lock()
	s := sessions.current
	if s == nil || s.ctx.Err() != nil || s.tailscaleProbe == nil || s.tailscaleProbe.token != int64(token) || s.tailscaleProbe.running {
		sessions.Unlock()
		return tailscaleProbeStale
	}
	probe := s.tailscaleProbe
	probe.running = true
	s.tailscale.work.Add(1)
	sessions.Unlock()
	defer func() {
		probe.cancel()
		sessions.Lock()
		s.tailscaleProbe = nil
		sessions.Unlock()
		s.tailscale.work.Done()
	}()
	addr, err := netip.ParseAddr(C.GoStringN(address, addressSize))
	if err != nil {
		return tailscaleProbeStale
	}
	return C.int64_t(s.tailscale.devices.probe(probe.ctx, C.GoStringN(deviceID, idSize), addr))
}

//export mishkaCancelTailscaleProbe
func mishkaCancelTailscaleProbe(token C.int64_t) {
	sessions.Lock()
	defer sessions.Unlock()
	s := sessions.current
	if s == nil || s.tailscaleProbe == nil || s.tailscaleProbe.token != int64(token) {
		return
	}
	probe := s.tailscaleProbe
	probe.cancel()
	if !probe.running {
		s.tailscaleProbe = nil
	}
}
