package ref

import "testing"

func TestParse(t *testing.T) {
	cases := []struct {
		in       string
		registry string
		repo     string
		tag      string
		digest   string
		display  string
	}{
		{"alpine", "docker.io", "library/alpine", "latest", "", "alpine:latest"},
		{"alpine:3.20", "docker.io", "library/alpine", "3.20", "", "alpine:3.20"},
		{"user/app:dev", "docker.io", "user/app", "dev", "", "user/app:dev"},
		{"ghcr.io/anomalyco/opencode:latest", "ghcr.io", "anomalyco/opencode", "latest", "", "ghcr.io/anomalyco/opencode:latest"},
		{"localhost:5000/foo/bar", "localhost:5000", "foo/bar", "latest", "", "localhost:5000/foo/bar:latest"},
		{"registry-1.docker.io/library/ubuntu:22.04", "docker.io", "library/ubuntu", "22.04", "", "ubuntu:22.04"},
		{"alpine@sha256:" + repeat("a", 64), "docker.io", "library/alpine", "", "sha256:" + repeat("a", 64), "alpine@sha256:" + repeat("a", 64)},
		{"docker.io/library/alpine:latest", "docker.io", "library/alpine", "latest", "", "alpine:latest"},
	}
	for _, c := range cases {
		r, err := Parse(c.in)
		if err != nil {
			t.Fatalf("Parse(%q): %v", c.in, err)
		}
		if r.Registry != c.registry || r.Repository != c.repo || r.Tag != c.tag || r.Digest != c.digest {
			t.Errorf("Parse(%q) = %+v", c.in, r)
		}
		if got := r.Display(); got != c.display {
			t.Errorf("Display(%q) = %q, want %q", c.in, got, c.display)
		}
	}
	for _, bad := range []string{"", "UPPER", "../evil", "foo:", "foo@bad"} {
		if _, err := Parse(bad); err == nil {
			t.Errorf("expected Parse(%q) to fail", bad)
		}
	}
}

func TestSameTag(t *testing.T) {
	if !SameTag("alpine", "docker.io/library/alpine:latest") {
		t.Fatal("expected same tag")
	}
	if SameTag("alpine:3.19", "alpine:3.20") {
		t.Fatal("expected different tags")
	}
}

func repeat(s string, n int) string {
	out := ""
	for i := 0; i < n; i++ {
		out += s
	}
	return out
}
