package main

import (
	"reflect"
	"testing"
)

func TestComposeNameFromFile(t *testing.T) {
	cases := []struct {
		name    string
		project string
		ok      bool
	}{
		{"web.yaml", "web", true},
		{"my-app_2.yml", "my-app_2", true},
		{"UPPER.yaml", "", false},
		{"-bad.yaml", "", false},
		{"../escape.yaml", "", false},
		{"config.json", "", false},
		{"", "", false},
	}
	for _, tc := range cases {
		project, ok := composeNameFromFile(tc.name)
		if project != tc.project || ok != tc.ok {
			t.Fatalf("composeNameFromFile(%q) = (%q, %v), want (%q, %v)", tc.name, project, ok, tc.project, tc.ok)
		}
	}
}

func TestComposeStatus(t *testing.T) {
	cases := []struct {
		running, paused, total int
		want                   string
	}{
		{0, 0, 0, "stopped"},
		{2, 0, 2, "running"},
		{1, 1, 2, "partial"},
		{0, 2, 2, "paused"},
		{0, 1, 2, "partial"},
		{0, 0, 2, "stopped"},
	}
	for _, tc := range cases {
		if got := composeStatus(tc.running, tc.paused, tc.total); got != tc.want {
			t.Fatalf("composeStatus(%d,%d,%d) = %q, want %q", tc.running, tc.paused, tc.total, got, tc.want)
		}
	}
}

func TestCombineComposeOutput(t *testing.T) {
	cases := []struct {
		parts []string
		want  string
	}{
		{nil, ""},
		{[]string{"", "  "}, ""},
		{[]string{"pulled\n", "\nstarted\n"}, "pulled\n\nstarted"},
		{[]string{"started"}, "started"},
	}
	for _, tc := range cases {
		if got := combineComposeOutput(tc.parts...); got != tc.want {
			t.Fatalf("combineComposeOutput(%q) = %q, want %q", tc.parts, got, tc.want)
		}
	}
}

func TestComposeContainerCanStart(t *testing.T) {
	for _, state := range []string{"created", "exited", "dead"} {
		if !composeContainerCanStart(state) {
			t.Fatalf("composeContainerCanStart(%q) = false, want true", state)
		}
	}
	for _, state := range []string{"running", "paused", "restarting", "removing", ""} {
		if composeContainerCanStart(state) {
			t.Fatalf("composeContainerCanStart(%q) = true, want false", state)
		}
	}
}

func TestComposeProjectViewSortsServices(t *testing.T) {
	summary := &composeProjectSummary{
		project:    composeProject{Name: "demo", Managed: true},
		running:    1,
		paused:     1,
		total:      2,
		services:   map[string]bool{"web": true, "api": true},
		configFile: composeDir + "/demo.yaml",
		updatedAt:  1234,
	}
	got := summary.view()
	want := composeProject{
		Name:       "demo",
		Status:     "partial",
		Managed:    true,
		ConfigFile: composeDir + "/demo.yaml",
		Running:    1,
		Paused:     1,
		Total:      2,
		Services:   []string{"api", "web"},
		UpdatedAt:  1234,
	}
	if !reflect.DeepEqual(got, want) {
		t.Fatalf("view() = %#v, want %#v", got, want)
	}
}

func TestComposeKillArgs(t *testing.T) {
	args, err := composeKillArgs("")
	if err != nil || !reflect.DeepEqual(args, []string{"kill"}) {
		t.Fatalf("composeKillArgs(empty) = %#v, %v", args, err)
	}
	args, err = composeKillArgs(" SIGTERM ")
	if err != nil || !reflect.DeepEqual(args, []string{"kill", "--signal", "SIGTERM"}) {
		t.Fatalf("composeKillArgs(SIGTERM) = %#v, %v", args, err)
	}
	if _, err := composeKillArgs("bad signal"); err == nil {
		t.Fatal("expected invalid signal error")
	}
}
