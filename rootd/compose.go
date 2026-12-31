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
	"strconv"
	"strings"
	"sync"
	"time"
)

var composeProjectRe = regexp.MustCompile(`^[a-z0-9][a-z0-9_-]{0,62}$`)
var composeServiceRe = regexp.MustCompile(`^[A-Za-z0-9][A-Za-z0-9_.-]{0,63}$`)

const maxComposeFileBytes = 256 * 1024

type composeProject struct {
	Name       string   `json:"name"`
	Status     string   `json:"status"`
	Managed    bool     `json:"managed"`
	ConfigFile string   `json:"configFile"`
	Running    int      `json:"running"`
	Paused     int      `json:"paused"`
	Total      int      `json:"total"`
	Services   []string `json:"services"`
	UpdatedAt  int64    `json:"updatedAt"`
}

type composeProjectSummary struct {
	project    composeProject
	running    int
	paused     int
	total      int
	services   map[string]bool
	configFile string
	updatedAt  int64
}

func (b *bridge) registerComposeRoutes(mux *http.ServeMux) {
	mux.HandleFunc("GET /v1/compose/projects", b.handleComposeList)
	mux.HandleFunc("GET /v1/compose/projects/{name}", b.handleComposeGet)
	mux.HandleFunc("PUT /v1/compose/projects/{name}", b.handleComposeSave)
	mux.HandleFunc("POST /v1/compose/validate", b.handleComposeValidateContent)
	mux.HandleFunc("DELETE /v1/compose/projects/{name}", b.handleComposeDelete)
	mux.HandleFunc("POST /v1/compose/projects/{name}/up", b.handleComposeUp)
	mux.HandleFunc("POST /v1/compose/projects/{name}/down", b.handleComposeDown)
	mux.HandleFunc("POST /v1/compose/projects/{name}/start", b.handleComposeStart)
	mux.HandleFunc("POST /v1/compose/projects/{name}/restart", b.handleComposeRestart)
	mux.HandleFunc("POST /v1/compose/projects/{name}/stop", b.handleComposeStop)
	mux.HandleFunc("POST /v1/compose/projects/{name}/kill", b.handleComposeKill)
	mux.HandleFunc("POST /v1/compose/projects/{name}/pause", b.handleComposePause)
	mux.HandleFunc("POST /v1/compose/projects/{name}/unpause", b.handleComposeUnpause)
	mux.HandleFunc("POST /v1/compose/projects/{name}/pull", b.handleComposePull)
	mux.HandleFunc("POST /v1/compose/projects/{name}/build", b.handleComposeBuild)
	mux.HandleFunc("POST /v1/compose/projects/{name}/create", b.handleComposeCreate)
	mux.HandleFunc("GET /v1/compose/projects/{name}/config", b.handleComposeConfig)
	mux.HandleFunc("GET /v1/compose/projects/{name}/top", b.handleComposeTop)
	mux.HandleFunc("POST /v1/compose/projects/{name}/scale", b.handleComposeScale)
	mux.HandleFunc("POST /v1/compose/projects/{name}/validate", b.handleComposeValidate)
	mux.HandleFunc("GET /v1/compose/projects/{name}/logs", b.handleComposeLogs)
}

