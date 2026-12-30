package main

import "testing"

func TestNormalizeContainerArchivePath(t *testing.T) {
	cases := map[string]string{
		"/":               "/",
		"/etc/hosts":      "/etc/hosts",
		"/app//data/.":    "/app/data",
		"/var/log/../tmp": "/var/tmp",
	}
	for raw, want := range cases {
		got, err := normalizeContainerArchivePath(raw)
		if err != nil {
			t.Fatalf("normalizeContainerArchivePath(%q) error: %v", raw, err)
		}
		if got != want {
			t.Fatalf("normalizeContainerArchivePath(%q) = %q, want %q", raw, got, want)
		}
	}
	for _, bad := range []string{"", "   ", "etc/hosts", "relative/path", "/bad\x00path"} {
		if got, err := normalizeContainerArchivePath(bad); err == nil {
			t.Fatalf("normalizeContainerArchivePath(%q) = %q, expected error", bad, got)
		}
	}
}

func TestContainerArchiveFileName(t *testing.T) {
	cases := map[string]string{
		"/":                "container-web-root.tar",
		"/etc/hosts":       "container-web-hosts.tar",
		"/app/data/file 1": "container-web-file_1.tar",
	}
	for path, want := range cases {
		if got := containerArchiveFileName("web", path); got != want {
			t.Fatalf("containerArchiveFileName(web, %q) = %q, want %q", path, got, want)
		}
	}
	if got := containerArchiveFileName("bad name!", "/"); got != "container-bad_name_-root.tar" {
		t.Fatalf("sanitized container archive filename = %q", got)
	}
}
