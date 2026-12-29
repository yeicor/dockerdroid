package main

import (
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"os"
	"path"
	"path/filepath"
	"regexp"
	"sort"
	"strings"
	"time"
)

var (
	errInvalidFilePath = errors.New("invalid path")
	volumeNameRe       = regexp.MustCompile(`^[A-Za-z0-9][A-Za-z0-9_.-]{0,127}$`)
	containerNameRe    = regexp.MustCompile(`^[A-Za-z0-9][A-Za-z0-9_.-]{0,127}$`)
)

type fileEntry struct {
	Name  string `json:"name"`
	Path  string `json:"path"`
	IsDir bool   `json:"isDir"`
	Size  int64  `json:"size"`
	Mtime int64  `json:"mtime"`
}

type fileRoot struct {
	ID         string `json:"id"`
	Title      string `json:"title"`
	Summary    string `json:"summary"`
	DocumentID string `json:"documentId"`
}

func (b *bridge) registerFileRoutes(mux *http.ServeMux) {
	mux.HandleFunc("GET /v1/files/roots", b.handleFilesRoots)
	mux.HandleFunc("GET /v1/files/list", b.handleFilesList)
	mux.HandleFunc("GET /v1/files/stat", b.handleFilesStat)
	mux.HandleFunc("GET /v1/files/content", b.handleFilesGet)
	mux.HandleFunc("PUT /v1/files/content", b.handleFilesPut)
	mux.HandleFunc("POST /v1/files/mkdir", b.handleFilesMkdir)
	mux.HandleFunc("DELETE /v1/files/content", b.handleFilesDelete)
	mux.HandleFunc("POST /v1/files/rename", b.handleFilesRename)
}

func cleanVirtualPath(raw string) (string, error) {
	if strings.ContainsRune(raw, 0) || strings.TrimSpace(raw) == "" {
		return "", errInvalidFilePath
	}
	if !strings.HasPrefix(raw, "/") {
		raw = "/" + raw
	}
	for _, seg := range strings.Split(raw, "/") {
		if seg == ".." {
			return "", errInvalidFilePath
		}
	}
	cleaned := path.Clean(raw)
	if cleaned == "." {
		cleaned = "/"
	}
	return cleaned, nil
}

func pathWithin(root, candidate string) bool {
	if root == candidate {
		return true
	}
	rel, err := filepath.Rel(root, candidate)
	if err != nil {
		return false
	}
	return rel != ".." && !strings.HasPrefix(rel, ".."+string(os.PathSeparator))
}

func secureJoin(root, rel string, allowMissing bool) (string, error) {
	if root == "" || !filepath.IsAbs(root) {
		return "", errInvalidFilePath
	}
	info, err := os.Stat(root)
	if err != nil {
		return "", err
	}
	if !info.IsDir() {
		return "", fmt.Errorf("root is not a directory")
	}
	realRoot, err := filepath.EvalSymlinks(root)
	if err != nil {
		return "", err
	}
	rel = strings.TrimPrefix(filepath.ToSlash(rel), "/")
	if rel == "" || rel == "." {
		return realRoot, nil
	}
	for _, seg := range strings.Split(rel, "/") {
		if seg == ".." {
			return "", errInvalidFilePath
		}
	}
	cleaned := strings.TrimPrefix(path.Clean("/"+rel), "/")
	if cleaned == "" || cleaned == "." {
		return realRoot, nil
	}
	candidate := filepath.Join(realRoot, filepath.FromSlash(cleaned))
	if !pathWithin(realRoot, candidate) {
		return "", errInvalidFilePath
	}
	if allowMissing {
		if _, err := os.Lstat(candidate); errors.Is(err, os.ErrNotExist) {
			resolvedParent, err := filepath.EvalSymlinks(filepath.Dir(candidate))
			if err != nil {
				return "", err
			}
			if !pathWithin(realRoot, resolvedParent) {
				return "", errInvalidFilePath
			}
			final := filepath.Join(resolvedParent, filepath.Base(candidate))
			if !pathWithin(realRoot, final) {
				return "", errInvalidFilePath
			}
			return final, nil
		}
	}
	resolved, err := filepath.EvalSymlinks(candidate)
	if err != nil {
		return "", err
	}
	if !pathWithin(realRoot, resolved) {
		return "", errInvalidFilePath
	}
	return resolved, nil
}

