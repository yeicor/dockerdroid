package cli

import (
	"context"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"os"
	"os/signal"
	"path/filepath"
	"regexp"
	"sort"
	"strconv"
	"strings"
	"sync"
	"syscall"
	"time"

	"gopkg.in/yaml.v3"

	"dockerdroid/engine/internal/apitypes"
	"dockerdroid/engine/internal/model"
)

type composeService struct {
	Image         string         `yaml:"image"`
	Build         any            `yaml:"build"`
	Command       any            `yaml:"command"`
	Entrypoint    any            `yaml:"entrypoint"`
	Environment   any            `yaml:"environment"`
	EnvFile       any            `yaml:"env_file"`
	Volumes       []any          `yaml:"volumes"`
	Ports         []any          `yaml:"ports"`
	Labels        any            `yaml:"labels"`
	WorkingDir    string         `yaml:"working_dir"`
	User          string         `yaml:"user"`
	Hostname      string         `yaml:"hostname"`
	ContainerName string         `yaml:"container_name"`
	Restart       string         `yaml:"restart"`
	Tty           bool           `yaml:"tty"`
	StdinOpen     bool           `yaml:"stdin_open"`
	DependsOn     any            `yaml:"depends_on"`
	Platform      string         `yaml:"platform"`
	Deploy        map[string]any `yaml:"deploy"`
	Profiles      []string       `yaml:"profiles"`
	NetworkMode   string         `yaml:"network_mode"`
}

type composeFile struct {
	Name     string                    `yaml:"name"`
	Services map[string]composeService `yaml:"services"`
	Volumes  map[string]any            `yaml:"volumes"`
}

type composeProject struct {
	Name        string
	WorkDir     string
	Files       []string
	File        *composeFile
	Env         map[string]string
	ProjectFlag string
}

var composeVarRe = regexp.MustCompile(`\$\{([A-Za-z_][A-Za-z0-9_]*)(?:(:?-)([^}]*))?\}|\$([A-Za-z_][A-Za-z0-9_]*)`)

func composeExpand(s string, env map[string]string) string {
	return composeVarRe.ReplaceAllStringFunc(s, func(m string) string {
		sub := composeVarRe.FindStringSubmatch(m)
		name := sub[1]
		if name == "" {
			name = sub4(sub)
		}
		op := sub[2]
		arg := sub[3]
		val, ok := env[name]
		if op == ":-" {
			if !ok || val == "" {
				return arg
			}
			return val
		}
		if op == "-" {
			if !ok {
				return arg
			}
			return val
		}
		return val
	})
}

func sub4(m []string) string {
	if len(m) > 4 {
		return m[4]
	}
	return ""
}

func loadComposeEnv(files []string, workDir string) map[string]string {
	env := map[string]string{}
	// Host environment first.
	for _, kv := range os.Environ() {
		if i := strings.IndexByte(kv, '='); i > 0 {
			env[kv[:i]] = kv[i+1:]
		}
	}
	for _, f := range files {
		if !filepath.IsAbs(f) {
			f = filepath.Join(workDir, f)
		}
		data, err := os.ReadFile(f)
		if err != nil {
			continue
		}
		for _, line := range strings.Split(string(data), "\n") {
			line = strings.TrimSpace(line)
			if line == "" || strings.HasPrefix(line, "#") {
				continue
			}
			if i := strings.IndexByte(line, '='); i > 0 {
				k := strings.TrimSpace(line[:i])
				v := strings.TrimSpace(line[i+1:])
				v = strings.Trim(v, "\"'")
				env[k] = v
			}
		}
	}
	return env
}

func findComposeFiles(explicit []string) ([]string, error) {
	if len(explicit) > 0 {
		return explicit, nil
	}
	for _, name := range []string{"compose.yaml", "compose.yml", "docker-compose.yaml", "docker-compose.yml"} {
		if fi, err := os.Stat(name); err == nil && !fi.IsDir() {
			return []string{name}, nil
		}
	}
	return nil, fmt.Errorf("no configuration file provided: not found")
}

func expandAny(v any, env map[string]string) any {
	switch t := v.(type) {
	case string:
		return composeExpand(t, env)
	case []any:
		out := make([]any, len(t))
		for i, x := range t {
			out[i] = expandAny(x, env)
		}
		return out
	case map[string]any:
		out := make(map[string]any, len(t))
		for k, x := range t {
			out[composeExpand(k, env)] = expandAny(x, env)
		}
		return out
	default:
		return v
	}
}

