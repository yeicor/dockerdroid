package main

import (
	"reflect"
	"testing"
)

func TestParsePortMappings(t *testing.T) {
	exposed, bindings, err := parsePortMappings([]string{
		"8080:80",
		"127.0.0.1:8443:443/udp",
		"[::1]:9000:9000/tcp",
		"127.0.0.2:8081:81",
	})
	if err != nil {
		t.Fatalf("unexpected error: %v", err)
	}
	wantExposed := map[string]struct{}{
		"80/tcp":   {},
		"443/udp":  {},
		"9000/tcp": {},
		"81/tcp":   {},
	}
	if !reflect.DeepEqual(exposed, wantExposed) {
		t.Fatalf("exposed = %#v", exposed)
	}
	wantBindings := map[string][]map[string]string{
		"80/tcp":   {{"HostIp": "", "HostPort": "8080"}},
		"443/udp":  {{"HostIp": "127.0.0.1", "HostPort": "8443"}},
		"9000/tcp": {{"HostIp": "::1", "HostPort": "9000"}},
		"81/tcp":   {{"HostIp": "127.0.0.2", "HostPort": "8081"}},
	}
	if !reflect.DeepEqual(bindings, wantBindings) {
		t.Fatalf("bindings = %#v", bindings)
	}
}

func TestParsePortMappingsRejectsInvalid(t *testing.T) {
	cases := [][]string{
		{""},
		{"80"},
		{"8080:"},
		{":80"},
		{"0:80"},
		{"8080:0"},
		{"70000:80"},
		{"8080:70000"},
		{"8080:80/http"},
		{"8080:80/tcp/extra"},
		{"abc:80"},
		{"8080:abc"},
		{"127.0.0.1::80"},
		{"::1:8080:80"},
		{"[::1]8080:80"},
		{"[not-an-ip]:8080:80"},
		{"/:80"},
		{"8080:80", "8443:80"},
		{"8080:80", "8080:81"},
		{"8080:80", "0.0.0.0:8080:81"},
		{"127.0.0.1:8080:80", "8080:81"},
		{"8080:80", "0.0.0.0:8080:81"},
	}
	for _, specs := range cases {
		if _, _, err := parsePortMappings(specs); err == nil {
			t.Fatalf("expected error for %#v", specs)
		}
	}
}
