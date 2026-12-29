package main

import (
	"reflect"
	"testing"
)

func TestExtractVolumeUsage(t *testing.T) {
	items := []map[string]any{
		{
			"Id":    "aaaaaaaaaaaaaaaaaaaa",
			"Names": []any{"/web"},
			"Mounts": []any{
				map[string]any{"Type": "volume", "Name": "data", "Destination": "/data"},
				map[string]any{"Type": "volume", "Name": "data", "Destination": "/other"},
				map[string]any{"Type": "bind", "Name": "", "Source": "/host"},
			},
		},
		{
			"Id":    "bbbbbbbbbbbbbbbbbbbb",
			"Names": []any{"/db"},
			"Mounts": []any{
				map[string]any{"Type": "volume", "Name": "data"},
				map[string]any{"Type": "volume", "Name": "cache"},
			},
		},
		{
			"Id": "cccccccccccccccccccc",
		},
	}
	got := extractVolumeUsage(items)
	want := map[string][]string{
		"data":  {"db", "web"},
		"cache": {"db"},
	}
	if !reflect.DeepEqual(got, want) {
		t.Fatalf("extractVolumeUsage() = %#v, want %#v", got, want)
	}
}

func TestContainerPorts(t *testing.T) {
	list := containerPortsFromList([]any{
		map[string]any{"PrivatePort": float64(80), "PublicPort": float64(8080), "Type": "tcp", "IP": "0.0.0.0"},
		map[string]any{"PrivatePort": float64(53), "Type": "udp"},
		map[string]any{"PrivatePort": float64(9000), "PublicPort": float64(9000), "Type": "tcp", "IP": "127.0.0.1"},
	})
	wantList := []string{"127.0.0.1:9000->9000/tcp", "53/udp", "8080->80/tcp"}
	if !reflect.DeepEqual(list, wantList) {
		t.Fatalf("containerPortsFromList() = %#v, want %#v", list, wantList)
	}
	inspect := containerPortsFromInspect(map[string]any{
		"NetworkSettings": map[string]any{
			"Ports": map[string]any{
				"80/tcp": []any{
					map[string]any{"HostIp": "0.0.0.0", "HostPort": "8080"},
				},
				"443/tcp": nil,
			},
		},
	})
	wantInspect := []string{"443/tcp", "8080->80/tcp"}
	if !reflect.DeepEqual(inspect, wantInspect) {
		t.Fatalf("containerPortsFromInspect() = %#v, want %#v", inspect, wantInspect)
	}
}

func TestContainerMounts(t *testing.T) {
	got := containerMounts([]any{
		map[string]any{
			"Type": "bind", "Source": "/host", "Destination": "/data",
			"Mode": "ro", "RW": false,
		},
	})
	want := []map[string]any{{
		"type": "bind", "name": "", "source": "/host", "destination": "/data",
		"mode": "ro", "rw": false,
	}}
	if !reflect.DeepEqual(got, want) {
		t.Fatalf("containerMounts() = %#v, want %#v", got, want)
	}
}