func loadComposeProject(files []string, envFiles []string, projectName, workDir string) (*composeProject, error) {
	if workDir == "" {
		workDir, _ = os.Getwd()
	}
	workDir, _ = filepath.Abs(workDir)
	explicitEnvFiles := envFiles
	// Compose reads .env from the project directory by default.
	if len(envFiles) == 0 {
		explicitEnvFiles = []string{".env"}
	}
	env := loadComposeEnv(explicitEnvFiles, workDir)
	merged := &composeFile{Services: map[string]composeService{}, Volumes: map[string]any{}}
	for _, f := range files {
		path := f
		if !filepath.IsAbs(path) {
			path = filepath.Join(workDir, path)
		}
		data, err := os.ReadFile(path)
		if err != nil {
			return nil, fmt.Errorf("open compose file %s: %w", f, err)
		}
		var cf composeFile
		if err := yaml.Unmarshal(data, &cf); err != nil {
			return nil, fmt.Errorf("parse %s: %w", f, err)
		}
		// Expand variables in the generic way by re-unmarshalling through any.
		var raw any
		if err := yaml.Unmarshal(data, &raw); err == nil {
			expanded := expandAny(raw, env)
			if b, err := yaml.Marshal(expanded); err == nil {
				var cf2 composeFile
				if err := yaml.Unmarshal(b, &cf2); err == nil {
					cf = cf2
				}
			}
		}
		if cf.Name != "" && merged.Name == "" {
			merged.Name = composeExpand(cf.Name, env)
		}
		for name, svc := range cf.Services {
			merged.Services[name] = svc
		}
		for name, v := range cf.Volumes {
			merged.Volumes[name] = v
		}
	}
	name := projectName
	if name == "" {
		name = merged.Name
	}
	if name == "" {
		name = strings.ToLower(filepath.Base(workDir))
	}
	name = sanitizeProjectName(name)
	if len(merged.Services) == 0 {
		return nil, fmt.Errorf("compose file defines no services")
	}
	return &composeProject{Name: name, WorkDir: workDir, Files: files, File: merged, Env: env, ProjectFlag: projectName}, nil
}

func sanitizeProjectName(name string) string {
	name = strings.ToLower(name)
	var b strings.Builder
	for _, r := range name {
		switch {
		case r >= 'a' && r <= 'z', r >= '0' && r <= '9', r == '-', r == '_':
			b.WriteRune(r)
		default:
			b.WriteByte('-')
		}
	}
	out := strings.Trim(b.String(), "-_")
	if out == "" {
		out = "default"
	}
	return out
}

func (p *composeProject) containerName(service string) string {
	svc := p.File.Services[service]
	if svc.ContainerName != "" {
		return svc.ContainerName
	}
	return p.Name + "-" + service + "-1"
}

func toStringSlice(v any) []string {
	switch t := v.(type) {
	case nil:
		return nil
	case string:
		return []string{t}
	case []any:
		out := make([]string, 0, len(t))
		for _, x := range t {
			switch xv := x.(type) {
			case string:
				out = append(out, xv)
			default:
				out = append(out, fmt.Sprint(xv))
			}
		}
		return out
	case []string:
		return t
	default:
		return []string{fmt.Sprint(v)}
	}
}

func asStringMap(v any) map[string]string {
	out := map[string]string{}
	switch t := v.(type) {
	case map[string]any:
		for k, x := range t {
			if x == nil {
				continue
			}
			out[k] = fmt.Sprint(x)
		}
	case map[string]string:
		for k, x := range t {
			out[k] = x
		}
	}
	return out
}

func (p *composeProject) dependencyOrder(selected []string) ([]string, error) {
	// Validate selections.
	if len(selected) == 0 {
		for name := range p.File.Services {
			selected = append(selected, name)
		}
		sort.Strings(selected)
	}
	for _, s := range selected {
		if _, ok := p.File.Services[s]; !ok {
			return nil, fmt.Errorf("no such service: %s", s)
		}
	}
	selSet := map[string]bool{}
	for _, s := range selected {
		selSet[s] = true
	}
	var order []string
	state := map[string]int{} // 0 unvisited, 1 visiting, 2 done
	var visit func(string) error
	visit = func(name string) error {
		if !selSet[name] {
			return nil
		}
		switch state[name] {
		case 1:
			return fmt.Errorf("dependency cycle detected involving service %q", name)
		case 2:
			return nil
		}
		state[name] = 1
		svc := p.File.Services[name]
		var deps []string
		switch d := svc.DependsOn.(type) {
		case []any:
			for _, x := range d {
				if s, ok := x.(string); ok {
					deps = append(deps, s)
				}
			}
		case map[string]any:
			for k := range d {
				deps = append(deps, k)
			}
			sort.Strings(deps)
		case string:
			deps = append(deps, d)
		}
		for _, dep := range deps {
			if _, ok := p.File.Services[dep]; !ok {
				return fmt.Errorf("service %q depends on undefined service %q", name, dep)
			}
			selSet[dep] = true
			if err := visit(dep); err != nil {
				return err
			}
		}
		state[name] = 2
		order = append(order, name)
		return nil
	}
	for _, s := range selected {
		if err := visit(s); err != nil {
			return nil, err
		}
	}
	return order, nil
}

type composeBuildSpec struct {
	Context    string
	Dockerfile string
	Args       []string
	Tags       []string
	Platform   string
}

