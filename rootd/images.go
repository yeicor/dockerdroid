package main

import (
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"regexp"
	"sort"
	"strings"
	"time"
)

var imageTagPartRe = regexp.MustCompile(`^[A-Za-z0-9_][A-Za-z0-9_.-]{0,127}$`)

type imageConfigSummary struct {
	Entrypoint   []string          `json:"entrypoint"`
	Cmd          []string          `json:"cmd"`
	WorkingDir   string            `json:"workingDir"`
	User         string            `json:"user"`
	ExposedPorts []string          `json:"exposedPorts"`
	Labels       map[string]string `json:"labels"`
}

type imageDetail struct {
	ID           string             `json:"id"`
	RepoTags     []string           `json:"repoTags"`
	RepoDigests  []string           `json:"repoDigests"`
	Created      string             `json:"created"`
	Size         int64              `json:"size"`
	Architecture string             `json:"architecture"`
	OS           string             `json:"os"`
	Variant      string             `json:"variant"`
	Author       string             `json:"author"`
	Comment      string             `json:"comment"`
	Config       imageConfigSummary `json:"config"`
}

func (b *bridge) registerImageRoutes(mux *http.ServeMux) {
	mux.HandleFunc("GET /v1/images/inspect", b.handleImageInspect)
	mux.HandleFunc("POST /v1/images/tag", b.handleImageTag)
	mux.HandleFunc("POST /v1/images/prune", b.handleImagePrune)
}

func mapImagePruneResult(raw map[string]any) ([]string, int64) {
	deleted := make([]string, 0)
	seen := map[string]bool{}
	for _, entry := range asSlice(raw["ImagesDeleted"]) {
		m := asMap(entry)
		if m == nil {
			continue
		}
		ref := asString(m["Untagged"])
		if ref == "" {
			ref = asString(m["Deleted"])
		}
		if ref == "" || seen[ref] {
			continue
		}
		seen[ref] = true
		deleted = append(deleted, ref)
	}
	return deleted, int64(asNum(raw["SpaceReclaimed"]))
}

func (b *bridge) handleImagePrune(w http.ResponseWriter, r *http.Request) {
	var req struct {
		DanglingOnly *bool `json:"danglingOnly"`
	}
	if err := json.NewDecoder(r.Body).Decode(&req); err != nil && err != io.EOF {
		writeErr(w, http.StatusBadRequest, "invalid JSON body: "+err.Error())
		return
	}
	danglingOnly := true
	if req.DanglingOnly != nil {
		danglingOnly = *req.DanglingOnly
	}
	filters := `{"dangling":{"false":true}}`
	if danglingOnly {
		filters = `{"dangling":{"true":true}}`
	}
	q := url.Values{}
	q.Set("filters", filters)
	var raw map[string]any
	if _, _, err := b.d.doJSON(300*time.Second, "POST", "/images/prune?"+q.Encode(), nil, &raw); err != nil {
		writeDockerErr(w, err)
		return
	}
	deleted, reclaimed := mapImagePruneResult(raw)
	writeJSON(w, http.StatusOK, map[string]any{
		"deleted":        deleted,
		"reclaimedBytes": reclaimed,
		"danglingOnly":   danglingOnly,
	})
}

func splitImageTagTarget(target string) (repo, tag string, err error) {
	target = strings.TrimSpace(target)
	if target == "" {
		return "", "", fmt.Errorf("target image reference is required")
	}
	if strings.Contains(target, "@") {
		return "", "", fmt.Errorf("target must be a repository tag, not a digest")
	}
	if strings.ContainsAny(target, " \t\r\n") {
		return "", "", fmt.Errorf("target image reference must not contain whitespace")
	}
	lastSlash := strings.LastIndex(target, "/")
	lastColon := strings.LastIndex(target, ":")
	if lastColon > lastSlash {
		repo = strings.TrimSpace(target[:lastColon])
		tag = target[lastColon+1:]
		if tag == "" {
			return "", "", fmt.Errorf("target tag is empty")
		}
	} else {
		repo = target
		tag = "latest"
	}
	if repo == "" {
		return "", "", fmt.Errorf("target repository is required")
	}
	if strings.HasPrefix(repo, "/") || strings.HasSuffix(repo, "/") || strings.Contains(repo, "//") {
		return "", "", fmt.Errorf("invalid target repository: %s", repo)
	}
	parts := strings.Split(repo, "/")
	if strings.Contains(parts[0], ":") {
		port := strings.SplitN(parts[0], ":", 2)[1]
		if len(parts) < 2 || port == "" {
			return "", "", fmt.Errorf("invalid target repository: %s", repo)
		}
		for _, c := range port {
			if c < '0' || c > '9' {
				return "", "", fmt.Errorf("invalid target repository: %s", repo)
			}
		}
	}
	for i, part := range parts {
		if part == "" || (i > 0 && strings.Contains(part, ":")) {
			return "", "", fmt.Errorf("invalid target repository: %s", repo)
		}
	}
	if !imageTagPartRe.MatchString(tag) {
		return "", "", fmt.Errorf("invalid target tag: %s", tag)
	}
	return repo, tag, nil
}

