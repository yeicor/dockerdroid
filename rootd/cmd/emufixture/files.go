package main

import (
	"encoding/json"
	"errors"
	"io"
	"log"
	"net/http"
	"os"
	"path"
	"path/filepath"
	"sort"
	"strings"
	"time"
)

type fixtureFile struct {
	isDir bool
	data  []byte
	mtime int64
}

// fixtureStateFile stores the mutable virtual file tree and registry auth so
// the fixture's engine backup/restore smoke test can verify persistence across
// a real app backup, stop, restore and restart cycle.
const fixtureStateFile = "fixture-state.json"

type fixtureFileRecord struct {
	IsDir bool   `json:"isDir,omitempty"`
	Data  []byte `json:"data,omitempty"`
	Mtime int64  `json:"mtime"`
}

type fixtureState struct {
	Version   int                          `json:"version"`
	Files     map[string]fixtureFileRecord `json:"files"`
	AuthCreds map[string]string            `json:"authCreds,omitempty"`
}

func (f *fixture) statePath() string {
	return filepath.Join(f.runtimeDir, fixtureStateFile)
}

// loadState restores the persisted fixture state if present, otherwise writes
// the deterministic defaults so the file is part of engine backups.
func (f *fixture) loadState() {
	f.mu.Lock()
	defer f.mu.Unlock()
	raw, err := os.ReadFile(f.statePath())
	if errors.Is(err, os.ErrNotExist) {
		if saveErr := f.saveStateLocked(); saveErr != nil {
			log.Printf("warning: write fixture state: %v", saveErr)
		}
		return
	}
	if err != nil {
		log.Printf("warning: read fixture state: %v", err)
		return
	}
	var state fixtureState
	if err := json.Unmarshal(raw, &state); err != nil {
		log.Printf("warning: parse fixture state: %v", err)
		return
	}
	if len(state.Files) > 0 {
		files := make(map[string]*fixtureFile, len(state.Files))
		for p, record := range state.Files {
			files[p] = &fixtureFile{isDir: record.IsDir, data: record.Data, mtime: record.Mtime}
		}
		f.files = files
	}
	if state.AuthCreds != nil {
		f.authCreds = state.AuthCreds
	}
}

// saveStateLocked atomically persists the virtual file tree and auth creds.
// Callers must hold f.mu.
func (f *fixture) saveStateLocked() error {
	state := fixtureState{
		Version:   1,
		Files:     make(map[string]fixtureFileRecord, len(f.files)),
		AuthCreds: make(map[string]string, len(f.authCreds)),
	}
	for p, item := range f.files {
		if item == nil {
			continue
		}
		state.Files[p] = fixtureFileRecord{
			IsDir: item.isDir,
			Data:  append([]byte(nil), item.data...),
			Mtime: item.mtime,
		}
	}
	for registry, username := range f.authCreds {
		state.AuthCreds[registry] = username
	}
	raw, err := json.MarshalIndent(state, "", "  ")
	if err != nil {
		return err
	}
	if err := os.MkdirAll(f.runtimeDir, 0o700); err != nil {
		return err
	}
	tmp := f.statePath() + ".tmp"
	if err := f.writeOwned(tmp, raw); err != nil {
		return err
	}
	if err := os.Rename(tmp, f.statePath()); err != nil {
		_ = os.Remove(tmp)
		return err
	}
	return nil
}

func (f *fixture) saveState() {
	f.mu.Lock()
	defer f.mu.Unlock()
	if err := f.saveStateLocked(); err != nil {
		log.Printf("warning: write fixture state: %v", err)
	}
}

type fixtureFileEntry struct {
	Name  string `json:"name"`
	Path  string `json:"path"`
	IsDir bool   `json:"isDir"`
	Size  int64  `json:"size"`
	Mtime int64  `json:"mtime"`
}

var fixtureFileRoots = []map[string]any{
	{
		"id":         "volumes",
		"title":      "Docker volumes",
		"summary":    "Persistent data stored in Docker named volumes",
		"documentId": "/volumes",
	},
	{
		"id":         "containers",
		"title":      "Running containers",
		"summary":    "Files visible in currently running containers",
		"documentId": "/containers",
	},
	{
		"id":         "workspace",
		"title":      "Workspace",
		"summary":    "Files shared with containers in the workspace root",
		"documentId": "/workspace",
	},
}