func (p *composeProject) buildSpec(service string) (*composeBuildSpec, error) {
	svc := p.File.Services[service]
	if svc.Build == nil {
		return nil, nil
	}
	spec := &composeBuildSpec{Platform: svc.Platform, Tags: []string{svc.Image}}
	switch b := svc.Build.(type) {
	case string:
		spec.Context = b
	case map[string]any:
		if c, ok := b["context"].(string); ok {
			spec.Context = c
		}
		if df, ok := b["dockerfile"].(string); ok {
			spec.Dockerfile = df
		}
		switch args := b["args"].(type) {
		case map[string]any:
			var keys []string
			for k := range args {
				keys = append(keys, k)
			}
			sort.Strings(keys)
			for _, k := range keys {
				v := args[k]
				if v == nil {
					if ev, ok := p.Env[k]; ok {
						spec.Args = append(spec.Args, k+"="+ev)
					}
				} else {
					spec.Args = append(spec.Args, k+"="+fmt.Sprint(v))
				}
			}
		case []any:
			for _, x := range args {
				s := fmt.Sprint(x)
				if !strings.Contains(s, "=") {
					if ev, ok := p.Env[s]; ok {
						s += "=" + ev
					}
				}
				spec.Args = append(spec.Args, s)
			}
		}
		if tags := toStringSlice(b["tags"]); len(tags) > 0 {
			spec.Tags = tags
		}
	default:
		return nil, fmt.Errorf("invalid build section for service %s", service)
	}
	if spec.Tags == nil || len(spec.Tags) == 0 || spec.Tags[0] == "" {
		spec.Tags = []string{p.Name + "-" + service}
	}
	if spec.Context == "" {
		spec.Context = "."
	}
	if !filepath.IsAbs(spec.Context) {
		spec.Context = filepath.Join(p.WorkDir, spec.Context)
	}
	if spec.Dockerfile != "" && !filepath.IsAbs(spec.Dockerfile) {
		spec.Dockerfile = filepath.Join(spec.Context, spec.Dockerfile)
	}
	return spec, nil
}

func runComposeBuild(c *Client, spec *composeBuildSpec) int {
	args := []string{}
	for _, t := range spec.Tags {
		args = append(args, "-t", t)
	}
	if spec.Dockerfile != "" {
		args = append(args, "-f", spec.Dockerfile)
	}
	if spec.Platform != "" {
		args = append(args, "--platform", spec.Platform)
	}
	for _, a := range spec.Args {
		args = append(args, "--build-arg", a)
	}
	args = append(args, spec.Context)
	return cmdBuild(c, args)
}

func (p *composeProject) createRequest(service string) (*apitypes.CreateContainerRequest, error) {
	svc := p.File.Services[service]
	req := &apitypes.CreateContainerRequest{
		Image:         svc.Image,
		Name:          p.containerName(service),
		Workdir:       svc.WorkingDir,
		User:          svc.User,
		Hostname:      svc.Hostname,
		RestartPolicy: strings.ToLower(strings.TrimSpace(svc.Restart)),
		Tty:           svc.Tty,
		OpenStdin:     svc.StdinOpen || svc.Tty,
		Platform:      svc.Platform,
		PullIfMissing: true,
		Agent:         "",
		Labels:        map[string]string{},
		ParentContainer: os.Getenv("DOCKERDROID_PARENT_CONTAINER"),
	}
	if req.Image == "" && svc.Build != nil {
		spec, err := p.buildSpec(service)
		if err != nil {
			return nil, err
		}
		req.Image = spec.Tags[0]
	}
	if req.Image == "" {
		return nil, fmt.Errorf("service %s has neither image nor build", service)
	}
	if req.RestartPolicy == "unless-stopped" || req.RestartPolicy == "always" || req.RestartPolicy == "on-failure" || req.RestartPolicy == "" {
	} else if req.RestartPolicy != "no" {
		return nil, fmt.Errorf("service %s: unsupported restart policy %q", service, req.RestartPolicy)
	} else {
		req.RestartPolicy = ""
	}
	if dp, ok := svc.Deploy["replicas"]; ok && dp != nil {
		if n, err := strconv.Atoi(fmt.Sprint(dp)); err == nil && n > 1 {
			return nil, fmt.Errorf("service %s: deploy.replicas=%d is not supported (PRoot engine runs one container per service)", service, n)
		}
	}
	// Command / entrypoint.
	if svc.Command != nil {
		req.OverrideCmd = true
		switch cmd := svc.Command.(type) {
		case string:
			req.Cmd = []string{"/bin/sh", "-c", cmd}
		default:
			req.Cmd = toStringSlice(cmd)
		}
	}
	if svc.Entrypoint != nil {
		req.OverrideEntrypoint = true
		switch ep := svc.Entrypoint.(type) {
		case string:
			req.Entrypoint = []string{"/bin/sh", "-c", ep}
		default:
			req.Entrypoint = toStringSlice(ep)
		}
	}
	// Environment.
	var env []string
	if list, ok := svc.Environment.([]any); ok {
		for _, item := range list {
			s := fmt.Sprint(item)
			if strings.Contains(s, "=") {
				env = append(env, s)
			} else if v, ok := p.Env[s]; ok {
				env = append(env, s+"="+v)
			}
		}
	} else if m, ok := svc.Environment.(map[string]any); ok {
		var keys []string
		for k := range m {
			keys = append(keys, k)
		}
		sort.Strings(keys)
		for _, k := range keys {
			v := m[k]
			if v == nil {
				if ev, ok := p.Env[k]; ok {
					env = append(env, k+"="+ev)
				}
			} else {
				env = append(env, k+"="+fmt.Sprint(v))
			}
		}
	}
	for _, ef := range toStringSlice(svc.EnvFile) {
		path := ef
		if !filepath.IsAbs(path) {
			path = filepath.Join(p.WorkDir, path)
		}
		lines, err := loadEnvFile(path)
		if err != nil {
			return nil, fmt.Errorf("service %s: %w", service, err)
		}
		env = append(env, lines...)
	}
	req.Env = env
	// Labels.
	labels := map[string]string{}
	switch l := svc.Labels.(type) {
	case []any:
		for _, x := range l {
			if eq := strings.IndexByte(fmt.Sprint(x), '='); eq > 0 {
				labels[fmt.Sprint(x)[:eq]] = fmt.Sprint(x)[eq+1:]
			}
		}
	case map[string]any:
		for k, v := range l {
			labels[k] = fmt.Sprint(v)
		}
	}
	labels["com.docker.compose.project"] = p.Name
	labels["com.docker.compose.service"] = service
	labels["com.docker.compose.container-number"] = "1"
	labels["com.docker.compose.oneoff"] = "False"
	labels["com.docker.compose.project.working_dir"] = p.WorkDir
	req.Labels = labels
	// Volumes.
	for _, v := range svc.Volumes {
		spec, err := p.volumeBind(v)
		if err != nil {
			return nil, fmt.Errorf("service %s: %w", service, err)
		}
		if spec != "" {
			req.Binds = append(req.Binds, spec)
		}
	}
	// Ports (recorded for compatibility; host networking is used).
	for _, pt := range svc.Ports {
		s, err := normalizeComposePort(fmt.Sprint(pt))
		if err != nil {
			return nil, fmt.Errorf("service %s: %w", service, err)
		}
		if s != "" {
			req.Ports = append(req.Ports, s)
		}
	}
	return req, nil
}

