package main

import (
	"net/http"
	"net/url"
	"sort"
	"strings"
	"time"
)

type volumeInfo struct {
	Name       string            `json:"name"`
	Driver     string            `json:"driver"`
	Mountpoint string            `json:"mountpoint"`
	CreatedAt  string            `json:"createdAt"`
	Labels     map[string]string `json:"labels"`
	Project    string            `json:"project"`
	InUse      bool              `json:"inUse"`
	UsedBy     []string          `json:"usedBy"`
}

func (b *bridge) registerResourceRoutes(mux *http.ServeMux) {
	mux.HandleFunc("GET /v1/volumes", b.handleVolumesList)
	mux.HandleFunc("DELETE /v1/volumes/{name}", b.handleVolumeRemove)
	mux.HandleFunc("POST /v1/volumes/prune", b.handleVolumesPrune)
}

func extractVolumeUsage(items []map[string]any) map[string][]string {
	used := map[string][]string{}
	seen := map[string]map[string]bool{}
	for _, item := range items {
		name := ""
		if names := stringSlice(item["Names"]); len(names) > 0 {
			name = strings.TrimPrefix(names[0], "/")
		}
		if name == "" {
			id := asString(item["Id"])
			if len(id) > 12 {
				id = id[:12]
			}
			name = id
		}
		if name == "" {
			continue
		}
		for _, raw := range asSlice(item["Mounts"]) {
			mount := asMap(raw)
			if mount == nil || asString(mount["Type"]) != "volume" {
				continue
			}
			volume := asString(mount["Name"])
			if volume == "" {
				continue
			}
			if seen[volume] == nil {
				seen[volume] = map[string]bool{}
			}
			if !seen[volume][name] {
				seen[volume][name] = true
				used[volume] = append(used[volume], name)
			}
		}
	}
	for volume := range used {
		sort.Strings(used[volume])
	}
	return used
}

func (b *bridge) volumeUsage() map[string][]string {
	items, err := b.d.listContainers(true)
	if err != nil {
		return map[string][]string{}
	}
	return extractVolumeUsage(items)
}

func (b *bridge) handleVolumesList(w http.ResponseWriter, r *http.Request) {
	var resp struct {
		Volumes []map[string]any `json:"Volumes"`
	}
	if _, _, err := b.d.doJSON(15*time.Second, "GET", "/volumes", nil, &resp); err != nil {
		writeDockerErr(w, err)
		return
	}
	used := b.volumeUsage()
	out := make([]volumeInfo, 0, len(resp.Volumes))
	for _, raw := range resp.Volumes {
		name := asString(raw["Name"])
		if name == "" {
			continue
		}
		labels := stringMap(raw["Labels"])
		driver := asString(raw["Driver"])
		if driver == "" {
			driver = "local"
		}
		usedBy := used[name]
		if usedBy == nil {
			usedBy = []string{}
		}
		out = append(out, volumeInfo{
			Name:       name,
			Driver:     driver,
			Mountpoint: asString(raw["Mountpoint"]),
			CreatedAt:  asString(raw["CreatedAt"]),
			Labels:     labels,
			Project:    labels["com.docker.compose.project"],
			InUse:      len(usedBy) > 0,
			UsedBy:     usedBy,
		})
	}
	sort.Slice(out, func(i, j int) bool { return strings.ToLower(out[i].Name) < strings.ToLower(out[j].Name) })
	writeJSON(w, http.StatusOK, map[string]any{"volumes": out})
}

func (b *bridge) handleVolumeRemove(w http.ResponseWriter, r *http.Request) {
	name := r.PathValue("name")
	if !volumeNameRe.MatchString(name) {
		writeErr(w, http.StatusBadRequest, "invalid volume name")
		return
	}
	force := "0"
	if r.URL.Query().Get("force") == "1" || r.URL.Query().Get("force") == "true" {
		force = "1"
	}
	path := "/volumes/" + url.PathEscape(name) + "?force=" + force
	if _, _, err := b.d.doJSON(60*time.Second, "DELETE", path, nil, nil); err != nil {
		if isDockerStatus(err, http.StatusNotFound) {
			writeErr(w, http.StatusNotFound, "volume not found")
			return
		}
		writeDockerErr(w, err)
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{"ok": true})
}

func (b *bridge) handleVolumesPrune(w http.ResponseWriter, r *http.Request) {
	var resp struct {
		VolumesDeleted []string `json:"VolumesDeleted"`
		SpaceReclaimed uint64   `json:"SpaceReclaimed"`
	}
	if _, _, err := b.d.doJSON(120*time.Second, "POST", "/volumes/prune?filters=%7B%7D", nil, &resp); err != nil {
		writeDockerErr(w, err)
		return
	}
	deleted := resp.VolumesDeleted
	if deleted == nil {
		deleted = []string{}
	}
	writeJSON(w, http.StatusOK, map[string]any{
		"deleted":        deleted,
		"reclaimedBytes": int64(resp.SpaceReclaimed),
	})
}
