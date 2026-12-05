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

func TestRuntimeTunStack(t *testing.T) {
	tests := []struct {
		name         string
		subscription string
		override     string
		want         Const.TUNStack
	}{
		{"no stack set", "rules: []\n", `{ "tun": { "enable": true } }`, Const.TunMips},
		{"VPN default", "rules: []\n", `{ "tun": { "enable": true, "file-descriptor": 42, "mtu": 9000, "auto-route": false } }`, Const.TunMips},
		{"subscription stack", "tun:\n  stack: system\n", `{ "tun": { "enable": true } }`, Const.TunSystem},
		{"user stack", "rules: []\n", `{ "tun": { "enable": true, "stack": "gvisor" } }`, Const.TunGvisor},
		{"both stacks", "tun:\n  stack: system\n", `{ "tun": { "enable": true, "stack": "gvisor" } }`, Const.TunGvisor},
	}
	for _, tt := range tests {
		t.Run(tt.name, func(t *testing.T) {
			got := parseRuntimeConfig(t, []byte(tt.subscription), tt.override).General.Tun.Stack
			if got != tt.want {
				t.Fatalf("TUN stack = %v, want %v", got, tt.want)
			}
		})
	}
}

func TestRuntimeTunStackWithEncryptedSubscription(t *testing.T) {
	secretKey, publicKey, err := age.GenX25519KeyPair()
	if err != nil {
		t.Fatal(err)
	}
	data, err := age.EncryptBytes([]byte("tun:\n  stack: mixed\n"), publicKey)
	if err != nil {
		t.Fatal(err)
	}
	age.SetGlobalSecretKeys(secretKey)
	t.Cleanup(func() { age.SetGlobalSecretKeys() })
	got := parseRuntimeConfig(t, data, `{ "tun": { "enable": true } }`).General.Tun.Stack
	if got != Const.TunMixed {
		t.Fatal("encrypted subscription's explicit stack was ignored")
	}
}

func TestSubscriptionCannotAcquirePrivilegedInbounds(t *testing.T) {
	raw, err := compileRaw([]byte("tun: {enable: true, file-descriptor: 99, auto-route: true, congestion-controller: bbr}\niptables: {enable: true}\ntproxy-port: 4321\nntp: {write-to-system: true}\n"), nil, t.TempDir())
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
	if _, err := compileRaw([]byte("rule-providers:\n  bad:\n    path: escape/new-file"), nil, dir); err == nil {
		t.Fatal("accepted symlink")
	}
}
