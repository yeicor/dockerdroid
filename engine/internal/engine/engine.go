// Package engine implements the DockerDroid container engine: image pulls,
// persistent image/container/volume state, PRoot-backed lifecycle management
// and exec sessions.
package engine

import (
	"context"
	"crypto/rand"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"net"
	"os"
	"os/exec"
	"path/filepath"
	"runtime"
	"strings"
	"sync"
	"time"

	"golang.org/x/sys/unix"

	"dockerdroid/engine/internal/apitypes"
	"dockerdroid/engine/internal/archive"
	"dockerdroid/engine/internal/model"
	"dockerdroid/engine/internal/proot"
	"dockerdroid/engine/internal/ref"
	"dockerdroid/engine/internal/registry"
	"dockerdroid/engine/internal/store"
)

const (
	NativeArch = "arm64"
	NativeOS   = "linux"

	defaultVersion = "1.0.0"
)

// GuestRuntime is the process launcher abstraction, implemented by
// *proot.Runtime in production and replaced by tests.
type GuestRuntime interface {
	Validate() error
	Start(spec proot.Spec) (*proot.Proc, error)
}

type Config struct {
	DataDir      string
	RuntimeDir   string
	TmpDir       string
	DockerSocket string
	EngineBinary string
	DNS          []string
	Version      string
	Runtime      GuestRuntime
}

type Engine struct {
	cfg     Config
	version string
	store   *store.Store
	rt      GuestRuntime
	dataDir string

	mu       sync.Mutex
	state    store.State
	fsMu     sync.RWMutex
	pullMu   sync.Mutex
	runs     map[string]*containerRun
	sessions map[string]*sessionProc
	stopping map[string]bool

	authMu sync.Mutex
	auth   map[string][2]string

	engineBinary string
	closed       bool
}

// Open initializes the engine and its data directory.
func Open(cfg Config) (*Engine, error) {
	if cfg.DataDir == "" {
		return nil, errors.New("data directory is required")
	}
	if cfg.TmpDir == "" {
		cfg.TmpDir = filepath.Join(cfg.DataDir, "tmp")
	}
	if cfg.TmpDir == "tmp" {
		cfg.TmpDir = filepath.Join(cfg.DataDir, "tmp")
	}
	if cfg.Version == "" {
		cfg.Version = defaultVersion
	}
	st, state, err := store.Open(cfg.DataDir)
	if err != nil {
		return nil, err
	}
	e := &Engine{
		cfg:      cfg,
		version:  cfg.Version,
		store:    st,
		dataDir:  st.Root,
		state:    state,
		runs:     map[string]*containerRun{},
		sessions: map[string]*sessionProc{},
		stopping: map[string]bool{},
		auth:     map[string][2]string{},
	}
	if cfg.Runtime != nil {
		e.rt = cfg.Runtime
	} else {
		tmp := cfg.TmpDir
		if tmp == "tmp" || tmp == "" {
			tmp = filepath.Join(st.Root, "tmp")
		}
		e.rt = proot.DefaultRuntime(cfg.RuntimeDir, tmp)
	}
	exe := cfg.EngineBinary
	if exe == "" {
		if p, err := os.Executable(); err == nil {
			exe = p
		}
	}
	e.engineBinary = exe
	if err := os.MkdirAll(e.tmpDir(), 0700); err != nil {
		return nil, err
	}
	e.loadAuth()
	e.writeResolvConf(e.resolveDNS())
	// Any container persisted as running belonged to a previous daemon
	// instance and can no longer be running.
	changed := false
	now := time.Now().UTC()
	for i := range e.state.Containers {
		c := &e.state.Containers[i]
		if c.State == "running" {
			c.State = "exited"
			c.ExitCode = 137
			c.Pid = 0
			c.FinishedAt = &now
			c.ErrorMsg = "engine restarted"
			changed = true
		}
	}
	if changed {
		if err := e.saveLocked(); err != nil {
			return nil, err
		}
	}
	return e, nil
}

func (e *Engine) tmpDir() string {
	if e.cfg.TmpDir != "" && e.cfg.TmpDir != "tmp" {
		return e.cfg.TmpDir
	}
	return filepath.Join(e.dataDir, "tmp")
}

func (e *Engine) saveLocked() error {
	return e.store.Save(e.state)
}