func (b *bridge) containerRoot(ref string) (string, error) {
	if !containerNameRe.MatchString(ref) {
		return "", errInvalidFilePath
	}
	var raw map[string]any
	if _, _, err := b.d.doJSON(10*time.Second, "GET", "/containers/"+url.PathEscape(ref)+"/json", nil, &raw); err != nil {
		return "", err
	}
	state := asMap(raw["State"])
	if !asBool(state["Running"]) {
		return "", fmt.Errorf("container %s is not running", ref)
	}
	driver := asMap(raw["GraphDriver"])
	data := asMap(driver["Data"])
	merged := asString(data["MergedDir"])
	if merged == "" || !filepath.IsAbs(merged) {
		return "", fmt.Errorf("container filesystem is not accessible")
	}
	info, err := os.Stat(merged)
	if err != nil {
		return "", err
	}
	if !info.IsDir() {
		return "", fmt.Errorf("container filesystem is not a directory")
	}
	return merged, nil
}

// resolveVirtual maps a SAF virtual path under /volumes, /containers,
// /compose or /workspace to a physical path. It rejects traversal and symlink
// escapes.
func (b *bridge) resolveVirtual(virtual string, allowMissing bool) (physical, root string, err error) {
	virtual, err = cleanVirtualPath(virtual)
	if err != nil {
		return "", "", err
	}
	var rel string
	switch {
	case strings.HasPrefix(virtual, "/volumes/"):
		rest := strings.TrimPrefix(virtual, "/volumes/")
		name := rest
		if i := strings.IndexByte(rest, '/'); i >= 0 {
			name = rest[:i]
			rel = rest[i+1:]
		}
		if !volumeNameRe.MatchString(name) {
			return "", "", errInvalidFilePath
		}
		root = filepath.Join(dataRoot, "volumes", name, "_data")
	case strings.HasPrefix(virtual, "/containers/"):
		rest := strings.TrimPrefix(virtual, "/containers/")
		name := rest
		if i := strings.IndexByte(rest, '/'); i >= 0 {
			name = rest[:i]
			rel = rest[i+1:]
		}
		if !containerNameRe.MatchString(name) {
			return "", "", errInvalidFilePath
		}
		root, err = b.containerRoot(name)
		if err != nil {
			return "", "", err
		}
	case virtual == "/compose":
		root = composeDir
	case strings.HasPrefix(virtual, "/compose/"):
		root = composeDir
		rel = strings.TrimPrefix(virtual, "/compose/")
	case virtual == "/workspace":
		if workspaceDir == "" {
			return "", "", errInvalidFilePath
		}
		root = workspaceDir
	case strings.HasPrefix(virtual, "/workspace/"):
		if workspaceDir == "" {
			return "", "", errInvalidFilePath
		}
		root = workspaceDir
		rel = strings.TrimPrefix(virtual, "/workspace/")
	default:
		return "", "", errInvalidFilePath
	}
	physical, err = secureJoin(root, rel, allowMissing)
	if err != nil {
		return "", root, err
	}
	return physical, root, nil
}

func virtualName(virtual string) string {
	if virtual == "/" {
		return "DockerDroid AI"
	}
	return path.Base(virtual)
}

func entryFromInfo(virtual string, info os.FileInfo) fileEntry {
	size := info.Size()
	if info.IsDir() {
		size = 0
	}
	return fileEntry{
		Name:  virtualName(virtual),
		Path:  virtual,
		IsDir: info.IsDir(),
		Size:  size,
		Mtime: info.ModTime().UnixMilli(),
	}
}

