package main

import (
	"reflect"
	"testing"
)

func TestSplitImageTagTarget(t *testing.T) {
	cases := []struct {
		target string
		repo   string
		tag    string
	}{
		{"app:linux", "app", "linux"},
		{"app", "app", "latest"},
		{"ghcr.io/owner/app:v1.2", "ghcr.io/owner/app", "v1.2"},
		{"localhost:5000/app", "localhost:5000/app", "latest"},
		{"localhost:5000/app:dev", "localhost:5000/app", "dev"},
	}
	for _, tc := range cases {
		repo, tag, err := splitImageTagTarget(tc.target)
		if err != nil {
			t.Fatalf("splitImageTagTarget(%q) error: %v", tc.target, err)
		}
		if repo != tc.repo || tag != tc.tag {
			t.Fatalf("splitImageTagTarget(%q) = %q, %q; want %q, %q", tc.target, repo, tag, tc.repo, tc.tag)
		}
	}
	for _, bad := range []string{"", "app:", "app@sha256:abc", ":tag", "app:bad tag", "app: bad", "app:/tag", "app:bad/"} {
		if repo, tag, err := splitImageTagTarget(bad); err == nil {
			t.Fatalf("splitImageTagTarget(%q) = %q, %q; expected error", bad, repo, tag)
		}
	}
}

func TestMapImageDetailFromInspect(t *testing.T) {
	raw := map[string]any{
		"Id":           "sha256:abc",
		"RepoTags":     []any{"app:old"},
		"RepoDigests":  []any{"app@sha256:def"},
		"Created":      "2026-01-02T03:04:05Z",
		"Size":         float64(12345),
		"Architecture": "arm64",
		"Os":           "linux",
		"Variant":      "v8",
		"Author":       "author",
		"Comment":      "comment",
		"Config": map[string]any{
			"Entrypoint":   []any{"/bin/sh"},
			"Cmd":          []any{"-c", "echo hi"},
			"WorkingDir":   "/app",
			"User":         "1000",
			"ExposedPorts": map[string]any{"8080/tcp": map[string]any{}, "53/udp": map[string]any{}},
			"Labels":       map[string]any{"org.example": "value"},
			"Env":          []any{"SECRET=should-not-be-mapped"},
		},
	}
	got := mapImageDetailFromInspect(raw)
	if got.ID != "sha256:abc" || got.Size != 12345 || got.Created != "2026-01-02T03:04:05Z" ||
		got.Architecture != "arm64" || got.OS != "linux" || got.Variant != "v8" ||
		got.Author != "author" || got.Comment != "comment" {
		t.Fatalf("detail = %#v", got)
	}
	if !reflect.DeepEqual(got.RepoTags, []string{"app:old"}) ||
		!reflect.DeepEqual(got.RepoDigests, []string{"app@sha256:def"}) ||
		!reflect.DeepEqual(got.Config.Entrypoint, []string{"/bin/sh"}) ||
		!reflect.DeepEqual(got.Config.Cmd, []string{"-c", "echo hi"}) ||
		!reflect.DeepEqual(got.Config.ExposedPorts, []string{"53/udp", "8080/tcp"}) ||
		got.Config.WorkingDir != "/app" || got.Config.User != "1000" ||
		got.Config.Labels["org.example"] != "value" {
		t.Fatalf("config = %#v", got.Config)
	}
}

func TestMapImageHistoryEntry(t *testing.T) {
	got := mapImageHistoryEntry(map[string]any{
		"Id":        "sha256:layer",
		"Created":   float64(1700000000),
		"CreatedBy": "/bin/sh -c echo hi",
		"Tags":      []any{"app:latest"},
		"Size":      float64(1234),
		"Comment":   "build",
	})
	if got["id"] != "sha256:layer" || got["createdBy"] != "/bin/sh -c echo hi" ||
		got["size"] != int64(1234) || got["comment"] != "build" ||
		got["createdAt"] != "2023-11-14T22:13:20Z" {
		t.Fatalf("mapImageHistoryEntry() = %#v", got)
	}
	if tags, ok := got["tags"].([]string); !ok || !reflect.DeepEqual(tags, []string{"app:latest"}) {
		t.Fatalf("history tags = %#v", got["tags"])
	}
	empty := mapImageHistoryEntry(map[string]any{})
	if tags, ok := empty["tags"].([]string); !ok || len(tags) != 0 {
		t.Fatalf("empty history tags = %#v", empty["tags"])
	}
}

func TestMapImageDetailDefaults(t *testing.T) {
	got := mapImageDetailFromInspect(map[string]any{})
	if got.RepoTags == nil || got.RepoDigests == nil || got.Config.Entrypoint == nil ||
		got.Config.Cmd == nil || got.Config.ExposedPorts == nil || got.Config.Labels == nil {
		t.Fatalf("expected non-nil collections: %#v", got)
	}
}