func (e *Engine) Runtime() GuestRuntime { return e.rt }
func (e *Engine) DataDir() string       { return e.dataDir }
func (e *Engine) DockerSocket() string  { return e.cfg.DockerSocket }
func (e *Engine) EngineBinary() string  { return e.engineBinary }

func newID(nBytes int) string {
	b := make([]byte, nBytes)
	if _, err := rand.Read(b); err != nil {
		// crypto/rand failing is catastrophic; fall back to time.
		now := time.Now().UnixNano()
		for i := range b {
			b[i] = byte(now >> (uint(i%8) * 8))
		}
	}
	return hex.EncodeToString(b)
}

// Close terminates all processes managed by the engine.
func (e *Engine) Close() error {
	e.mu.Lock()
	if e.closed {
		e.mu.Unlock()
		return nil
	}
	e.closed = true
	var procs []*managedProcess
	for _, r := range e.runs {
		if r.proc != nil {
			procs = append(procs, r.proc)
		}
	}
	for _, s := range e.sessions {
		if s.proc != nil {
			procs = append(procs, s.proc)
		}
	}
	e.mu.Unlock()
	for _, p := range procs {
		_ = p.Kill()
	}
	deadline := time.After(3 * time.Second)
	for _, p := range procs {
		select {
		case <-p.done:
		case <-deadline:
			return nil
		}
	}
	return nil
}

// Version returns basic version and platform information.
func (e *Engine) Version() apitypes.VersionInfo {
	return apitypes.VersionInfo{
		Version:    e.version,
		APIVersion: "v1",
		Engine:     "dockerdroid-proot",
		Platform:   NativeOS + "/" + NativeArch,
		Emulation:  false,
	}
}

// detectPidNamespace tries to determine CONFIG_PID_NS from the running kernel.
// It returns a human-readable string and whether the config was readable.
func detectPidNamespace() (string, bool) {
	if data, err := os.ReadFile("/proc/config.gz"); err == nil {
		if raw, err := gunzip(data); err == nil {
			text := string(raw)
			if strings.Contains(text, "CONFIG_PID_NS=y") {
				return "enabled (CONFIG_PID_NS=y)", true
			}
			if strings.Contains(text, "# CONFIG_PID_NS is not set") {
				return "disabled (CONFIG_PID_NS is not set)", true
			}
			return "CONFIG_PID_NS not present in kernel config", true
		}
	}
	return "unknown (kernel config not readable)", false
}

func gunzip(data []byte) ([]byte, error) {
	// Small helper using compress/gzip lives in util.go to keep imports tidy.
	return gzipDecompress(data)
}

