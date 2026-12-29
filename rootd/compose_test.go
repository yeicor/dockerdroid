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
	if got := composeStatus(0, 0); got != "stopped" {
		t.Fatalf("empty status = %q", got)
	}
	if got := composeStatus(2, 2); got != "running" {
		t.Fatalf("full status = %q", got)
	}
	if got := composeStatus(1, 2); got != "partial" {
		t.Fatalf("partial status = %q", got)
	}
	if got := composeStatus(0, 2); got != "stopped" {
		t.Fatalf("stopped status = %q", got)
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

func TestComposeProjectViewSortsServices(t *testing.T) {
	summary := &composeProjectSummary{
		project:    composeProject{Name: "demo", Managed: true},
		running:    1,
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
		Total:      2,
		Services:   []string{"api", "web"},
		UpdatedAt:  1234,
	}
	if !reflect.DeepEqual(got, want) {
		t.Fatalf("view() = %#v, want %#v", got, want)
	}
}
