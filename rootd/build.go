package main

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"net/http"
	"os"
	"os/exec"
	"path/filepath"
	"regexp"
	"sort"
	"strconv"
	"strings"
	"time"
)

const (
	maxBuildTags          = 16
	maxBuildArgs          = 64
	maxBuildArgValueLen   = 4096
	maxBuildContextLen    = 1024
	maxBuildDockerfileLen = 512
	maxBuildTargetLen     = 128
	maxBuildRequestBytes  = 64 * 1024
	buildCommandTimeout   = 15 * time.Minute
	maxBuildOutputBytes   = 64 * 1024
	maxBuildErrorOutBytes = 8 * 1024
	maxBuildExtraHosts    = 64
	maxBuildShmSizeBytes  = 1024 * 1024 * 1024 * 1024
)

var (
	buildTagRe     = regexp.MustCompile(`^[A-Za-z0-9][A-Za-z0-9._/:@-]{0,511}$`)
	buildArgNameRe = regexp.MustCompile(`^[A-Za-z_][A-Za-z0-9_]*$`)
	buildTargetRe  = regexp.MustCompile(`^[A-Za-z0-9][A-Za-z0-9._-]{0,127}$`)
	buildNetworkRe = regexp.MustCompile(`^[A-Za-z0-9][A-Za-z0-9_.:-]{0,127}$`)
)

type buildImageRequest struct {
	Context    string            `json:"context"`
	Dockerfile string            `json:"dockerfile"`
	Tags       []string          `json:"tags"`
	BuildArgs  map[string]string `json:"buildArgs,omitempty"`
	Labels     map[string]string `json:"labels,omitempty"`
	Target       string            `json:"target,omitempty"`
	Network      string            `json:"network,omitempty"`
	ExtraHosts   []string          `json:"extraHosts,omitempty"`
	ShmSizeBytes int64             `json:"shmSizeBytes,omitempty"`
	NoCache      bool              `json:"noCache,omitempty"`
	Pull         bool              `json:"pull,omitempty"`
	Load         *bool             `json:"load,omitempty"`
}

func (b *bridge) registerBuildRoutes(mux *http.ServeMux) {
	mux.HandleFunc("POST /v1/images/build", b.handleImagesBuild)
}

func normalizeBuildRequest(req *buildImageRequest) error {
	ctxPath := strings.TrimSpace(req.Context)
	if ctxPath == "" {
		ctxPath = "/workspace"
	}
	if len(ctxPath) > maxBuildContextLen || strings.ContainsRune(ctxPath, 0) {
		return errors.New("invalid build context path")
	}
	req.Context = ctxPath

	dockerfile := strings.TrimSpace(req.Dockerfile)
	if dockerfile == "" {
		dockerfile = "Dockerfile"
	}
	if len(dockerfile) > maxBuildDockerfileLen || strings.ContainsRune(dockerfile, 0) ||
		strings.HasPrefix(dockerfile, "/") {
		return errors.New("dockerfile must be a relative path inside the build context")
	}
	for _, seg := range strings.Split(filepath.ToSlash(dockerfile), "/") {
		if seg == ".." {
			return errors.New("dockerfile must be a relative path inside the build context")
		}
	}
	req.Dockerfile = filepath.ToSlash(dockerfile)

	tags := make([]string, 0, len(req.Tags))
	seen := map[string]bool{}
	for _, raw := range req.Tags {
		tag := strings.TrimSpace(raw)
		if tag == "" {
			continue
		}
		if !buildTagRe.MatchString(tag) {
			return fmt.Errorf("invalid image tag: %s", tag)
		}
		if seen[tag] {
			continue
		}
		seen[tag] = true
		tags = append(tags, tag)
	}
	if len(tags) == 0 {
		return errors.New("at least one image tag is required")
	}
	if len(tags) > maxBuildTags {
		return fmt.Errorf("too many image tags (max %d)", maxBuildTags)
	}
	req.Tags = tags

	if len(req.BuildArgs) > maxBuildArgs {
		return fmt.Errorf("too many build args (max %d)", maxBuildArgs)
	}
	args := make(map[string]string, len(req.BuildArgs))
	for rawKey, value := range req.BuildArgs {
		key := strings.TrimSpace(rawKey)
		if !buildArgNameRe.MatchString(key) {
			return fmt.Errorf("invalid build arg name: %s", rawKey)
		}
		if strings.ContainsRune(value, 0) || len(value) > maxBuildArgValueLen {
			return fmt.Errorf("invalid value for build arg %s", key)
		}
		args[key] = value
	}
	req.BuildArgs = args

	if len(req.Labels) > maxBuildArgs {
		return fmt.Errorf("too many build labels (max %d)", maxBuildArgs)
	}
	labels, err := normalizeKeyValues(req.Labels)
	if err != nil {
		return fmt.Errorf("build label: %w", err)
	}
	for key, value := range labels {
		if strings.ContainsRune(value, 0) || len(value) > maxBuildArgValueLen {
			return fmt.Errorf("invalid value for build label %s", key)
		}
	}
	req.Labels = labels

	target := strings.TrimSpace(req.Target)
	if len(target) > maxBuildTargetLen || (target != "" && !buildTargetRe.MatchString(target)) {
		return fmt.Errorf("invalid build target: %s", target)
	}
	req.Target = target

	network := strings.TrimSpace(req.Network)
	if network != "" && !buildNetworkRe.MatchString(network) {
		return fmt.Errorf("invalid build network: %s", network)
	}
	req.Network = network

	if len(req.ExtraHosts) > maxBuildExtraHosts {
		return fmt.Errorf("too many build extra hosts (max %d)", maxBuildExtraHosts)
	}
	extraHosts, err := normalizeExtraHosts(req.ExtraHosts)
	if err != nil {
		return fmt.Errorf("build extra host: %w", err)
	}
	req.ExtraHosts = extraHosts

	if req.ShmSizeBytes < 0 || req.ShmSizeBytes > maxBuildShmSizeBytes {
		return errors.New("shared memory size must be non-negative and at most 1 TiB")
	}
	return nil
}