func (p *composeProject) volumeBind(v any) (string, error) {
	switch t := v.(type) {
	case string:
		parts := strings.Split(t, ":")
		if len(parts) < 2 || len(parts) > 3 {
			return "", fmt.Errorf("invalid volume specification %q", t)
		}
		src, dst := parts[0], parts[1]
		opt := ""
		if len(parts) == 3 {
			opt = ":" + parts[2]
		}
		isPath := strings.HasPrefix(src, ".") || strings.HasPrefix(src, "/") || strings.HasPrefix(src, "~")
		if isPath {
			if strings.HasPrefix(src, "~") {
				home, _ := os.UserHomeDir()
				src = filepath.Join(home, strings.TrimPrefix(src, "~"))
			}
			if !filepath.IsAbs(src) {
				src = filepath.Join(p.WorkDir, src)
			}
			return src + ":" + dst + opt, nil
		}
		return p.volumeName(src) + ":" + dst + opt, nil
	case map[string]any:
		typ := fmt.Sprint(t["type"])
		if typ == "" {
			typ = "volume"
		}
		source := fmt.Sprint(t["source"])
		target := fmt.Sprint(t["target"])
		if target == "" || target == "<nil>" {
			return "", fmt.Errorf("volume target is required")
		}
		ro := ""
		if b, ok := t["read_only"].(bool); ok && b {
			ro = ":ro"
		}
		switch typ {
		case "bind":
			if !filepath.IsAbs(source) {
				source = filepath.Join(p.WorkDir, source)
			}
			return source + ":" + target + ro, nil
		case "volume":
			if source == "" || source == "<nil>" {
				return "", fmt.Errorf("anonymous volumes are not supported; name the volume")
			}
			return p.volumeName(source) + ":" + target + ro, nil
		case "tmpfs":
			return "", fmt.Errorf("tmpfs volumes are not supported (use a named volume or bind mount)")
		default:
			return "", fmt.Errorf("unsupported volume type %q", typ)
		}
	}
	return "", fmt.Errorf("invalid volume entry")
}

func (p *composeProject) volumeName(name string) string {
	if cfg, ok := p.File.Volumes[name].(map[string]any); ok {
		if ext, _ := cfg["external"].(bool); ext {
			return name
		}
		if extMap, ok := cfg["external"].(map[string]any); ok {
			if n, ok := extMap["name"].(string); ok && n != "" {
				return n
			}
			return name
		}
		if n, ok := cfg["name"].(string); ok && n != "" {
			return n
		}
	}
	return p.Name + "_" + name
}

// normalizeComposePort converts short/long compose port syntax into the
// engine's port mapping string format (recorded only; host networking).
func normalizeComposePort(s string) (string, error) {
	if s == "" || s == "<nil>" {
		return "", nil
	}
	// Long syntax was encoded as map[...] by fmt.Sprint; skip in that case.
	if strings.HasPrefix(s, "map[") {
		return "", nil
	}
	// Strip host IP prefix: 127.0.0.1:8080:80 -> 127.0.0.1:8080:80 works with engine.
	proto := ""
	if i := strings.IndexByte(s, '/'); i >= 0 {
		proto = strings.ToLower(s[i+1:])
		s = s[:i]
	}
	parts := strings.Split(s, ":")
	switch len(parts) {
	case 1:
		// Just container port: host port is random/ephemeral normally; use
		// same port as container port for compatibility.
		if _, err := strconv.Atoi(parts[0]); err != nil {
			return "", fmt.Errorf("invalid port %q", s)
		}
		if proto != "" {
			return parts[0] + "/" + proto, nil
		}
		return parts[0], nil
	case 2:
		if _, err := strconv.Atoi(strings.Split(parts[1], "-")[0]); err != nil {
			return "", fmt.Errorf("invalid port %q", s)
		}
		if proto != "" {
			return s + "/" + proto, nil
		}
		return s, nil
	case 3:
		if proto != "" {
			return s + "/" + proto, nil
		}
		return s, nil
	default:
		return "", fmt.Errorf("invalid port %q", s)
	}
}

