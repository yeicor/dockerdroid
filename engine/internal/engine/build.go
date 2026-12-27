package engine

import (
	"context"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"io"
	"os"
	"path"
	"path/filepath"
	"regexp"
	"strconv"
	"strings"
	"sync"
	"time"

	"dockerdroid/engine/internal/apitypes"
	"dockerdroid/engine/internal/archive"
	"dockerdroid/engine/internal/model"
	"dockerdroid/engine/internal/proot"
	"dockerdroid/engine/internal/ref"
)

type buildStage struct {
	name    string
	rootfs  string
	cfg     model.OCIConfig
	workdir string
	shell   []string
	args    map[string]string
}

type dockerInstruction struct {
	Cmd  string
	Rest string
	Line int
	Raw  string
}

func emitBuild(progress func(apitypes.BuildEvent), ev apitypes.BuildEvent) {
	if progress != nil {
		progress(ev)
	}
}

func copyOCIConfig(cfg model.OCIConfig) model.OCIConfig {
	data, err := json.Marshal(cfg)
	if err != nil {
		return cfg
	}
	var out model.OCIConfig
	if err := json.Unmarshal(data, &out); err != nil {
		return cfg
	}
	return out
}

func parseDockerfile(content string) ([]dockerInstruction, error) {
	lines := strings.Split(strings.ReplaceAll(content, "\r\n", "\n"), "\n")
	var logical []struct {
		text string
		line int
	}
	var acc strings.Builder
	startLine := 0
	inCont := false
	for i, raw := range lines {
		lineNo := i + 1
		trimmed := strings.TrimSpace(raw)
		if !inCont {
			if trimmed == "" || strings.HasPrefix(trimmed, "#") {
				continue
			}
			startLine = lineNo
		} else {
			// Comments inside a continuation are ignored by Docker.
			if strings.HasPrefix(strings.TrimSpace(raw), "#") {
				continue
			}
		}
		cont := strings.HasSuffix(strings.TrimRight(raw, " \t"), "\\")
		part := raw
		if cont {
			part = strings.TrimRight(raw, " \t")
			part = strings.TrimSuffix(part, "\\")
		}
		if inCont {
			acc.WriteString(" ")
			acc.WriteString(strings.TrimSpace(part))
		} else {
			acc.WriteString(part)
		}
		if cont {
			inCont = true
			continue
		}
		inCont = false
		logical = append(logical, struct {
			text string
			line int
		}{text: strings.TrimSpace(acc.String()), line: startLine})
		acc.Reset()
	}
	if inCont {
		logical = append(logical, struct {
			text string
			line int
		}{text: strings.TrimSpace(acc.String()), line: startLine})
	}
	var out []dockerInstruction
	for _, l := range logical {
		if l.text == "" {
			continue
		}
		idx := strings.IndexAny(l.text, " \t")
		cmd := l.text
		rest := ""
		if idx >= 0 {
			cmd = l.text[:idx]
			rest = strings.TrimSpace(l.text[idx+1:])
		}
		out = append(out, dockerInstruction{Cmd: strings.ToUpper(cmd), Rest: rest, Line: l.line, Raw: l.text})
	}
	return out, nil
}

var varRe = regexp.MustCompile(`\$\{([A-Za-z_][A-Za-z0-9_]*)(?:(:?-)([^}]*))?\}|\$([A-Za-z_][A-Za-z0-9_]*)`)

func expandVars(s string, vars map[string]string) string {
	return varRe.ReplaceAllStringFunc(s, func(m string) string {
		sub := varRe.FindStringSubmatch(m)
		if sub == nil {
			return m
		}
		name := sub[1]
		if name == "" {
			name = sub[4]
		}
		val, ok := vars[name]
		if !ok {
			if sub[2] != "" {
				return sub[3]
			}
			return ""
		}
		if val == "" && sub[2] == ":-" {
			return sub[3]
		}
		return val
	})
}

func shellWords(s string) ([]string, error) {
	var out []string
	var cur strings.Builder
	inWord := false
	quote := byte(0)
	escaped := false
	for i := 0; i < len(s); i++ {
		c := s[i]
		if escaped {
			cur.WriteByte(c)
			inWord = true
			escaped = false
			continue
		}
		if quote != 0 {
			if c == quote {
				quote = 0
				continue
			}
			if quote == '"' && c == '\\' {
				if i+1 < len(s) {
					next := s[i+1]
					if next == '"' || next == '\\' || next == '$' || next == '`' {
						i++
						cur.WriteByte(next)
						continue
					}
				}
			}
			cur.WriteByte(c)
			inWord = true
			continue
		}
		switch c {
		case '\\':
			escaped = true
			inWord = true
		case '\'', '"':
			quote = c
			inWord = true
		case ' ', '\t':
			if inWord {
				out = append(out, cur.String())
				cur.Reset()
				inWord = false
			}
		default:
			cur.WriteByte(c)
			inWord = true
		}
	}
	if escaped {
		cur.WriteByte('\\')
	}
	if quote != 0 {
		return nil, fmt.Errorf("unterminated quote in %q", s)
	}
	if inWord {
		out = append(out, cur.String())
	}
	return out, nil
}

