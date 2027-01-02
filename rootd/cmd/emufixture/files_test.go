package main

import (
	"net/http"
	"net/http/httptest"
	"os"
	"strings"
	"testing"
)

func newStateTestFixture(dir string) *fixture {
	return &fixture{
		runtimeDir: dir,
		uid:        -1,
		files:      defaultFixtureFiles(),
		authCreds:  map[string]string{"ghcr.io": "demo-user"},
	}
}

func TestFixtureStatePersistsAcrossRestart(t *testing.T) {
	dir := t.TempDir()
	first := newStateTestFixture(dir)
	first.loadState()
	if _, err := os.Stat(first.statePath()); err != nil {
		t.Fatalf("state file was not initialized: %v", err)
	}

	put := httptest.NewRequest(http.MethodPut, "/v1/files/content?path=/workspace/persisted.txt", strings.NewReader("before-backup"))
	rec := httptest.NewRecorder()
	first.handleFilesPut(rec, put)
	if rec.Code != http.StatusOK {
		t.Fatalf("put status = %d, body = %s", rec.Code, rec.Body.String())
	}

	rename := httptest.NewRequest(http.MethodPost, "/v1/files/rename", strings.NewReader(`{"from":"/workspace/persisted.txt","to":"/workspace/renamed.txt"}`))
	rec = httptest.NewRecorder()
	first.handleFilesRename(rec, rename)
	if rec.Code != http.StatusOK {
		t.Fatalf("rename status = %d, body = %s", rec.Code, rec.Body.String())
	}

	del := httptest.NewRequest(http.MethodDelete, "/v1/files/content?path=/workspace/README.md", nil)
	rec = httptest.NewRecorder()
	first.handleFilesDelete(rec, del)
	if rec.Code != http.StatusOK {
		t.Fatalf("delete status = %d, body = %s", rec.Code, rec.Body.String())
	}

	auth := httptest.NewRequest(http.MethodPost, "/v1/auth", strings.NewReader(`{"registry":"docker.io","username":"fixture-user"}`))
	rec = httptest.NewRecorder()
	first.handleAuthSet(rec, auth)
	if rec.Code != http.StatusOK {
		t.Fatalf("auth status = %d, body = %s", rec.Code, rec.Body.String())
	}

	second := newStateTestFixture(dir)
	second.loadState()
	item, ok := second.files["/workspace/renamed.txt"]
	if !ok || item.isDir || string(item.data) != "before-backup" {
		t.Fatalf("renamed file did not persist: %#v (exists=%v)", item, ok)
	}
	if _, ok := second.files["/workspace/persisted.txt"]; ok {
		t.Fatal("old path still present after restart")
	}
	if _, ok := second.files["/workspace/README.md"]; ok {
		t.Fatal("deleted file reappeared after restart")
	}
	if got := second.authCreds["docker.io"]; got != "fixture-user" {
		t.Fatalf("auth creds did not persist: %q", got)
	}
}