func cmdCompose(args []string) int {
	files := []string{}
	envFiles := []string{}
	projectName := ""
	workDir := ""
	// Parse global flags until the subcommand.
	i := 0
	for i < len(args) {
		a := args[i]
		if !strings.HasPrefix(a, "-") {
			break
		}
		switch {
		case a == "-f" || a == "--file":
			if i+1 >= len(args) {
				return fail(fmt.Errorf("flag %s requires a value", a))
			}
			i++
			files = append(files, args[i])
		case strings.HasPrefix(a, "--file="):
			files = append(files, strings.TrimPrefix(a, "--file="))
		case strings.HasPrefix(a, "-f="):
			files = append(files, strings.TrimPrefix(a, "-f="))
		case a == "-p" || a == "--project-name":
			if i+1 >= len(args) {
				return fail(fmt.Errorf("flag %s requires a value", a))
			}
			i++
			projectName = args[i]
		case strings.HasPrefix(a, "--project-name="):
			projectName = strings.TrimPrefix(a, "--project-name=")
		case a == "--env-file":
			if i+1 >= len(args) {
				return fail(fmt.Errorf("flag --env-file requires a value"))
			}
			i++
			envFiles = append(envFiles, args[i])
		case a == "--project-directory":
			if i+1 >= len(args) {
				return fail(fmt.Errorf("flag --project-directory requires a value"))
			}
			i++
			workDir = args[i]
		case strings.HasPrefix(a, "--project-directory="):
			workDir = strings.TrimPrefix(a, "--project-directory=")
		case a == "--profile" || a == "--ansi" || a == "--progress" || a == "--parallel":
			i++
		case strings.HasPrefix(a, "--profile=") || strings.HasPrefix(a, "--ansi=") || strings.HasPrefix(a, "--progress=") || strings.HasPrefix(a, "--parallel="):
		case a == "--help" || a == "-h":
			printComposeUsage()
			return 0
		default:
			return fail(fmt.Errorf("unknown flag %s", a))
		}
		i++
	}
	if i >= len(args) {
		printComposeUsage()
		return 1
	}
	sub := args[i]
	rest := args[i+1:]
	composeFiles, err := findComposeFiles(files)
	if err != nil {
		return fail(err)
	}
	if workDir == "" {
		first, _ := filepath.Abs(composeFiles[0])
		workDir = filepath.Dir(first)
	}
	proj, err := loadComposeProject(composeFiles, envFiles, projectName, workDir)
	if err != nil {
		return fail(err)
	}
	c, err := NewClient()
	if err != nil {
		return fail(err)
	}
	if sub != "config" {
		if err := c.ensureEngine(); err != nil {
			return fail(err)
		}
	}
	if sub == "version" {
		fmt.Println("Docker Compose version v2.29.0-dockerdroid")
		return 0
	}
	switch sub {
	case "up":
		return composeUp(c, proj, rest)
	case "down":
		return composeDown(c, proj, rest)
	case "ps":
		return composePs(c, proj, rest)
	case "logs":
		return composeLogs(c, proj, rest)
	case "build":
		return composeBuild(c, proj, rest)
	case "pull":
		return composePull(c, proj, rest)
	case "start", "stop", "restart", "rm":
		return composeLifecycle(c, proj, sub, rest)
	case "config":
		b, err := yaml.Marshal(proj.File)
		if err != nil {
			return fail(err)
		}
		os.Stdout.Write(b)
		return 0
	default:
		return fail(fmt.Errorf("docker compose: unsupported command %q", sub))
	}
}

func printComposeUsage() {
	fmt.Print(`Usage:  docker compose [OPTIONS] COMMAND

Docker Compose plugin for the DockerDroid PRoot engine (host networking).

Options:
  -f, --file FILE             Compose configuration file
  -p, --project-name NAME     Project name
  --env-file FILE             Environment file
  --project-directory DIR     Working directory

Commands:
  up        Create and start containers
  down      Stop and remove containers and networks
  ps        List containers
  logs      View output from containers
  build     Build or rebuild services
  pull      Pull service images
  start     Start services
  stop      Stop services
  restart   Restart services
  rm        Remove stopped service containers
  config    Print the parsed configuration
  version   Show the Compose version
`)
}