func parseKeyValuePairs(rest string, vars map[string]string) ([][2]string, error) {
	words, err := shellWords(rest)
	if err != nil {
		return nil, err
	}
	if len(words) == 0 {
		return nil, fmt.Errorf("expected key=value")
	}
	// Legacy form: KEY value (no '=' in the first word).
	if !strings.Contains(words[0], "=") {
		idx := strings.IndexAny(rest, " \t")
		if idx < 0 {
			return nil, fmt.Errorf("expected key=value")
		}
		key := strings.TrimSpace(rest[:idx])
		val := strings.TrimSpace(rest[idx+1:])
		if len(val) >= 2 && ((val[0] == '"' && val[len(val)-1] == '"') || (val[0] == '\'' && val[len(val)-1] == '\'')) {
			val = val[1 : len(val)-1]
		}
		return [][2]string{{key, expandVars(val, vars)}}, nil
	}
	var out [][2]string
	for _, w := range words {
		i := strings.IndexByte(w, '=')
		if i <= 0 {
			return nil, fmt.Errorf("invalid key=value pair %q", w)
		}
		out = append(out, [2]string{w[:i], expandVars(w[i+1:], vars)})
	}
	return out, nil
}

func stageVars(stage *buildStage) map[string]string {
	vars := map[string]string{}
	for k, v := range stage.args {
		vars[k] = v
	}
	for _, e := range stage.cfg.Config.Env {
		if i := strings.IndexByte(e, '='); i > 0 {
			vars[e[:i]] = e[i+1:]
		}
	}
	return vars
}

