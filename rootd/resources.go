package main

import (
	"encoding/json"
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
	Options    map[string]string `json:"options"`
	Scope      string            `json:"scope"`
	Project    string            `json:"project"`
	InUse      bool              `json:"inUse"`
	UsedBy     []string          `json:"usedBy"`
}

func (b *bridge) registerResourceRoutes(mux *http.ServeMux) {
	mux.HandleFunc("GET /v1/volumes", b.handleVolumesList)
	mux.HandleFunc("POST /v1/volumes", b.handleVolumeCreate)
	mux.HandleFunc("DELETE /v1/volumes/{name}", b.handleVolumeRemove)
	mux.HandleFunc("GET /v1/volumes/{name}/archive", b.handleVolumeArchiveGet)
	mux.HandleFunc("PUT /v1/volumes/{name}/archive", b.handleVolumeArchivePut)
	mux.HandleFunc("POST /v1/volumes/prune", b.handleVolumesPrune)
}

func volumeInfoFromRaw(raw map[string]any, usedBy []string) volumeInfo {
	labels := stringMap(raw["Labels"])
	driver := asString(raw["Driver"])
	if driver == "" {
		driver = "local"
	}
	if usedBy == nil {
		usedBy = []string{}
	}
	options := stringMap(raw["Options"])
	if options == nil {
		options = map[string]string{}
	}
	if labels == nil {
		labels = map[string]string{}
	}
	return volumeInfo{
		Name:       asString(raw["Name"]),
		Driver:     driver,
		Mountpoint: asString(raw["Mountpoint"]),
		CreatedAt:  asString(raw["CreatedAt"]),
		Labels:     labels,
		Options:    options,
		Scope:      asString(raw["Scope"]),
		Project:    labels["com.docker.compose.project"],
		InUse:      len(usedBy) > 0,
		UsedBy:     usedBy,
	}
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
		info := volumeInfoFromRaw(raw, used[asString(raw["Name"])])
		if info.Name == "" {
			continue
		}
		out = append(out, info)
	}
	sort.Slice(out, func(i, j int) bool { return strings.ToLower(out[i].Name) < strings.ToLower(out[j].Name) })
	writeJSON(w, http.StatusOK, map[string]any{"volumes": out})
}

func (b *bridge) handleVolumeCreate(w http.ResponseWriter, r *http.Request) {
	var req struct {
		Name    string            `json:"name"`
		Driver  string            `json:"driver"`
		Options map[string]string `json:"options"`
		Labels  map[string]string `json:"labels"`
	}
	if err := json.NewDecoder(r.Body).Decode(&req); err != nil {
		writeErr(w, http.StatusBadRequest, "invalid JSON body: "+err.Error())
		return
	}
	name := strings.TrimSpace(req.Name)
	if name == "" {
		writeErr(w, http.StatusBadRequest, "volume name is required")
		return
	}
	if !volumeNameRe.MatchString(name) {
		writeErr(w, http.StatusBadRequest, "volume name must start with a letter or digit and use letters, digits, '.', '-' or '_'")
		return
	}
	driver := strings.TrimSpace(req.Driver)
	if driver == "" {
		driver = "local"
	}
	options, err := normalizeKeyValues(req.Options)
	if err != nil {
		writeErr(w, http.StatusBadRequest, "options: "+err.Error())
		return
	}
	labels, err := normalizeKeyValues(req.Labels)
	if err != nil {
		writeErr(w, http.StatusBadRequest, "labels: "+err.Error())
		return
	}
	body := map[string]any{
		"Name":   name,
		"Driver": driver,
	}
	if len(options) > 0 {
		body["DriverOpts"] = options
	}
	if len(labels) > 0 {
		body["Labels"] = labels
	}
	var raw map[string]any
	if _, _, err := b.d.doJSON(60*time.Second, "POST", "/volumes/create", body, &raw); err != nil {
		if isDockerStatus(err, http.StatusConflict) {
			writeErr(w, http.StatusConflict, "volume already exists")
			return
		}
		writeDockerErr(w, err)
		return
	}
	info := volumeInfoFromRaw(raw, nil)
	if info.Name == "" {
		info.Name = name
	}
	writeJSON(w, http.StatusOK, map[string]any{"volume": info})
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
