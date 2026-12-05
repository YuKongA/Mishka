package main

import (
	"os"
	"path/filepath"
	"testing"

	"github.com/metacubex/mihomo/component/age"
	"github.com/metacubex/mihomo/config"
	Const "github.com/metacubex/mihomo/constant"
)

func parseRuntimeConfig(t *testing.T, data []byte, override string) *config.Config {
	t.Helper()
	dir := t.TempDir()
	previous := Const.Path.HomeDir()
	Const.SetHomeDir(dir)
	t.Cleanup(func() { resetProfileCache(); Const.SetHomeDir(previous) })
	raw, err := compileRaw(data, []byte(override), dir)
	if err != nil {
		t.Fatal(err)
	}
	cfg, err := config.ParseRawConfig(raw)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { destroyProviders(cfg) })
	return cfg
}

func TestVPNRuntimeTunStack(t *testing.T) {
	for _, tt := range []struct {
		stack string
		want  Const.TUNStack
	}{
		{"mips", Const.TunMips},
		{"gViSoR", Const.TunGvisor},
		{"unknown", Const.TunSystem},
	} {
		t.Run(tt.stack, func(t *testing.T) {
			cfg := parseRuntimeConfig(t, []byte("proxies: [{name: local, type: direct}]\ntun: {stack: mixed, mtu: 512, dns-hijack: ['8.8.8.8:53']}"), "")
			options, err := (vpnTunRequest{
				Gateway: "172.19.0.1/30", Stack: tt.stack, MTU: 9000, DNSHijack: []string{"172.19.0.2:53"},
			}).options()
			if err != nil {
				t.Fatal(err)
			}
			options(cfg)
			tun := cfg.General.Tun
			if tun.Stack != tt.want || tun.MTU != 9000 || len(tun.DNSHijack) != 1 || tun.DNSHijack[0] != "172.19.0.2:53" || tun.Enable || tun.AutoRoute || tun.AutoDetectInterface {
				t.Fatalf("unexpected platform TUN settings: %+v", tun)
			}
		})
	}
}

func TestRuntimeTunStackWithEncryptedSubscription(t *testing.T) {
	secretKey, publicKey, err := age.GenX25519KeyPair()
	if err != nil {
		t.Fatal(err)
	}
	data, err := age.EncryptBytes([]byte("proxies: [{name: local, type: direct}]\ntun: {stack: mixed}\n"), publicKey)
	if err != nil {
		t.Fatal(err)
	}
	age.SetGlobalSecretKeys(secretKey)
	t.Cleanup(func() { age.SetGlobalSecretKeys() })
	cfg := parseRuntimeConfig(t, data, "")
	options, err := (vpnTunRequest{Gateway: "172.19.0.1/30", Stack: "mips"}).options()
	if err != nil {
		t.Fatal(err)
	}
	options(cfg)
	if cfg.General.Tun.Stack != Const.TunMips {
		t.Fatal("encrypted profile replaced the platform TUN stack")
	}
}

func TestSubscriptionCannotAcquirePrivilegedInbounds(t *testing.T) {
	raw, err := compileRaw([]byte("proxies: [{name: local, type: direct}]\ntun: {enable: true, file-descriptor: 99, auto-route: true, congestion-controller: bbr}\niptables: {enable: true}\ntproxy-port: 4321\nntp: {write-to-system: true}\n"), nil, t.TempDir())
	if err != nil {
		t.Fatal(err)
	}
	if raw.Tun.Enable || raw.Tun.FileDescriptor != 0 || raw.Tun.AutoRoute || raw.Tun.CongestionController != "" || raw.IPTables.Enable || raw.TProxyPort != 0 || raw.NTP.WriteToSystem {
		t.Fatal("unsafe configuration reached executor")
	}
}

func TestProviderPathsAreConfinedBeforePrefetch(t *testing.T) {
	dir := t.TempDir()
	for _, path := range []string{"../outside", "/etc/hosts", ".mishka/config", "GeoIP.dat", "config.yaml", "cache.db"} {
		_, err := compileRaw([]byte("proxy-providers:\n  bad:\n    type: file\n    path: "+path), nil, dir)
		if err == nil {
			t.Errorf("accepted provider path %q", path)
		}
	}
	if err := os.Symlink(t.TempDir(), filepath.Join(dir, "escape")); err != nil {
		t.Fatal(err)
	}
	if _, err := compileRaw([]byte("proxies: [{name: local, type: direct}]\nrule-providers:\n  bad:\n    path: escape/new-file"), nil, dir); err == nil {
		t.Fatal("accepted symlink")
	}
}
