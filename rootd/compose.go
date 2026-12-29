package main

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"net/http"
	"net/url"
	"os"
	"os/exec"
	"path/filepath"
	"regexp"
	"sort"
	"strings"
	"time"
)

var composeProjectRe = regexp.MustCompile(`^[a-z0-9][a-z0-9_-]{0,62}$`)

const maxComposeFileBytes = 256 * 1024

type composeProject struct {
	Name       string   `json:"name"`
	Status     string   `json:"status"`
	Managed    bool     `json:"managed"`
	ConfigFile string   `json:"configFile"`
	Running    int      `json:"running"`
	Total      int      `json:"total"`
	Services   []string `json:"services"`
	UpdatedAt  int64    `json:"updatedAt"`
}

type composeProjectSummary struct {
	project    composeProject
	running    int
	total      int
	services   map[string]bool
	configFile string
	updatedAt  int64
}

func (b *bridge) registerComposeRoutes(mux *http.ServeMux) {
	mux.HandleFunc("GET /v1/compose/projects", b.handleComposeList)
	mux.HandleFunc("GET /v1/compose/projects/{name}", b.handleComposeGet)
	mux.HandleFunc("PUT /v1/compose/projects/{name}", b.handleComposeSave)
	mux.HandleFunc("DELETE /v1/compose/projects/{name}", b.handleComposeDelete)
	mux.HandleFunc("POST /v1/compose/projects/{name}/up", b.handleComposeUp)
	mux.HandleFunc("POST /v1/compose/projects/{name}/down", b.handleComposeDown)
	mux.HandleFunc("POST /v1/compose/projects/{name}/restart", b.handleComposeRestart)
}

func composeStatus(running, total int) string {
	switch {
	case total == 0:
		return "stopped"
	case running == total:
		return "running"
	case running > 0:
		return "partial"
	default:
		return "stopped"
	}
}

func (s *composeProjectSummary) view() composeProject {
	services := make([]string, 0, len(s.services))
	for name := range s.services {
		services = append(services, name)
	}
	sort.Strings(services)
	return composeProject{
		Name:       s.project.Name,
		Status:     composeStatus(s.running, s.total),
		Managed:    s.project.Managed,
		ConfigFile: s.configFile,
		Running:    s.running,
		Total:      s.total,
		Services:   services,
		UpdatedAt:  s.updatedAt,
	}
}

func composeNameFromFile(name string) (string, bool) {
	ext := filepath.Ext(name)
	if ext != ".yaml" && ext != ".yml" {
		return "", false
	}
	project := strings.TrimSuffix(name, ext)
	if !composeProjectRe.MatchString(project) {
		return "", false
	}
	return project, true
}

func (b *bridge) managedComposeFile(name string) string {
	if !composeProjectRe.MatchString(name) {
		return ""
	}
	for _, ext := range []string{".yaml", ".yml"} {
		path := filepath.Join(composeDir, name+ext)
		if info, err := os.Stat(path); err == nil && !info.IsDir() {
			return path
		}
	}
	return ""
}

func isComposeConfigAllowed(configFile string) bool {
	if configFile == "" || !filepath.IsAbs(configFile) {
		return false
	}
	clean := filepath.Clean(configFile)
	info, err := os.Stat(clean)
	if err != nil || info.IsDir() {
		return false
	}
	resolved, err := filepath.EvalSymlinks(clean)
	if err != nil {
		return false
	}
	allowed := []string{filepath.Clean(runtimeDir)}
	if workspaceDir != "" {
		allowed = append(allowed, filepath.Clean(workspaceDir))
	}
	for _, root := range allowed {
		if realRoot, err := filepath.EvalSymlinks(root); err == nil && pathWithin(realRoot, resolved) {
			return true
		}
	}
	return false
}

func composeConfigFromLabels(labels map[string]string) string {
	raw := labels["com.docker.compose.project.config_files"]
	for _, entry := range strings.Split(raw, ",") {
		candidate := strings.TrimSpace(entry)
		if isComposeConfigAllowed(candidate) {
			return filepath.Clean(candidate)
		}
	}
	return ""
}