func (e *Engine) Info() apitypes.Info {
	e.mu.Lock()
	running, stopped := 0, 0
	for _, c := range e.state.Containers {
		if c.State == "running" {
			running++
		} else {
			stopped++
		}
	}
	info := apitypes.Info{
		Version:               e.version,
		DataDir:               e.dataDir,
		RuntimeDir:            e.cfg.RuntimeDir,
		OperatingSystem:       "Android (PRoot userspace)",
		Architecture:          runtime.GOARCH,
		NativeDockerSupported: false,
		NativeDockerReason:    "Stock LineageOS ARM64 kernels set # CONFIG_PID_NS is not set; APatch/KernelPatch cannot add compiled-out PID namespace support, so native Docker would require a kernel rebuild. DockerDroid uses a native ARM64 PRoot container engine instead.",
		HostNetworking:        true,
		Emulation:             false,
		RunningContainers:     running,
		StoppedContainers:     stopped,
		Images:                len(e.state.Images),
		Volumes:               len(e.state.Volumes),
		Features: []string{
			"native-arm64-only",
			"host-networking",
			"proot-rootfs",
			"no-emulation",
			"docker-cli-shim",
			"unix-socket-api",
			"registry-v2-pull",
		},
	}
	e.mu.Unlock()

	pidDetail, _ := detectPidNamespace()
	info.PidNamespace = pidDetail

	var st unix.Statfs_t
	if err := unix.Statfs(e.dataDir, &st); err == nil {
		info.StorageFreeBytes = st.Bavail * uint64(st.Bsize)
		info.StorageTotalBytes = st.Blocks * uint64(st.Bsize)
	}

	checks := []apitypes.DiagnosticCheck{}
	if err := e.rt.Validate(); err != nil {
		checks = append(checks, apitypes.DiagnosticCheck{
			Name:   "PRoot runtime",
			OK:     false,
			Detail: err.Error(),
			Fix:    "Reinstall the app or re-extract runtime assets with scripts/fetch-assets.sh.",
		})
	} else {
		checks = append(checks, apitypes.DiagnosticCheck{
			Name:   "PRoot runtime",
			OK:     true,
			Detail: "ARM64 PRoot, loaders and shared libraries are present.",
		})
	}
	if e.engineBinary != "" {
		if fi, err := os.Stat(e.engineBinary); err == nil && !fi.IsDir() {
			checks = append(checks, apitypes.DiagnosticCheck{
				Name:   "Engine binary",
				OK:     true,
				Detail: e.engineBinary,
			})
		} else {
			checks = append(checks, apitypes.DiagnosticCheck{Name: "Engine binary", OK: false, Detail: e.engineBinary})
		}
	} else {
		checks = append(checks, apitypes.DiagnosticCheck{Name: "Engine binary", OK: false, Detail: "not configured"})
	}
	if e.cfg.DockerSocket != "" {
		if fi, err := os.Stat(e.cfg.DockerSocket); err == nil && fi.Mode()&os.ModeSocket != 0 {
			checks = append(checks, apitypes.DiagnosticCheck{
				Name:   "Container Docker socket",
				OK:     true,
				Detail: e.cfg.DockerSocket + " is listening.",
			})
		} else {
			checks = append(checks, apitypes.DiagnosticCheck{
				Name:   "Container Docker socket",
				OK:     false,
				Detail: e.cfg.DockerSocket + " is not available yet.",
			})
		}
	} else {
		checks = append(checks, apitypes.DiagnosticCheck{
			Name:   "Container Docker socket",
			OK:     false,
			Detail: "No Unix socket configured; containers will not receive /var/run/docker.sock.",
		})
	}
	if runtime.GOARCH == NativeArch {
		checks = append(checks, apitypes.DiagnosticCheck{
			Name:   "Native architecture",
			OK:     true,
			Detail: "Engine and images execute natively on linux/arm64 with no emulation.",
		})
	} else {
		checks = append(checks, apitypes.DiagnosticCheck{
			Name:   "Native architecture",
			OK:     false,
			Detail: "Engine was built for " + runtime.GOARCH + ", but the device and the shipped engine are arm64.",
			Fix:    "Build the engine with GOARCH=arm64 for Android devices.",
		})
	}
	checks = append(checks, apitypes.DiagnosticCheck{
		Name:   "Native Docker feasibility",
		OK:     false,
		Detail: info.NativeDockerReason,
		Fix:    "Use the built-in PRoot engine. Kernel recompilation is intentionally avoided for LineageOS weekly updates.",
	})
	if len(info.Features) > 0 && strings.Contains(strings.Join(info.Features, ","), "host-networking") {
		checks = append(checks, apitypes.DiagnosticCheck{
			Name:   "Networking mode",
			OK:     true,
			Detail: "Containers share the Android host network; -p mappings are recorded for compatibility but not remapped.",
		})
	}
	info.Checks = checks
	return info
}

// resolveDNS determines the nameservers written into resolv.conf.
func (e *Engine) resolveDNS() []string {
	if len(e.cfg.DNS) > 0 {
		if dns := sanitizeDNS(e.cfg.DNS); len(dns) > 0 {
			return dns
		}
	}
	if env := os.Getenv("DOCKERDROID_DNS"); env != "" {
		if dns := sanitizeDNS(strings.FieldsFunc(env, func(r rune) bool { return r == ',' || r == ' ' || r == ';' })); len(dns) > 0 {
			return dns
		}
	}
	var dns []string
	if _, err := os.Stat("/system/bin/getprop"); err == nil {
		for _, prop := range []string{"net.dns1", "net.dns2", "net.dns3", "net.dns4"} {
			ctx, cancel := context.WithTimeout(context.Background(), 500*time.Millisecond)
			out, err := exec.CommandContext(ctx, "/system/bin/getprop", prop).Output()
			cancel()
			if err == nil {
				dns = append(dns, strings.TrimSpace(string(out)))
			}
		}
	}
	dns = sanitizeDNS(dns)
	if len(dns) == 0 {
		dns = []string{"1.1.1.1", "8.8.8.8"}
	}
	return dns
}

func sanitizeDNS(in []string) []string {
	seen := map[string]bool{}
	var out []string
	for _, s := range in {
		s = strings.TrimSpace(s)
		if s == "" || seen[s] {
			continue
		}
		if net.ParseIP(s) == nil {
			continue
		}
		seen[s] = true
		out = append(out, s)
	}
	return out
}