func mapImageDetailFromInspect(raw map[string]any) imageDetail {
	cfg := asMap(raw["Config"])
	if cfg == nil {
		cfg = map[string]any{}
	}
	exposed := make([]string, 0)
	for port := range asMap(cfg["ExposedPorts"]) {
		exposed = append(exposed, port)
	}
	sort.Strings(exposed)
	created := asString(raw["Created"])
	if created == "" {
		created = unixToRFC3339(raw["Created"])
	}
	tags := stringSlice(raw["RepoTags"])
	if tags == nil {
		tags = []string{}
	}
	digests := stringSlice(raw["RepoDigests"])
	if digests == nil {
		digests = []string{}
	}
	entrypoint := stringSlice(cfg["Entrypoint"])
	if entrypoint == nil {
		entrypoint = []string{}
	}
	cmd := stringSlice(cfg["Cmd"])
	if cmd == nil {
		cmd = []string{}
	}
	labels := stringMap(cfg["Labels"])
	if labels == nil {
		labels = map[string]string{}
	}
	return imageDetail{
		ID:           asString(raw["Id"]),
		RepoTags:     tags,
		RepoDigests:  digests,
		Created:      created,
		Size:         int64(asNum(raw["Size"])),
		Architecture: asString(raw["Architecture"]),
		OS:           asString(raw["Os"]),
		Variant:      asString(raw["Variant"]),
		Author:       asString(raw["Author"]),
		Comment:      asString(raw["Comment"]),
		Config: imageConfigSummary{
			Entrypoint:   entrypoint,
			Cmd:          cmd,
			WorkingDir:   asString(cfg["WorkingDir"]),
			User:         asString(cfg["User"]),
			ExposedPorts: exposed,
			Labels:       labels,
		},
	}
}

func (b *bridge) handleImageInspect(w http.ResponseWriter, r *http.Request) {
	ref := strings.TrimSpace(r.URL.Query().Get("ref"))
	if ref == "" {
		writeErr(w, http.StatusBadRequest, "image reference is required")
		return
	}
	var raw map[string]any
	if _, _, err := b.d.doJSON(10*time.Second, "GET", "/images/"+imagePath(ref)+"/json", nil, &raw); err != nil {
		if isDockerNotFound(err) {
			writeErr(w, http.StatusNotFound, "image not found")
			return
		}
		writeDockerErr(w, err)
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{"image": mapImageDetailFromInspect(raw)})
}

func (b *bridge) handleImageTag(w http.ResponseWriter, r *http.Request) {
	var req struct {
		Source string `json:"source"`
		Target string `json:"target"`
	}
	if err := json.NewDecoder(r.Body).Decode(&req); err != nil {
		writeErr(w, http.StatusBadRequest, "invalid JSON body: "+err.Error())
		return
	}
	source := strings.TrimSpace(req.Source)
	if source == "" {
		writeErr(w, http.StatusBadRequest, "source image reference is required")
		return
	}
	repo, tag, err := splitImageTagTarget(req.Target)
	if err != nil {
		writeErr(w, http.StatusBadRequest, err.Error())
		return
	}
	path := fmt.Sprintf("/images/%s/tag?repo=%s&tag=%s",
		imagePath(source), url.QueryEscape(repo), url.QueryEscape(tag))
	if _, _, err := b.d.doJSON(30*time.Second, "POST", path, nil, nil); err != nil {
		if isDockerNotFound(err) {
			writeErr(w, http.StatusNotFound, "source image not found")
			return
		}
		writeDockerErr(w, err)
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{"image": b.imageInfo(repo + ":" + tag)})
}
