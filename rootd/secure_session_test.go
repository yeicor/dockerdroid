package main

import (
	"bytes"
	"encoding/base64"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

func TestNormalizeVaultKey(t *testing.T) {
	raw := bytes.Repeat([]byte{0xfb, 0xff, 0xbf, 0x00}, 16)
	standard := base64.StdEncoding.EncodeToString(raw)
	got, err := normalizeVaultKey(standard)
	if err != nil {
		t.Fatalf("normalizeVaultKey: %v", err)
	}
	if want := base64.RawURLEncoding.EncodeToString(raw); got != want {
		t.Fatalf("normalizeVaultKey = %q, want %q", got, want)
	}
	if _, err := normalizeVaultKey("not-base64!!!"); err == nil {
		t.Fatal("expected invalid base64 error")
	}
	if _, err := normalizeVaultKey(base64.RawURLEncoding.EncodeToString(raw[:32])); err == nil {
		t.Fatal("expected invalid key length error")
	}
}

func TestValidateSecureSessionConfig(t *testing.T) {
	rawKey := bytes.Repeat([]byte{0x5a}, 64)
	valid := normalizeSecureSessionConfig(secureSessionConfig{
		Enabled:    true,
		Repository: "owner/repo",
		Workflow:   "session.yml",
		Ref:        "main",
		Container:  "opencode",
		GHToken:    "github_pat_example_token",
		VaultKey:   base64.RawURLEncoding.EncodeToString(rawKey),
		ProxyPort:  18080,
		ProxyID:    "droid-test-id",
	})
	if err := validateSecureSessionConfig(valid, true); err != nil {
		t.Fatalf("valid config rejected: %v", err)
	}
	tests := []struct {
		name string
		edit func(*secureSessionConfig)
	}{
		{"repository", func(c *secureSessionConfig) { c.Repository = "not-a-repo" }},
		{"workflow", func(c *secureSessionConfig) { c.Workflow = "../bad" }},
		{"ref", func(c *secureSessionConfig) { c.Ref = "main..dev" }},
		{"container", func(c *secureSessionConfig) { c.Container = "-bad" }},
		{"port", func(c *secureSessionConfig) { c.ProxyPort = 80 }},
		{"proxy id", func(c *secureSessionConfig) { c.ProxyID = "short" }},
		{"token", func(c *secureSessionConfig) { c.GHToken = "" }},
		{"vault key", func(c *secureSessionConfig) { c.VaultKey = "" }},
		{"whitespace token", func(c *secureSessionConfig) { c.GHToken = "github_pat_bad token" }},
	}
	for _, tc := range tests {
		t.Run(tc.name, func(t *testing.T) {
			cfg := valid
			tc.edit(&cfg)
			if err := validateSecureSessionConfig(cfg, true); err == nil {
				t.Fatal("expected validation error")
			}
		})
	}
	disabled := secureSessionConfig{}
	disabled = normalizeSecureSessionConfig(disabled)
	disabled.Enabled = false
	disabled.GHToken = ""
	disabled.VaultKey = ""
	if err := validateSecureSessionConfig(disabled, false); err != nil {
		t.Fatalf("disabled config with no credentials rejected: %v", err)
	}
}

func TestSecureSessionBackoff(t *testing.T) {
	want := []time.Duration{
		5 * time.Second,
		15 * time.Second,
		30 * time.Second,
		60 * time.Second,
		180 * time.Second,
		180 * time.Second,
	}
	for i, expected := range want {
		if got := secureSessionBackoff(i + 1); got != expected {
			t.Fatalf("backoff(%d) = %v, want %v", i+1, got, expected)
		}
	}
}

func TestStageSecureSessionAssetsIncludesRecoveryNav(t *testing.T) {
	oldStage := secureSessionStageDir
	secureSessionStageDir = filepath.Join(t.TempDir(), "stage")
	defer func() { secureSessionStageDir = oldStage }()

	cfg := normalizeSecureSessionConfig(secureSessionConfig{
		Repository: "owner/repo",
		Workflow:   "session.yml",
		Ref:        "main",
		Container:  "opencode",
		ProxyPort:  18080,
	})
	if err := stageSecureSessionAssets(cfg); err != nil {
		t.Fatalf("stageSecureSessionAssets: %v", err)
	}
	for _, name := range []string{"index.ts", "tui.ts", "rpc.ts", "package.json"} {
		data, err := os.ReadFile(filepath.Join(secureSessionStageDir, "recovery-nav", name))
		if err != nil {
			t.Fatalf("missing staged recovery-nav/%s: %v", name, err)
		}
		if len(data) == 0 {
			t.Fatalf("staged recovery-nav/%s is empty", name)
		}
	}
	pkg, err := os.ReadFile(filepath.Join(secureSessionStageDir, "recovery-nav", "package.json"))
	if err != nil {
		t.Fatal(err)
	}
	if !strings.Contains(string(pkg), "opencode-recovery-nav") {
		t.Fatalf("unexpected recovery-nav package.json: %s", pkg)
	}
}

func TestTrimSecureSessionLogTail(t *testing.T) {
	if got := trimSecureSessionLogTail("a\nb\n", 100); got != "a\nb" {
		t.Fatalf("trimSecureSessionLogTail under limit = %q", got)
	}
	if got := trimSecureSessionLogTail("first\nsecond\nthird\n", 12); got != "third" {
		t.Fatalf("trimSecureSessionLogTail over limit = %q, want complete trailing lines", got)
	}
	if got := trimSecureSessionLogTail("single-long-line", 4); got != "" {
		t.Fatalf("trimSecureSessionLogTail without newline = %q, want empty", got)
	}
}

func TestRedactSecureSessionText(t *testing.T) {
	token := "github_pat_1234567890abcdef_SECRET"
	key := base64.RawURLEncoding.EncodeToString(bytes.Repeat([]byte{0xab}, 64))
	text := strings.Join([]string{
		"token=" + token,
		"key=" + key,
		"oauth=gho_abcdefghijklmnopqrstuvwxyz0123456789",
		"relay=wss://relay.example.invalid/session?token=abc",
		"local=http://127.0.0.1:18080",
		"run=https://github.com/owner/repo/actions/runs/123",
		"api=https://api.github.com/repos/owner/repo",
	}, "\n")
	got := redactSecureSessionText(text, token, key)
	for _, secret := range []string{token, key, "gho_abcdefghijklmnopqrstuvwxyz0123456789", "relay.example.invalid", "127.0.0.1:18080"} {
		if strings.Contains(got, secret) {
			t.Fatalf("redacted text still contains %q: %q", secret, got)
		}
	}
	for _, keep := range []string{
		"https://github.com/owner/repo/actions/runs/123",
		"https://api.github.com/repos/owner/repo",
		"<redacted>",
		"<url>",
	} {
		if !strings.Contains(got, keep) {
			t.Fatalf("redacted text missing %q: %q", keep, got)
		}
	}
}