func composeUp(c *Client, p *composeProject, args []string) int {
	detach := false
	doBuild := false
	noBuild := false
	forceRecreate := false
	noDeps := false
	timeout := 10
	var selected []string
	for i := 0; i < len(args); i++ {
		a := args[i]
		switch {
		case a == "-d" || a == "--detach":
			detach = true
		case a == "--build":
			doBuild = true
		case a == "--no-build":
			noBuild = true
		case a == "--force-recreate" || a == "--recreate-docker":
			forceRecreate = true
		case a == "--remove-orphans" || a == "--wait" || a == "--wait-timeout" || a == "--quiet-pull" || a == "--no-color" || a == "--no-log-prefix" || a == "--pull" || a == "--no-start":
			if a == "--wait-timeout" {
				i++
			}
		case a == "-t" || a == "--timeout":
			if i+1 < len(args) {
				i++
				timeout, _ = strconv.Atoi(args[i])
			}
		case strings.HasPrefix(a, "--timeout="):
			timeout, _ = strconv.Atoi(strings.TrimPrefix(a, "--timeout="))
		case a == "--no-deps":
			noDeps = true
		case strings.HasPrefix(a, "-") && a != "-":
			return fail(fmt.Errorf("docker compose up: unknown flag %s", a))
		default:
			selected = append(selected, a)
		}
	}
	_ = noDeps
	order, err := p.dependencyOrder(selected)
	if err != nil {
		return fail(err)
	}
	// Build services with build configs.
	for _, svcName := range order {
		svc := p.File.Services[svcName]
		if svc.Build == nil || noBuild {
			continue
		}
		spec, err := p.buildSpec(svcName)
		if err != nil {
			return fail(err)
		}
		needBuild := doBuild || svc.Image == ""
		if !needBuild {
			var ir apitypes.ImageResponse
			if err := c.doJSON("GET", "/v1/images/inspect?ref="+escapePath(svc.Image), nil, &ir); err != nil {
				needBuild = true
			}
		}
		if needBuild {
			fmt.Printf("Building %s\n", svcName)
			if code := runComposeBuild(c, spec); code != 0 {
				return code
			}
		}
	}
	// Create named volumes.
	for _, vname := range p.File.Volumes {
		_ = vname
	}
	for vname := range p.File.Volumes {
		full := p.volumeName(vname)
		var vr apitypes.VolumeResponse
		_ = c.doJSON("POST", "/v1/volumes", apitypes.VolumeRequest{Name: full, Labels: map[string]string{"com.docker.compose.project": p.Name}}, &vr)
	}
	var started []string
	for _, svcName := range order {
		req, err := p.createRequest(svcName)
		if err != nil {
			return fail(err)
		}
		existing := false
		var cr apitypes.ContainerResponse
		if err := c.doJSON("GET", "/v1/containers/"+escapePath(req.Name), nil, &cr); err == nil {
			existing = true
			if forceRecreate {
				if cr.Container.State == "running" {
					_ = c.doJSON("POST", "/v1/containers/"+escapePath(cr.Container.ID)+"/stop", apitypes.StopRequest{TimeoutSeconds: timeout}, nil)
				}
				if err := c.doJSON("DELETE", "/v1/containers/"+escapePath(cr.Container.ID)+"?force=true", nil, nil); err != nil {
					return fail(err)
				}
				existing = false
			}
		}
		if !existing {
			var created apitypes.ContainerResponse
			if err := c.doJSON("POST", "/v1/containers", req, &created); err != nil {
				return fail(err)
			}
			cr = created
		}
		if cr.Container.State != "running" {
			if err := c.doJSON("POST", "/v1/containers/"+escapePath(cr.Container.ID)+"/start", nil, nil); err != nil {
				return fail(err)
			}
		}
		fmt.Printf("Container %s  Started\n", req.Name)
		started = append(started, cr.Container.ID)
	}
	if detach {
		return 0
	}
	// Foreground: follow logs until interrupted or all containers exit.
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	sigCh := make(chan os.Signal, 2)
	signal.Notify(sigCh, syscall.SIGINT, syscall.SIGTERM)
	defer signal.Stop(sigCh)
	go func() {
		<-sigCh
		cancel()
	}()
	var wg sync.WaitGroup
	var outMu sync.Mutex
	for _, cid := range started {
		wg.Add(1)
		go func(id string) {
			defer wg.Done()
			req, _ := newHTTPRequest(ctx, c, "GET", "/v1/containers/"+escapePath(id)+"/logs?follow=1", nil)
			if req == nil {
				return
			}
			resp, err := c.HTTP.Do(req)
			if err != nil {
				return
			}
			defer resp.Body.Close()
			buf := make([]byte, 8192)
			for {
				n, err := resp.Body.Read(buf)
				if n > 0 {
					outMu.Lock()
					_, _ = os.Stdout.Write(buf[:n])
					outMu.Unlock()
				}
				if err != nil {
					return
				}
			}
		}(cid)
	}
	done := make(chan struct{})
	go func() {
		wg.Wait()
		close(done)
	}()
	select {
	case <-done:
	case <-ctx.Done():
		return 130
	}
	return 0
}

func composeDown(c *Client, p *composeProject, args []string) int {
	removeVolumes := false
	timeout := 10
	for i := 0; i < len(args); i++ {
		a := args[i]
		switch {
		case a == "-v" || a == "--volumes":
			removeVolumes = true
		case a == "--remove-orphans" || a == "--rmi" || strings.HasPrefix(a, "--rmi="):
			// accepted; images are kept
		case a == "-t" || a == "--timeout":
			if i+1 < len(args) {
				i++
				timeout, _ = strconv.Atoi(args[i])
			}
		case strings.HasPrefix(a, "--timeout="):
			timeout, _ = strconv.Atoi(strings.TrimPrefix(a, "--timeout="))
		case strings.HasPrefix(a, "-") && a != "-":
			return fail(fmt.Errorf("docker compose down: unknown flag %s", a))
		default:
			return fail(fmt.Errorf("docker compose down: unexpected argument %s", a))
		}
	}
	var list apitypes.ContainersResponse
	if err := c.doJSON("GET", "/v1/containers?all=1", nil, &list); err != nil {
		return fail(err)
	}
	exit := 0
	for _, ct := range list.Containers {
		if ct.Labels["com.docker.compose.project"] != p.Name {
			continue
		}
		if ct.State == "running" {
			_ = c.doJSON("POST", "/v1/containers/"+escapePath(ct.ID)+"/stop", apitypes.StopRequest{TimeoutSeconds: timeout}, nil)
		}
		if err := c.doJSON("DELETE", "/v1/containers/"+escapePath(ct.ID)+"?force=true", nil, nil); err != nil {
			fmt.Fprintln(os.Stderr, err)
			exit = 1
			continue
		}
		fmt.Printf("Container %s  Removed\n", ct.Name)
	}
	if removeVolumes {
		for vname := range p.File.Volumes {
			full := p.volumeName(vname)
			if err := c.doJSON("DELETE", "/v1/volumes/"+escapePath(full), nil, nil); err != nil {
				fmt.Fprintln(os.Stderr, err)
				exit = 1
			} else {
				fmt.Printf("Volume %s  Removed\n", full)
			}
		}
	}
	return exit
}