func (e *Engine) writeResolvConf(dns []string) error {
	var b strings.Builder
	for _, d := range dns {
		b.WriteString("nameserver " + d + "\n")
	}
	path := e.store.ResolvConfPath()
	tmp := path + ".tmp"
	if err := os.WriteFile(tmp, []byte(b.String()), 0644); err != nil {
		return err
	}
	if err := os.Rename(tmp, path); err != nil {
		return err
	}
	return nil
}

// SetDNS updates the nameserver list used by subsequently created containers.
func (e *Engine) SetDNS(dns []string) error {
	clean := sanitizeDNS(dns)
	if len(clean) == 0 {
		return fmt.Errorf("no valid DNS server addresses supplied")
	}
	e.cfg.DNS = clean
	return e.writeResolvConf(clean)
}

func normalizeAuthRegistry(registryHost string) string {
	k := strings.TrimSpace(strings.ToLower(registryHost))
	for _, p := range []string{"https://", "http://"} {
		k = strings.TrimPrefix(k, p)
	}
	if i := strings.IndexByte(k, '/'); i >= 0 {
		k = k[:i]
	}
	switch k {
	case "index.docker.io", "registry-1.docker.io", "docker.io", "registry.hub.docker.com":
		return "docker.io"
	}
	return k
}

func (e *Engine) loadAuth() {
	path := filepath.Join(e.dataDir, "config.json")
	data, err := os.ReadFile(path)
	if err != nil {
		return
	}
	parsed := registry.ParseDockerConfigAuth(data)
	e.authMu.Lock()
	for k, v := range parsed {
		e.auth[normalizeAuthRegistry(k)] = v
	}
	e.authMu.Unlock()
}

func (e *Engine) saveAuthLocked() error {
	type entry struct {
		Auth string `json:"auth"`
	}
	cfg := struct {
		Auths map[string]entry `json:"auths"`
	}{Auths: map[string]entry{}}
	for reg, creds := range e.auth {
		key := reg
		if reg == "docker.io" {
			key = "https://index.docker.io/v1/"
		}
		cfg.Auths[key] = entry{Auth: base64.StdEncoding.EncodeToString([]byte(creds[0] + ":" + creds[1]))}
	}
	data, err := json.MarshalIndent(cfg, "", "  ")
	if err != nil {
		return err
	}
	path := filepath.Join(e.dataDir, "config.json")
	tmp, err := os.CreateTemp(e.dataDir, "config.json.tmp-*")
	if err != nil {
		return err
	}
	name := tmp.Name()
	if _, err := tmp.Write(data); err != nil {
		tmp.Close()
		os.Remove(name)
		return err
	}
	if err := tmp.Close(); err != nil {
		os.Remove(name)
		return err
	}
	if err := os.Chmod(name, 0600); err != nil {
		os.Remove(name)
		return err
	}
	if err := os.Rename(name, path); err != nil {
		os.Remove(name)
		return err
	}
	return nil
}

// SetAuth stores registry credentials and persists them to config.json.
func (e *Engine) SetAuth(reg, username, password string) error {
	key := normalizeAuthRegistry(reg)
	if key == "" {
		return fmt.Errorf("registry is required")
	}
	e.authMu.Lock()
	defer e.authMu.Unlock()
	if username == "" && password == "" {
		delete(e.auth, key)
	} else {
		e.auth[key] = [2]string{username, password}
	}
	return e.saveAuthLocked()
}

func (e *Engine) registryCreds() func(reg, repo string) (string, string, bool) {
	return func(reg, _ string) (string, string, bool) {
		e.authMu.Lock()
		defer e.authMu.Unlock()
		if c, ok := e.auth[normalizeAuthRegistry(reg)]; ok {
			return c[0], c[1], true
		}
		if c, ok := e.auth[normalizeAuthRegistry(ref.DockerHubEndpoint)]; ok && normalizeAuthRegistry(reg) == "docker.io" {
			return c[0], c[1], true
		}
		return "", "", false
	}
}

func (e *Engine) registryClient() *registry.Client {
	c := registry.NewClient()
	c.Creds = e.registryCreds()
	return c
}

func imageIDHex(id string) (string, error) {
	return store.DigestHex(id)
}

