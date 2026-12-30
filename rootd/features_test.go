package main

import (
	"reflect"
	"strings"
	"testing"
)

func TestNormalizeTmpfs(t *testing.T) {
	got, err := normalizeTmpfs(map[string]string{
		" /tmp ": "size=64m",
		"/run":   "",
		"":       "ignored",
	})
	if err != nil {
		t.Fatalf("normalizeTmpfs() error = %v", err)
	}
	if !reflect.DeepEqual(got, map[string]string{"/tmp": "size=64m", "/run": ""}) {
		t.Fatalf("normalizeTmpfs() = %#v", got)
	}
	for _, bad := range []map[string]string{
		{"relative": ""},
		{"/tm\np": ""},
		{"/tmp": "bad\x00opt"},
	} {
		if _, err := normalizeTmpfs(bad); err == nil {
			t.Fatalf("normalizeTmpfs(%#v) expected error", bad)
		}
	}
}

func TestNormalizeDevices(t *testing.T) {
	got, err := normalizeDevices([]string{
		"/dev/null:/dev/null",
		"/dev/tty:/dev/tty:rw",
		"/dev/null:/dev/null:rw",
		" ",
	})
	if err != nil {
		t.Fatalf("normalizeDevices() error = %v", err)
	}
	want := []map[string]any{
		{"PathOnHost": "/dev/null", "PathInContainer": "/dev/null", "CgroupPermissions": "rwm"},
		{"PathOnHost": "/dev/tty", "PathInContainer": "/dev/tty", "CgroupPermissions": "rw"},
	}
	if !reflect.DeepEqual(got, want) {
		t.Fatalf("normalizeDevices() = %#v, want %#v", got, want)
	}
	for _, bad := range []string{
		"dev/null:/dev/null",
		"/dev/null:dev/null",
		"/dev/null:/dev/null:rx",
		"/dev/null:/dev/null:rwm:extra",
		"/dev/null:/dev/null:rw x",
	} {
		if _, err := normalizeDevices([]string{bad}); err == nil {
			t.Fatalf("normalizeDevices(%q) expected error", bad)
		}
	}
}

func TestNormalizeContainerSecurityOptions(t *testing.T) {
	opts, err := normalizeSecurityOpts([]string{" no-new-privileges:true ", "", "seccomp=unconfined", "no-new-privileges:true"})
	if err != nil {
		t.Fatalf("normalizeSecurityOpts() error = %v", err)
	}
	if !reflect.DeepEqual(opts, []string{"no-new-privileges:true", "seccomp=unconfined"}) {
		t.Fatalf("normalizeSecurityOpts() = %#v", opts)
	}
	if _, err := normalizeSecurityOpts([]string{"bad option"}); err == nil {
		t.Fatal("normalizeSecurityOpts expected whitespace error")
	}
	for _, tc := range []struct {
		field, value, want string
	}{
		{"ipcMode", "host", "host"},
		{"pidMode", "container:web_1", "container:web_1"},
		{"utsMode", "", ""},
	} {
		got, err := normalizeNamespaceMode(tc.field, "  "+tc.value+"  ")
		if err != nil || got != tc.want {
			t.Fatalf("normalizeNamespaceMode(%q, %q) = %q, %v", tc.field, tc.value, got, err)
		}
	}
	for _, bad := range []string{"bad mode", "bad\nmode", "-bad"} {
		if _, err := normalizeNamespaceMode("ipcMode", bad); err == nil {
			t.Fatalf("normalizeNamespaceMode(%q) expected error", bad)
		}
	}
	signal, err := normalizeStopSignal(" SIGTERM ")
	if err != nil || signal != "SIGTERM" {
		t.Fatalf("normalizeStopSignal() = %q, %v", signal, err)
	}
	if _, err := normalizeStopSignal("SIG TERM"); err == nil {
		t.Fatal("normalizeStopSignal expected error")
	}
}