// Build builds a native arm64 image from a Dockerfile and a tarred build
// context stream, emitting NDJSON-friendly progress events.
func (e *Engine) Build(ctx context.Context, contextTar io.Reader, dockerfileName string, tags []string, buildArgs map[string]string, platformStr string, progress func(apitypes.BuildEvent)) (model.Image, error) {
	if platformStr != "" {
		if err := validateNativePlatform(model.ParsePlatform(platformStr)); err != nil {
			return model.Image{}, err
		}
	}
	var tagNames []string
	seenTag := map[string]bool{}
	for _, t := range tags {
		r, err := ref.ParseTag(t)
		if err != nil {
			return model.Image{}, fmt.Errorf("invalid tag %q: %w", t, err)
		}
		d := r.Display()
		if !seenTag[d] {
			seenTag[d] = true
			tagNames = append(tagNames, d)
		}
	}

	tmpBase := e.tmpDir()
	if err := os.MkdirAll(tmpBase, 0700); err != nil {
		return model.Image{}, err
	}
	buildTmp, err := os.MkdirTemp(tmpBase, "build-*")
	if err != nil {
		return model.Image{}, err
	}
	defer archive.ForceRemoveAll(buildTmp)

	tarPath := filepath.Join(buildTmp, "context.tar")
	tf, err := os.Create(tarPath)
	if err != nil {
		return model.Image{}, err
	}
	if _, err := io.Copy(tf, contextTar); err != nil {
		tf.Close()
		return model.Image{}, fmt.Errorf("read build context: %w", err)
	}
	if err := tf.Close(); err != nil {
		return model.Image{}, err
	}
	ctxDir := filepath.Join(buildTmp, "context")
	if err := os.MkdirAll(ctxDir, 0700); err != nil {
		return model.Image{}, err
	}
	if err := archive.ApplyLayer(ctxDir, tarPath, "application/x-tar", "", nil); err != nil {
		return model.Image{}, fmt.Errorf("unpack build context: %w", err)
	}
	_ = os.Remove(tarPath)

	dfName := strings.TrimSpace(dockerfileName)
	if dfName == "" {
		dfName = "Dockerfile"
	}
	dfClean, err := archive.CleanTarName(dfName)
	if err != nil || dfClean == "" {
		return model.Image{}, fmt.Errorf("invalid Dockerfile path %q", dockerfileName)
	}
	dfBytes, err := os.ReadFile(filepath.Join(ctxDir, filepath.FromSlash(dfClean)))
	if err != nil {
		return model.Image{}, fmt.Errorf("read Dockerfile: %w", err)
	}
	instructions, err := parseDockerfile(string(dfBytes))
	if err != nil {
		return model.Image{}, err
	}
	if len(instructions) == 0 {
		return model.Image{}, fmt.Errorf("Dockerfile is empty")
	}

	var stages []*buildStage
	var current *buildStage
	stageByName := map[string]*buildStage{}
	globalArgs := map[string]string{}
	globalArgNames := map[string]bool{}
	var tempRoots []string
	defer func() {
		for _, r := range tempRoots {
			_ = archive.ForceRemoveAll(r)
		}
	}()
	var buildBindTargets []string

	for _, ins := range instructions {
		emitBuild(progress, apitypes.BuildEvent{Stream: "step", Message: fmt.Sprintf("#%d %s", ins.Line, ins.Raw)})
		switch ins.Cmd {
		case "ARG":
			rest := expandVars(ins.Rest, globalArgs)
			name := rest
			defVal := ""
			hasDef := false
			if i := strings.IndexByte(rest, '='); i >= 0 {
				name = rest[:i]
				defVal = rest[i+1:]
				hasDef = true
			}
			name = strings.TrimSpace(name)
			if name == "" {
				return model.Image{}, fmt.Errorf("line %d: ARG requires a name", ins.Line)
			}
			val := ""
			if current == nil {
				if supplied, ok := buildArgs[name]; ok {
					val = supplied
				} else if hasDef {
					val = defVal
				}
				globalArgs[name] = val
				globalArgNames[name] = true
			} else {
				if supplied, ok := buildArgs[name]; ok {
					val = supplied
				} else if hasDef {
					val = expandVars(defVal, stageVars(current))
				} else if v, ok := current.args[name]; ok {
					val = v
				} else if v, ok := globalArgs[name]; ok && globalArgNames[name] {
					val = v
				}
				current.args[name] = val
			}
			continue
		case "FROM":
			if current != nil {
				// Finish previous stage; keep it available by name/for COPY.
			}
			rest := ins.Rest
			fromPlatform := ""
			for {
				trim := strings.TrimSpace(rest)
				if strings.HasPrefix(trim, "--platform=") {
					sp := strings.IndexAny(trim, " \t")
					if sp < 0 {
						return model.Image{}, fmt.Errorf("line %d: FROM missing image", ins.Line)
					}
					fromPlatform = expandVars(strings.TrimPrefix(trim[:sp], "--platform="), globalArgs)
					rest = strings.TrimSpace(trim[sp+1:])
					continue
				}
				break
			}
			if fromPlatform != "" {
				if err := validateNativePlatform(model.ParsePlatform(fromPlatform)); err != nil {
					return model.Image{}, err
				}
			}
			words, err := shellWords(rest)
			if err != nil || len(words) == 0 {
				return model.Image{}, fmt.Errorf("line %d: invalid FROM", ins.Line)
			}
			baseRef := expandVars(words[0], globalArgs)
			stageName := ""
			if len(words) >= 3 && strings.EqualFold(words[1], "AS") {
				stageName = strings.ToLower(words[2])
				if !containerNameRe.MatchString(stageName) {
					return model.Image{}, fmt.Errorf("line %d: invalid stage name %q", ins.Line, stageName)
				}
			} else if len(words) != 1 {
				return model.Image{}, fmt.Errorf("line %d: invalid FROM syntax", ins.Line)
			}
			rootDir, err := os.MkdirTemp(buildTmp, "stage-*")
			if err != nil {
				return model.Image{}, err
			}
			tempRoots = append(tempRoots, rootDir)
			_ = os.RemoveAll(rootDir)
			var cfg model.OCIConfig
			if prev, ok := stageByName[strings.ToLower(baseRef)]; ok && prev != nil {
				if err := archive.CopyPath(prev.rootfs, rootDir); err != nil {
					return model.Image{}, fmt.Errorf("line %d: copy stage %s: %w", ins.Line, baseRef, err)
				}
				cfg = copyOCIConfig(prev.cfg)
			} else if strings.EqualFold(baseRef, "scratch") {
				if err := os.MkdirAll(rootDir, 0755); err != nil {
					return model.Image{}, err
				}
				cfg = model.OCIConfig{OS: "linux", Architecture: "arm64"}
			} else {
				img, err := e.resolveImageForCreate(ctx, baseRef, "linux/arm64", true)
				if err != nil {
					return model.Image{}, fmt.Errorf("line %d: FROM %s: %w", ins.Line, baseRef, err)
				}
				imageRoot, err := e.store.ImageRootfs(img.ID)
				if err != nil {
					return model.Image{}, err
				}
				if err := e.copyImageRootfs(imageRoot, rootDir); err != nil {
					return model.Image{}, fmt.Errorf("line %d: copy base image: %w", ins.Line, err)
				}
				cfg = copyOCIConfig(img.Config)
				cfg.OS = "linux"
				cfg.Architecture = "arm64"
			}
			st := &buildStage{
				name:   stageName,
				rootfs: rootDir,
				cfg:    cfg,
				workdir: cfg.Config.WorkingDir,
				shell:  append([]string(nil), cfg.Config.Shell...),
				args:   map[string]string{},
			}
			if st.workdir == "" {
				st.workdir = "/"
			}
			if !strings.HasPrefix(st.workdir, "/") {
				st.workdir = "/" + st.workdir
			}
			st.workdir = path.Clean(st.workdir)
			if len(st.shell) == 0 {
				st.shell = []string{"/bin/sh", "-c"}
			}
			for k, v := range globalArgs {
				st.args[k] = v
			}
			if stageName != "" {
				stageByName[stageName] = st
			}
			stages = append(stages, st)
			current = st
			continue
		case "RUN":
			if current == nil {
				return model.Image{}, fmt.Errorf("line %d: RUN before FROM", ins.Line)
			}
			args, err := dockerCommandArgs(ins.Rest, current.shell)
			if err != nil {
				return model.Image{}, fmt.Errorf("line %d: %w", ins.Line, err)
			}
			if len(args) == 0 {
				return model.Image{}, fmt.Errorf("line %d: empty RUN", ins.Line)
			}
			uinfo, err := resolveUser(current.rootfs, current.cfg.Config.User)
			if err != nil {
				return model.Image{}, fmt.Errorf("line %d: %w", ins.Line, err)
			}
			argEnv := make([]string, 0, len(current.args))
			for k, v := range current.args {
				argEnv = append(argEnv, k+"="+v)
			}
			env := mergeEnv(argEnv, current.cfg.Config.Env)
			if !envHas(env, "PATH") {
				env = envSet(env, "PATH", "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin")
			}
			if !envHas(env, "HOME") {
				home := uinfo.home
				if home == "" {
					home = "/root"
				}
				env = envSet(env, "HOME", home)
			}
			binds, err := e.buildRunBinds(current.rootfs, &buildBindTargets)
			if err != nil {
				return model.Image{}, err
			}
			args, err = resolveExecArgs(current.rootfs, current.workdir, env, args)
			if err != nil {
				return model.Image{}, fmt.Errorf("line %d: RUN failed: %w", ins.Line, err)
			}
			spec := proot.Spec{
				Rootfs:  current.rootfs,
				Workdir: current.workdir,
				UID:     uinfo.uid,
				GID:     uinfo.gid,
				Env:     env,
				Args:    args,
				Binds:   binds,
			}
			code, runErr := e.runBuildStep(ctx, spec, func(data []byte) {
				emitBuild(progress, apitypes.BuildEvent{Stream: "log", Message: string(data)})
			})
			if runErr != nil {
				return model.Image{}, fmt.Errorf("line %d: RUN failed: %w", ins.Line, runErr)
			}
			if code != 0 {
				return model.Image{}, fmt.Errorf("line %d: RUN %q returned non-zero exit code %d", ins.Line, ins.Rest, code)
			}
		case "COPY", "ADD":
			if current == nil {
				return model.Image{}, fmt.Errorf("line %d: %s before FROM", ins.Line, ins.Cmd)
			}
			if err := e.buildCopy(ctx, current, ins, ctxDir, stageByName, progress); err != nil {
				return model.Image{}, err
			}
		case "ENV":
			if current == nil {
				return model.Image{}, fmt.Errorf("line %d: ENV before FROM", ins.Line)
			}
			pairs, err := parseKeyValuePairs(ins.Rest, stageVars(current))
			if err != nil {
				return model.Image{}, fmt.Errorf("line %d: ENV: %w", ins.Line, err)
			}
			for _, p := range pairs {
				current.cfg.Config.Env = envSet(current.cfg.Config.Env, p[0], p[1])
			}
		case "WORKDIR":
			if current == nil {
				return model.Image{}, fmt.Errorf("line %d: WORKDIR before FROM", ins.Line)
			}
			wd := expandVars(ins.Rest, stageVars(current))
			if wd == "" {
				return model.Image{}, fmt.Errorf("line %d: WORKDIR requires a path", ins.Line)
			}
			if !strings.HasPrefix(wd, "/") {
				wd = path.Join(current.workdir, wd)
			}
			wd = path.Clean("/" + wd)
			if _, err := archive.EnsureDir(current.rootfs, wd, 0755); err != nil {
				return model.Image{}, fmt.Errorf("line %d: WORKDIR %s: %w", ins.Line, wd, err)
			}
			current.workdir = wd
			current.cfg.Config.WorkingDir = wd
		case "USER":
			if current == nil {
				return model.Image{}, fmt.Errorf("line %d: USER before FROM", ins.Line)
			}
			u := strings.TrimSpace(expandVars(ins.Rest, stageVars(current)))
			if u == "" {
				return model.Image{}, fmt.Errorf("line %d: USER requires a user", ins.Line)
			}
			current.cfg.Config.User = u
		case "CMD":
			if current == nil {
				return model.Image{}, fmt.Errorf("line %d: CMD before FROM", ins.Line)
			}
			cmd, err := dockerCommandArgs(ins.Rest, current.shell)
			if err != nil {
				return model.Image{}, fmt.Errorf("line %d: CMD: %w", ins.Line, err)
			}
			current.cfg.Config.Cmd = cmd
		case "ENTRYPOINT":
			if current == nil {
				return model.Image{}, fmt.Errorf("line %d: ENTRYPOINT before FROM", ins.Line)
			}
			ep, err := dockerCommandArgs(ins.Rest, current.shell)
			if err != nil {
				return model.Image{}, fmt.Errorf("line %d: ENTRYPOINT: %w", ins.Line, err)
			}
			current.cfg.Config.Entrypoint = ep
			current.cfg.Config.Cmd = nil
		case "EXPOSE":
			if current == nil {
				return model.Image{}, fmt.Errorf("line %d: EXPOSE before FROM", ins.Line)
			}
			if current.cfg.Config.ExposedPorts == nil {
				current.cfg.Config.ExposedPorts = map[string]json.RawMessage{}
			}
			for _, tok := range strings.Fields(expandVars(ins.Rest, stageVars(current))) {
				proto := "tcp"
				p := tok
				if i := strings.IndexByte(tok, '/'); i >= 0 {
					p = tok[:i]
					proto = strings.ToLower(tok[i+1:])
				}
				n, err := strconv.Atoi(p)
				if err != nil || n < 1 || n > 65535 {
					return model.Image{}, fmt.Errorf("line %d: invalid EXPOSE port %q", ins.Line, tok)
				}
				if proto != "tcp" && proto != "udp" {
					return model.Image{}, fmt.Errorf("line %d: invalid EXPOSE protocol %q", ins.Line, proto)
				}
				current.cfg.Config.ExposedPorts[fmt.Sprintf("%d/%s", n, proto)] = json.RawMessage(`{}`)
			}
		case "LABEL":
			if current == nil {
				return model.Image{}, fmt.Errorf("line %d: LABEL before FROM", ins.Line)
			}
			pairs, err := parseKeyValuePairs(ins.Rest, stageVars(current))
			if err != nil {
				return model.Image{}, fmt.Errorf("line %d: LABEL: %w", ins.Line, err)
			}
			if current.cfg.Config.Labels == nil {
				current.cfg.Config.Labels = map[string]string{}
			}
			for _, p := range pairs {
				current.cfg.Config.Labels[p[0]] = p[1]
			}
		case "VOLUME":
			if current == nil {
				return model.Image{}, fmt.Errorf("line %d: VOLUME before FROM", ins.Line)
			}
			if current.cfg.Config.Volumes == nil {
				current.cfg.Config.Volumes = map[string]json.RawMessage{}
			}
			var vols []string
			if strings.HasPrefix(strings.TrimSpace(ins.Rest), "[") {
				if err := json.Unmarshal([]byte(ins.Rest), &vols); err != nil {
					return model.Image{}, fmt.Errorf("line %d: VOLUME: %w", ins.Line, err)
				}
			} else {
				vols, err = shellWords(ins.Rest)
				if err != nil {
					return model.Image{}, fmt.Errorf("line %d: VOLUME: %w", ins.Line, err)
				}
			}
			for _, v := range vols {
				v = expandVars(v, stageVars(current))
				if v == "" {
					continue
				}
				if !strings.HasPrefix(v, "/") {
					v = path.Join(current.workdir, v)
				}
				current.cfg.Config.Volumes[path.Clean(v)] = json.RawMessage(`{}`)
			}
		case "STOPSIGNAL":
			if current == nil {
				return model.Image{}, fmt.Errorf("line %d: STOPSIGNAL before FROM", ins.Line)
			}
			sig := strings.TrimSpace(expandVars(ins.Rest, stageVars(current)))
			if _, err := parseSignal(sig); err != nil {
				return model.Image{}, fmt.Errorf("line %d: STOPSIGNAL: %w", ins.Line, err)
			}
			current.cfg.Config.StopSignal = sig
		case "SHELL":
			if current == nil {
				return model.Image{}, fmt.Errorf("line %d: SHELL before FROM", ins.Line)
			}
			var sh []string
			if err := json.Unmarshal([]byte(ins.Rest), &sh); err != nil || len(sh) == 0 {
				return model.Image{}, fmt.Errorf("line %d: SHELL requires a JSON array", ins.Line)
			}
			current.shell = sh
			current.cfg.Config.Shell = sh
		case "HEALTHCHECK", "MAINTAINER":
			// Accepted for compatibility; health checks are not implemented
			// by the PRoot runtime.
			emitBuild(progress, apitypes.BuildEvent{Stream: "log", Message: ins.Cmd + " is accepted but not enforced by the runtime\n"})
		case "ONBUILD":
			return model.Image{}, fmt.Errorf("line %d: ONBUILD is not supported", ins.Line)
		default:
			return model.Image{}, fmt.Errorf("line %d: unknown Dockerfile instruction %s", ins.Line, ins.Cmd)
		}
	}
	if current == nil || len(stages) == 0 {
		return model.Image{}, fmt.Errorf("Dockerfile has no FROM instruction")
	}
	// Clean up temporary bind placeholders created for RUN, but leave files
	// that a COPY/ADD instruction replaced with real content.
	for _, p := range buildBindTargets {
		if fi, err := os.Stat(p); err == nil && fi.Mode().IsRegular() && fi.Size() == 0 {
			_ = os.Remove(p)
		}
	}

	// Expose useful default PATH/HOME for images that set none? Keep image
	// config as declared to stay faithful to the Dockerfile.

	now := time.Now().UTC().Format(time.RFC3339)
	layerTmp := filepath.Join(buildTmp, "layer.tar")
	lf, err := os.Create(layerTmp)
	if err != nil {
		return model.Image{}, err
	}
	hasher := sha256.New()
	mw := io.MultiWriter(lf, hasher)
	if err := archive.SnapshotTar(current.rootfs, mw); err != nil {
		lf.Close()
		return model.Image{}, fmt.Errorf("snapshot rootfs: %w", err)
	}
	if err := lf.Sync(); err != nil {
		lf.Close()
		return model.Image{}, err
	}
	fi, err := lf.Stat()
	if err != nil {
		lf.Close()
		return model.Image{}, err
	}
	layerSize := fi.Size()
	if err := lf.Close(); err != nil {
		return model.Image{}, err
	}
	diffID := "sha256:" + hex.EncodeToString(hasher.Sum(nil))

	cfg := copyOCIConfig(current.cfg)
	cfg.OS = "linux"
	cfg.Architecture = "arm64"
	cfg.Variant = ""
	cfg.Created = now
	cfg.RootFS = model.RootFS{Type: "layers", DiffIDs: []string{diffID}}
	cfg.History = []model.History{{Created: now, CreatedBy: "DockerDroid build", Comment: "built from " + dfName, EmptyLayer: false}}
	cfgBytes, err := json.Marshal(cfg)
	if err != nil {
		return model.Image{}, err
	}
	cfgSum := sha256.Sum256(cfgBytes)
	imageID := "sha256:" + hex.EncodeToString(cfgSum[:])

	// Store layer and config blobs.
	layerBlob, err := e.store.BlobPath(diffID)
	if err != nil {
		return model.Image{}, err
	}
	if err := os.MkdirAll(filepath.Dir(layerBlob), 0700); err != nil {
		return model.Image{}, err
	}
	if err := os.Rename(layerTmp, layerBlob); err != nil {
		return model.Image{}, err
	}
	cfgBlob, err := e.store.BlobPath(imageID)
	if err == nil {
		_ = os.WriteFile(cfgBlob, cfgBytes, 0644)
	}

	// Install rootfs under image directory.
	imageDir, err := e.store.ImageDir(imageID)
	if err != nil {
		return model.Image{}, err
	}
	finalRoot := filepath.Join(imageDir, "rootfs")
	e.fsMu.Lock()
	if err := os.MkdirAll(imageDir, 0700); err != nil {
		e.fsMu.Unlock()
		return model.Image{}, err
	}
	if _, err := os.Stat(finalRoot); err != nil {
		if err := os.Rename(current.rootfs, finalRoot); err != nil {
			e.fsMu.Unlock()
			return model.Image{}, err
		}
	}
	e.fsMu.Unlock()

	img := model.Image{
		ID:       imageID,
		Platform: model.Platform{OS: "linux", Architecture: "arm64"},
		Config:   cfg,
		Layers: []model.Layer{{
			Digest:    diffID,
			MediaType: "application/vnd.oci.image.layer.v1.tar",
			Size:      layerSize,
			DiffID:    diffID,
		}},
		Size:    layerSize,
		Created: now,
		Source:  "build",
	}

	e.mu.Lock()
	if existing, ok := e.findImageByIDLocked(imageID); ok {
		img.RepoTags = append([]string(nil), existing.RepoTags...)
		img.RepoDigests = append([]string(nil), existing.RepoDigests...)
		e.replaceImageLocked(imageID, img)
	} else {
		e.state.Images = append(e.state.Images, img)
	}
	for _, tag := range tagNames {
		// Untag other images first.
		for i := range e.state.Images {
			other := &e.state.Images[i]
			if other.ID == imageID {
				continue
			}
			kept := other.RepoTags[:0]
			for _, t := range other.RepoTags {
				if !ref.SameTag(t, tag) {
					kept = append(kept, t)
				}
			}
			other.RepoTags = kept
		}
		target, _ := e.findImageByIDLocked(imageID)
		if target != nil {
			found := false
			for _, t := range target.RepoTags {
				if ref.SameTag(t, tag) {
					found = true
					break
				}
			}
			if !found {
				target.RepoTags = append(target.RepoTags, tag)
			}
		}
	}
	if err := e.saveLocked(); err != nil {
		e.mu.Unlock()
		return model.Image{}, err
	}
	final, _ := e.findImageByIDLocked(imageID)
	out := *final
	e.mu.Unlock()
	return out, nil
}

