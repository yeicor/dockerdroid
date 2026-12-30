package main

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"regexp"
	"sort"
	"strconv"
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
	mux.HandleFunc("GET /v1/images/history", b.handleImageHistory)
	mux.HandleFunc("GET /v1/images/search", b.handleImageSearch)
	mux.HandleFunc("POST /v1/images/tag", b.handleImageTag)
	mux.HandleFunc("GET /v1/images/save", b.handleImageSave)
	mux.HandleFunc("POST /v1/images/load", b.handleImagesLoad)
	mux.HandleFunc("POST /v1/images/import", b.handleImagesImport)
	mux.HandleFunc("POST /v1/images/prune", b.handleImagePrune)
	mux.HandleFunc("POST /v1/images/push", b.handleImagesPush)
}

const (
	maxImageLoadBytes       int64 = 4 << 30
	maxImageLoadOutputLines       = 200
)

func (b *bridge) handleImageSave(w http.ResponseWriter, r *http.Request) {
	ref := strings.TrimSpace(r.URL.Query().Get("ref"))
	if ref == "" {
		writeErr(w, http.StatusBadRequest, "image reference is required")
		return
	}
	ctx, cancel := context.WithTimeout(r.Context(), 15*time.Minute)
	defer cancel()
	resp, err := b.d.doRaw(ctx, "GET", "/images/"+imagePath(ref)+"/get", nil, nil)
	if err != nil {
		writeDockerErr(w, err)
		return
	}
	defer resp.Body.Close()
	if resp.StatusCode < 200 || resp.StatusCode >= 300 {
		data, _ := io.ReadAll(io.LimitReader(resp.Body, 16*1024))
		writeDockerErr(w, &dockerStatusError{Status: resp.StatusCode, Message: dockerErrorMessage(data, resp.StatusCode)})
		return
	}
	w.Header().Set("Content-Type", "application/x-tar")
	w.Header().Set("Content-Disposition", fmt.Sprintf(`attachment; filename="%s"`, archiveFileName("image", ref)))
	w.WriteHeader(http.StatusOK)
	_, _ = io.Copy(w, resp.Body)
}

func parseImageLoadStream(rd io.Reader) (string, []string, error) {
	dec := json.NewDecoder(rd)
	lines := make([]string, 0, 16)
	loaded := make([]string, 0, 4)
	seen := map[string]bool{}
	for {
		var ev map[string]any
		if err := dec.Decode(&ev); err != nil {
			if err == io.EOF {
				break
			}
			return strings.Join(lines, "\n"), loaded, fmt.Errorf("reading image load stream: %w", err)
		}
		if msg := asString(ev["error"]); msg != "" {
			return strings.Join(lines, "\n"), loaded, errors.New(msg)
		}
		if ed := asMap(ev["errorDetail"]); ed != nil {
			if msg := asString(ed["message"]); msg != "" {
				return strings.Join(lines, "\n"), loaded, errors.New(msg)
			}
		}
		stream := strings.TrimSpace(asString(ev["stream"]))
		if stream == "" {
			continue
		}
		for _, rawLine := range strings.Split(stream, "\n") {
			line := strings.TrimSpace(rawLine)
			if line == "" {
				continue
			}
			if len(lines) < maxImageLoadOutputLines && (len(lines) == 0 || lines[len(lines)-1] != line) {
				lines = append(lines, line)
			}
			for _, prefix := range []string{"Loaded image: ", "Loaded image ID: "} {
				if strings.HasPrefix(line, prefix) {
					ref := strings.TrimSpace(strings.TrimPrefix(line, prefix))
					if ref != "" && !seen[ref] {
						seen[ref] = true
						loaded = append(loaded, ref)
					}
				}
			}
		}
	}
	return strings.Join(lines, "\n"), loaded, nil
}

func (b *bridge) handleImagesLoad(w http.ResponseWriter, r *http.Request) {
	ctx, cancel := context.WithTimeout(r.Context(), 15*time.Minute)
	defer cancel()
	q := url.Values{}
	if r.URL.Query().Get("quiet") == "1" {
		q.Set("quiet", "1")
	}
	body := http.MaxBytesReader(w, r.Body, maxImageLoadBytes)
	resp, err := b.d.doRaw(ctx, "POST", "/images/load?"+q.Encode(), body, map[string]string{
		"Content-Type": "application/x-tar",
	})
	if err != nil {
		writeDockerErr(w, err)
		return
	}
	defer resp.Body.Close()
	if resp.StatusCode < 200 || resp.StatusCode >= 300 {
		data, _ := io.ReadAll(io.LimitReader(resp.Body, 16*1024))
		writeDockerErr(w, &dockerStatusError{Status: resp.StatusCode, Message: dockerErrorMessage(data, resp.StatusCode)})
		return
	}
	output, loaded, err := parseImageLoadStream(resp.Body)
	if err != nil {
		writeDockerErr(w, err)
		return
	}
	if loaded == nil {
		loaded = []string{}
	}
	writeJSON(w, http.StatusOK, map[string]any{
		"output": output,
		"loaded": loaded,
	})
}