func (b *bridge) composeProjects() ([]composeProject, error) {
	items, err := b.d.listContainers(true)
	if err != nil {
		return nil, err
	}
	byName := map[string]*composeProjectSummary{}
	ensure := func(name string) *composeProjectSummary {
		if existing := byName[name]; existing != nil {
			return existing
		}
		s := &composeProjectSummary{
			project:  composeProject{Name: name},
			services: map[string]bool{},
		}
		byName[name] = s
		return s
	}
	for _, item := range items {
		labels := stringMap(item["Labels"])
		project := labels["com.docker.compose.project"]
		if !composeProjectRe.MatchString(project) {
			continue
		}
		s := ensure(project)
		s.total++
		if strings.ToLower(asString(item["State"])) == "running" {
			s.running++
		}
		if service := labels["com.docker.compose.service"]; service != "" {
			s.services[service] = true
		}
		if s.configFile == "" {
			s.configFile = composeConfigFromLabels(labels)
		}
	}
	entries, err := os.ReadDir(composeDir)
	if err != nil && !errors.Is(err, os.ErrNotExist) {
		return nil, err
	}
	for _, entry := range entries {
		if entry.IsDir() {
			continue
		}
		name, ok := composeNameFromFile(entry.Name())
		if !ok {
			continue
		}
		s := ensure(name)
		s.project.Managed = true
		if s.configFile == "" {
			path := filepath.Join(composeDir, entry.Name())
			s.configFile = path
			if info, err := entry.Info(); err == nil {
				s.updatedAt = info.ModTime().UnixMilli()
			}
		}
	}
	out := make([]composeProject, 0, len(byName))
	for _, s := range byName {
		out = append(out, s.view())
	}
	sort.Slice(out, func(i, j int) bool { return out[i].Name < out[j].Name })
	return out, nil
}

func (b *bridge) findComposeProject(name string) (composeProject, error) {
	projects, err := b.composeProjects()
	if err != nil {
		return composeProject{}, err
	}
	for _, p := range projects {
		if p.Name == name {
			return p, nil
		}
	}
	file := b.managedComposeFile(name)
	if file != "" {
		info, _ := os.Stat(file)
		updated := int64(0)
		if info != nil {
			updated = info.ModTime().UnixMilli()
		}
		return composeProject{
			Name:       name,
			Status:     "stopped",
			Managed:    true,
			ConfigFile: file,
			Services:   []string{},
			UpdatedAt:  updated,
		}, nil
	}
	return composeProject{}, os.ErrNotExist
}

func (b *bridge) handleComposeList(w http.ResponseWriter, r *http.Request) {
	projects, err := b.composeProjects()
	if err != nil {
		writeDockerErr(w, err)
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{"projects": projects})
}

func (b *bridge) handleComposeGet(w http.ResponseWriter, r *http.Request) {
	name := r.PathValue("name")
	if !composeProjectRe.MatchString(name) {
		writeErr(w, http.StatusBadRequest, "invalid compose project name")
		return
	}
	project, err := b.findComposeProject(name)
	if err != nil {
		if errors.Is(err, os.ErrNotExist) {
			writeErr(w, http.StatusNotFound, "compose project not found")
		} else {
			writeDockerErr(w, err)
		}
		return
	}
	content := ""
	file := b.managedComposeFile(name)
	if file == "" && isComposeConfigAllowed(project.ConfigFile) {
		file = project.ConfigFile
	}
	if file != "" {
		data, err := os.ReadFile(file)
		if err != nil && !errors.Is(err, os.ErrNotExist) {
			writeFileErr(w, err)
			return
		}
		if len(data) <= maxComposeFileBytes {
			content = string(data)
		}
	}
	writeJSON(w, http.StatusOK, map[string]any{"project": project, "content": content})
}

func writeComposeProjectFile(path, content string) error {
	if strings.ContainsRune(content, 0) {
		return errors.New("compose file contains invalid characters")
	}
	if len(content) > maxComposeFileBytes {
		return fmt.Errorf("compose file exceeds %d KiB", maxComposeFileBytes/1024)
	}
	if err := os.MkdirAll(composeDir, 0o700); err != nil {
		return err
	}
	_ = os.Chmod(composeDir, 0o700)
	tmp := path + ".tmp"
	if err := os.WriteFile(tmp, []byte(content), 0o600); err != nil {
		return err
	}
	if err := os.Chmod(tmp, 0o600); err != nil {
		_ = os.Remove(tmp)
		return err
	}
	if err := os.Rename(tmp, path); err != nil {
		_ = os.Remove(tmp)
		return err
	}
	if filepath.Ext(path) == ".yaml" {
		_ = os.Remove(strings.TrimSuffix(path, ".yaml") + ".yml")
	}
	return nil
}

