package main

import (
	"math"
	"net/http"
	"net/url"
	"strings"
	"time"
)

type containerStats struct {
	CPUPercent    float64 `json:"cpuPercent"`
	MemoryUsage   int64   `json:"memoryUsage"`
	MemoryLimit   int64   `json:"memoryLimit"`
	MemoryPercent float64 `json:"memoryPercent"`
	NetworkRx     int64   `json:"networkRx"`
	NetworkTx     int64   `json:"networkTx"`
	BlockRead     int64   `json:"blockRead"`
	BlockWrite    int64   `json:"blockWrite"`
	PIDs          int     `json:"pids"`
}

type containerProcessList struct {
	Titles    []string   `json:"titles"`
	Processes [][]string `json:"processes"`
}

func round2(v float64) float64 {
	if math.IsNaN(v) || math.IsInf(v, 0) {
		return 0
	}
	return math.Round(v*100) / 100
}

func statNumber(m map[string]any, key string) (float64, bool) {
	if m == nil {
		return 0, false
	}
	v, ok := m[key]
	if !ok || v == nil {
		return 0, false
	}
	return asNum(v), true
}

func mapContainerStats(raw map[string]any) containerStats {
	cpu := asMap(raw["cpu_stats"])
	pre := asMap(raw["precpu_stats"])
	cpuUsage := asMap(cpu["cpu_usage"])
	preUsage := asMap(pre["cpu_usage"])
	cpuDelta := asNum(cpuUsage["total_usage"]) - asNum(preUsage["total_usage"])
	systemDelta := asNum(cpu["system_cpu_usage"]) - asNum(pre["system_cpu_usage"])
	cpus := asNum(cpu["online_cpus"])
	if cpus <= 0 {
		cpus = float64(len(asSlice(cpuUsage["percpu_usage"])))
	}
	if cpus <= 0 {
		cpus = 1
	}
	cpuPercent := 0.0
	if cpuDelta > 0 && systemDelta > 0 {
		cpuPercent = cpuDelta / systemDelta * cpus * 100.0
	}

	mem := asMap(raw["memory_stats"])
	memStats := asMap(mem["stats"])
	memUsage := asNum(mem["usage"])
	if v, ok := statNumber(memStats, "total_inactive_file"); ok && v < memUsage {
		memUsage -= v
	} else if v, ok := statNumber(memStats, "inactive_file"); ok && v < memUsage {
		memUsage -= v
	} else if v, ok := statNumber(memStats, "cache"); ok && v < memUsage {
		memUsage -= v
	}
	memLimit := asNum(mem["limit"])
	memPercent := 0.0
	if memLimit > 0 {
		memPercent = memUsage / memLimit * 100.0
	}

	var netRx, netTx int64
	for _, rawNet := range asMap(raw["networks"]) {
		n := asMap(rawNet)
		netRx += int64(asNum(n["rx_bytes"]))
		netTx += int64(asNum(n["tx_bytes"]))
	}

	var blockRead, blockWrite int64
	blkio := asMap(raw["blkio_stats"])
	for _, rawEntry := range asSlice(blkio["io_service_bytes_recursive"]) {
		entry := asMap(rawEntry)
		op := strings.ToLower(asString(entry["op"]))
		switch op {
		case "read":
			blockRead += int64(asNum(entry["value"]))
		case "write":
			blockWrite += int64(asNum(entry["value"]))
		}
	}

	pids := 0
	if v, ok := statNumber(asMap(raw["pids_stats"]), "current"); ok && v > 0 {
		pids = int(v)
	}

	return containerStats{
		CPUPercent:    round2(cpuPercent),
		MemoryUsage:   int64(memUsage),
		MemoryLimit:   int64(memLimit),
		MemoryPercent: round2(memPercent),
		NetworkRx:     netRx,
		NetworkTx:     netTx,
		BlockRead:     blockRead,
		BlockWrite:    blockWrite,
		PIDs:          pids,
	}
}

func mapContainerTop(raw map[string]any) containerProcessList {
	titles := stringSlice(raw["Titles"])
	if titles == nil {
		titles = []string{}
	}
	processes := make([][]string, 0)
	for _, rawRow := range asSlice(raw["Processes"]) {
		row := make([]string, 0)
		for _, cell := range asSlice(rawRow) {
			if s, ok := cell.(string); ok {
				row = append(row, s)
			} else {
				row = append(row, "")
			}
		}
		processes = append(processes, row)
	}
	return containerProcessList{Titles: titles, Processes: processes}
}

func (b *bridge) handleContainerStats(w http.ResponseWriter, r *http.Request) {
	ref := r.PathValue("ref")
	var raw map[string]any
	if _, _, err := b.d.doJSON(20*time.Second, "GET", "/containers/"+url.PathEscape(ref)+"/stats?stream=false", nil, &raw); err != nil {
		writeDockerErr(w, err)
		return
	}
	stats := mapContainerStats(raw)
	if stats.PIDs == 0 {
		var top map[string]any
		if _, _, err := b.d.doJSON(5*time.Second, "GET", "/containers/"+url.PathEscape(ref)+"/top", nil, &top); err == nil {
			stats.PIDs = len(mapContainerTop(top).Processes)
		}
	}
	writeJSON(w, http.StatusOK, map[string]any{"stats": stats})
}

func (b *bridge) handleContainerTop(w http.ResponseWriter, r *http.Request) {
	ref := r.PathValue("ref")
	var raw map[string]any
	if _, _, err := b.d.doJSON(15*time.Second, "GET", "/containers/"+url.PathEscape(ref)+"/top", nil, &raw); err != nil {
		writeDockerErr(w, err)
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{"processes": mapContainerTop(raw)})
}