func defaultFixtureFiles() map[string]*fixtureFile {
	now := time.Date(2026, 12, 30, 9, 15, 0, 0, time.UTC).UnixMilli()
	dir := func() *fixtureFile { return &fixtureFile{isDir: true, mtime: now} }
	file := func(content string) *fixtureFile {
		return &fixtureFile{data: []byte(content), mtime: now}
	}
	return map[string]*fixtureFile{
		"/volumes":                                dir(),
		"/volumes/demo-app_uploads":               dir(),
		"/volumes/demo-app_uploads/index.html":    file("<!doctype html>\n<title>Demo uploads</title>\n<h1>DockerDroid fixture volume</h1>\n"),
		"/volumes/demo-app_uploads/config.json":   file("{\n  \"site\": \"demo\",\n  \"retentionDays\": 7\n}\n"),
		"/volumes/backup-archive":                 dir(),
		"/volumes/backup-archive/README.txt":      file("Nightly backup archive for the UI fixture.\n"),
		"/containers":                             dir(),
		"/containers/web":                         dir(),
		"/containers/web/etc":                     dir(),
		"/containers/web/etc/hosts":               file("127.0.0.1\tlocalhost\n172.20.0.3\tweb\n"),
		"/containers/api":                         dir(),
		"/containers/api/etc":                     dir(),
		"/containers/api/etc/hosts":               file("127.0.0.1\tlocalhost\n172.20.0.2\tapi\n"),
		"/containers/db":                          dir(),
		"/containers/db/etc":                      dir(),
		"/containers/db/etc/hosts":                file("127.0.0.1\tlocalhost\n172.20.0.4\tdb\n"),
		"/containers/web/var":                     dir(),
		"/containers/web/var/www":                 dir(),
		"/containers/web/var/www/html":            dir(),
		"/containers/web/var/www/html/index.html": file("<!doctype html>\n<title>DockerDroid demo web</title>\n<h1>Hello from the fixture container</h1>\n"),
		"/compose":                                dir(),
		"/compose/demo-app.yaml":                  file(demoCompose),
		"/compose/scratch.yaml":                   file("services:\n  runner:\n    image: alpine:3.20\n    command: echo hello\n"),
		"/workspace":                              dir(),
		"/workspace/README.md":                    file("# DockerDroid workspace\n\nFiles shared with containers live here.\n"),
	}
}

func (f *fixture) registerFileRoutes(mux *http.ServeMux) {
	mux.HandleFunc("GET /v1/files/roots", f.handleFilesRoots)
	mux.HandleFunc("GET /v1/files/list", f.handleFilesList)
	mux.HandleFunc("GET /v1/files/stat", f.handleFilesStat)
	mux.HandleFunc("GET /v1/files/content", f.handleFilesGet)
	mux.HandleFunc("PUT /v1/files/content", f.handleFilesPut)
	mux.HandleFunc("POST /v1/files/mkdir", f.handleFilesMkdir)
	mux.HandleFunc("DELETE /v1/files/content", f.handleFilesDelete)
	mux.HandleFunc("POST /v1/files/rename", f.handleFilesRename)
}

func fixtureCleanPath(raw string) (string, bool) {
	if strings.ContainsRune(raw, 0) || strings.TrimSpace(raw) == "" {
		return "", false
	}
	if !strings.HasPrefix(raw, "/") {
		raw = "/" + raw
	}
	for _, seg := range strings.Split(raw, "/") {
		if seg == ".." {
			return "", false
		}
	}
	cleaned := path.Clean(raw)
	if cleaned == "." {
		cleaned = "/"
	}
	return cleaned, true
}

func fixtureVirtualRoot(p string) bool {
	p = strings.TrimSuffix(p, "/")
	if p == "" || p == "/volumes" || p == "/containers" || p == "/compose" || p == "/workspace" {
		return true
	}
	for _, prefix := range []string{"/volumes/", "/containers/"} {
		if strings.HasPrefix(p, prefix) && !strings.Contains(strings.TrimPrefix(p, prefix), "/") {
			return true
		}
	}
	return false
}

func (f *fixture) fixtureEntryLocked(p string) (fixtureFileEntry, bool) {
	if p == "/" {
		return fixtureFileEntry{Name: "DockerDroid", Path: "/", IsDir: true}, true
	}
	item, ok := f.files[p]
	if !ok {
		return fixtureFileEntry{}, false
	}
	entry := fixtureFileEntry{
		Name:  path.Base(p),
		Path:  p,
		IsDir: item.isDir,
		Mtime: item.mtime,
	}
	if !item.isDir {
		entry.Size = int64(len(item.data))
	}
	return entry, true
}