func composeStatus(running, paused, total int) string {
	switch {
	case total == 0:
		return "stopped"
	case running == total:
		return "running"
	case running == 0 && paused == 0:
		return "stopped"
	case running == 0 && paused == total:
		return "paused"
	default:
		return "partial"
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
		Status:     composeStatus(s.running, s.paused, s.total),
		Managed:    s.project.Managed,
		ConfigFile: s.configFile,
		Running:    s.running,
		Paused:     s.paused,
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
		switch strings.ToLower(asString(item["State"])) {
		case "running":
			s.running++
		case "paused":
			s.paused++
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
		Pull          bool `json:"pull"`
		Build         bool `json:"build"`
		ForceRecreate bool `json:"forceRecreate"`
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
	upArgs := []string{"up", "--detach", "--remove-orphans"}
	if req.Build {
		upArgs = append(upArgs, "--build")
	}
	if req.ForceRecreate {
		upArgs = append(upArgs, "--force-recreate")
	}
	upOut, err := b.runCompose(ctx, name, file, upArgs...)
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

func composeDownArgs(removeVolumes bool, removeImages string) ([]string, error) {
	images := strings.ToLower(strings.TrimSpace(removeImages))
	if images != "" && images != "local" && images != "all" {
		return nil, fmt.Errorf("removeImages must be 'local' or 'all'")
	}
	args := []string{"down", "--remove-orphans"}
	if removeVolumes {
		args = append(args, "--volumes")
	}
	if images != "" {
		args = append(args, "--rmi", images)
	}
	return args, nil
}

func (b *bridge) handleComposeDown(w http.ResponseWriter, r *http.Request) {
	name := r.PathValue("name")
	if !composeProjectRe.MatchString(name) {
		writeErr(w, http.StatusBadRequest, "invalid compose project name")
		return
	}
	var req struct {
		RemoveVolumes bool   `json:"removeVolumes"`
		RemoveImages  string `json:"removeImages"`
	}
	if r.Body != nil {
		_ = json.NewDecoder(r.Body).Decode(&req)
		if errors.Is(r.Context().Err(), context.Canceled) {
			return
		}
	}
	if _, err := composeDownArgs(req.RemoveVolumes, req.RemoveImages); err != nil {
		writeErr(w, http.StatusBadRequest, err.Error())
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
	ctx, cancel := context.WithTimeout(r.Context(), 10*time.Minute)
	defer cancel()
	if file == "" {
		out, err := b.fallbackComposeDown(name)
		if err != nil {
			writeDockerErr(w, err)
			return
		}
		if strings.TrimSpace(req.RemoveImages) != "" {
			out = strings.TrimSpace(out) + "\nImages were not removed because the compose file is unavailable."
		}
		writeJSON(w, http.StatusOK, map[string]any{"output": out})
		return
	}
	args, _ := composeDownArgs(req.RemoveVolumes, req.RemoveImages)
	out, err := b.runCompose(ctx, name, file, args...)
	if err != nil {
		writeErr(w, http.StatusInternalServerError, err.Error())
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{"output": out})
}

func composeContainerCanStart(state string) bool {
	return state == "created" || state == "exited" || state == "dead"
}

func (b *bridge) handleComposeStart(w http.ResponseWriter, r *http.Request) {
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
	ctx, cancel := context.WithTimeout(r.Context(), 10*time.Minute)
	defer cancel()
	if file != "" {
		out, err := b.runCompose(ctx, name, file, "start")
		if err != nil {
			writeErr(w, http.StatusInternalServerError, err.Error())
			return
		}
		writeJSON(w, http.StatusOK, map[string]any{"output": out})
		return
	}
	items, err := b.composeContainers(name)
	if err != nil {
		writeDockerErr(w, err)
		return
	}
	started := 0
	for _, c := range items {
		if !composeContainerCanStart(c.State) {
			continue
		}
		if _, _, err := b.d.doJSON(90*time.Second, "POST", "/containers/"+url.PathEscape(c.ID)+"/start", nil, nil); err != nil {
			writeDockerErr(w, err)
			return
		}
		started++
	}
	out := fmt.Sprintf("Started %d container(s) for project %s.", started, name)
	if started == 0 {
		out = "No stopped containers for this project."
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

type composeContainer struct {
	ID    string
	Name  string
	State string
}

func (b *bridge) composeContainers(name string) ([]composeContainer, error) {
	items, err := b.d.listContainers(true)
	if err != nil {
		return nil, err
	}
	out := make([]composeContainer, 0)
	for _, item := range items {
		labels := stringMap(item["Labels"])
		if labels["com.docker.compose.project"] != name {
			continue
		}
		id := asString(item["Id"])
		if id == "" {
			continue
		}
		name := ""
		if names := stringSlice(item["Names"]); len(names) > 0 {
			name = strings.TrimPrefix(names[0], "/")
		}
		out = append(out, composeContainer{
			ID:    id,
			Name:  name,
			State: strings.ToLower(asString(item["State"])),
		})
	}
	return out, nil
}

func (b *bridge) handleComposeStop(w http.ResponseWriter, r *http.Request) {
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
	ctx, cancel := context.WithTimeout(r.Context(), 10*time.Minute)
	defer cancel()
	if file != "" {
		out, err := b.runCompose(ctx, name, file, "stop")
		if err != nil {
			writeErr(w, http.StatusInternalServerError, err.Error())
			return
		}
		writeJSON(w, http.StatusOK, map[string]any{"output": out})
		return
	}
	items, err := b.composeContainers(name)
	if err != nil {
		writeDockerErr(w, err)
		return
	}
	stopped := 0
	for _, c := range items {
		if c.State == "paused" {
			_, _, _ = b.d.doJSON(15*time.Second, "POST", "/containers/"+url.PathEscape(c.ID)+"/unpause", nil, nil)
		}
		if c.State != "running" && c.State != "paused" {
			continue
		}
		if _, _, err := b.d.doJSON(90*time.Second, "POST", "/containers/"+url.PathEscape(c.ID)+"/stop?t=8", nil, nil); err != nil {
			writeDockerErr(w, err)
			return
		}
		stopped++
	}
	out := fmt.Sprintf("Stopped %d container(s) for project %s.", stopped, name)
	if stopped == 0 {
		out = "No running containers for this project."
	}
	writeJSON(w, http.StatusOK, map[string]any{"output": out})
}

func composeKillArgs(signal string) ([]string, error) {
	normalized, err := normalizeStopSignal(signal)
	if err != nil {
		return nil, err
	}
	args := []string{"kill"}
	if normalized != "" {
		args = append(args, "--signal", normalized)
	}
	return args, nil
}

func (b *bridge) handleComposeKill(w http.ResponseWriter, r *http.Request) {
	name := r.PathValue("name")
	if !composeProjectRe.MatchString(name) {
		writeErr(w, http.StatusBadRequest, "invalid compose project name")
		return
	}
	var req struct {
		Signal string `json:"signal"`
	}
	if r.Body != nil {
		_ = json.NewDecoder(r.Body).Decode(&req)
		if errors.Is(r.Context().Err(), context.Canceled) {
			return
		}
	}
	args, err := composeKillArgs(req.Signal)
	if err != nil {
		writeErr(w, http.StatusBadRequest, err.Error())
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
	ctx, cancel := context.WithTimeout(r.Context(), 2*time.Minute)
	defer cancel()
	if file != "" {
		out, err := b.runCompose(ctx, name, file, args...)
		if err != nil {
			writeErr(w, http.StatusInternalServerError, err.Error())
			return
		}
		if strings.TrimSpace(out) == "" {
			out = "Signal sent to project " + name + " containers."
		}
		writeJSON(w, http.StatusOK, map[string]any{"output": out})
		return
	}
	items, err := b.composeContainers(name)
	if err != nil {
		writeDockerErr(w, err)
		return
	}
	signal, _ := normalizeStopSignal(req.Signal)
	killed := 0
	for _, c := range items {
		if c.State != "running" {
			continue
		}
		target := "/containers/" + url.PathEscape(c.ID) + "/kill"
		if signal != "" {
			target += "?signal=" + url.QueryEscape(signal)
		}
		if _, _, err := b.d.doJSON(30*time.Second, "POST", target, nil, nil); err != nil {
			writeDockerErr(w, err)
			return
		}
		killed++
	}
	out := fmt.Sprintf("Sent %s to %d running container(s) for project %s.", signalOrKill(signal), killed, name)
	if killed == 0 {
		out = fmt.Sprintf("No running containers to kill for project %s.", name)
	}
	writeJSON(w, http.StatusOK, map[string]any{"output": out})
}

func signalOrKill(signal string) string {
	if signal == "" {
		return "SIGKILL"
	}
	return signal
}

func (b *bridge) handleComposeContainerStateAction(w http.ResponseWriter, r *http.Request, action string) {
	name := r.PathValue("name")
	if !composeProjectRe.MatchString(name) {
		writeErr(w, http.StatusBadRequest, "invalid compose project name")
		return
	}
	if _, err := b.findComposeProject(name); err != nil {
		if errors.Is(err, os.ErrNotExist) {
			writeErr(w, http.StatusNotFound, "compose project not found")
		} else {
			writeDockerErr(w, err)
		}
		return
	}
	items, err := b.composeContainers(name)
	if err != nil {
		writeDockerErr(w, err)
		return
	}
	want, verb, past := "running", "Pause", "Paused"
	if action == "unpause" {
		want, verb, past = "paused", "Unpause", "Unpaused"
	}
	affected := 0
	for _, c := range items {
		if c.State != want {
			continue
		}
		if _, _, err := b.d.doJSON(30*time.Second, "POST", "/containers/"+url.PathEscape(c.ID)+"/"+action, nil, nil); err != nil {
			writeDockerErr(w, err)
			return
		}
		affected++
	}
	out := fmt.Sprintf("%s %d container(s).", past, affected)
	if affected == 0 {
		out = fmt.Sprintf("No %s containers to %s.", want, strings.ToLower(verb))
	}
	writeJSON(w, http.StatusOK, map[string]any{"output": out})
}

func (b *bridge) handleComposePause(w http.ResponseWriter, r *http.Request) {
	b.handleComposeContainerStateAction(w, r, "pause")
}

func (b *bridge) handleComposeUnpause(w http.ResponseWriter, r *http.Request) {
	b.handleComposeContainerStateAction(w, r, "unpause")
}

func (b *bridge) handleComposePull(w http.ResponseWriter, r *http.Request) {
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
	out, err := b.runCompose(ctx, name, file, "pull")
	if err != nil {
		writeErr(w, http.StatusInternalServerError, err.Error())
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{"output": out})
}

func (b *bridge) handleComposeBuild(w http.ResponseWriter, r *http.Request) {
	name := r.PathValue("name")
	if !composeProjectRe.MatchString(name) {
		writeErr(w, http.StatusBadRequest, "invalid compose project name")
		return
	}
	var req struct {
		NoCache bool `json:"noCache"`
		Pull    bool `json:"pull"`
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
	args := []string{"build"}
	if req.NoCache {
		args = append(args, "--no-cache")
	}
	if req.Pull {
		args = append(args, "--pull")
	}
	ctx, cancel := context.WithTimeout(r.Context(), 15*time.Minute)
	defer cancel()
	out, err := b.runCompose(ctx, name, file, args...)
	if err != nil {
		writeErr(w, http.StatusInternalServerError, err.Error())
		return
	}
	if strings.TrimSpace(out) == "" {
		out = "Compose build completed."
	}
	writeJSON(w, http.StatusOK, map[string]any{"output": out})
}

func (b *bridge) handleComposeCreate(w http.ResponseWriter, r *http.Request) {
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
	out, err := b.runCompose(ctx, name, file, "create")
	if err != nil {
		writeErr(w, http.StatusInternalServerError, err.Error())
		return
	}
	if strings.TrimSpace(out) == "" {
		out = "Compose project containers created."
	}
	writeJSON(w, http.StatusOK, map[string]any{"output": out})
}

func (b *bridge) handleComposeConfig(w http.ResponseWriter, r *http.Request) {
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
	ctx, cancel := context.WithTimeout(r.Context(), 2*time.Minute)
	defer cancel()
	out, err := b.runCompose(ctx, name, file, "config")
	if err != nil {
		writeErr(w, http.StatusBadRequest, err.Error())
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{"output": out})
}

func (b *bridge) handleComposeTop(w http.ResponseWriter, r *http.Request) {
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
	ctx, cancel := context.WithTimeout(r.Context(), 60*time.Second)
	defer cancel()
	out, err := b.runCompose(ctx, name, file, "top")
	if err != nil {
		writeErr(w, http.StatusInternalServerError, err.Error())
		return
	}
	if strings.TrimSpace(out) == "" {
		out = "No running processes for this project."
	}
	writeJSON(w, http.StatusOK, map[string]any{"output": out})
}

func (b *bridge) handleComposeScale(w http.ResponseWriter, r *http.Request) {
	name := r.PathValue("name")
	if !composeProjectRe.MatchString(name) {
		writeErr(w, http.StatusBadRequest, "invalid compose project name")
		return
	}
	var req struct {
		Service  string `json:"service"`
		Replicas *int   `json:"replicas"`
	}
	if err := json.NewDecoder(r.Body).Decode(&req); err != nil {
		writeErr(w, http.StatusBadRequest, "invalid JSON body: "+err.Error())
		return
	}
	service := strings.TrimSpace(req.Service)
	if !composeServiceRe.MatchString(service) {
		writeErr(w, http.StatusBadRequest, "service name is required and must be a valid compose service")
		return
	}
	if req.Replicas == nil {
		writeErr(w, http.StatusBadRequest, "replicas count is required")
		return
	}
	replicas := *req.Replicas
	if replicas < 0 || replicas > 64 {
		writeErr(w, http.StatusBadRequest, "replicas must be between 0 and 64")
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
	out, err := b.runCompose(ctx, name, file, "scale", fmt.Sprintf("%s=%d", service, replicas))
	if err != nil {
		writeErr(w, http.StatusInternalServerError, err.Error())
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{"output": out, "service": service, "replicas": replicas})
}

func (b *bridge) handleComposeValidateContent(w http.ResponseWriter, r *http.Request) {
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
	if strings.ContainsRune(content, 0) {
		writeErr(w, http.StatusBadRequest, "compose file contains invalid characters")
		return
	}
	if len(content) > maxComposeFileBytes {
		writeErr(w, http.StatusBadRequest, fmt.Sprintf("compose file exceeds %d KiB", maxComposeFileBytes/1024))
		return
	}
	if err := os.MkdirAll(composeDir, 0o700); err != nil {
		writeFileErr(w, err)
		return
	}
	_ = os.Chmod(composeDir, 0o700)
	tmp, err := os.CreateTemp(composeDir, ".validate-*.yaml")
	if err != nil {
		writeFileErr(w, err)
		return
	}
	tmpName := tmp.Name()
	defer os.Remove(tmpName)
	if _, err := tmp.WriteString(content); err != nil {
		_ = tmp.Close()
		writeFileErr(w, err)
		return
	}
	if err := tmp.Close(); err != nil {
		writeFileErr(w, err)
		return
	}
	ctx, cancel := context.WithTimeout(r.Context(), 2*time.Minute)
	defer cancel()
	out, err := b.runCompose(ctx, "validate", tmpName, "config", "--quiet")
	if err != nil {
		writeErr(w, http.StatusBadRequest, err.Error())
		return
	}
	if strings.TrimSpace(out) == "" {
		out = "Compose file is valid."
	}
	writeJSON(w, http.StatusOK, map[string]any{"output": out, "valid": true})
}

func (b *bridge) handleComposeValidate(w http.ResponseWriter, r *http.Request) {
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
	ctx, cancel := context.WithTimeout(r.Context(), 2*time.Minute)
	defer cancel()
	out, err := b.runCompose(ctx, name, file, "config", "--quiet")
	if err != nil {
		writeErr(w, http.StatusBadRequest, err.Error())
		return
	}
	if strings.TrimSpace(out) == "" {
		out = "Compose file is valid."
	}
	writeJSON(w, http.StatusOK, map[string]any{"output": out, "valid": true})
}

func (b *bridge) handleComposeLogs(w http.ResponseWriter, r *http.Request) {
	name := r.PathValue("name")
	if !composeProjectRe.MatchString(name) {
		writeErr(w, http.StatusBadRequest, "invalid compose project name")
		return
	}
	tail := 200
	if raw := strings.TrimSpace(r.URL.Query().Get("tail")); raw != "" {
		if parsed, err := strconv.Atoi(raw); err == nil {
			tail = parsed
		}
	}
	if tail < 1 {
		tail = 1
	}
	if tail > 2000 {
		tail = 2000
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
	timestamps := r.URL.Query().Get("timestamps") == "1" || r.URL.Query().Get("timestamps") == "true"
	follow := r.URL.Query().Get("follow") == "1" || r.URL.Query().Get("follow") == "true"
	if follow && file != "" {
		b.streamComposeLogs(w, r, name, file, tail, timestamps)
		return
	}
	ctx, cancel := context.WithTimeout(r.Context(), 60*time.Second)
	defer cancel()
	if file != "" {
		args := []string{"logs", "--no-color", "--tail", strconv.Itoa(tail)}
		if timestamps {
			args = append(args, "--timestamps")
		}
		out, err := b.runCompose(ctx, name, file, args...)
		if err != nil {
			writeErr(w, http.StatusInternalServerError, err.Error())
			return
		}
		w.Header().Set("Content-Type", "text/plain; charset=utf-8")
		_, _ = fmt.Fprint(w, capOutput(out, 256*1024))
		return
	}
	items, err := b.composeContainers(name)
	if err != nil {
		writeDockerErr(w, err)
		return
	}
	parts := make([]string, 0, len(items))
	for _, c := range items {
		text, err := b.containerLogsText(ctx, c.ID, strconv.Itoa(tail), timestamps)
		if err != nil {
			continue
		}
		label := c.Name
		if label == "" {
			label = c.ID[:min(12, len(c.ID))]
		}
		parts = append(parts, "==> "+label+" <==\n"+strings.TrimRight(text, "\r\n"))
	}
	out := strings.Join(parts, "\n\n")
	if out == "" {
		out = "No container logs for this project."
	}
	w.Header().Set("Content-Type", "text/plain; charset=utf-8")
	_, _ = fmt.Fprint(w, capOutput(out, 256*1024))
}

type composeStreamWriter struct {
	w       http.ResponseWriter
	flusher http.Flusher
	mu      sync.Mutex
}

func (s *composeStreamWriter) Write(p []byte) (int, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	n, err := s.w.Write(p)
	if n > 0 {
		s.flusher.Flush()
	}
	return n, err
}

func (b *bridge) streamComposeLogs(w http.ResponseWriter, r *http.Request, project, file string, tail int, timestamps bool) {
	composeBin := filepath.Join(binDir, "docker-compose")
	if info, err := os.Stat(composeBin); err != nil || info.IsDir() {
		writeErr(w, http.StatusInternalServerError, "docker-compose binary is not staged")
		return
	}
	flusher, ok := w.(http.Flusher)
	if !ok {
		writeErr(w, http.StatusInternalServerError, "streaming unsupported")
		return
	}
	args := []string{"logs", "--no-color", "--tail", strconv.Itoa(tail), "--follow"}
	if timestamps {
		args = append(args, "--timestamps")
	}
	cmdArgs := []string{"--project-name", project, "--file", file}
	cmdArgs = append(cmdArgs, args...)
	cmd := exec.CommandContext(r.Context(), composeBin, cmdArgs...)
	cmd.Dir = filepath.Dir(file)
	cmd.Env = []string{
		"PATH=" + binDir + ":/system/bin:/system/xbin:/vendor/bin:/sbin:/usr/sbin:/usr/bin",
		"HOME=" + runtimeDir,
		"TMPDIR=" + runtimeDir + "/tmp",
		"DOCKER_HOST=unix://" + sockPath,
		"DOCKER_CONFIG=" + filepath.Join(runtimeDir, ".docker"),
		"COMPOSE_ANSI=never",
		"NO_COLOR=1",
	}
	w.Header().Set("Content-Type", "text/plain; charset=utf-8")
	w.Header().Set("Cache-Control", "no-cache")
	w.Header().Set("X-Accel-Buffering", "no")
	w.WriteHeader(http.StatusOK)
	flusher.Flush()
	stream := &composeStreamWriter{w: w, flusher: flusher}
	cmd.Stdout = stream
	cmd.Stderr = stream
	if err := cmd.Start(); err != nil {
		_, _ = fmt.Fprintf(stream, "compose logs failed: %v\n", err)
		return
	}
	if err := cmd.Wait(); err != nil && r.Context().Err() == nil {
		_, _ = fmt.Fprintf(stream, "compose logs failed: %v\n", err)
	}
}