func dockerCommandArgs(rest string, shell []string) ([]string, error) {
	trimmed := strings.TrimSpace(rest)
	if trimmed == "" {
		return nil, fmt.Errorf("missing command")
	}
	if strings.HasPrefix(trimmed, "[") {
		var arr []string
		if err := json.Unmarshal([]byte(trimmed), &arr); err != nil {
			return nil, fmt.Errorf("invalid JSON exec form: %w", err)
		}
		return arr, nil
	}
	sh := shell
	if len(sh) == 0 {
		sh = []string{"/bin/sh", "-c"}
	}
	out := append([]string(nil), sh...)
	return append(out, trimmed), nil
}

func (e *Engine) buildRunBinds(rootfs string, created *[]string) ([]model.Bind, error) {
	var binds []model.Bind
	add := func(src, guest string) error {
		if src == "" {
			return nil
		}
		if _, err := os.Stat(src); err != nil {
			return nil
		}
		host, err := archive.ResolvePath(rootfs, guest, false)
		if err != nil {
			return err
		}
		if _, err := os.Lstat(host); os.IsNotExist(err) {
			if err := os.MkdirAll(filepath.Dir(host), 0755); err != nil {
				return err
			}
			f, err := os.OpenFile(host, os.O_CREATE|os.O_WRONLY, 0644)
			if err != nil {
				return err
			}
			_ = f.Close()
			*created = append(*created, host)
		}
		binds = append(binds, model.Bind{HostPath: src, GuestPath: guest, Type: "injected"})
		return nil
	}
	if err := add(e.store.ResolvConfPath(), "/etc/resolv.conf"); err != nil {
		return nil, err
	}
	if err := add(e.engineBinary, "/usr/local/bin/docker"); err != nil {
		return nil, err
	}
	if e.cfg.DockerSocket != "" {
		if err := add(e.cfg.DockerSocket, "/var/run/docker.sock"); err != nil {
			return nil, err
		}
	}
	return binds, nil
}

