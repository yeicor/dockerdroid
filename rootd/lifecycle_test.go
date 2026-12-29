package main

import (
	"reflect"
	"testing"
)

func TestParseRestartPolicy(t *testing.T) {
	cases := []struct {
		spec string
		want map[string]any
	}{
		{"", nil},
		{"no", nil},
		{" NO ", nil},
		{"always", map[string]any{"Name": "always"}},
		{"unless-stopped", map[string]any{"Name": "unless-stopped"}},
		{"on-failure", map[string]any{"Name": "on-failure", "MaximumRetryCount": 0}},
		{"on-failure:3", map[string]any{"Name": "on-failure", "MaximumRetryCount": 3}},
		{"ON-FAILURE:0", map[string]any{"Name": "on-failure", "MaximumRetryCount": 0}},
	}
	for _, tc := range cases {
		got, err := parseRestartPolicy(tc.spec)
		if err != nil {
			t.Fatalf("parseRestartPolicy(%q) error: %v", tc.spec, err)
		}
		if !reflect.DeepEqual(got, tc.want) {
			t.Fatalf("parseRestartPolicy(%q) = %#v, want %#v", tc.spec, got, tc.want)
		}
	}
	bad := []string{"always:2", "unless-stopped:1", "on-failure:", "on-failure:-1", "on-failure:abc", "on-failure:1001", "foo", "no:1"}
	for _, spec := range bad {
		if got, err := parseRestartPolicy(spec); err == nil {
			t.Fatalf("parseRestartPolicy(%q) = %#v, want error", spec, got)
		}
	}
}

func TestRestartPolicyLabel(t *testing.T) {
	cases := []struct {
		raw  any
		want string
	}{
		{nil, ""},
		{map[string]any{"Name": "no"}, ""},
		{map[string]any{"Name": ""}, ""},
		{map[string]any{"Name": "always"}, "always"},
		{map[string]any{"Name": "unless-stopped"}, "unless-stopped"},
		{map[string]any{"Name": "on-failure"}, "on-failure"},
		{map[string]any{"Name": "on-failure", "MaximumRetryCount": float64(3)}, "on-failure:3"},
	}
	for _, tc := range cases {
		if got := restartPolicyLabel(tc.raw); got != tc.want {
			t.Fatalf("restartPolicyLabel(%#v) = %q, want %q", tc.raw, got, tc.want)
		}
	}
}

func TestContainerInspectRestartPolicyAndPaused(t *testing.T) {
	c := containerFromInspect(map[string]any{
		"Id":   "abc",
		"Name": "/demo",
		"Config": map[string]any{
			"Image": "alpine:3.20",
			"Cmd":   []any{"sleep", "10"},
		},
		"State": map[string]any{
			"Status":  "paused",
			"Running": true,
		},
		"HostConfig": map[string]any{
			"RestartPolicy": map[string]any{
				"Name":              "on-failure",
				"MaximumRetryCount": float64(2),
			},
		},
	})
	if c["state"] != "paused" || c["status"] != "Paused" {
		t.Fatalf("paused state/status = %v/%v", c["state"], c["status"])
	}
	if c["restartPolicy"] != "on-failure:2" {
		t.Fatalf("restartPolicy = %#v", c["restartPolicy"])
	}
}

func TestMapImagePruneResult(t *testing.T) {
	deleted, reclaimed := mapImagePruneResult(map[string]any{
		"ImagesDeleted": []any{
			map[string]any{"Untagged": "demo:old"},
			map[string]any{"Deleted": "sha256:aaa"},
			map[string]any{"Untagged": "demo:old"},
			map[string]any{},
		},
		"SpaceReclaimed": float64(2048),
	})
	want := []string{"demo:old", "sha256:aaa"}
	if !reflect.DeepEqual(deleted, want) || reclaimed != 2048 {
		t.Fatalf("mapImagePruneResult() = %#v, %d; want %#v, 2048", deleted, reclaimed, want)
	}
	empty, zero := mapImagePruneResult(map[string]any{})
	if empty == nil || len(empty) != 0 || zero != 0 {
		t.Fatalf("empty prune = %#v, %d", empty, zero)
	}
}
