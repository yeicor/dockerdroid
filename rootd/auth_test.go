package main

import (
	"path/filepath"
	"reflect"
	"strings"
	"testing"
)

func TestAuthStoreListOmitsSecrets(t *testing.T) {
	path := filepath.Join(t.TempDir(), "auth.json")
	store := newAuthStore(path)
	if err := store.set("ghcr.io", "alice", "super-secret-token"); err != nil {
		t.Fatalf("set(ghcr.io): %v", err)
	}
	if err := store.set("docker.io", "", "docker-secret"); err != nil {
		t.Fatalf("set(docker.io): %v", err)
	}
	got := store.list()
	want := []authCredentialSummary{
		{Registry: "docker.io", Username: ""},
		{Registry: "ghcr.io", Username: "alice"},
	}
	if !reflect.DeepEqual(got, want) {
		t.Fatalf("list() = %#v, want %#v", got, want)
	}
	if err := store.set("ghcr.io", "", ""); err != nil {
		t.Fatalf("remove(ghcr.io): %v", err)
	}
	got = store.list()
	if len(got) != 1 || got[0].Registry != "docker.io" {
		t.Fatalf("list() after removal = %#v", got)
	}
}

func TestAuthStoreHeaderDoesNotLeakPlainPassword(t *testing.T) {
	store := newAuthStore(filepath.Join(t.TempDir(), "auth.json"))
	if err := store.set("ghcr.io", "alice", "super-secret-token"); err != nil {
		t.Fatalf("set: %v", err)
	}
	header := store.headerFor("ghcr.io/owner/app:latest")
	if header == "" {
		t.Fatal("expected auth header for ghcr.io")
	}
	if strings.Contains(header, "secret") {
		t.Fatal("auth header must be base64 encoded")
	}
}
