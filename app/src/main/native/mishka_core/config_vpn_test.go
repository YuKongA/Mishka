package main

import (
	"strings"
	"testing"
)

func TestVPNConfigIdentifiesUnsupportedInbounds(t *testing.T) {
	for _, tt := range []struct {
		name     string
		profile  string
		override string
		entries  []string
	}{
		{"listeners and tunnels", `listeners:
  - {name: office, type: http, port: 9000}
  - {name: guest, type: socks, port: 9001}
tunnels:
  - tcp,127.0.0.1:8443,example.org:443
`, "", []string{`listeners[0] ("office")`, `listeners[1] ("guest")`, "tunnels[0] (127.0.0.1:8443 -> example.org:443)"}},
		{"unnamed listener", "listeners: [{type: http, port: 8080}]", "", []string{"listeners[0]"}},
		{"merged override", "rules: []", `{"tunnels":[{"address":"127.0.0.1:8080","target":"example.org:80"}]}`, []string{"tunnels[0] (127.0.0.1:8080 -> example.org:80)"}},
	} {
		t.Run(tt.name, func(t *testing.T) {
			_, err := compileRaw([]byte(tt.profile), []byte(tt.override), t.TempDir())
			if err == nil {
				t.Fatal("unsupported inbounds accepted")
			}
			for _, entry := range tt.entries {
				if !strings.Contains(err.Error(), entry) {
					t.Errorf("expected %q in %v", entry, err)
				}
			}
		})
	}
}