func (f *fixture) handleFilesRoots(w http.ResponseWriter, r *http.Request) {
	writeJSON(w, http.StatusOK, map[string]any{"roots": fixtureFileRoots})
}

func (f *fixture) handleFilesList(w http.ResponseWriter, r *http.Request) {
	p, ok := fixtureCleanPath(r.URL.Query().Get("path"))
	if !ok {
		writeErr(w, http.StatusBadRequest, "invalid path")
		return
	}
	if p == "/" {
		out := make([]fixtureFileEntry, 0, len(fixtureFileRoots))
		for _, root := range fixtureFileRoots {
			out = append(out, fixtureFileEntry{
				Name:  root["title"].(string),
				Path:  root["documentId"].(string),
				IsDir: true,
			})
		}
		writeJSON(w, http.StatusOK, map[string]any{"path": "/", "entries": out})
		return
	}
	f.mu.Lock()
	defer f.mu.Unlock()
	if item, exists := f.files[p]; !exists || !item.isDir {
		writeErr(w, http.StatusNotFound, "directory not found")
		return
	}
	parent := path.Dir(p)
	out := make([]fixtureFileEntry, 0)
	for candidate, item := range f.files {
		if candidate == p || path.Dir(candidate) != p {
			continue
		}
		if parent == "/" && candidate == p {
			continue
		}
		entry := fixtureFileEntry{
			Name:  path.Base(candidate),
			Path:  candidate,
			IsDir: item.isDir,
			Mtime: item.mtime,
		}
		if !item.isDir {
			entry.Size = int64(len(item.data))
		}
		out = append(out, entry)
	}
	sort.Slice(out, func(i, j int) bool {
		if out[i].IsDir != out[j].IsDir {
			return out[i].IsDir
		}
		return strings.ToLower(out[i].Name) < strings.ToLower(out[j].Name)
	})
	writeJSON(w, http.StatusOK, map[string]any{"path": p, "entries": out})
}

func (f *fixture) handleFilesStat(w http.ResponseWriter, r *http.Request) {
	p, ok := fixtureCleanPath(r.URL.Query().Get("path"))
	if !ok {
		writeErr(w, http.StatusBadRequest, "invalid path")
		return
	}
	f.mu.Lock()
	entry, exists := f.fixtureEntryLocked(p)
	f.mu.Unlock()
	if !exists {
		writeErr(w, http.StatusNotFound, "file not found")
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{"document": entry})
}

func (f *fixture) handleFilesGet(w http.ResponseWriter, r *http.Request) {
	p, ok := fixtureCleanPath(r.URL.Query().Get("path"))
	if !ok {
		writeErr(w, http.StatusBadRequest, "invalid path")
		return
	}
	f.mu.Lock()
	item, exists := f.files[p]
	var data []byte
	isDir := false
	mtime := int64(0)
	if exists {
		data = append([]byte(nil), item.data...)
		isDir = item.isDir
		mtime = item.mtime
	}
	f.mu.Unlock()
	if !exists {
		writeErr(w, http.StatusNotFound, "file not found")
		return
	}
	if isDir {
		writeErr(w, http.StatusBadRequest, "path is a directory")
		return
	}
	w.Header().Set("Content-Type", "application/octet-stream")
	w.Header().Set("Last-Modified", time.UnixMilli(mtime).UTC().Format(http.TimeFormat))
	_, _ = w.Write(data)
}

func (f *fixture) handleFilesPut(w http.ResponseWriter, r *http.Request) {
	p, ok := fixtureCleanPath(r.URL.Query().Get("path"))
	if !ok {
		writeErr(w, http.StatusBadRequest, "invalid path")
		return
	}
	data, err := io.ReadAll(io.LimitReader(r.Body, 4<<20))
	if err != nil {
		writeErr(w, http.StatusBadRequest, err.Error())
		return
	}
	f.mu.Lock()
	defer f.mu.Unlock()
	if fixtureVirtualRoot(p) {
		writeErr(w, http.StatusBadRequest, "cannot overwrite a root directory")
		return
	}
	parent := path.Dir(p)
	if parentItem, exists := f.files[parent]; !exists || !parentItem.isDir {
		writeErr(w, http.StatusBadRequest, "parent directory does not exist")
		return
	}
	if existing, exists := f.files[p]; exists && existing.isDir {
		writeErr(w, http.StatusBadRequest, "path is a directory")
		return
	}
	f.files[p] = &fixtureFile{data: data, mtime: time.Now().UnixMilli()}
	if err := f.saveStateLocked(); err != nil {
		log.Printf("warning: write fixture state: %v", err)
	}
	entry, _ := f.fixtureEntryLocked(p)
	writeJSON(w, http.StatusOK, map[string]any{"document": entry})
}

