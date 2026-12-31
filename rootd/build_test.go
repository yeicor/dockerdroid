package main

import (
	"os"
	"path/filepath"
	"reflect"
	"strings"
	"testing"
)

func boolPtr(v bool) *bool { return &v }

func TestNormalizeBuildRequestDefaults(t *testing.T) {
	req := buildImageRequest{Tags: []string{" app:1 ", "app:1", "app:2"}}
	if err := normalizeBuildRequest(&req); err != nil {
		t.Fatalf("normalizeBuildRequest() error = %v", err)
	}
	if req.Context != "/workspace" {
		t.Fatalf("context = %q, want /workspace", req.Context)
	}
	if req.Dockerfile != "Dockerfile" {
		t.Fatalf("dockerfile = %q, want Dockerfile", req.Dockerfile)
	}
	if !reflect.DeepEqual(req.Tags, []string{"app:1", "app:2"}) {
		t.Fatalf("tags = %#v", req.Tags)
	}
}

func TestNormalizeBuildRequestRejectsInvalidInput(t *testing.T) {
	cases := []struct {
		name string
		req  buildImageRequest
		want string
	}{
		{"no tags", buildImageRequest{}, "at least one image tag"},
		{"leading dash tag", buildImageRequest{Tags: []string{"-bad"}}, "invalid image tag"},
		{"space tag", buildImageRequest{Tags: []string{"bad tag"}}, "invalid image tag"},
		{"shell tag", buildImageRequest{Tags: []string{"app;rm"}}, "invalid image tag"},
		{"absolute dockerfile", buildImageRequest{Tags: []string{"app:1"}, Dockerfile: "/etc/passwd"}, "dockerfile must be a relative path"},
		{"traversal dockerfile", buildImageRequest{Tags: []string{"app:1"}, Dockerfile: "a/../../Dockerfile"}, "dockerfile must be a relative path"},
		{"nul dockerfile", buildImageRequest{Tags: []string{"app:1"}, Dockerfile: "Docker\x00file"}, "dockerfile must be a relative path"},
		{"bad arg name", buildImageRequest{Tags: []string{"app:1"}, BuildArgs: map[string]string{"1BAD": "x"}}, "invalid build arg name"},
		{"dash arg name", buildImageRequest{Tags: []string{"app:1"}, BuildArgs: map[string]string{"A-B": "x"}}, "invalid build arg name"},
		{"nul arg value", buildImageRequest{Tags: []string{"app:1"}, BuildArgs: map[string]string{"A": "x\x00y"}}, "invalid value for build arg"},
		{"bad target", buildImageRequest{Tags: []string{"app:1"}, Target: "bad target"}, "invalid build target"},
		{"dash target", buildImageRequest{Tags: []string{"app:1"}, Target: "-bad"}, "invalid build target"},
		{"nul context", buildImageRequest{Tags: []string{"app:1"}, Context: "/workspace\x00"}, "invalid build context"},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			err := normalizeBuildRequest(&tc.req)
			if err == nil || !strings.Contains(err.Error(), tc.want) {
				t.Fatalf("error = %v, want containing %q", err, tc.want)
			}
		})
	}
}

func TestNormalizeBuildRequestRejectsTooManyTags(t *testing.T) {
	tags := make([]string, maxBuildTags+1)
	for i := range tags {
		tags[i] = "app" + string(rune('a'+i))
	}
	req := buildImageRequest{Tags: tags}
	if err := normalizeBuildRequest(&req); err == nil || !strings.Contains(err.Error(), "too many image tags") {
		t.Fatalf("error = %v, want too many image tags", err)
	}
}

func TestBuildxArgs(t *testing.T) {
	req := buildImageRequest{
		Tags:       []string{"app:1", "registry.local:5000/app:2"},
		BuildArgs:  map[string]string{"B": "two", "A": "one"},
		Target:     "final",
		NoCache:    true,
		Pull:       true,
		Dockerfile: "docker/Dockerfile",
	}
	got := buildxArgs(req, "docker/Dockerfile")
	want := []string{
		"build", "--progress=plain", "--platform", "linux/arm64",
		"--tag", "app:1", "--tag", "registry.local:5000/app:2",
		"--file", "docker/Dockerfile",
		"--build-arg", "A=one", "--build-arg", "B=two",
		"--target", "final", "--no-cache", "--pull", "--load", ".",
	}
	if !reflect.DeepEqual(got, want) {
		t.Fatalf("buildxArgs() = %#v, want %#v", got, want)
	}

	req.Load = boolPtr(false)
	got = buildxArgs(req, "")
	for _, arg := range got {
		if arg == "--load" {
			t.Fatalf("buildxArgs() included --load when load=false: %#v", got)
		}
	}
}