func (b *bridge) handleComposeSave(w http.ResponseWriter, r *http.Request) {
	name := r.PathValue("name")
	if !composeProjectRe.MatchString(name) {
		writeErr(w, http.StatusBadRequest, "project name must use lowercase letters, digits, '-' or '_'")
		return
	}
	var req struct {
		Content string `json:"content"`
		Yaml    string `json:"yaml"`
	}
	if err := json.NewDecoder(r.Body).Decode(&req); err != nil {
		writeErr(w, http.StatusBadRequest, "invalid JSON body: "+err.Error())
		return
	}
	content := req.Content
	if content == "" {
		content = req.Yaml
	}
	if strings.TrimSpace(content) == "" {
		writeErr(w, http.StatusBadRequest, "compose file is required")
		return
	}
	if err := writeComposeProjectFile(filepath.Join(composeDir, name+".yaml"), content); err != nil {
		writeErr(w, http.StatusBadRequest, err.Error())
		return
	}
	project, err := b.findComposeProject(name)
	if err != nil {
		writeDockerErr(w, err)
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{"project": project})
}

func (b *bridge) handleComposeDelete(w http.ResponseWriter, r *http.Request) {
	name := r.PathValue("name")
	if !composeProjectRe.MatchString(name) {
		writeErr(w, http.StatusBadRequest, "invalid compose project name")
		return
	}
	file := b.managedComposeFile(name)
	if file == "" {
		writeErr(w, http.StatusNotFound, "managed compose project not found")
		return
	}
	if err := os.Remove(file); err != nil {
		writeFileErr(w, err)
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{"ok": true})
}

func capOutput(text string, max int) string {
	text = strings.TrimSpace(text)
	if len(text) > max {
		text = text[len(text)-max:]
	}
	return text
}

func (b *bridge) runCompose(ctx context.Context, project, file string, args ...string) (string, error) {
	composeBin := filepath.Join(binDir, "docker-compose")
	if info, err := os.Stat(composeBin); err != nil || info.IsDir() {
		return "", errors.New("docker-compose binary is not staged")
	}
	cmdArgs := []string{"--project-name", project}
	if file != "" {
		cmdArgs = append(cmdArgs, "--file", file)
	}
	cmdArgs = append(cmdArgs, args...)
	cmd := exec.CommandContext(ctx, composeBin, cmdArgs...)
	if file != "" {
		cmd.Dir = filepath.Dir(file)
	} else {
		cmd.Dir = composeDir
	}
	cmd.Env = []string{
		"PATH=" + binDir + ":/system/bin:/system/xbin:/vendor/bin:/sbin:/usr/sbin:/usr/bin",
		"HOME=" + runtimeDir,
		"TMPDIR=" + runtimeDir + "/tmp",
		"DOCKER_HOST=unix://" + sockPath,
		"DOCKER_CONFIG=" + filepath.Join(runtimeDir, ".docker"),
		"COMPOSE_ANSI=never",
		"NO_COLOR=1",
	}
	var buf bytes.Buffer
	cmd.Stdout = &buf
	cmd.Stderr = &buf
	err := cmd.Run()
	out := capOutput(buf.String(), 64*1024)
	if err != nil {
		if errors.Is(ctx.Err(), context.DeadlineExceeded) {
			if out != "" {
				return out, fmt.Errorf("compose timed out: %s", capOutput(out, 8000))
			}
			return out, errors.New("compose timed out")
		}
		if out != "" {
			return out, fmt.Errorf("%s", capOutput(out, 8000))
		}
		return out, err
	}
	return out, nil
}

func (b *bridge) composeTargetFile(name string) (string, composeProject, error) {
	project, err := b.findComposeProject(name)
	if err != nil {
		return "", composeProject{}, err
	}
	file := b.managedComposeFile(name)
	if file == "" && isComposeConfigAllowed(project.ConfigFile) {
		file = project.ConfigFile
	}
	return file, project, nil
}

func combineComposeOutput(parts ...string) string {
	nonEmpty := make([]string, 0, len(parts))
	for _, part := range parts {
		if trimmed := strings.TrimSpace(part); trimmed != "" {
			nonEmpty = append(nonEmpty, trimmed)
		}
	}
	return strings.Join(nonEmpty, "\n\n")
}

func (b *bridge) handleComposeUp(w http.ResponseWriter, r *http.Request) {
	name := r.PathValue("name")
	if !composeProjectRe.MatchString(name) {
		writeErr(w, http.StatusBadRequest, "invalid compose project name")
		return
	}
	var req struct {
		Pull bool `json:"pull"`
	}
	if r.Body != nil {
		_ = json.NewDecoder(r.Body).Decode(&req)
		if errors.Is(r.Context().Err(), context.Canceled) {
			return
		}
	}
	file, _, err := b.composeTargetFile(name)
	if err != nil {
		if errors.Is(err, os.ErrNotExist) {
			writeErr(w, http.StatusNotFound, "compose project not found")
		} else {
			writeDockerErr(w, err)
		}
		return
	}
	if file == "" {
		writeErr(w, http.StatusBadRequest, "compose file not found for this project")
		return
	}
	ctx, cancel := context.WithTimeout(r.Context(), 10*time.Minute)
	defer cancel()
	var pullOut string
	if req.Pull {
		pullOut, err = b.runCompose(ctx, name, file, "pull")
		if err != nil {
			writeErr(w, http.StatusInternalServerError, err.Error())
			return
		}
	}
	upOut, err := b.runCompose(ctx, name, file, "up", "--detach", "--remove-orphans")
	if err != nil {
		writeErr(w, http.StatusInternalServerError, err.Error())
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{"output": combineComposeOutput(pullOut, upOut)})
}