// nativePlatform enforces native-only execution: no emulation is ever used.
func validateNativePlatform(p model.Platform) error {
	n := p.Normalized()
	if n.OS != NativeOS || n.Architecture != NativeArch {
		return fmt.Errorf("unsupported platform %s: this engine only runs native %s/%s images (no emulation)", n.String(), NativeOS, NativeArch)
	}
	return nil
}

// PullImage downloads, verifies and extracts an image, returning the stored
// image and a short status message.
func (e *Engine) PullImage(ctx context.Context, refStr, platformStr string) (model.Image, string, error) {
	r, err := ref.Parse(refStr)
	if err != nil {
		return model.Image{}, "", err
	}
	var requested model.Platform
	if strings.TrimSpace(platformStr) != "" {
		requested = model.ParsePlatform(platformStr)
		if err := validateNativePlatform(requested); err != nil {
			return model.Image{}, "", err
		}
	}
	e.pullMu.Lock()
	defer e.pullMu.Unlock()

	client := e.registryClient()
	resolved, err := client.Resolve(ctx, r, requested, nil)
	if err != nil {
		return model.Image{}, "", err
	}

	// If an image with the same manifest digest already exists, just update
	// its tags/digests without re-downloading layers.
	if existing, ok := e.findImageByManifest(resolved.ManifestDigest); ok {
		if p := resolved.Platform.Normalized(); p.Architecture != "" {
			if err := validateNativePlatform(p); err != nil {
				return model.Image{}, "", err
			}
		}
		if err := e.applyPulledMetadata(existing.ID, r, resolved, model.Platform{}); err != nil {
			return model.Image{}, "", err
		}
		img, _ := e.findImageByID(existing.ID)
		return img, "Image is up to date", nil
	}

	oci, err := e.fetchImageConfig(ctx, client, resolved)
	if err != nil {
		return model.Image{}, "", err
	}
	cfgPlatform := model.Platform{
		OS:           oci.OS,
		Architecture: oci.Architecture,
		Variant:      oci.Variant,
	}.Normalized()
	if err := validateNativePlatform(cfgPlatform); err != nil {
		return model.Image{}, "", err
	}
	if len(oci.RootFS.DiffIDs) != len(resolved.Layers) {
		return model.Image{}, "", fmt.Errorf("image config has %d diff_ids but manifest has %d layers", len(oci.RootFS.DiffIDs), len(resolved.Layers))
	}

	imageID := strings.ToLower(resolved.Config.Digest)
	if _, err := store.DigestHex(imageID); err != nil {
		return model.Image{}, "", fmt.Errorf("invalid config digest %q: %w", resolved.Config.Digest, err)
	}
	// If the image already exists locally with rootfs, reuse it.
	if existing, ok := e.findImageByID(imageID); ok {
		rootfs, _ := e.store.ImageRootfs(existing.ID)
		if fi, err := os.Stat(rootfs); err == nil && fi.IsDir() {
			if err := e.applyPulledMetadata(existing.ID, r, resolved, cfgPlatform); err != nil {
				return model.Image{}, "", err
			}
			img, _ := e.findImageByID(existing.ID)
			return img, "Image is up to date", nil
		}
	}

	// Download every layer blob, verifying digests as we go.
	blobPaths := make([]string, len(resolved.Layers))
	var totalSize int64
	for i, layer := range resolved.Layers {
		if layer.Digest == "" {
			return model.Image{}, "", fmt.Errorf("layer %d has no digest", i)
		}
		blobPath, err := e.store.BlobPath(layer.Digest)
		if err != nil {
			return model.Image{}, "", fmt.Errorf("layer %d: %w", i, err)
		}
		needDownload := true
		if fi, err := os.Stat(blobPath); err == nil && fi.Mode().IsRegular() {
			if layer.Size <= 0 || fi.Size() == layer.Size {
				needDownload = false
			}
		}
		if needDownload {
			if _, err := client.DownloadBlob(ctx, r, registry.Descriptor{
				MediaType: layer.MediaType,
				Digest:    layer.Digest,
				Size:      layer.Size,
			}, blobPath, nil); err != nil {
				return model.Image{}, "", fmt.Errorf("download layer %s: %w", layer.Digest, err)
			}
		}
		blobPaths[i] = blobPath
		if layer.Size > 0 {
			totalSize += layer.Size
		} else if fi, err := os.Stat(blobPath); err == nil {
			totalSize += fi.Size()
		}
	}

	// Extract layers into a temporary rootfs outside the state lock.
	tmpRoot, err := os.MkdirTemp(filepath.Join(e.dataDir, "images"), ".extract-*")
	if err != nil {
		return model.Image{}, "", err
	}
	cleanupTmp := true
	defer func() {
		if cleanupTmp {
			_ = archive.ForceRemoveAll(tmpRoot)
		}
	}()
	for i, layer := range resolved.Layers {
		diffID := oci.RootFS.DiffIDs[i]
		if err := archive.ApplyLayer(tmpRoot, blobPaths[i], layer.MediaType, diffID, nil); err != nil {
			return model.Image{}, "", fmt.Errorf("extract layer %d (%s): %w", i, layer.Digest, err)
		}
	}

	// Install the rootfs under the image directory.
	imageDir, err := e.store.ImageDir(imageID)
	if err != nil {
		return model.Image{}, "", err
	}
	finalRoot := filepath.Join(imageDir, "rootfs")
	e.fsMu.Lock()
	if err := os.MkdirAll(imageDir, 0700); err != nil {
		e.fsMu.Unlock()
		return model.Image{}, "", err
	}
	if _, err := os.Stat(finalRoot); err == nil {
		_ = archive.ForceRemoveAll(finalRoot)
	}
	if err := os.Rename(tmpRoot, finalRoot); err != nil {
		e.fsMu.Unlock()
		return model.Image{}, "", err
	}
	cleanupTmp = false
	e.fsMu.Unlock()

	layers := make([]model.Layer, len(resolved.Layers))
	for i, l := range resolved.Layers {
		layers[i] = model.Layer{
			Digest:    strings.ToLower(l.Digest),
			MediaType: l.MediaType,
			Size:      l.Size,
			DiffID:    oci.RootFS.DiffIDs[i],
		}
	}
	created := oci.Created
	if created == "" {
		created = time.Now().UTC().Format(time.RFC3339)
	}
	platform := cfgPlatform
	img := model.Image{
		ID:             imageID,
		Platform:       platform,
		Config:         *oci,
		Layers:         layers,
		Size:           totalSize,
		Created:        created,
		Source:         r.Canonical(),
		ManifestDigest: resolved.ManifestDigest,
	}

	e.mu.Lock()
	if existing, ok := e.findImageByIDLocked(imageID); ok {
		// Another path installed it concurrently (shouldn't happen with
		// pullMu, but stay safe).
		img.RepoTags = existing.RepoTags
		img.RepoDigests = existing.RepoDigests
		e.replaceImageLocked(existing.ID, img)
	} else {
		e.state.Images = append(e.state.Images, img)
	}
	if err := e.applyPulledMetadataLocked(imageID, r, resolved); err != nil {
		e.mu.Unlock()
		return model.Image{}, "", err
	}
	if err := e.saveLocked(); err != nil {
		e.mu.Unlock()
		return model.Image{}, "", err
	}
	final, _ := e.findImageByIDLocked(imageID)
	cp := *final
	e.mu.Unlock()
	return cp, "Pulled", nil
}