func TestNormalizeExecRequest(t *testing.T) {
	req := execRequest{
		Cmd:     []string{"/bin/sh"},
		Workdir: " /app ",
		User:    " 1000 ",
		Env:     []string{" A=1 ", "B=two words"},
	}
	if err := normalizeExecRequest(&req); err != nil {
		t.Fatalf("normalizeExecRequest() error = %v", err)
	}
	if req.Workdir != "/app" || req.User != "1000" ||
		!reflect.DeepEqual(req.Env, []string{"A=1", "B=two words"}) {
		t.Fatalf("normalized = %#v", req)
	}
	for _, bad := range []execRequest{
		{Cmd: nil},
		{Cmd: []string{"/bin/sh"}, Workdir: "relative"},
		{Cmd: []string{"/bin/sh"}, User: "bad\nuser"},
		{Cmd: []string{"/bin/sh"}, Env: []string{"NOEQUALS"}},
		{Cmd: []string{"/bin/sh\x00"}},
	} {
		if err := normalizeExecRequest(&bad); err == nil {
			t.Fatalf("normalizeExecRequest(%#v) expected error", bad)
		}
	}
}

func TestMapImageSearchResult(t *testing.T) {
	got := mapImageSearchResult(map[string]any{
		"name":        "alpine",
		"description": "Minimal image",
		"starCount":   float64(1200),
		"isOfficial":  true,
		"isAutomated": false,
	})
	if got["name"] != "alpine" || got["description"] != "Minimal image" ||
		got["starCount"] != int64(1200) || got["isOfficial"] != true || got["isAutomated"] != false {
		t.Fatalf("mapImageSearchResult() = %#v", got)
	}
}

func TestBuildxArgsLabels(t *testing.T) {
	req := buildImageRequest{
		Tags:      []string{"app:1"},
		BuildArgs: map[string]string{"B": "2"},
		Labels:    map[string]string{"org.example.z": "last", "org.example.a": "first"},
	}
	got := buildxArgs(req, "")
	joined := strings.Join(got, " ")
	wantLabels := "--label org.example.a=first --label org.example.z=last"
	if !strings.Contains(joined, wantLabels) {
		t.Fatalf("buildxArgs() = %#v, want labels %q", got, wantLabels)
	}
	if strings.Index(joined, "--label org.example.a=first") > strings.Index(joined, "--label org.example.z=last") {
		t.Fatalf("labels not sorted: %#v", got)
	}
}

func TestContainerInspectSecurityFields(t *testing.T) {
	c := containerFromInspect(map[string]any{
		"Id":   "abc",
		"Name": "/demo",
		"Config": map[string]any{
			"Image":       "alpine:3.20",
			"StopSignal":  "SIGTERM",
			"StopTimeout": float64(15),
		},
		"HostConfig": map[string]any{
			"Tmpfs":       map[string]any{"/tmp": "size=64m"},
			"Devices":     []any{map[string]any{"PathOnHost": "/dev/null", "PathInContainer": "/dev/null", "CgroupPermissions": "rw"}},
			"SecurityOpt": []any{"no-new-privileges:true"},
			"IpcMode":     "host",
			"PidMode":     "container:web_1",
			"UTSMode":     "host",
			"ShmSize":     float64(67108864),
		},
	})
	if got := c["stopSignal"]; got != "SIGTERM" {
		t.Fatalf("stopSignal = %#v", got)
	}
	if got := c["stopTimeout"]; got != 15 {
		t.Fatalf("stopTimeout = %#v", got)
	}
	if got := c["shmSizeBytes"]; got != int64(67108864) {
		t.Fatalf("shmSizeBytes = %#v", got)
	}
	if got := c["devices"]; !reflect.DeepEqual(got, []string{"/dev/null:/dev/null:rw"}) {
		t.Fatalf("devices = %#v", got)
	}
	if got := c["securityOpt"]; !reflect.DeepEqual(got, []string{"no-new-privileges:true"}) {
		t.Fatalf("securityOpt = %#v", got)
	}
	if c["ipcMode"] != "host" || c["pidMode"] != "container:web_1" || c["utsMode"] != "host" {
		t.Fatalf("modes = %#v", c)
	}
	if got := c["tmpfs"]; !reflect.DeepEqual(got, map[string]string{"/tmp": "size=64m"}) {
		t.Fatalf("tmpfs = %#v", got)
	}
}
