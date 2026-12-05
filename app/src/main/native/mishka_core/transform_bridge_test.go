package main

import (
	"encoding/json"
	"os"
	"path/filepath"
	"testing"

	Const "github.com/metacubex/mihomo/constant"

	"mishka_core/overrides"
)

func TestTransformedMixedPortUsesScriptResult(t *testing.T) {
	workDir := t.TempDir()
	if err := os.WriteFile(filepath.Join(workDir, "config.yaml"), []byte("mixed-port: 7890\nrules: ['MATCH,DIRECT']\n"), 0600); err != nil {
		t.Fatal(err)
	}
	metadata := filepath.Join(workDir, ".mishka")
	if err := os.Mkdir(metadata, 0700); err != nil {
		t.Fatal(err)
	}
	scriptPath := filepath.Join(metadata, "script-0")
	if err := os.WriteFile(scriptPath, []byte(`function main(c) { c["mixed-port"] = 7895; c.tun = {stack: "system"}; return c; }`), 0600); err != nil {
		t.Fatal(err)
	}
	transformPath := filepath.Join(metadata, "transform.json")
	transform, err := json.Marshal(overrides.Transform{Overrides: []overrides.Spec{{Name: "port", Format: overrides.FormatJS, Path: scriptPath}}})
	if err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(transformPath, transform, 0600); err != nil {
		t.Fatal(err)
	}
	out, err := readTransformedConfig(workDir, transformPath, "")
	if err != nil {
		t.Fatal(err)
	}
	raw, err := compileRaw(out, nil, workDir)
	if err != nil {
		t.Fatal(err)
	}
	if raw.MixedPort != 7895 {
		t.Fatalf("transformed mixed-port = %d, want 7895", raw.MixedPort)
	}
	stack := raw.Tun.Stack
	if stack != Const.TunSystem {
		t.Fatal("transformed subscription's explicit stack was ignored")
	}
}

func TestTransformRejectsExternalScript(t *testing.T) {
	dir := t.TempDir()
	metadata := filepath.Join(dir, ".mishka")
	if err := os.Mkdir(metadata, 0700); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(dir, "config.yaml"), []byte("rules: ['MATCH,DIRECT']"), 0600); err != nil {
		t.Fatal(err)
	}
	outside := filepath.Join(t.TempDir(), "override.yaml")
	if err := os.WriteFile(outside, []byte("mixed-port: 7895"), 0600); err != nil {
		t.Fatal(err)
	}
	payload, err := json.Marshal(overrides.Transform{Overrides: []overrides.Spec{{Format: overrides.FormatYAML, Path: outside}}})
	if err != nil {
		t.Fatal(err)
	}
	manifest := filepath.Join(metadata, "transform.json")
	if err := os.WriteFile(manifest, payload, 0600); err != nil {
		t.Fatal(err)
	}
	if _, err := readTransformedConfig(dir, manifest, ""); err == nil {
		t.Fatal("accepted override script outside the request snapshot")
	}
}