func (b *bridge) fileRoots() []fileRoot {
	roots := []fileRoot{
		{
			ID:         "volumes",
			Title:      "Docker volumes",
			Summary:    "Persistent data stored in Docker named volumes",
			DocumentID: "/volumes",
		},
		{
			ID:         "containers",
			Title:      "Running containers",
			Summary:    "Files visible in currently running containers",
			DocumentID: "/containers",
		},
	}
	roots = append(roots, fileRoot{
		ID:         "compose",
		Title:      "Compose projects",
		Summary:    "Compose YAML files managed on this device",
		DocumentID: "/compose",
	})
	if workspaceDir != "" {
		if info, err := os.Stat(workspaceDir); err == nil && info.IsDir() {
			roots = append(roots, fileRoot{
				ID:         "workspace",
				Title:      "Workspace",
				Summary:    "Files shared with containers in the workspace root",
				DocumentID: "/workspace",
			})
		}
	}
	return roots
}

func (b *bridge) listVirtual(virtual string) ([]fileEntry, error) {
	switch virtual {
	case "/":
		roots := b.fileRoots()
		out := make([]fileEntry, 0, len(roots))
		for _, root := range roots {
			out = append(out, fileEntry{Name: root.Title, Path: root.DocumentID, IsDir: true})
		}
		return out, nil
	case "/volumes":
		dir := filepath.Join(dataRoot, "volumes")
		entries, err := os.ReadDir(dir)
		if errors.Is(err, os.ErrNotExist) {
			return []fileEntry{}, nil
		}
		if err != nil {
			return nil, err
		}
		out := make([]fileEntry, 0, len(entries))
		for _, entry := range entries {
			name := entry.Name()
			if !entry.IsDir() || name == "tmp" || !volumeNameRe.MatchString(name) {
				continue
			}
			dataDir := filepath.Join(dir, name, "_data")
			info, err := os.Stat(dataDir)
			if err != nil || !info.IsDir() {
				continue
			}
			out = append(out, fileEntry{
				Name:  name,
				Path:  "/volumes/" + name,
				IsDir: true,
				Mtime: info.ModTime().UnixMilli(),
			})
		}
		sortFileEntries(out)
		return out, nil
	case "/containers":
		items, err := b.d.listContainers(false)
		if err != nil {
			return nil, err
		}
		out := make([]fileEntry, 0, len(items))
		seen := map[string]bool{}
		for _, item := range items {
			names := stringSlice(item["Names"])
			name := ""
			if len(names) > 0 {
				name = strings.TrimPrefix(names[0], "/")
			}
			if name == "" || !containerNameRe.MatchString(name) {
				id := asString(item["Id"])
				if len(id) > 12 {
					id = id[:12]
				}
				name = id
			}
			if name == "" || seen[name] {
				continue
			}
			seen[name] = true
			out = append(out, fileEntry{
				Name:  name,
				Path:  "/containers/" + name,
				IsDir: true,
				Mtime: int64(asNum(item["Created"])) * 1000,
			})
		}
		sortFileEntries(out)
		return out, nil
	}

	physical, _, err := b.resolveVirtual(virtual, false)
	if err != nil {
		return nil, err
	}
	info, err := os.Stat(physical)
	if err != nil {
		return nil, err
	}
	if !info.IsDir() {
		return nil, fmt.Errorf("not a directory")
	}
	dirEntries, err := os.ReadDir(physical)
	if err != nil {
		return nil, err
	}
	out := make([]fileEntry, 0, len(dirEntries))
	for _, entry := range dirEntries {
		name := entry.Name()
		childPhysical := filepath.Join(physical, name)
		childInfo, err := os.Stat(childPhysical)
		if err != nil {
			childInfo, err = entry.Info()
			if err != nil {
				continue
			}
		}
		childVirtual := path.Join(virtual, name)
		out = append(out, entryFromInfo(childVirtual, childInfo))
	}
	sortFileEntries(out)
	return out, nil
}

func sortFileEntries(entries []fileEntry) {
	sort.Slice(entries, func(i, j int) bool {
		if entries[i].IsDir != entries[j].IsDir {
			return entries[i].IsDir
		}
		return strings.ToLower(entries[i].Name) < strings.ToLower(entries[j].Name)
	})
}

