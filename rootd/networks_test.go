package main

import (
	"reflect"
	"strings"
	"testing"
)

func TestNormalizeCreateNetworkRequest(t *testing.T) {
	got, err := normalizeCreateNetworkRequest(createNetworkRequest{Name: "  app-net  "})
	if err != nil {
		t.Fatalf("unexpected error: %v", err)
	}
	if got.Name != "app-net" || got.Driver != "bridge" {
		t.Fatalf("defaults = %#v", got)
	}
	got, err = normalizeCreateNetworkRequest(createNetworkRequest{
		Name:       "app-net",
		Driver:     "BRIDGE",
		Subnet:     "172.20.0.0/16",
		Gateway:    "172.20.0.1",
		Internal:   true,
		Attachable: true,
	})
	if err != nil {
		t.Fatalf("unexpected error: %v", err)
	}
	if got.Subnet != "172.20.0.0/16" || got.Driver != "bridge" {
		t.Fatalf("normalized = %#v", got)
	}

	bad := []createNetworkRequest{
		{Name: ""},
		{Name: "-bad"},
		{Name: "bridge"},
		{Name: "app", Driver: "host"},
		{Name: "app", IPv6: true},
		{Name: "app", Gateway: "172.20.0.1"},
		{Name: "app", Subnet: "10.0.0.0/16"},
		{Name: "app", Subnet: "172.20.1.4/16"},
		{Name: "app", Subnet: "172.20.0.0/12"},
		{Name: "app", Subnet: "172.20.0.0/31"},
		{Name: "app", Subnet: "not-a-cidr"},
		{Name: "app", Subnet: "172.20.0.0/16", Gateway: "172.21.0.1"},
		{Name: "app", Subnet: "172.20.0.0/24", Gateway: "172.20.0.0"},
		{Name: "app", Subnet: "172.20.0.0/24", Gateway: "172.20.0.255"},
		{Name: "app", Subnet: "172.20.0.0/24", Gateway: "fd00::1"},
	}
	for _, req := range bad {
		if _, err := normalizeCreateNetworkRequest(req); err == nil {
			t.Fatalf("expected error for %#v", req)
		}
	}
}

func TestValidateContainerSubnet(t *testing.T) {
	got, err := validateContainerSubnet("172.16.0.0/16")
	if err != nil || got != "172.16.0.0/16" {
		t.Fatalf("validateContainerSubnet() = %q, %v", got, err)
	}
	if _, err := validateContainerSubnet("192.168.1.0/24"); err == nil || !strings.Contains(err.Error(), containerCIDR) {
		t.Fatalf("expected container CIDR error, got %v", err)
	}
}

func TestMapNetworkFromRaw(t *testing.T) {
	raw := map[string]any{
		"Id":         "net-id",
		"Name":       "demo_default",
		"Driver":     "bridge",
		"Scope":      "local",
		"Created":    "2026-01-02T03:04:05Z",
		"Internal":   true,
		"Attachable": true,
		"IPAM": map[string]any{
			"Config": []any{
				map[string]any{"Subnet": "172.20.0.0/16", "Gateway": "172.20.0.1"},
				map[string]any{"Subnet": "172.21.0.0/16"},
				map[string]any{},
			},
		},
		"Containers": map[string]any{
			"bbbb": map[string]any{"Name": "web", "IPv4Address": "172.20.0.2/16"},
			"aaaa": map[string]any{"Name": "api", "IPv4Address": "172.20.0.3/16", "IPv6Address": "", "Aliases": []any{"api", "api.local"}},
		},
		"Labels": map[string]any{
			"com.docker.compose.project": "demo",
			"custom":                     "yes",
		},
		"Options": map[string]any{"com.docker.network.bridge.name": "br-demo"},
	}
	got := mapNetworkFromRaw(raw)
	if got.ID != "net-id" || got.Name != "demo_default" || got.Driver != "bridge" ||
		got.Scope != "local" || got.CreatedAt != "2026-01-02T03:04:05Z" ||
		!got.Internal || !got.Attachable || got.Builtin {
		t.Fatalf("network = %#v", got)
	}
	wantIPAM := []networkIPAMConfig{
		{Subnet: "172.20.0.0/16", Gateway: "172.20.0.1"},
		{Subnet: "172.21.0.0/16"},
	}
	if !reflect.DeepEqual(got.IPAM, wantIPAM) {
		t.Fatalf("ipam = %#v", got.IPAM)
	}
	if len(got.Endpoints) != 2 || got.Endpoints[0].Name != "api" ||
		got.Endpoints[0].IPv4 != "172.20.0.3" || got.Endpoints[1].Name != "web" ||
		!reflect.DeepEqual(got.Endpoints[0].Aliases, []string{"api", "api.local"}) {
		t.Fatalf("endpoints = %#v", got.Endpoints)
	}
	if !reflect.DeepEqual(got.UsedBy, []string{"api", "web"}) || got.Project != "demo" ||
		got.Labels["custom"] != "yes" || got.Options["com.docker.network.bridge.name"] != "br-demo" {
		t.Fatalf("network metadata = %#v", got)
	}

	bridge := mapNetworkFromRaw(map[string]any{
		"Name": "bridge",
		"IPAM": map[string]any{"Config": []any{}},
	})
	if !bridge.Builtin || bridge.Endpoints == nil || bridge.UsedBy == nil ||
		bridge.IPAM == nil || bridge.Options == nil || bridge.Labels == nil {
		t.Fatalf("builtin network defaults = %#v", bridge)
	}
}

func TestNormalizeNetworkEndpointRequest(t *testing.T) {
	got, err := normalizeNetworkEndpointRequest(networkEndpointRequest{
		Container:   "  web  ",
		IPv4Address: " 172.20.0.9 ",
		Force:       true,
	})
	if err != nil {
		t.Fatalf("unexpected error: %v", err)
	}
	if got.Container != "web" || got.IPv4Address != "172.20.0.9" || !got.Force {
		t.Fatalf("normalized = %#v", got)
	}
	bad := []networkEndpointRequest{
		{Container: ""},
		{Container: "-bad"},
		{Container: "web", IPv4Address: "not-an-ip"},
		{Container: "web", IPv4Address: "fd00::1"},
	}
	for _, req := range bad {
		if _, err := normalizeNetworkEndpointRequest(req); err == nil {
			t.Fatalf("expected error for %#v", req)
		}
	}
}

func TestSortNetworks(t *testing.T) {
	items := []networkInfo{
		{Name: "zeta"},
		{Name: "none"},
		{Name: "bridge"},
		{Name: "Alpha"},
		{Name: "host"},
	}
	sortNetworks(items)
	got := make([]string, len(items))
	for i, item := range items {
		got[i] = item.Name
	}
	want := []string{"bridge", "host", "none", "Alpha", "zeta"}
	if !reflect.DeepEqual(got, want) {
		t.Fatalf("sortNetworks() names = %#v, want %#v", got, want)
	}
}
