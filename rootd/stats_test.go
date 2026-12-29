package main

import (
	"reflect"
	"testing"
)

func TestMapContainerStats(t *testing.T) {
	raw := map[string]any{
		"cpu_stats": map[string]any{
			"cpu_usage":        map[string]any{"total_usage": float64(120), "percpu_usage": []any{float64(40), float64(80)}},
			"system_cpu_usage": float64(1100),
			"online_cpus":      float64(2),
		},
		"precpu_stats": map[string]any{
			"cpu_usage":        map[string]any{"total_usage": float64(100)},
			"system_cpu_usage": float64(1000),
		},
		"memory_stats": map[string]any{
			"usage": float64(2048),
			"limit": float64(8192),
			"stats": map[string]any{"inactive_file": float64(512)},
		},
		"networks": map[string]any{
			"eth0": map[string]any{"rx_bytes": float64(1000), "tx_bytes": float64(2000)},
			"eth1": map[string]any{"rx_bytes": float64(50), "tx_bytes": float64(75)},
		},
		"blkio_stats": map[string]any{
			"io_service_bytes_recursive": []any{
				map[string]any{"op": "Read", "value": float64(4096)},
				map[string]any{"op": "Write", "value": float64(1024)},
				map[string]any{"op": "read", "value": float64(96)},
			},
		},
		"pids_stats": map[string]any{"current": float64(3)},
	}
	got := mapContainerStats(raw)
	want := containerStats{
		CPUPercent:    40,
		MemoryUsage:   1536,
		MemoryLimit:   8192,
		MemoryPercent: 18.75,
		NetworkRx:     1050,
		NetworkTx:     2075,
		BlockRead:     4192,
		BlockWrite:    1024,
		PIDs:          3,
	}
	if !reflect.DeepEqual(got, want) {
		t.Fatalf("mapContainerStats() = %#v, want %#v", got, want)
	}
}

func TestMapContainerStatsEdgeCases(t *testing.T) {
	zero := mapContainerStats(map[string]any{})
	if zero != (containerStats{}) {
		t.Fatalf("empty stats = %#v", zero)
	}
	cgroupV1 := mapContainerStats(map[string]any{
		"cpu_stats": map[string]any{
			"cpu_usage":        map[string]any{"total_usage": float64(10)},
			"system_cpu_usage": float64(20),
		},
		"memory_stats": map[string]any{
			"usage": float64(1024),
			"limit": float64(4096),
			"stats": map[string]any{"cache": float64(256), "inactive_file": float64(2048)},
		},
	})
	if cgroupV1.MemoryUsage != 768 || cgroupV1.MemoryPercent != 18.75 {
		t.Fatalf("cgroup v1 stats = %#v", cgroupV1)
	}
	noCache := mapContainerStats(map[string]any{
		"memory_stats": map[string]any{
			"usage": float64(1024),
			"limit": float64(4096),
			"stats": map[string]any{"cache": float64(2048)},
		},
	})
	if noCache.MemoryUsage != 1024 {
		t.Fatalf("cache larger than usage should not subtract: %#v", noCache)
	}
}

func TestMapContainerTop(t *testing.T) {
	got := mapContainerTop(map[string]any{
		"Titles": []any{"UID", "PID", "CMD"},
		"Processes": []any{
			[]any{"root", "1", "sleep 300"},
			[]any{"root", "7"},
		},
	})
	want := containerProcessList{
		Titles: []string{"UID", "PID", "CMD"},
		Processes: [][]string{
			{"root", "1", "sleep 300"},
			{"root", "7"},
		},
	}
	if !reflect.DeepEqual(got, want) {
		t.Fatalf("mapContainerTop() = %#v, want %#v", got, want)
	}
	empty := mapContainerTop(map[string]any{})
	if empty.Titles == nil || empty.Processes == nil || len(empty.Titles) != 0 || len(empty.Processes) != 0 {
		t.Fatalf("empty top = %#v", empty)
	}
}