func TestResolveBuildDockerfile(t *testing.T) {
	root := t.TempDir()
	ctxDir := filepath.Join(root, "context")
	if err := os.MkdirAll(filepath.Join(ctxDir, "v1"), 0o755); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(ctxDir, "Dockerfile"), []byte("FROM scratch\n"), 0o644); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(ctxDir, "v1", "Dockerfile"), []byte("FROM scratch\n"), 0o644); err != nil {
		t.Fatal(err)
	}
	outside := filepath.Join(root, "outside")
	if err := os.WriteFile(outside, []byte("FROM scratch\n"), 0o644); err != nil {
		t.Fatal(err)
	}
	if err := os.Symlink(outside, filepath.Join(ctxDir, "escape")); err != nil {
		t.Fatal(err)
	}

	for _, rel := range []string{"Dockerfile", "v1/Dockerfile"} {
		physical, gotRel, err := resolveBuildDockerfile(ctxDir, rel)
		if err != nil {
			t.Fatalf("resolveBuildDockerfile(%q) error = %v", rel, err)
		}
		if physical != filepath.Join(ctxDir, filepath.FromSlash(rel)) || gotRel != rel {
			t.Fatalf("resolveBuildDockerfile(%q) = (%q, %q)", rel, physical, gotRel)
		}
	}

	for _, rel := range []string{
		"../outside",
		"v1/../../outside",
		"/etc/passwd",
		"escape",
		"missing",
		"v1",
		".",
	} {
		if _, _, err := resolveBuildDockerfile(ctxDir, rel); err == nil {
			t.Fatalf("resolveBuildDockerfile(%q) succeeded, want error", rel)
		}
	}
}

func TestResolveBuildContext(t *testing.T) {
	root := t.TempDir()
	workspace := filepath.Join(root, "workspace")
	compose := filepath.Join(root, "compose")
	outside := filepath.Join(root, "outside")
	for _, dir := range []string{workspace, compose, outside, filepath.Join(workspace, "sub")} {
		if err := os.MkdirAll(dir, 0o755); err != nil {
			t.Fatal(err)
		}
	}
	if err := os.WriteFile(filepath.Join(workspace, "file.txt"), []byte("x"), 0o644); err != nil {
		t.Fatal(err)
	}
	if err := os.Symlink(outside, filepath.Join(workspace, "escape")); err != nil {
		t.Fatal(err)
	}

	oldRuntime, oldWorkspace, oldCompose := runtimeDir, workspaceDir, composeDir
	defer func() {
		runtimeDir, workspaceDir, composeDir = oldRuntime, oldWorkspace, oldCompose
	}()
	runtimeDir = filepath.Join(root, "runtime")
	workspaceDir = workspace
	composeDir = compose
	b := &bridge{}

	valid := map[string]string{
		"/workspace":     workspace,
		"/workspace/sub": filepath.Join(workspace, "sub"),
		"/compose":       compose,
	}
	for virtual, want := range valid {
		got, err := b.resolveBuildContext(virtual)
		if err != nil {
			t.Fatalf("resolveBuildContext(%q) error = %v", virtual, err)
		}
		if got != want {
			t.Fatalf("resolveBuildContext(%q) = %q, want %q", virtual, got, want)
		}
	}

	for _, virtual := range []string{
		"",
		"/volumes/data",
		"/containers/web",
		"/workspace/../outside",
		"/workspace/escape",
		"/workspace/file.txt",
		"/workspace/missing",
		"/etc/passwd",
	} {
		if _, err := b.resolveBuildContext(virtual); err == nil {
			t.Fatalf("resolveBuildContext(%q) succeeded, want error", virtual)
		}
	}

	workspaceDir = ""
	if _, err := b.resolveBuildContext("/workspace"); err == nil || !strings.Contains(err.Error(), "workspace is not configured") {
		t.Fatalf("error = %v, want workspace is not configured", err)
	}
	if _, err := b.resolveBuildContext("/compose"); err != nil {
		t.Fatalf("resolveBuildContext(/compose) without workspace error = %v", err)
	}
}

func TestBuildxArgsExtras(t *testing.T) {
	req := buildImageRequest{
		Tags:         []string{"app:1"},
		Network:      "bridge",
		ExtraHosts:   []string{"api.local:10.0.0.5"},
		ShmSizeBytes: 64 * 1024 * 1024,
	}
	got := buildxArgs(req, "Dockerfile")
	want := []string{
		"build", "--progress=plain", "--platform", "linux/arm64",
		"--tag", "app:1", "--file", "Dockerfile",
		"--add-host", "api.local:10.0.0.5",
		"--network", "bridge", "--shm-size", "67108864",
		"--load", ".",
	}
	if !reflect.DeepEqual(got, want) {
		t.Fatalf("buildxArgs() = %#v, want %#v", got, want)
	}
}

func TestNormalizeBuildRequestExtras(t *testing.T) {
	req := buildImageRequest{
		Tags:         []string{"app:1"},
		Network:      " host ",
		ExtraHosts:   []string{" api.local:10.0.0.5 ", "api.local:10.0.0.5"},
		ShmSizeBytes: 64 * 1024 * 1024,
	}
	if err := normalizeBuildRequest(&req); err != nil {
		t.Fatalf("normalizeBuildRequest() error = %v", err)
	}
	if req.Network != "host" || !reflect.DeepEqual(req.ExtraHosts, []string{"api.local:10.0.0.5"}) {
		t.Fatalf("normalized = %#v", req)
	}
	for _, tc := range []struct {
		name string
		req  buildImageRequest
		want string
	}{
		{"bad network", buildImageRequest{Tags: []string{"app:1"}, Network: "bad network"}, "invalid build network"},
		{"bad host", buildImageRequest{Tags: []string{"app:1"}, ExtraHosts: []string{"bad"}}, "build extra host"},
		{"negative shm", buildImageRequest{Tags: []string{"app:1"}, ShmSizeBytes: -1}, "shared memory size"},
	} {
		t.Run(tc.name, func(t *testing.T) {
			err := normalizeBuildRequest(&tc.req)
			if err == nil || !strings.Contains(err.Error(), tc.want) {
				t.Fatalf("error = %v, want containing %q", err, tc.want)
			}
		})
	}
}