func (e *Engine) fetchImageConfig(ctx context.Context, client *registry.Client, resolved *registry.Resolved) (*model.OCIConfig, error) {
	if resolved.Config.Digest == "" {
		return nil, fmt.Errorf("manifest has no config digest")
	}
	data, err := client.GetBlobBytes(ctx, resolved.Reference, resolved.Config.Digest)
	if err != nil {
		return nil, fmt.Errorf("fetch image config: %w", err)
	}
	var oci model.OCIConfig
	if err := json.Unmarshal(data, &oci); err != nil {
		return nil, fmt.Errorf("decode image config: %w", err)
	}
	return &oci, nil
}

func (e *Engine) findImageByID(id string) (model.Image, bool) {
	e.mu.Lock()
	defer e.mu.Unlock()
	img, ok := e.findImageByIDLocked(id)
	if !ok {
		return model.Image{}, false
	}
	return *img, true
}

func (e *Engine) findImageByManifest(digest string) (model.Image, bool) {
	if digest == "" {
		return model.Image{}, false
	}
	e.mu.Lock()
	defer e.mu.Unlock()
	for i := range e.state.Images {
		img := &e.state.Images[i]
		if strings.EqualFold(img.ManifestDigest, digest) {
			rootfs, err := e.store.ImageRootfs(img.ID)
			if err == nil {
				if fi, err := os.Stat(rootfs); err == nil && fi.IsDir() {
					return *img, true
				}
			}
		}
	}
	return model.Image{}, false
}