func (b *bridge) statVirtual(virtual string) (fileEntry, error) {
	virtual, err := cleanVirtualPath(virtual)
	if err != nil {
		return fileEntry{}, err
	}
	switch virtual {
	case "/", "/volumes", "/containers", "/compose", "/workspace":
		return fileEntry{Name: virtualName(virtual), Path: virtual, IsDir: true}, nil
	}
	physical, _, err := b.resolveVirtual(virtual, false)
	if err != nil {
		return fileEntry{}, err
	}
	info, err := os.Stat(physical)
	if err != nil {
		return fileEntry{}, err
	}
	return entryFromInfo(virtual, info), nil
}

func writeFileErr(w http.ResponseWriter, err error) {
	status := http.StatusBadRequest
	switch {
	case errors.Is(err, errInvalidFilePath):
		status = http.StatusBadRequest
	case errors.Is(err, os.ErrNotExist):
		status = http.StatusNotFound
	case errors.Is(err, os.ErrPermission):
		status = http.StatusForbidden
	case errors.Is(err, os.ErrExist):
		status = http.StatusConflict
	}
	writeErr(w, status, err.Error())
}

func (b *bridge) handleFilesRoots(w http.ResponseWriter, r *http.Request) {
	writeJSON(w, http.StatusOK, map[string]any{"roots": b.fileRoots()})
}

func (b *bridge) handleFilesList(w http.ResponseWriter, r *http.Request) {
	virtual, err := cleanVirtualPath(r.URL.Query().Get("path"))
	if err != nil {
		writeFileErr(w, err)
		return
	}
	entries, err := b.listVirtual(virtual)
	if err != nil {
		writeFileErr(w, err)
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{"path": virtual, "entries": entries})
}

func (b *bridge) handleFilesStat(w http.ResponseWriter, r *http.Request) {
	entry, err := b.statVirtual(r.URL.Query().Get("path"))
	if err != nil {
		writeFileErr(w, err)
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{"document": entry})
}

func (b *bridge) handleFilesGet(w http.ResponseWriter, r *http.Request) {
	virtual, err := cleanVirtualPath(r.URL.Query().Get("path"))
	if err != nil {
		writeFileErr(w, err)
		return
	}
	physical, _, err := b.resolveVirtual(virtual, false)
	if err != nil {
		writeFileErr(w, err)
		return
	}
	info, err := os.Stat(physical)
	if err != nil {
		writeFileErr(w, err)
		return
	}
	if info.IsDir() {
		writeErr(w, http.StatusBadRequest, "path is a directory")
		return
	}
	f, err := os.Open(physical)
	if err != nil {
		writeFileErr(w, err)
		return
	}
	defer f.Close()
	w.Header().Set("Content-Type", "application/octet-stream")
	http.ServeContent(w, r, info.Name(), info.ModTime(), f)
}

func (b *bridge) handleFilesPut(w http.ResponseWriter, r *http.Request) {
	virtual, err := cleanVirtualPath(r.URL.Query().Get("path"))
	if err != nil {
		writeFileErr(w, err)
		return
	}
	physical, root, err := b.resolveVirtual(virtual, true)
	if err != nil {
		writeFileErr(w, err)
		return
	}
	if physical == root {
		writeErr(w, http.StatusBadRequest, "cannot overwrite a root directory")
		return
	}
	if info, err := os.Stat(physical); err == nil && info.IsDir() {
		writeErr(w, http.StatusBadRequest, "path is a directory")
		return
	}
	parent := filepath.Dir(physical)
	if info, err := os.Stat(parent); err != nil || !info.IsDir() {
		writeErr(w, http.StatusBadRequest, "parent directory does not exist")
		return
	}
	mode := os.FileMode(0o644)
	if info, err := os.Stat(physical); err == nil {
		mode = info.Mode().Perm()
	}
	tmp, err := os.CreateTemp(parent, ".dockerdroid-upload-*")
	if err != nil {
		writeFileErr(w, err)
		return
	}
	tmpName := tmp.Name()
	defer os.Remove(tmpName)
	if _, err := io.Copy(tmp, r.Body); err != nil {
		_ = tmp.Close()
		writeFileErr(w, err)
		return
	}
	if err := tmp.Close(); err != nil {
		writeFileErr(w, err)
		return
	}
	if err := os.Chmod(tmpName, mode); err != nil {
		writeFileErr(w, err)
		return
	}
	if err := os.Rename(tmpName, physical); err != nil {
		writeFileErr(w, err)
		return
	}
	info, err := os.Stat(physical)
	if err != nil {
		writeFileErr(w, err)
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{"document": entryFromInfo(virtual, info)})
}