func (b *bridge) resolveBuildContext(virtual string) (string, error) {
	cleaned, err := cleanVirtualPath(virtual)
	if err != nil {
		return "", errors.New("invalid build context path")
	}
	switch {
	case cleaned == "/workspace" || strings.HasPrefix(cleaned, "/workspace/"):
		if workspaceDir == "" {
			return "", errors.New("workspace is not configured")
		}
	case cleaned == "/compose" || strings.HasPrefix(cleaned, "/compose/"):
	default:
		return "", errors.New("build context must be under /workspace or /compose")
	}
	physical, _, err := b.resolveVirtual(cleaned, false)
	if err != nil {
		if errors.Is(err, os.ErrNotExist) {
			return "", fmt.Errorf("build context not found: %s", cleaned)
		}
		return "", errors.New("invalid build context path")
	}
	info, err := os.Stat(physical)
	if err != nil {
		return "", fmt.Errorf("build context not found: %s", cleaned)
	}
	if !info.IsDir() {
		return "", fmt.Errorf("build context is not a directory: %s", cleaned)
	}
	return physical, nil
}

func resolveBuildDockerfile(contextDir, dockerfileRel string) (string, string, error) {
	physical, err := secureJoin(contextDir, dockerfileRel, false)
	if err != nil {
		return "", "", fmt.Errorf("dockerfile not found in build context: %s", dockerfileRel)
	}
	info, err := os.Stat(physical)
	if err != nil || !info.Mode().IsRegular() {
		return "", "", fmt.Errorf("dockerfile not found in build context: %s", dockerfileRel)
	}
	rel, err := filepath.Rel(contextDir, physical)
	if err != nil || rel == ".." || strings.HasPrefix(rel, ".."+string(os.PathSeparator)) {
		return "", "", errors.New("dockerfile must be inside the build context")
	}
	return physical, filepath.ToSlash(rel), nil
}