func (e *Engine) findImageByIDLocked(id string) (*model.Image, bool) {
	for i := range e.state.Images {
		if strings.EqualFold(e.state.Images[i].ID, id) {
			return &e.state.Images[i], true
		}
	}
	return nil, false
}

func (e *Engine) replaceImageLocked(id string, img model.Image) {
	for i := range e.state.Images {
		if strings.EqualFold(e.state.Images[i].ID, id) {
			e.state.Images[i] = img
			return
		}
	}
}

// applyPulledMetadata adds a pulled tag/digest to an existing local image.
func (e *Engine) applyPulledMetadata(imageID string, r ref.Reference, resolved *registry.Resolved, _ model.Platform) error {
	e.mu.Lock()
	defer e.mu.Unlock()
	if err := e.applyPulledMetadataLocked(imageID, r, resolved); err != nil {
		return err
	}
	return e.saveLocked()
}

func (e *Engine) applyPulledMetadataLocked(imageID string, r ref.Reference, resolved *registry.Resolved) error {
	img, ok := e.findImageByIDLocked(imageID)
	if !ok {
		return fmt.Errorf("image %s not found after pull", imageID)
	}
	if r.Digest == "" && r.Tag != "" {
		tag := r.Display()
		// Remove this tag from any other image.
		for i := range e.state.Images {
			other := &e.state.Images[i]
			if other.ID == img.ID {
				continue
			}
			filtered := other.RepoTags[:0]
			for _, t := range other.RepoTags {
				if !ref.SameTag(t, tag) {
					filtered = append(filtered, t)
				}
			}
			other.RepoTags = filtered
		}
		found := false
		for _, t := range img.RepoTags {
			if ref.SameTag(t, tag) {
				found = true
				break
			}
		}
		if !found {
			img.RepoTags = append(img.RepoTags, tag)
		}
	}
	digest := resolved.ManifestDigest
	if resolved.IndexDigest != "" {
		digest = resolved.IndexDigest
	}
	if digest != "" {
		repoDigest := r.Registry + "/" + r.Repository + "@" + strings.ToLower(digest)
		found := false
		for _, d := range img.RepoDigests {
			if strings.EqualFold(d, repoDigest) {
				found = true
				break
			}
		}
		if !found {
			img.RepoDigests = append(img.RepoDigests, repoDigest)
		}
	}
	return nil
}

// FindImage locates an image by ID prefix, tag or repo digest.
func (e *Engine) FindImage(refStr string) (model.Image, error) {
	e.mu.Lock()
	defer e.mu.Unlock()
	img, err := e.findImageLocked(refStr)
	if err != nil {
		return model.Image{}, err
	}
	return *img, nil
}

func (e *Engine) findImageLocked(refStr string) (*model.Image, error) {
	s := strings.TrimSpace(refStr)
	if s == "" {
		return nil, fmt.Errorf("image reference is required")
	}
	// Try ID lookup first (full ID or unique prefix, with optional sha256:).
	idQuery := strings.ToLower(strings.TrimPrefix(s, "sha256:"))
	if isHexPrefix(idQuery) && len(idQuery) >= 4 {
		var match *model.Image
		for i := range e.state.Images {
			hexID := strings.TrimPrefix(strings.ToLower(e.state.Images[i].ID), "sha256:")
			if strings.HasPrefix(hexID, idQuery) {
				if match != nil {
					return nil, fmt.Errorf("image ID prefix %q is ambiguous", s)
				}
				match = &e.state.Images[i]
			}
		}
		if match != nil {
			return match, nil
		}
	}
	r, err := ref.Parse(s)
	if err != nil {
		return nil, err
	}
	// Exact canonical tag/digest matches first.
	for i := range e.state.Images {
		img := &e.state.Images[i]
		for _, t := range img.RepoTags {
			if ref.SameTag(t, s) || strings.EqualFold(canonicalTag(t), r.Canonical()) {
				return img, nil
			}
		}
		if r.Digest != "" {
			for _, d := range img.RepoDigests {
				if ref.SameTag(d, s) {
					return img, nil
				}
			}
			if strings.EqualFold(img.ID, r.Digest) {
				return img, nil
			}
		}
	}
	return nil, fmt.Errorf("image %s not found locally", refStr)
}

func canonicalTag(t string) string {
	r, err := ref.Parse(t)
	if err != nil {
		return t
	}
	return r.Canonical()
}

