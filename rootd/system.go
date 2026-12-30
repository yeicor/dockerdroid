package main

import (
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"time"
)

type systemUsage struct {
	LayersSize      int64 `json:"layersSize"`
	Images          int   `json:"images"`
	ImageBytes      int64 `json:"imageBytes"`
	Containers      int   `json:"containers"`
	ContainerBytes  int64 `json:"containerBytes"`
	Volumes         int   `json:"volumes"`
	VolumeBytes     int64 `json:"volumeBytes"`
	BuildCache      int   `json:"buildCache"`
	BuildCacheBytes int64 `json:"buildCacheBytes"`
}

func (b *bridge) registerSystemRoutes(mux *http.ServeMux) {
	mux.HandleFunc("GET /v1/system/df", b.handleSystemDf)
	mux.HandleFunc("POST /v1/build/prune", b.handleBuildPrune)
	mux.HandleFunc("POST /v1/containers/prune", b.handleContainersPrune)
}

func mapSystemUsage(raw map[string]any) systemUsage {
	usage := systemUsage{
		LayersSize: int64(asNum(raw["LayersSize"])),
	}
	images := asSlice(raw["Images"])
	usage.Images = len(images)
	for _, entry := range images {
		item := asMap(entry)
		if item == nil {
			continue
		}
		if size := int64(asNum(item["Size"])); size > 0 {
			usage.ImageBytes += size
		}
	}
	containers := asSlice(raw["Containers"])
	usage.Containers = len(containers)
	for _, entry := range containers {
		item := asMap(entry)
		if item == nil {
			continue
		}
		writable := int64(asNum(item["SizeRw"]))
		if writable > 0 {
			usage.ContainerBytes += writable
		}
	}
	volumes := asSlice(raw["Volumes"])
	usage.Volumes = len(volumes)
	for _, entry := range volumes {
		item := asMap(entry)
		if item == nil {
			continue
		}
		usageData := asMap(item["UsageData"])
		if usageData == nil {
			continue
		}
		if size := int64(asNum(usageData["Size"])); size > 0 {
			usage.VolumeBytes += size
		}
	}
	caches := asSlice(raw["BuildCache"])
	usage.BuildCache = len(caches)
	for _, entry := range caches {
		item := asMap(entry)
		if item == nil {
			continue
		}
		if size := int64(asNum(item["Size"])); size > 0 {
			usage.BuildCacheBytes += size
		}
	}
	return usage
}

func mapContainerPruneResult(raw map[string]any) ([]string, int64) {
	deleted := stringSlice(raw["ContainersDeleted"])
	if deleted == nil {
		deleted = []string{}
	}
	return deleted, int64(asNum(raw["SpaceReclaimed"]))
}

func (b *bridge) handleContainersPrune(w http.ResponseWriter, r *http.Request) {
	q := url.Values{}
	q.Set("filters", "{}")
	var raw map[string]any
	if _, _, err := b.d.doJSON(120*time.Second, "POST", "/containers/prune?"+q.Encode(), nil, &raw); err != nil {
		writeDockerErr(w, err)
		return
	}
	deleted, reclaimed := mapContainerPruneResult(raw)
	writeJSON(w, http.StatusOK, map[string]any{
		"deleted":        deleted,
		"reclaimedBytes": reclaimed,
	})
}

func (b *bridge) handleSystemDf(w http.ResponseWriter, r *http.Request) {
	var raw map[string]any
	if _, _, err := b.d.doJSON(60*time.Second, "GET", "/system/df", nil, &raw); err != nil {
		writeDockerErr(w, err)
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{"usage": mapSystemUsage(raw)})
}

func buildPruneFilters(all bool, keepStorageBytes int64) (string, error) {
	if keepStorageBytes < 0 {
		return "", fmt.Errorf("keep storage size cannot be negative")
	}
	filters := map[string]map[string]bool{}
	if all {
		filters["all"] = map[string]bool{"true": true}
	}
	if keepStorageBytes > 0 {
		filters["keep-storage"] = map[string]bool{fmt.Sprintf("%d", keepStorageBytes): true}
	}
	data, err := json.Marshal(filters)
	if err != nil {
		return "", err
	}
	return string(data), nil
}

func mapBuildPruneResult(raw map[string]any) ([]string, int64) {
	deleted := stringSlice(raw["CachesDeleted"])
	if deleted == nil {
		deleted = []string{}
	}
	return deleted, int64(asNum(raw["SpaceReclaimed"]))
}

func (b *bridge) handleBuildPrune(w http.ResponseWriter, r *http.Request) {
	var req struct {
		All              bool  `json:"all"`
		KeepStorageBytes int64 `json:"keepStorageBytes"`
	}
	if err := json.NewDecoder(r.Body).Decode(&req); err != nil && err != io.EOF {
		writeErr(w, http.StatusBadRequest, "invalid JSON body: "+err.Error())
		return
	}
	filters, err := buildPruneFilters(req.All, req.KeepStorageBytes)
	if err != nil {
		writeErr(w, http.StatusBadRequest, err.Error())
		return
	}
	q := url.Values{}
	q.Set("filters", filters)
	var raw map[string]any
	if _, _, err := b.d.doJSON(300*time.Second, "POST", "/build/prune?"+q.Encode(), nil, &raw); err != nil {
		writeDockerErr(w, err)
		return
	}
	deleted, reclaimed := mapBuildPruneResult(raw)
	writeJSON(w, http.StatusOK, map[string]any{
		"deleted":        deleted,
		"reclaimedBytes": reclaimed,
		"all":            req.All,
	})
}