func (e *Engine) runBuildStep(ctx context.Context, spec proot.Spec, output func([]byte)) (int, error) {
	p, err := e.rt.Start(spec)
	if err != nil {
		return -1, err
	}
	var wg sync.WaitGroup
	pump := func(r io.ReadCloser) {
		if r == nil {
			return
		}
		wg.Add(1)
		go func() {
			defer wg.Done()
			defer r.Close()
			buf := make([]byte, 16*1024)
			for {
				n, err := r.Read(buf)
				if n > 0 && output != nil {
					cp := append([]byte(nil), buf[:n]...)
					output(cp)
				}
				if err != nil {
					return
				}
			}
		}()
	}
	pump(p.Stdout)
	pump(p.Stderr)
	waitCh := make(chan error, 1)
	go func() { waitCh <- p.Cmd.Wait() }()
	select {
	case <-ctx.Done():
		_ = p.Kill()
		<-waitCh
		wg.Wait()
		return -1, ctx.Err()
	case werr := <-waitCh:
		wg.Wait()
		return proot.ExitCode(werr), nil
	}
}

func (e *Engine) buildCopy(ctx context.Context, stage *buildStage, ins dockerInstruction, ctxDir string, stageByName map[string]*buildStage, progress func(apitypes.BuildEvent)) error {
	vars := stageVars(stage)
	var from, chown, chmodStr string
	rest := ins.Rest
	for {
		trim := strings.TrimSpace(rest)
		if !strings.HasPrefix(trim, "--") {
			break
		}
		sp := strings.IndexAny(trim, " \t")
		flag := trim
		if sp >= 0 {
			flag = trim[:sp]
			rest = strings.TrimSpace(trim[sp+1:])
		} else {
			rest = ""
		}
		flag = expandVars(flag, vars)
		switch {
		case strings.HasPrefix(flag, "--from="):
			from = strings.TrimPrefix(flag, "--from=")
		case strings.HasPrefix(flag, "--chown="):
			chown = strings.TrimPrefix(flag, "--chown=")
		case strings.HasPrefix(flag, "--chmod="):
			chmodStr = strings.TrimPrefix(flag, "--chmod=")
		default:
			// Ignore unknown flags like --link for compatibility.
		}
	}
	_ = chown
	var args []string
	trimmed := strings.TrimSpace(rest)
	if strings.HasPrefix(trimmed, "[") {
		if err := json.Unmarshal([]byte(trimmed), &args); err != nil {
			return fmt.Errorf("line %d: %s: invalid JSON form: %w", ins.Line, ins.Cmd, err)
		}
	} else {
		var err error
		args, err = shellWords(trimmed)
		if err != nil {
			return fmt.Errorf("line %d: %s: %w", ins.Line, ins.Cmd, err)
		}
	}
	if len(args) < 2 {
		return fmt.Errorf("line %d: %s requires at least one source and a destination", ins.Line, ins.Cmd)
	}
	for i := range args {
		args[i] = expandVars(args[i], vars)
	}
	sources := args[:len(args)-1]
	destRaw := args[len(args)-1]
	if ins.Cmd == "ADD" {
		for _, s := range sources {
			if strings.HasPrefix(s, "http://") || strings.HasPrefix(s, "https://") {
				return fmt.Errorf("line %d: ADD remote URLs are not supported", ins.Line)
			}
		}
	}
	destGuest := destRaw
	if !strings.HasPrefix(destGuest, "/") {
		destGuest = path.Join(stage.workdir, destGuest)
	}
	destGuest = path.Clean("/" + destGuest)

	var sourceRoot string
	fromContext := from == ""
	if fromContext {
		sourceRoot = ctxDir
	} else {
		if prev, ok := stageByName[strings.ToLower(from)]; ok && prev != nil {
			sourceRoot = prev.rootfs
		} else {
			img, err := e.resolveImageForCreate(ctx, from, "linux/arm64", true)
			if err != nil {
				return fmt.Errorf("line %d: %s --from=%s: %w", ins.Line, ins.Cmd, from, err)
			}
			sourceRoot, err = e.store.ImageRootfs(img.ID)
			if err != nil {
				return err
			}
		}
	}

	var expandedSources []string
	for _, src := range sources {
		src = strings.TrimSpace(src)
		if src == "" {
			continue
		}
		var matches []string
		var err error
		if fromContext {
			rel := strings.TrimLeft(src, "/")
			clean := path.Clean("/" + rel)
			cleanRel := strings.TrimPrefix(clean, "/")
			if cleanRel == "." || cleanRel == "" {
				cleanRel = "."
			}
			if cleanRel != "." {
				for _, part := range strings.Split(cleanRel, "/") {
					if part == ".." {
						return fmt.Errorf("line %d: COPY source %q escapes build context", ins.Line, src)
					}
				}
			}
			pattern := filepath.Join(ctxDir, filepath.FromSlash(cleanRel))
			matches, err = filepath.Glob(pattern)
			if err != nil {
				return fmt.Errorf("line %d: COPY glob %q: %w", ins.Line, src, err)
			}
			if len(matches) == 0 {
				if _, statErr := os.Lstat(pattern); statErr == nil {
					matches = []string{pattern}
				} else {
					return fmt.Errorf("line %d: COPY failed: file not found in build context: %s", ins.Line, src)
				}
			}
			// Verify matches stay inside context.
			for _, m := range matches {
				relCheck, rerr := filepath.Rel(ctxDir, m)
				if rerr != nil || strings.HasPrefix(relCheck, "..") {
					return fmt.Errorf("line %d: COPY source %q escapes build context", ins.Line, src)
				}
			}
		} else {
			guestSrc := src
			if !strings.HasPrefix(guestSrc, "/") {
				guestSrc = "/" + guestSrc
			}
			// Resolve source directory then glob final component.
			base := path.Base(guestSrc)
			dir := path.Dir(guestSrc)
			if strings.ContainsAny(base, "*?[") {
				hostDir, err := archive.ResolvePath(sourceRoot, dir, true)
				if err != nil {
					return err
				}
				matches, err = filepath.Glob(filepath.Join(hostDir, base))
				if err != nil {
					return fmt.Errorf("line %d: COPY glob %q: %w", ins.Line, src, err)
				}
				if len(matches) == 0 {
					return fmt.Errorf("line %d: COPY failed: file not found in --from source: %s", ins.Line, src)
				}
			} else {
				host, err := archive.ResolvePath(sourceRoot, guestSrc, true)
				if err != nil {
					return err
				}
				if _, err := os.Lstat(host); err != nil {
					return fmt.Errorf("line %d: COPY failed: file not found in --from source: %s", ins.Line, src)
				}
				matches = []string{host}
			}
		}
		expandedSources = append(expandedSources, matches...)
	}
	if len(expandedSources) == 0 {
		return fmt.Errorf("line %d: %s matched no sources", ins.Line, ins.Cmd)
	}
	destIsDir := len(expandedSources) > 1 || strings.HasSuffix(strings.TrimSpace(destRaw), "/")
	if !destIsDir {
		if host, err := archive.ResolvePath(stage.rootfs, destGuest, true); err == nil {
			if fi, err := os.Stat(host); err == nil && fi.IsDir() {
				destIsDir = true
			}
		}
	}
	var modeOverride os.FileMode
	hasMode := false
	if chmodStr != "" {
		if m, err := strconv.ParseUint(chmodStr, 8, 32); err == nil {
			modeOverride = os.FileMode(m)
			hasMode = true
		} else {
			return fmt.Errorf("line %d: invalid --chmod value %q", ins.Line, chmodStr)
		}
	}
	for _, srcHost := range expandedSources {
		fi, err := os.Lstat(srcHost)
		if err != nil {
			return err
		}
		if fi.IsDir() {
			if _, err := archive.EnsureDir(stage.rootfs, destGuest, 0755); err != nil {
				return fmt.Errorf("line %d: %s destination %s: %w", ins.Line, ins.Cmd, destGuest, err)
			}
			entries, err := os.ReadDir(srcHost)
			if err != nil {
				return err
			}
			for _, ent := range entries {
				g := path.Join(destGuest, ent.Name())
				if err := copyIntoRootfs(stage.rootfs, filepath.Join(srcHost, ent.Name()), g); err != nil {
					return fmt.Errorf("line %d: %s %s: %w", ins.Line, ins.Cmd, g, err)
				}
				if hasMode {
					_ = applyMode(path.Join(rootfsHostPath(stage.rootfs), filepath.FromSlash(strings.TrimPrefix(g, "/"))), modeOverride, true)
				}
			}
		} else {
			targetGuest := destGuest
			if destIsDir {
				targetGuest = path.Join(destGuest, filepath.Base(srcHost))
			}
			if err := copyIntoRootfs(stage.rootfs, srcHost, targetGuest); err != nil {
				return fmt.Errorf("line %d: %s %s: %w", ins.Line, ins.Cmd, targetGuest, err)
			}
			if hasMode {
				_ = applyMode(path.Join(rootfsHostPath(stage.rootfs), filepath.FromSlash(strings.TrimPrefix(targetGuest, "/"))), modeOverride, false)
			}
		}
	}
	emitBuild(progress, apitypes.BuildEvent{Stream: "step", Message: fmt.Sprintf("copied %d source(s) to %s", len(expandedSources), destGuest)})
	return nil
}