func isHexPrefix(s string) bool {
	if s == "" {
		return false
	}
	for _, c := range s {
		if !((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f')) {
			return false
		}
	}
	return true
}

// ListImages returns all stored images.
func (e *Engine) ListImages() []model.Image {
	e.mu.Lock()
	defer e.mu.Unlock()
	out := make([]model.Image, len(e.state.Images))
	copy(out, e.state.Images)
	return out
}

// TagImage adds dstTag to the source image.
func (e *Engine) TagImage(source, dst string) error {
	dstRef, err := ref.ParseTag(dst)
	if err != nil {
		return err
	}
	if dstRef.Digest != "" {
		return fmt.Errorf("cannot tag with a digest reference")
	}
	e.mu.Lock()
	defer e.mu.Unlock()
	img, err := e.findImageLocked(source)
	if err != nil {
		return err
	}
	tag := dstRef.Display()
	for i := range e.state.Images {
		other := &e.state.Images[i]
		if other.ID == img.ID {
			continue
		}
		filtered := other.RepoTags[:0]
		for _, t := range other.RepoTags {
			if !ref.SameTag(t, tag) {
				filtered = append(filtered, t)
			}
		}
		other.RepoTags = filtered
	}
	for _, t := range img.RepoTags {
		if ref.SameTag(t, tag) {
			return nil
		}
	}
	img.RepoTags = append(img.RepoTags, tag)
	return e.saveLocked()
}

// RemoveImages untags or deletes images. Successfully removed references are
// returned as human-readable action messages.
func (e *Engine) RemoveImages(refs []string, force bool) ([]string, error) {
	if len(refs) == 0 {
		return nil, fmt.Errorf("no image specified")
	}
	e.pullMu.Lock()
	defer e.pullMu.Unlock()
	var removed []string
	var firstErr error
	for _, refStr := range refs {
		msgs, err := e.removeImage(refStr, force)
		if err != nil {
			if firstErr == nil {
				firstErr = err
			}
			continue
		}
		removed = append(removed, msgs...)
	}
	return removed, firstErr
}

func (e *Engine) removeImage(refStr string, force bool) ([]string, error) {
	e.fsMu.Lock()
	defer e.fsMu.Unlock()
	e.mu.Lock()
	defer e.mu.Unlock()
	img, err := e.findImageLocked(refStr)
	if err != nil {
		return nil, err
	}
	var msgs []string
	// If the reference names a specific tag and the image has other tags,
	// untagging is enough.
	r, rerr := ref.Parse(refStr)
	isByID := isHexPrefix(strings.ToLower(strings.TrimPrefix(refStr, "sha256:")))
	if rerr == nil && r.Digest == "" && r.Tag != "" && !isByID && len(img.RepoTags) > 1 {
		kept := img.RepoTags[:0]
		untagged := false
		for _, t := range img.RepoTags {
			if ref.SameTag(t, refStr) {
				msgs = append(msgs, "Untagged: "+t)
				untagged = true
			} else {
				kept = append(kept, t)
			}
		}
		if untagged {
			img.RepoTags = kept
			if err := e.saveLocked(); err != nil {
				return nil, err
			}
			return msgs, nil
		}
	}
	// Check container references unless forced.
	if !force {
		for _, c := range e.state.Containers {
			if c.ImageID == img.ID {
				return nil, fmt.Errorf("conflict: unable to delete %s (must be forced) - image is being used by container %s", img.ID, c.ID)
			}
		}
	}
	for _, t := range img.RepoTags {
		msgs = append(msgs, "Untagged: "+t)
	}
	for _, d := range img.RepoDigests {
		msgs = append(msgs, "Untagged: "+d)
	}
	imageID := img.ID
	rootfs, _ := e.store.ImageRootfs(imageID)
	imageDir, _ := e.store.ImageDir(imageID)
	// Remove from state.
	kept := e.state.Images[:0]
	for _, im := range e.state.Images {
		if im.ID != imageID {
			kept = append(kept, im)
		}
	}
	e.state.Images = kept
	if err := e.saveLocked(); err != nil {
		return nil, err
	}
	if imageDir != "" {
		_ = archive.ForceRemoveAll(imageDir)
	} else if rootfs != "" {
		_ = archive.ForceRemoveAll(rootfs)
	}
	msgs = append(msgs, "Deleted: "+imageID)
	return msgs, nil
}