func (f *fixture) handleFilesMkdir(w http.ResponseWriter, r *http.Request) {
	p, ok := fixtureCleanPath(r.URL.Query().Get("path"))
	if !ok {
		writeErr(w, http.StatusBadRequest, "invalid path")
		return
	}
	f.mu.Lock()
	defer f.mu.Unlock()
	if fixtureVirtualRoot(p) {
		writeErr(w, http.StatusBadRequest, "invalid directory path")
		return
	}
	if _, exists := f.files[p]; exists {
		writeErr(w, http.StatusConflict, "file exists")
		return
	}
	parent := path.Dir(p)
	if parentItem, exists := f.files[parent]; !exists || !parentItem.isDir {
		writeErr(w, http.StatusBadRequest, "parent directory does not exist")
		return
	}
	f.files[p] = &fixtureFile{isDir: true, mtime: time.Now().UnixMilli()}
	if err := f.saveStateLocked(); err != nil {
		log.Printf("warning: write fixture state: %v", err)
	}
	entry, _ := f.fixtureEntryLocked(p)
	writeJSON(w, http.StatusOK, map[string]any{"document": entry})
}

func (f *fixture) handleFilesDelete(w http.ResponseWriter, r *http.Request) {
	p, ok := fixtureCleanPath(r.URL.Query().Get("path"))
	if !ok {
		writeErr(w, http.StatusBadRequest, "invalid path")
		return
	}
	f.mu.Lock()
	defer f.mu.Unlock()
	if fixtureVirtualRoot(p) {
		writeErr(w, http.StatusBadRequest, "cannot delete a shared root")
		return
	}
	if _, exists := f.files[p]; !exists {
		writeErr(w, http.StatusNotFound, "file not found")
		return
	}
	prefix := strings.TrimSuffix(p, "/") + "/"
	for candidate := range f.files {
		if candidate == p || strings.HasPrefix(candidate, prefix) {
			delete(f.files, candidate)
		}
	}
	if err := f.saveStateLocked(); err != nil {
		log.Printf("warning: write fixture state: %v", err)
	}
	writeJSON(w, http.StatusOK, map[string]any{"ok": true})
}

func (f *fixture) handleFilesRename(w http.ResponseWriter, r *http.Request) {
	var req struct {
		From string `json:"from"`
		To   string `json:"to"`
	}
	if err := json.NewDecoder(r.Body).Decode(&req); err != nil {
		writeErr(w, http.StatusBadRequest, "invalid JSON body: "+err.Error())
		return
	}
	from, okFrom := fixtureCleanPath(req.From)
	to, okTo := fixtureCleanPath(req.To)
	if !okFrom || !okTo {
		writeErr(w, http.StatusBadRequest, "invalid path")
		return
	}
	f.mu.Lock()
	defer f.mu.Unlock()
	if fixtureVirtualRoot(from) || fixtureVirtualRoot(to) {
		writeErr(w, http.StatusBadRequest, "cannot rename a shared root")
		return
	}
	item, exists := f.files[from]
	if !exists {
		writeErr(w, http.StatusNotFound, "file not found")
		return
	}
	if parentItem, exists := f.files[path.Dir(to)]; !exists || !parentItem.isDir {
		writeErr(w, http.StatusBadRequest, "parent directory does not exist")
		return
	}
	if _, exists := f.files[to]; exists {
		writeErr(w, http.StatusConflict, "destination exists")
		return
	}
	f.files[to] = item
	delete(f.files, from)
	fromPrefix := strings.TrimSuffix(from, "/") + "/"
	toPrefix := strings.TrimSuffix(to, "/") + "/"
	for candidate, child := range f.files {
		if strings.HasPrefix(candidate, fromPrefix) {
			delete(f.files, candidate)
			f.files[toPrefix+strings.TrimPrefix(candidate, fromPrefix)] = child
		}
	}
	if err := f.saveStateLocked(); err != nil {
		log.Printf("warning: write fixture state: %v", err)
	}
	entry, _ := f.fixtureEntryLocked(to)
	writeJSON(w, http.StatusOK, map[string]any{"document": entry})
}