func rootfsHostPath(rootfs string) string { return rootfs }

func copyIntoRootfs(rootfs, srcHost, guestTarget string) error {
	guestParent := path.Dir(guestTarget)
	parentHost, err := archive.ResolvePath(rootfs, guestParent, true)
	if err != nil {
		return err
	}
	if err := os.MkdirAll(parentHost, 0755); err != nil {
		return err
	}
	target := filepath.Join(parentHost, path.Base(guestTarget))
	srcInfo, srcErr := os.Lstat(srcHost)
	srcIsDir := srcErr == nil && srcInfo.IsDir()
	if fi, err := os.Lstat(target); err == nil {
		targetIsDir := fi.IsDir()
		if targetIsDir && !srcIsDir {
			// Copy file into existing directory under its basename.
			return archive.CopyPath(srcHost, filepath.Join(target, filepath.Base(srcHost)))
		}
		if !(targetIsDir && srcIsDir) {
			if err := archive.ForceRemoveAll(target); err != nil {
				return err
			}
		}
	}
	return archive.CopyPath(srcHost, target)
}

func isDirHost(p string) bool {
	fi, err := os.Stat(p)
	return err == nil && fi.IsDir()
}

func applyMode(p string, mode os.FileMode, recursive bool) error {
	fi, err := os.Lstat(p)
	if err != nil {
		return err
	}
	if fi.Mode()&os.ModeSymlink != 0 {
		return nil
	}
	if err := os.Chmod(p, mode); err != nil {
		return err
	}
	if recursive && fi.IsDir() {
		entries, err := os.ReadDir(p)
		if err != nil {
			return err
		}
		for _, e := range entries {
			_ = applyMode(filepath.Join(p, e.Name()), mode, true)
		}
	}
	return nil
}