func (b *bridge) handleImagesImport(w http.ResponseWriter, r *http.Request) {
	repo := strings.TrimSpace(r.URL.Query().Get("repo"))
	tag := strings.TrimSpace(r.URL.Query().Get("tag"))
	if tag == "" {
		tag = "latest"
	}
	repo, tag, err := splitImageTagTarget(repo + ":" + tag)
	if err != nil {
		writeErr(w, http.StatusBadRequest, err.Error())
		return
	}
	message := strings.TrimSpace(r.URL.Query().Get("message"))
	if len(message) > 1024 || strings.ContainsRune(message, 0) {
		writeErr(w, http.StatusBadRequest, "invalid import message")
		return
	}
	ctx, cancel := context.WithTimeout(r.Context(), 15*time.Minute)
	defer cancel()
	q := url.Values{}
	q.Set("fromSrc", "-")
	q.Set("repo", repo)
	q.Set("tag", tag)
	if message != "" {
		q.Set("message", message)
	}
	body := http.MaxBytesReader(w, r.Body, maxImageLoadBytes)
	resp, err := b.d.doRaw(ctx, "POST", "/images/create?"+q.Encode(), body, map[string]string{
		"Content-Type": "application/x-tar",
	})
	if err != nil {
		writeDockerErr(w, err)
		return
	}
	defer resp.Body.Close()
	if resp.StatusCode < 200 || resp.StatusCode >= 300 {
		data, _ := io.ReadAll(io.LimitReader(resp.Body, 16*1024))
		writeDockerErr(w, &dockerStatusError{Status: resp.StatusCode, Message: dockerErrorMessage(data, resp.StatusCode)})
		return
	}
	output, _, err := parseImageLoadStream(resp.Body)
	if err != nil {
		writeDockerErr(w, err)
		return
	}
	ref := repo + ":" + tag
	writeJSON(w, http.StatusOK, map[string]any{
		"image":  b.imageInfo(ref),
		"output": output,
		"status": "imported",
	})
}

func mapImageSearchResult(raw map[string]any) map[string]any {
	name := asString(raw["name"])
	if name == "" {
		name = asString(raw["Name"])
	}
	description := asString(raw["description"])
	if description == "" {
		description = asString(raw["Description"])
	}
	return map[string]any{
		"name":        name,
		"description": description,
		"starCount":   int64(asNum(raw["starCount"])),
		"isOfficial":  asBool(raw["isOfficial"]),
		"isAutomated": asBool(raw["isAutomated"]),
	}
}

func (b *bridge) handleImageSearch(w http.ResponseWriter, r *http.Request) {
	term := strings.TrimSpace(r.URL.Query().Get("term"))
	if term == "" {
		writeErr(w, http.StatusBadRequest, "search term is required")
		return
	}
	if len(term) > 256 || strings.ContainsAny(term, "\x00\r\n") {
		writeErr(w, http.StatusBadRequest, "invalid search term")
		return
	}
	limit := 25
	if raw := strings.TrimSpace(r.URL.Query().Get("limit")); raw != "" {
		if parsed, err := strconv.Atoi(raw); err == nil {
			limit = parsed
		}
	}
	if limit < 1 {
		limit = 1
	}
	if limit > 100 {
		limit = 100
	}
	q := url.Values{}
	q.Set("term", term)
	q.Set("limit", strconv.Itoa(limit))
	headers := map[string]string{}
	if auth := b.auth.headerFor("docker.io"); auth != "" {
		headers["X-Registry-Auth"] = auth
	}
	ctx, cancel := context.WithTimeout(r.Context(), 30*time.Second)
	defer cancel()
	resp, err := b.d.doRaw(ctx, "GET", "/images/search?"+q.Encode(), nil, headers)
	if err != nil {
		writeDockerErr(w, err)
		return
	}
	defer resp.Body.Close()
	data, err := io.ReadAll(io.LimitReader(resp.Body, 2*1024*1024))
	if err != nil {
		writeDockerErr(w, err)
		return
	}
	if resp.StatusCode < 200 || resp.StatusCode >= 300 {
		writeDockerErr(w, &dockerStatusError{Status: resp.StatusCode, Message: dockerErrorMessage(data, resp.StatusCode)})
		return
	}
	var raw []map[string]any
	if err := json.Unmarshal(data, &raw); err != nil {
		writeErr(w, http.StatusInternalServerError, "decode Docker search response: "+err.Error())
		return
	}
	out := make([]map[string]any, 0, len(raw))
	for _, item := range raw {
		mapped := mapImageSearchResult(item)
		if mapped["name"] != "" {
			out = append(out, mapped)
		}
	}
	writeJSON(w, http.StatusOK, map[string]any{"results": out})
}