func composeServiceContainers(c *Client, p *composeProject, selected []string) ([]model.ContainerSummary, error) {
	order, err := p.dependencyOrder(selected)
	if err != nil {
		return nil, err
	}
	want := map[string]string{}
	for _, s := range order {
		want[p.containerName(s)] = s
	}
	var list apitypes.ContainersResponse
	if err := c.doJSON("GET", "/v1/containers?all=1", nil, &list); err != nil {
		return nil, err
	}
	byName := map[string]model.ContainerSummary{}
	for _, ct := range list.Containers {
		byName[ct.Name] = ct
	}
	var out []model.ContainerSummary
	for _, s := range order {
		name := p.containerName(s)
		if ct, ok := byName[name]; ok {
			out = append(out, ct)
		}
	}
	return out, nil
}

func composePs(c *Client, p *composeProject, args []string) int {
	quiet := false
	var selected []string
	for _, a := range args {
		switch {
		case a == "-q" || a == "--quiet":
			quiet = true
		case a == "-a" || a == "--all" || a == "--services" || a == "--format" || strings.HasPrefix(a, "--format="):
			// accepted/basic
		case strings.HasPrefix(a, "-"):
			return fail(fmt.Errorf("docker compose ps: unknown flag %s", a))
		default:
			selected = append(selected, a)
		}
	}
	cts, err := composeServiceContainers(c, p, selected)
	if err != nil {
		return fail(err)
	}
	if quiet {
		for _, ct := range cts {
			fmt.Println(ct.ID)
		}
		return 0
	}
	w := newTable(os.Stdout)
	w.row("NAME", "IMAGE", "COMMAND", "SERVICE", "CREATED", "STATUS")
	for _, ct := range cts {
		cmd := ct.Command
		if len(cmd) > 20 {
			cmd = cmd[:20]
		}
		w.row(ct.Name, ct.Image, cmd, ct.Labels["com.docker.compose.service"], humanAge(ct.CreatedAt), ct.Status)
	}
	w.flush()
	return 0
}

func composeLogs(c *Client, p *composeProject, args []string) int {
	follow := false
	tail := ""
	var selected []string
	for i := 0; i < len(args); i++ {
		a := args[i]
		switch {
		case a == "-f" || a == "--follow":
			follow = true
		case a == "--tail":
			if i+1 < len(args) {
				i++
				tail = args[i]
			}
		case strings.HasPrefix(a, "--tail="):
			tail = strings.TrimPrefix(a, "--tail=")
		case a == "--no-color" || a == "--no-log-prefix" || a == "-t" || a == "--timestamps" || a == "--since" || a == "--until":
			if a == "--since" || a == "--until" {
				i++
			}
		case strings.HasPrefix(a, "--since=") || strings.HasPrefix(a, "--until="):
		case strings.HasPrefix(a, "-") && a != "-":
			return fail(fmt.Errorf("docker compose logs: unknown flag %s", a))
		default:
			selected = append(selected, a)
		}
	}
	cts, err := composeServiceContainers(c, p, selected)
	if err != nil {
		return fail(err)
	}
	if len(cts) == 0 {
		return 0
	}
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	sigCh := make(chan os.Signal, 2)
	signal.Notify(sigCh, syscall.SIGINT, syscall.SIGTERM)
	defer signal.Stop(sigCh)
	go func() {
		<-sigCh
		cancel()
	}()
	var wg sync.WaitGroup
	var mu sync.Mutex
	for _, ct := range cts {
		wg.Add(1)
		go func(ct model.ContainerSummary) {
			defer wg.Done()
			q := "?follow=0"
			if follow {
				q = "?follow=1"
			}
			if tail != "" {
				q += "&tail=" + tail
			}
			req, _ := newHTTPRequest(ctx, c, "GET", "/v1/containers/"+escapePath(ct.ID)+"/logs"+q, nil)
			if req == nil {
				return
			}
			resp, err := c.HTTP.Do(req)
			if err != nil {
				return
			}
			defer resp.Body.Close()
			prefix := "[" + ct.Labels["com.docker.compose.service"] + "] "
			sc := newLinePrefixWriter(&mu, os.Stdout, prefix)
			_, _ = io.Copy(sc, resp.Body)
			sc.Flush()
		}(ct)
	}
	done := make(chan struct{})
	go func() {
		wg.Wait()
		close(done)
	}()
	if follow {
		select {
		case <-done:
		case <-ctx.Done():
		}
	} else {
		<-done
	}
	return 0
}

type linePrefixWriter struct {
	mu     *sync.Mutex
	w      io.Writer
	prefix string
	buf    []byte
}

func newLinePrefixWriter(mu *sync.Mutex, w io.Writer, prefix string) *linePrefixWriter {
	return &linePrefixWriter{mu: mu, w: w, prefix: prefix}
}

