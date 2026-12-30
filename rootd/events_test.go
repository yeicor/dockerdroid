package main

import (
	"net/url"
	"reflect"
	"strings"
	"testing"
	"time"
)

func TestParseEventsQueryDefaultsAndValidation(t *testing.T) {
	now := time.Unix(1_800_000_000, 0)
	since, limit, err := parseEventsQuery(url.Values{}, now)
	if err != nil {
		t.Fatalf("default query error: %v", err)
	}
	if since != now.Unix()-int64(defaultEventsWindow/time.Second) {
		t.Fatalf("default since = %d", since)
	}
	if limit != defaultEventsLimit {
		t.Fatalf("default limit = %d, want %d", limit, defaultEventsLimit)
	}

	since, limit, err = parseEventsQuery(url.Values{
		"since": {"1799996400"},
		"limit": {"25"},
	}, now)
	if err != nil {
		t.Fatalf("explicit query error: %v", err)
	}
	if since != 1_799_996_400 || limit != 25 {
		t.Fatalf("explicit query = since %d limit %d", since, limit)
	}

	// Older windows are capped to the maximum retained window; future timestamps
	// are clamped to the current time so Docker receives a valid range.
	minSince := now.Unix() - int64(maxEventsWindow/time.Second)
	since, _, err = parseEventsQuery(url.Values{"since": {"1"}}, now)
	if err != nil {
		t.Fatalf("old since error: %v", err)
	}
	if since != minSince {
		t.Fatalf("old since = %d, want clamp %d", since, minSince)
	}
	since, _, err = parseEventsQuery(url.Values{"since": {"1900000000"}}, now)
	if err != nil {
		t.Fatalf("future since error: %v", err)
	}
	if since != now.Unix() {
		t.Fatalf("future since = %d, want %d", since, now.Unix())
	}

	for _, bad := range []url.Values{
		{"limit": {"0"}},
		{"limit": {"501"}},
		{"limit": {"abc"}},
		{"since": {"-5"}},
		{"since": {"yesterday"}},
	} {
		if _, _, err := parseEventsQuery(bad, now); err == nil {
			t.Fatalf("parseEventsQuery(%v) expected error", bad)
		}
	}
}

func TestMapDockerEvent(t *testing.T) {
	raw := dockerEventWire{
		Type:     "container",
		Action:   "die",
		Scope:    "local",
		Time:     1_800_000_000,
		TimeNano: 1_800_000_000_123_456_789,
	}
	raw.Actor.ID = "abcdef0123456789"
	raw.Actor.Attributes = map[string]string{
		"name":                           "web",
		"image":                          "ghcr.io/example/web:2.4",
		"exitCode":                       "0",
		"signal":                         "TERM",
		"com.docker.compose.project":     "demo-app",
		"com.docker.compose.service":     "web",
		"org.opencontainers.image.title": "should not leak",
		"empty":                          "",
	}
	got, ok := mapDockerEvent(raw)
	if !ok {
		t.Fatal("mapDockerEvent returned ok=false")
	}
	if got.Type != "container" || got.Action != "die" || got.ActorName != "web" ||
		got.ActorID != "abcdef0123456789" || got.Image != "ghcr.io/example/web:2.4" {
		t.Fatalf("unexpected event mapping: %#v", got)
	}
	if got.Time != 1_800_000_000 || got.TimeNano != 1_800_000_000_123_456_789 {
		t.Fatalf("unexpected times: %#v", got)
	}
	wantAttrs := map[string]string{
		"name":                       "web",
		"image":                      "ghcr.io/example/web:2.4",
		"exitCode":                   "0",
		"signal":                     "TERM",
		"com.docker.compose.project": "demo-app",
		"com.docker.compose.service": "web",
	}
	if !reflect.DeepEqual(got.Attributes, wantAttrs) {
		t.Fatalf("attributes = %#v, want %#v", got.Attributes, wantAttrs)
	}

	// Legacy status-only payloads and image-name fallbacks still map.
	legacy := dockerEventWire{Status: "pull", Time: 100}
	legacy.Actor.Attributes = map[string]string{"name": "alpine:3.20"}
	got, ok = mapDockerEvent(legacy)
	if !ok || got.Action != "pull" || got.ActorName != "alpine:3.20" || got.TimeNano != 100*int64(time.Second) {
		t.Fatalf("legacy mapping = %#v (ok=%v)", got, ok)
	}

	if _, ok := mapDockerEvent(dockerEventWire{}); ok {
		t.Fatal("empty event should be skipped")
	}
}

func TestParseDockerEventsKeepsNewestAndSortsDescending(t *testing.T) {
	stream := strings.Join([]string{
		`{"Type":"container","Action":"create","Actor":{"ID":"a","Attributes":{"name":"web","image":"web:1"}},"scope":"local","time":100,"timeNano":100000000000}`,
		`{"Type":"container","Action":"start","Actor":{"ID":"a","Attributes":{"name":"web","image":"web:1"}},"scope":"local","time":200,"timeNano":200000000000}`,
		`{"Type":"image","Action":"pull","Actor":{"ID":"sha256:abc","Attributes":{"name":"alpine:3.20"}},"time":150,"timeNano":150000000000}`,
		`{"Type":"volume","Action":"create","Actor":{"ID":"vol","Attributes":{"name":"data"}},"time":300,"timeNano":300000000000}`,
	}, "\n")
	events, err := parseDockerEvents(strings.NewReader(stream), 2)
	if err != nil {
		t.Fatalf("parseDockerEvents error: %v", err)
	}
	if len(events) != 2 {
		t.Fatalf("got %d events, want 2: %#v", len(events), events)
	}
	if events[0].Action != "create" || events[0].Type != "volume" {
		t.Fatalf("newest event = %#v", events[0])
	}
	if events[1].Action != "pull" || events[1].Type != "image" {
		t.Fatalf("second event = %#v", events[1])
	}

	empty, err := parseDockerEvents(strings.NewReader(""), 10)
	if err != nil || len(empty) != 0 {
		t.Fatalf("empty stream = %#v, err=%v", empty, err)
	}
}