func mapImageHistoryEntry(raw map[string]any) map[string]any {
	tags := stringSlice(raw["Tags"])
	if tags == nil {
		tags = []string{}
	}
	return map[string]any{
		"id":        asString(raw["Id"]),
		"createdAt": unixToRFC3339(raw["Created"]),
		"createdBy": asString(raw["CreatedBy"]),
		"tags":      tags,
		"size":      int64(asNum(raw["Size"])),
		"comment":   asString(raw["Comment"]),
	}
}

func (b *bridge) handleImageHistory(w http.ResponseWriter, r *http.Request) {
	ref := strings.TrimSpace(r.URL.Query().Get("ref"))
	if ref == "" {
		writeErr(w, http.StatusBadRequest, "image reference is required")
		return
	}
	var raw []map[string]any
	if _, _, err := b.d.doJSON(20*time.Second, "GET", "/images/"+imagePath(ref)+"/history", nil, &raw); err != nil {
		if isDockerNotFound(err) {
			writeErr(w, http.StatusNotFound, "image not found")
			return
		}
		writeDockerErr(w, err)
		return
	}
	out := make([]map[string]any, 0, len(raw))
	for _, item := range raw {
		out = append(out, mapImageHistoryEntry(item))
	}
	writeJSON(w, http.StatusOK, map[string]any{"history": out})
}

func (b *bridge) pushImage(ctx context.Context, ref string) (string, error) {
	ref = strings.TrimSpace(ref)
	if ref == "" {
		return "", errors.New("image reference is required")
	}
	if strings.Contains(ref, "@") {
		return "", errors.New("push requires a tagged image reference, not a digest")
	}
	repo, tag, err := splitImageTagTarget(ref)
	if err != nil {
		return "", err
	}
	q := url.Values{}
	q.Set("tag", tag)
	headers := map[string]string{}
	if auth := b.auth.headerFor(ref); auth != "" {
		headers["X-Registry-Auth"] = auth
	}
	resp, err := b.d.doRaw(ctx, "POST", "/images/"+imagePath(repo)+"/push?"+q.Encode(), nil, headers)
	if err != nil {
		return "", err
	}
	defer resp.Body.Close()
	if resp.StatusCode < 200 || resp.StatusCode >= 300 {
		data, _ := io.ReadAll(io.LimitReader(resp.Body, 16*1024))
		return "", &dockerStatusError{Status: resp.StatusCode, Message: dockerErrorMessage(data, resp.StatusCode)}
	}
	dec := json.NewDecoder(resp.Body)
	lines := make([]string, 0, 32)
	for {
		var ev map[string]any
		if err := dec.Decode(&ev); err != nil {
			if err == io.EOF {
				break
			}
			return "", fmt.Errorf("reading push stream: %w", err)
		}
		if msg := asString(ev["error"]); msg != "" {
			return "", errors.New(msg)
		}
		if ed := asMap(ev["errorDetail"]); ed != nil {
			if msg := asString(ed["message"]); msg != "" {
				return "", errors.New(msg)
			}
		}
		if status := asString(ev["status"]); status != "" {
			line := status
			if id := asString(ev["id"]); id != "" {
				line = id + ": " + status
			}
			if len(lines) == 0 || lines[len(lines)-1] != line {
				lines = append(lines, line)
			}
		}
	}
	if len(lines) > 200 {
		lines = lines[len(lines)-200:]
	}
	return strings.Join(lines, "\n"), nil
}

func (b *bridge) handleImagesPush(w http.ResponseWriter, r *http.Request) {
	var req struct {
		Ref string `json:"ref"`
	}
	if err := json.NewDecoder(r.Body).Decode(&req); err != nil {
		writeErr(w, http.StatusBadRequest, "invalid JSON body: "+err.Error())
		return
	}
	output, err := b.pushImage(r.Context(), req.Ref)
	if err != nil {
		writeDockerErr(w, err)
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{
		"status": "pushed",
		"ref":    strings.TrimSpace(req.Ref),
		"output": output,
	})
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