func (b *bridge) handleFilesMkdir(w http.ResponseWriter, r *http.Request) {
	virtual, err := cleanVirtualPath(r.URL.Query().Get("path"))
	if err != nil {
		writeFileErr(w, err)
		return
	}
	physical, root, err := b.resolveVirtual(virtual, true)
	if err != nil {
		writeFileErr(w, err)
		return
	}
	if physical == root || virtual == "/" || virtual == "/volumes" || virtual == "/containers" || virtual == "/compose" || virtual == "/workspace" {
		writeErr(w, http.StatusBadRequest, "invalid directory path")
		return
	}
	if err := os.Mkdir(physical, 0o755); err != nil {
		writeFileErr(w, err)
		return
	}
	info, err := os.Stat(physical)
	if err != nil {
		writeFileErr(w, err)
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{"document": entryFromInfo(virtual, info)})
}

func isVirtualRoot(virtual string) bool {
	if virtual == "/" || virtual == "/volumes" || virtual == "/containers" || virtual == "/compose" || virtual == "/workspace" {
		return true
	}
	for _, prefix := range []string{"/volumes/", "/containers/"} {
		if strings.HasPrefix(virtual, prefix) {
			rest := strings.TrimPrefix(virtual, prefix)
			if !strings.Contains(rest, "/") {
				return true
			}
		}
	}
	return false
}

func (b *bridge) handleFilesDelete(w http.ResponseWriter, r *http.Request) {
	virtual, err := cleanVirtualPath(r.URL.Query().Get("path"))
	if err != nil {
		writeFileErr(w, err)
		return
	}
	if isVirtualRoot(virtual) {
		writeErr(w, http.StatusBadRequest, "cannot delete a shared root")
		return
	}
	physical, root, err := b.resolveVirtual(virtual, false)
	if err != nil {
		writeFileErr(w, err)
		return
	}
	if physical == root {
		writeErr(w, http.StatusBadRequest, "cannot delete a shared root")
		return
	}
	if err := os.RemoveAll(physical); err != nil {
		writeFileErr(w, err)
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{"ok": true})
}

func (b *bridge) handleFilesRename(w http.ResponseWriter, r *http.Request) {
	var req struct {
		From string `json:"from"`
		To   string `json:"to"`
	}
	if err := json.NewDecoder(r.Body).Decode(&req); err != nil {
		writeErr(w, http.StatusBadRequest, "invalid JSON body: "+err.Error())
		return
	}
	from, err := cleanVirtualPath(req.From)
	if err != nil {
		writeFileErr(w, err)
		return
	}
	to, err := cleanVirtualPath(req.To)
	if err != nil {
		writeFileErr(w, err)
		return
	}
	if isVirtualRoot(from) || isVirtualRoot(to) {
		writeErr(w, http.StatusBadRequest, "cannot rename a shared root")
		return
	}
	fromPhysical, fromRoot, err := b.resolveVirtual(from, false)
	if err != nil {
		writeFileErr(w, err)
		return
	}
	toPhysical, toRoot, err := b.resolveVirtual(to, true)
	if err != nil {
		writeFileErr(w, err)
		return
	}
	if filepath.Clean(fromRoot) != filepath.Clean(toRoot) {
		writeErr(w, http.StatusBadRequest, "cannot move between different storage roots")
		return
	}
	if fromPhysical == fromRoot || toPhysical == toRoot {
		writeErr(w, http.StatusBadRequest, "cannot rename a shared root")
		return
	}
	if err := os.Rename(fromPhysical, toPhysical); err != nil {
		writeFileErr(w, err)
		return
	}
	info, err := os.Stat(toPhysical)
	if err != nil {
		writeFileErr(w, err)
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{"document": entryFromInfo(to, info)})
}
