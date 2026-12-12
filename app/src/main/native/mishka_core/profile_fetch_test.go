package main

import (
	"bytes"
	"context"
	"errors"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"testing"
	"time"

	"github.com/metacubex/mihomo/component/age"
	C "github.com/metacubex/mihomo/constant"
)

func TestProfileFetchCancellationStopsDownloadBeforeReturn(t *testing.T) {
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	started := make(chan struct{})
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, req *http.Request) {
		w.WriteHeader(http.StatusOK)
		_, _ = w.Write([]byte("partial"))
		w.(http.Flusher).Flush()
		close(started)
		<-req.Context().Done()
	}))
	defer server.Close()
	dir := t.TempDir()
	done := make(chan error, 1)
	go func() {
		_, err := runFetchAndValid(ctx, 1, dir, server.URL, true, nil, "test-agent")
		done <- err
	}()
	select {
	case <-started:
	case err := <-done:
		t.Fatalf("download failed before request: %v", err)
	case <-time.After(2 * time.Second):
		cancel()
		t.Fatal("download did not start")
	}
	cancel()
	select {
	case err := <-done:
		if !errors.Is(err, context.Canceled) {
			t.Fatalf("fetch error = %v", err)
		}
	case <-time.After(2 * time.Second):
		t.Fatal("native fetch did not acknowledge cancellation")
	}
	if _, err := os.Stat(filepath.Join(dir, "config.yaml")); !os.IsNotExist(err) {
		t.Fatal("partial configuration was published")
	}
}

func TestProfileFetchSubscriptionUserinfo(t *testing.T) {
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		w.Header().Set("subscription-userinfo", "Upload = 17; download=12.9; total = 90.2; expire=invalid")
		_, _ = w.Write([]byte("proxies: [{name: test-direct, type: direct}]\nrules: ['MATCH,test-direct']\n"))
	}))
	defer server.Close()

	result, err := runFetchAndValid(context.Background(), 3, t.TempDir(), server.URL, true, nil, "test-agent")
	if err != nil {
		t.Fatal(err)
	}
	if result.Upload != 17 || result.Download != 12 || result.Total != 90 || result.Expire != 0 {
		t.Fatalf("unexpected subscription quota: %+v", result)
	}
}

func TestProfileFetchUpdateIntervalHeader(t *testing.T) {
	for _, tt := range []struct {
		name   string
		header string
		want   int64
	}{
		{name: "hours", header: " 6\t", want: 21_600_000},
		{name: "missing"},
		{name: "zero", header: "0"},
		{name: "negative", header: "-1"},
		{name: "fractional", header: "1.5"},
		{name: "duration", header: "6h"},
		{name: "one week", header: "168", want: 604_800_000},
		{name: "thirty days", header: "720", want: 2_592_000_000},
		{name: "over thirty days", header: "721"},
		{name: "oversized but representable", header: "2562047788015"},
		{name: "integer overflow", header: "9223372036854775808"},
	} {
		t.Run(tt.name, func(t *testing.T) {
			server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
				if tt.header != "" {
					w.Header().Set("Profile-Update-Interval", tt.header)
				}
				_, _ = w.Write([]byte("proxies: [{name: test-direct, type: direct}]\nrules: ['MATCH,test-direct']\n"))
			}))
			defer server.Close()

			result, err := runFetchAndValid(context.Background(), 3, t.TempDir(), server.URL, true, nil, "test-agent")
			if err != nil {
				t.Fatal(err)
			}
			if result.UpdateIntervalMillis != tt.want {
				t.Fatalf("interval = %d ms, want %d ms", result.UpdateIntervalMillis, tt.want)
			}
		})
	}
}

func TestEncryptedProfileValidationKeepsCiphertextAndRestoresHome(t *testing.T) {
	home := C.Path.HomeDir()
	secret, public, err := age.GenX25519KeyPair()
	if err != nil {
		t.Fatal(err)
	}
	cipher, err := age.EncryptBytes([]byte("proxies: [{name: test-direct, type: direct}]\nrules: ['MATCH,DIRECT']\n"), public)
	if err != nil {
		t.Fatal(err)
	}
	dir := t.TempDir()
	config := filepath.Join(dir, "config.yaml")
	if err := os.WriteFile(config, cipher, 0600); err != nil {
		t.Fatal(err)
	}
	age.SetGlobalSecretKeys(secret)
	defer age.SetGlobalSecretKeys()
	if _, err := runFetchAndValid(context.Background(), 2, dir, "", false, nil, ""); err != nil {
		t.Fatal(err)
	}
	if C.Path.HomeDir() != home {
		t.Fatal("native request did not restore home")
	}
	result, err := os.ReadFile(config)
	if err != nil {
		t.Fatal(err)
	}
	if !bytes.Equal(result, cipher) {
		t.Fatal("validation replaced on-disk ciphertext")
	}
}