func (b *bridge) fallbackComposeDown(name string) (string, error) {
	items, err := b.d.listContainers(true)
	if err != nil {
		return "", err
	}
	removed := 0
	for _, item := range items {
		labels := stringMap(item["Labels"])
		if labels["com.docker.compose.project"] != name {
			continue
		}
		id := asString(item["Id"])
		if id == "" {
			continue
		}
		if strings.ToLower(asString(item["State"])) == "running" {
			_, _, _ = b.d.doJSON(60*time.Second, "POST", "/containers/"+url.PathEscape(id)+"/stop?t=8", nil, nil)
		}
		if _, _, err := b.d.doJSON(60*time.Second, "DELETE", "/containers/"+url.PathEscape(id)+"?force=1&v=0", nil, nil); err != nil {
			return "", err
		}
		removed++
	}
	filterRaw, _ := json.Marshal(map[string][]string{
		"label": {"com.docker.compose.project=" + name},
	})
	var networks []map[string]any
	if _, _, err := b.d.doJSON(10*time.Second, "GET", "/networks?filters="+url.QueryEscape(string(filterRaw)), nil, &networks); err == nil {
		for _, network := range networks {
			id := asString(network["Id"])
			if id == "" {
				continue
			}
			_, _, _ = b.d.doJSON(15*time.Second, "DELETE", "/networks/"+url.PathEscape(id), nil, nil)
		}
	}
	if removed == 0 {
		return "No containers were running for this project.", nil
	}
	return fmt.Sprintf("Removed %d container(s) for project %s (compose file unavailable; volumes kept).", removed, name), nil
}

func (b *bridge) handleComposeDown(w http.ResponseWriter, r *http.Request) {
	name := r.PathValue("name")
	if !composeProjectRe.MatchString(name) {
		writeErr(w, http.StatusBadRequest, "invalid compose project name")
		return
	}
	var req struct {
		RemoveVolumes bool `json:"removeVolumes"`
	}
	if r.Body != nil {
		_ = json.NewDecoder(r.Body).Decode(&req)
		if errors.Is(r.Context().Err(), context.Canceled) {
			return
		}
	}
	file, _, err := b.composeTargetFile(name)
	if err != nil {
		if errors.Is(err, os.ErrNotExist) {
			writeErr(w, http.StatusNotFound, "compose project not found")
		} else {
			writeDockerErr(w, err)
		}
		return
	}
	ctx, cancel := context.WithTimeout(r.Context(), 10*time.Minute)
	defer cancel()
	if file == "" {
		out, err := b.fallbackComposeDown(name)
		if err != nil {
			writeDockerErr(w, err)
			return
		}
		writeJSON(w, http.StatusOK, map[string]any{"output": out})
		return
	}
	args := []string{"down", "--remove-orphans"}
	if req.RemoveVolumes {
		args = append(args, "--volumes")
	}
	out, err := b.runCompose(ctx, name, file, args...)
	if err != nil {
		writeErr(w, http.StatusInternalServerError, err.Error())
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{"output": out})
}

func (b *bridge) handleComposeRestart(w http.ResponseWriter, r *http.Request) {
	name := r.PathValue("name")
	if !composeProjectRe.MatchString(name) {
		writeErr(w, http.StatusBadRequest, "invalid compose project name")
		return
	}
	file, _, err := b.composeTargetFile(name)
	if err != nil {
		if errors.Is(err, os.ErrNotExist) {
			writeErr(w, http.StatusNotFound, "compose project not found")
		} else {
			writeDockerErr(w, err)
		}
		return
	}
	if file == "" {
		writeErr(w, http.StatusBadRequest, "compose file not found for this project")
		return
	}
	ctx, cancel := context.WithTimeout(r.Context(), 10*time.Minute)
	defer cancel()
	out, err := b.runCompose(ctx, name, file, "restart")
	if err != nil {
		writeErr(w, http.StatusInternalServerError, err.Error())
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{"output": out})
}