func buildxArgs(req buildImageRequest, dockerfileRel string) []string {
	args := []string{"build", "--progress=plain", "--platform", "linux/arm64"}
	for _, tag := range req.Tags {
		args = append(args, "--tag", tag)
	}
	if dockerfileRel != "" {
		args = append(args, "--file", dockerfileRel)
	}
	keys := make([]string, 0, len(req.BuildArgs))
	for key := range req.BuildArgs {
		keys = append(keys, key)
	}
	sort.Strings(keys)
	for _, key := range keys {
		args = append(args, "--build-arg", key+"="+req.BuildArgs[key])
	}
	labelKeys := make([]string, 0, len(req.Labels))
	for key := range req.Labels {
		labelKeys = append(labelKeys, key)
	}
	sort.Strings(labelKeys)
	for _, key := range labelKeys {
		args = append(args, "--label", key+"="+req.Labels[key])
	}
	for _, host := range req.ExtraHosts {
		args = append(args, "--add-host", host)
	}
	if req.Network != "" {
		args = append(args, "--network", req.Network)
	}
	if req.ShmSizeBytes > 0 {
		args = append(args, "--shm-size", strconv.FormatInt(req.ShmSizeBytes, 10))
	}
	if req.Target != "" {
		args = append(args, "--target", req.Target)
	}
	if req.NoCache {
		args = append(args, "--no-cache")
	}
	if req.Pull {
		args = append(args, "--pull")
	}
	if req.Load == nil || *req.Load {
		args = append(args, "--load")
	}
	return append(args, ".")
}

func (b *bridge) runBuildx(ctx context.Context, contextDir string, args []string) (string, error) {
	bin := filepath.Join(binDir, "docker-buildx")
	if info, err := os.Stat(bin); err != nil || info.IsDir() {
		return "", errors.New("docker-buildx binary is not staged")
	}
	cmd := exec.CommandContext(ctx, bin, args...)
	cmd.Dir = contextDir
	cmd.Env = []string{
		"PATH=" + binDir + ":/system/bin:/system/xbin:/vendor/bin:/sbin:/usr/sbin:/usr/bin",
		"HOME=" + runtimeDir,
		"TMPDIR=" + runtimeDir + "/tmp",
		"DOCKER_HOST=unix://" + sockPath,
		"DOCKER_CONFIG=" + filepath.Join(runtimeDir, ".docker"),
		"BUILDKIT_PROGRESS=plain",
		"DOCKER_CLI_HINTS=false",
		"NO_COLOR=1",
	}
	cmd.WaitDelay = 5 * time.Second
	var buf bytes.Buffer
	cmd.Stdout = &buf
	cmd.Stderr = &buf
	err := cmd.Run()
	out := capOutput(buf.String(), maxBuildOutputBytes)
	if err != nil {
		if errors.Is(ctx.Err(), context.DeadlineExceeded) {
			if out != "" {
				return out, fmt.Errorf("build timed out after %s: %s", buildCommandTimeout, capOutput(out, maxBuildErrorOutBytes))
			}
			return out, fmt.Errorf("build timed out after %s", buildCommandTimeout)
		}
		if errors.Is(ctx.Err(), context.Canceled) {
			return out, errors.New("build canceled")
		}
		if out != "" {
			return out, errors.New(capOutput(out, maxBuildErrorOutBytes))
		}
		return out, err
	}
	return out, nil
}

func (b *bridge) handleImagesBuild(w http.ResponseWriter, r *http.Request) {
	r.Body = http.MaxBytesReader(w, r.Body, maxBuildRequestBytes)
	var req buildImageRequest
	if err := json.NewDecoder(r.Body).Decode(&req); err != nil {
		writeErr(w, http.StatusBadRequest, "invalid JSON body: "+err.Error())
		return
	}
	if err := normalizeBuildRequest(&req); err != nil {
		writeErr(w, http.StatusBadRequest, err.Error())
		return
	}
	contextDir, err := b.resolveBuildContext(req.Context)
	if err != nil {
		writeErr(w, http.StatusBadRequest, err.Error())
		return
	}
	_, dockerfileRel, err := resolveBuildDockerfile(contextDir, req.Dockerfile)
	if err != nil {
		writeErr(w, http.StatusBadRequest, err.Error())
		return
	}
	ctx, cancel := context.WithTimeout(r.Context(), buildCommandTimeout)
	defer cancel()
	out, err := b.runBuildx(ctx, contextDir, buildxArgs(req, dockerfileRel))
	if err != nil {
		writeErr(w, http.StatusInternalServerError, err.Error())
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{
		"output": out,
		"tags":   req.Tags,
	})
}