func (l *linePrefixWriter) Write(p []byte) (int, error) {
	l.buf = append(l.buf, p...)
	for {
		idx := strings.IndexByte(string(l.buf), '\n')
		if idx < 0 {
			break
		}
		line := string(l.buf[:idx])
		l.buf = l.buf[idx+1:]
		l.mu.Lock()
		_, err := io.WriteString(l.w, l.prefix+line+"\n")
		l.mu.Unlock()
		if err != nil {
			return len(p), err
		}
	}
	return len(p), nil
}

func (l *linePrefixWriter) Flush() {
	if len(l.buf) > 0 {
		l.mu.Lock()
		_, _ = io.WriteString(l.w, l.prefix+string(l.buf)+"\n")
		l.mu.Unlock()
		l.buf = nil
	}
}

func composeBuild(c *Client, p *composeProject, args []string) int {
	var selected []string
	noCache := false
	quiet := false
	for i := 0; i < len(args); i++ {
		a := args[i]
		switch {
		case a == "--no-cache":
			noCache = true
		case a == "-q" || a == "--quiet":
			quiet = true
		case a == "--progress" || a == "--parallell":
			i++
		case strings.HasPrefix(a, "--progress=") || strings.HasPrefix(a, "--parallel="):
		case strings.HasPrefix(a, "-"):
			return fail(fmt.Errorf("docker compose build: unknown flag %s", a))
		default:
			selected = append(selected, a)
		}
	}
	order, err := p.dependencyOrder(selected)
	if err != nil {
		return fail(err)
	}
	for _, svcName := range order {
		if p.File.Services[svcName].Build == nil {
			continue
		}
		spec, err := p.buildSpec(svcName)
		if err != nil {
			return fail(err)
		}
		if noCache {
			// engine always builds from scratch (no layer cache)
		}
		if quiet {
			_ = quiet
		}
		fmt.Printf("Building %s\n", svcName)
		if code := runComposeBuild(c, spec); code != 0 {
			return code
		}
	}
	return 0
}

func composePull(c *Client, p *composeProject, args []string) int {
	var selected []string
	quiet := false
	platform := ""
	for i := 0; i < len(args); i++ {
		a := args[i]
		switch {
		case a == "-q" || a == "--quiet":
			quiet = true
		case a == "--ignore-pull-failures" || a == "--ignore-buildable" || a == "--policy" || a == "--include-deps":
			if a == "--policy" {
				i++
			}
		case strings.HasPrefix(a, "--policy="):
		case a == "--platform":
			i++
			if i < len(args) {
				platform = args[i]
			}
		case strings.HasPrefix(a, "--platform="):
			platform = strings.TrimPrefix(a, "--platform=")
		case strings.HasPrefix(a, "-"):
			return fail(fmt.Errorf("docker compose pull: unknown flag %s", a))
		default:
			selected = append(selected, a)
		}
	}
	order, err := p.dependencyOrder(selected)
	if err != nil {
		return fail(err)
	}
	for _, svcName := range order {
		img := p.File.Services[svcName].Image
		if img == "" {
			continue
		}
		resp, err := pullImage(c, img, platform)
		if err != nil {
			return fail(err)
		}
		if quiet {
			fmt.Println(resp.Image.ID)
		} else {
			fmt.Printf("%s %s\n", svcName, resp.Status)
		}
	}
	return 0
}

func composeLifecycle(c *Client, p *composeProject, action string, args []string) int {
	var selected []string
	force := false
	timeout := 10
	for i := 0; i < len(args); i++ {
		a := args[i]
		switch {
		case a == "-f" || a == "--force":
			force = true
		case a == "-s" || a == "--stop" || a == "--time" || a == "-t":
			if a == "--time" || a == "-t" {
				if i+1 < len(args) {
					i++
					timeout, _ = strconv.Atoi(args[i])
				}
			}
		case strings.HasPrefix(a, "--timeout="):
			timeout, _ = strconv.Atoi(strings.TrimPrefix(a, "--timeout="))
		case strings.HasPrefix(a, "-") && a != "-":
			return fail(fmt.Errorf("docker compose %s: unknown flag %s", action, a))
		default:
			selected = append(selected, a)
		}
	}
	order, err := p.dependencyOrder(selected)
	if err != nil {
		return fail(err)
	}
	exit := 0
	for idx := range order {
		svcName := order[idx]
		if action == "stop" || action == "restart" {
			svcName = order[len(order)-1-idx]
		}
		name := p.containerName(svcName)
		var err error
		switch action {
		case "start":
			err = c.doJSON("POST", "/v1/containers/"+escapePath(name)+"/start", nil, nil)
		case "stop":
			err = c.doJSON("POST", "/v1/containers/"+escapePath(name)+"/stop", apitypes.StopRequest{TimeoutSeconds: timeout}, nil)
		case "restart":
			err = c.doJSON("POST", "/v1/containers/"+escapePath(name)+"/restart", apitypes.StopRequest{TimeoutSeconds: timeout}, nil)
		case "rm":
			err = c.doJSON("DELETE", "/v1/containers/"+escapePath(name)+"?force="+strconv.FormatBool(force), nil, nil)
		}
		if err != nil {
			fmt.Fprintln(os.Stderr, err)
			exit = 1
			continue
		}
		fmt.Printf("Container %s  %s\n", name, strings.Title(action))
	}
	return exit
}

func newHTTPRequest(ctx context.Context, c *Client, method, path string, body io.Reader) (*http.Request, error) {
	req, err := c.newRequest(method, path, body, "")
	if err != nil {
		return nil, err
	}
	return req.WithContext(ctx), nil
}

var _ = json.Marshal
var _ = time.Second
