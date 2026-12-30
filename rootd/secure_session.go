package main

import (
	"context"
	"embed"
	"encoding/base64"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log"
	"net/http"
	"os"
	"os/exec"
	"path/filepath"
	"regexp"
	"strconv"
	"strings"
	"sync"
	"syscall"
	"time"
)

//go:embed secure_session_assets/client.sh
//go:embed secure_session_assets/tunnel.py
//go:embed secure_session_assets/watch.py
//go:embed secure_session_assets/run_client.py
//go:embed secure_session_assets/recovery-nav/index.ts
//go:embed secure_session_assets/recovery-nav/tui.ts
//go:embed secure_session_assets/recovery-nav/rpc.ts
//go:embed secure_session_assets/recovery-nav/package.json
var secureSessionAssets embed.FS

const (
	secureSessionContDir   = "/root/.dockerdroid-secure-session"
	secureSessionMarker    = secureSessionContDir + "/"
	secureSessionLogPath   = secureSessionContDir + "/client.log"
	secureSessionAutoDeps  = "bash python3 openssl curl github-cli"
	secureSessionDefaultPt = 18080
	secureSessionLogMax    = 512 * 1024
)

var (
	secureSessionRepoRe    = regexp.MustCompile(`^[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+$`)
	secureSessionNameRe    = regexp.MustCompile(`^[A-Za-z0-9][A-Za-z0-9_.-]{0,127}$`)
	secureSessionRefRe     = regexp.MustCompile(`^[A-Za-z0-9][A-Za-z0-9._/-]{0,127}$`)
	secureSessionProxyIDRe = regexp.MustCompile(`^[A-Za-z0-9_-]{8,64}$`)
	secureSessionURLRe     = regexp.MustCompile(`(?i)(?:https?|wss?)://[^\s"'<>]+`)
	secureSessionTokRe     = regexp.MustCompile(`\b(?:gh[pousr]_[A-Za-z0-9_]+|github_pat_[A-Za-z0-9_]+)\b`)
)

type secureSessionConfig struct {
	Enabled    bool   `json:"enabled"`
	Repository string `json:"repository"`
	Workflow   string `json:"workflow"`
	Ref        string `json:"ref"`
	Container  string `json:"container"`
	GHUser     string `json:"ghUser,omitempty"`
	GHToken    string `json:"ghToken,omitempty"`
	VaultKey   string `json:"vaultKey,omitempty"`
	ProxyPort  int    `json:"proxyPort"`
	ProxyID    string `json:"proxyId,omitempty"`
}

func (c secureSessionConfig) complete() bool {
	return secureSessionRepoRe.MatchString(c.Repository) &&
		secureSessionWorkflowRe.MatchString(c.Workflow) &&
		secureSessionRefRe.MatchString(c.Ref) &&
		secureSessionNameRe.MatchString(c.Container) &&
		secureSessionProxyIDRe.MatchString(c.ProxyID) &&
		c.GHToken != "" && c.VaultKey != "" && c.ProxyPort >= 1024 && c.ProxyPort <= 65535
}

func generateSecureSessionProxyID() string {
	id := randomToken()
	if len(id) > 12 {
		id = id[:12]
	}
	for len(id) < 2 {
		id += "0"
	}
	return "droid-" + id
}

var secureSessionWorkflowRe = regexp.MustCompile(`^[A-Za-z0-9][A-Za-z0-9_.-]{0,127}$`)

func normalizeSecureSessionConfig(cfg secureSessionConfig) secureSessionConfig {
	cfg.Repository = strings.TrimSpace(cfg.Repository)
	cfg.Workflow = strings.TrimSpace(cfg.Workflow)
	cfg.Ref = strings.TrimSpace(cfg.Ref)
	cfg.Container = strings.TrimSpace(cfg.Container)
	cfg.GHUser = strings.TrimSpace(cfg.GHUser)
	cfg.GHToken = strings.TrimSpace(cfg.GHToken)
	cfg.VaultKey = strings.TrimSpace(cfg.VaultKey)
	cfg.ProxyID = strings.TrimSpace(cfg.ProxyID)
	if cfg.Workflow == "" {
		cfg.Workflow = "session.yml"
	}
	if cfg.Ref == "" {
		cfg.Ref = "main"
	}
	if cfg.Container == "" {
		cfg.Container = "opencode"
	}
	if cfg.ProxyPort == 0 {
		cfg.ProxyPort = secureSessionDefaultPt
	}
	if cfg.GHUser == "" {
		if parts := strings.SplitN(cfg.Repository, "/", 2); len(parts) == 2 && parts[0] != "" {
			cfg.GHUser = parts[0]
		}
	}
	return cfg
}

func normalizeVaultKey(value string) (string, error) {
	value = strings.TrimSpace(value)
	if value == "" {
		return "", errors.New("vault key is empty")
	}
	var raw []byte
	var err error
	for _, enc := range []*base64.Encoding{
		base64.RawURLEncoding,
		base64.URLEncoding,
		base64.RawStdEncoding,
		base64.StdEncoding,
	} {
		raw, err = enc.DecodeString(value)
		if err == nil {
			break
		}
	}
	if err != nil {
		return "", errors.New("vault key is not valid base64")
	}
	if len(raw) != 64 {
		return "", fmt.Errorf("vault key must decode to 64 bytes (got %d)", len(raw))
	}
	return base64.RawURLEncoding.EncodeToString(raw), nil
}

func validateSecureSessionConfig(cfg secureSessionConfig, requireComplete bool) error {
	if cfg.Repository != "" && !secureSessionRepoRe.MatchString(cfg.Repository) {
		return errors.New("repository must look like owner/repo")
	}
	if !secureSessionWorkflowRe.MatchString(cfg.Workflow) {
		return errors.New("workflow name is invalid")
	}
	if !secureSessionRefRe.MatchString(cfg.Ref) || strings.Contains(cfg.Ref, "..") {
		return errors.New("git ref is invalid")
	}
	if !secureSessionNameRe.MatchString(cfg.Container) {
		return errors.New("container name is invalid")
	}
	if cfg.ProxyPort < 1024 || cfg.ProxyPort > 65535 {
		return errors.New("proxy port must be between 1024 and 65535")
	}
	if cfg.ProxyID != "" && !secureSessionProxyIDRe.MatchString(cfg.ProxyID) {
		return errors.New("proxy identifier is invalid")
	}
	if cfg.GHUser != "" && strings.ContainsAny(cfg.GHUser, " \t\r\n") {
		return errors.New("GitHub username is invalid")
	}
	if cfg.GHToken != "" && (strings.ContainsAny(cfg.GHToken, " \t\r\n") || len(cfg.GHToken) < 8) {
		return errors.New("GitHub token is invalid")
	}
	if cfg.VaultKey != "" {
		normalized, err := normalizeVaultKey(cfg.VaultKey)
		if err != nil {
			return err
		}
		if normalized != cfg.VaultKey {
			return errors.New("vault key was not normalized")
		}
	}
	if requireComplete {
		if !secureSessionRepoRe.MatchString(cfg.Repository) {
			return errors.New("repository is required")
		}
		if cfg.GHToken == "" {
			return errors.New("GitHub token is required")
		}
		if cfg.VaultKey == "" {
			return errors.New("repository vault key is required")
		}
		if !cfg.complete() {
			return errors.New("secure session configuration is incomplete")
		}
	}
	return nil
}

func readSecureSessionConfigFile(path string) (secureSessionConfig, bool, error) {
	data, err := os.ReadFile(path)
	if errors.Is(err, os.ErrNotExist) {
		return secureSessionConfig{}, false, nil
	}
	if err != nil {
		return secureSessionConfig{}, false, err
	}
	var cfg secureSessionConfig
	if err := json.Unmarshal(data, &cfg); err != nil {
		return secureSessionConfig{}, false, fmt.Errorf("decode config: %w", err)
	}
	return normalizeSecureSessionConfig(cfg), true, nil
}

func writeSecureSessionConfigFile(path string, cfg secureSessionConfig) error {
	dir := filepath.Dir(path)
	if err := os.MkdirAll(dir, 0o700); err != nil {
		return err
	}
	_ = os.Chmod(dir, 0o700)
	data, err := json.MarshalIndent(cfg, "", "  ")
	if err != nil {
		return err
	}
	data = append(data, '\n')
	tmp := path + ".tmp"
	if err := os.WriteFile(tmp, data, 0o600); err != nil {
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
	return os.Chmod(path, 0o600)
}

func writeStageFile(name string, data []byte, mode os.FileMode) error {
	path := filepath.Join(secureSessionStageDir, name)
	if err := os.MkdirAll(filepath.Dir(path), 0o700); err != nil {
		return err
	}
	_ = os.Chmod(secureSessionStageDir, 0o700)
	tmp := path + ".tmp"
	if err := os.WriteFile(tmp, data, mode); err != nil {
		return err
	}
	if err := os.Chmod(tmp, mode); err != nil {
		_ = os.Remove(tmp)
		return err
	}
	if err := os.Rename(tmp, path); err != nil {
		_ = os.Remove(tmp)
		return err
	}
	return nil
}

func stageSecureSessionAssets(cfg secureSessionConfig) error {
	for _, item := range []struct {
		name string
		mode os.FileMode
	}{
		{"client.sh", 0o700},
		{"tunnel.py", 0o600},
		{"watch.py", 0o600},
		{"run_client.py", 0o600},
	} {
		data, err := secureSessionAssets.ReadFile("secure_session_assets/" + item.name)
		if err != nil {
			return err
		}
		if err := writeStageFile(item.name, data, item.mode); err != nil {
			return err
		}
	}
	for _, name := range []string{"index.ts", "tui.ts", "rpc.ts", "package.json"} {
		data, err := secureSessionAssets.ReadFile("secure_session_assets/recovery-nav/" + name)
		if err != nil {
			return err
		}
		if err := writeStageFile("recovery-nav/"+name, data, 0o644); err != nil {
			return err
		}
	}
	containerCfg := map[string]any{
		"repository": cfg.Repository,
		"workflow":   cfg.Workflow,
		"ref":        cfg.Ref,
		"gh_user":    cfg.GHUser,
		"gh_token":   cfg.GHToken,
		"vault_key":  cfg.VaultKey,
		"proxy_port": cfg.ProxyPort,
		"proxy_id":   cfg.ProxyID,
	}
	data, err := json.MarshalIndent(containerCfg, "", "  ")
	if err != nil {
		return err
	}
	data = append(data, '\n')
	return writeStageFile("config.json", data, 0o600)
}

func (b *bridge) dockerCLI(ctx context.Context, args ...string) (string, error) {
	cmd := exec.CommandContext(ctx, filepath.Join(binDir, "docker"), append([]string{"--host", "unix://" + sockPath}, args...)...)
	cmd.Env = []string{
		"PATH=" + binDir + ":/system/bin:/system/xbin:/vendor/bin:/sbin:/usr/sbin:/usr/bin",
		"HOME=" + runtimeDir,
		"TMPDIR=" + runtimeDir + "/tmp",
		"DOCKER_HOST=unix://" + sockPath,
	}
	out, err := cmd.CombinedOutput()
	text := strings.TrimSpace(string(out))
	if err != nil {
		if text != "" {
			return text, fmt.Errorf("%w: %s", err, text)
		}
		return text, err
	}
	return text, nil
}

func (m *secureSessionManager) dockerCLI(args ...string) (string, error) {
	ctx, cancel := context.WithTimeout(m.ctx, 8*time.Minute)
	defer cancel()
	return m.b.dockerCLI(ctx, args...)
}

func (m *secureSessionManager) dockerCLIShort(timeout time.Duration, args ...string) (string, error) {
	ctx, cancel := context.WithTimeout(m.ctx, timeout)
	defer cancel()
	return m.b.dockerCLI(ctx, args...)
}

type secureSessionManager struct {
	b      *bridge
	ctx    context.Context
	cancel context.CancelFunc
	wg     sync.WaitGroup
	wake   chan struct{}

	mu                sync.Mutex
	cfg               secureSessionConfig
	loaded            bool
	configErr         string
	gen               uint64
	state             string
	detail            string
	containerRunning  bool
	activeContainerID string
	lastLaunch        time.Time
	failures          int
	nextAttempt       time.Time
	lastError         string
	restartPending    bool
	updatedAt         time.Time
}

func newSecureSessionManager(b *bridge) *secureSessionManager {
	ctx, cancel := context.WithCancel(context.Background())
	m := &secureSessionManager{
		b:         b,
		ctx:       ctx,
		cancel:    cancel,
		wake:      make(chan struct{}, 1),
		state:     "disabled",
		detail:    "Not configured.",
		updatedAt: time.Now().UTC(),
	}
	_ = os.MkdirAll(secureSessionDir, 0o700)
	_ = os.Chmod(secureSessionDir, 0o700)
	_ = os.RemoveAll(secureSessionStageDir)
	cfg, loaded, err := readSecureSessionConfigFile(secureSessionConfigPath)
	if err != nil {
		m.configErr = err.Error()
		m.state = "error"
		m.detail = "Could not read configuration: " + err.Error()
		log.Printf("secure-session: %s", m.detail)
	} else if loaded {
		m.cfg = normalizeSecureSessionConfig(cfg)
		if !secureSessionProxyIDRe.MatchString(m.cfg.ProxyID) {
			m.cfg.ProxyID = generateSecureSessionProxyID()
			if err := writeSecureSessionConfigFile(secureSessionConfigPath, m.cfg); err != nil {
				log.Printf("secure-session: could not persist proxy identifier: %v", err)
			}
		}
		m.loaded = true
		m.restartPending = true
		if m.cfg.Enabled {
			if m.cfg.complete() {
				m.state = "waiting"
				m.detail = "Waiting for the OpenCode container."
			} else {
				m.state = "error"
				m.detail = "Incomplete configuration."
			}
		} else {
			m.detail = "Disabled."
		}
	}
	m.wg.Add(1)
	go m.run()
	return m
}

func (m *secureSessionManager) signal() {
	select {
	case m.wake <- struct{}{}:
	default:
	}
}

func (m *secureSessionManager) run() {
	defer m.wg.Done()
	first := time.NewTimer(1500 * time.Millisecond)
	select {
	case <-m.ctx.Done():
		first.Stop()
		return
	case <-m.wake:
		first.Stop()
	case <-first.C:
	}
	m.reconcile()
	ticker := time.NewTicker(2 * time.Second)
	defer ticker.Stop()
	for {
		select {
		case <-m.ctx.Done():
			return
		case <-m.wake:
			m.reconcile()
		case <-ticker.C:
			m.reconcile()
		}
	}
}

func (m *secureSessionManager) stop() {
	if m == nil {
		return
	}
	m.cancel()
	m.wg.Wait()
	m.stopProcesses()
	m.mu.Lock()
	loaded := m.loaded
	cfg := m.cfg
	m.mu.Unlock()
	if loaded {
		m.removeContainerConfig(cfg)
	}
}

func (m *secureSessionManager) removeContainerConfig(cfg secureSessionConfig) {
	if !secureSessionNameRe.MatchString(cfg.Container) {
		return
	}
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	_, _ = m.b.dockerCLI(ctx, "exec", cfg.Container, "rm", "-f", secureSessionContDir+"/config.json")
}

func (m *secureSessionManager) currentGen() uint64 {
	m.mu.Lock()
	defer m.mu.Unlock()
	return m.gen
}

func (m *secureSessionManager) setStatus(gen uint64, state, detail string, containerRunning bool) {
	m.mu.Lock()
	defer m.mu.Unlock()
	if gen != m.gen {
		return
	}
	m.state = state
	m.detail = detail
	m.containerRunning = containerRunning
	m.updatedAt = time.Now().UTC()
}

func (m *secureSessionManager) setContainerRunning(gen uint64, running bool) {
	m.mu.Lock()
	defer m.mu.Unlock()
	if gen != m.gen {
		return
	}
	m.containerRunning = running
}

func redactSecureSessionText(text, token, key string) string {
	text = secureSessionTokRe.ReplaceAllString(text, "<redacted>")
	for _, secret := range []string{key, token} {
		if len(secret) >= 8 {
			text = strings.ReplaceAll(text, secret, "<redacted>")
		}
	}
	return secureSessionURLRe.ReplaceAllStringFunc(text, func(raw string) string {
		lower := strings.ToLower(raw)
		if strings.HasPrefix(lower, "https://github.com/") ||
			strings.HasPrefix(lower, "https://api.github.com/") {
			return raw
		}
		return "<url>"
	})
}

func (m *secureSessionManager) removeSensitive(text string) string {
	m.mu.Lock()
	token := m.cfg.GHToken
	key := m.cfg.VaultKey
	m.mu.Unlock()
	return redactSecureSessionText(text, token, key)
}

func (m *secureSessionManager) findManagedPIDs() []int {
	entries, err := os.ReadDir("/proc")
	if err != nil {
		return nil
	}
	var pids []int
	self := os.Getpid()
	for _, entry := range entries {
		if !entry.IsDir() {
			continue
		}
		pid := 0
		if _, err := fmt.Sscanf(entry.Name(), "%d", &pid); err != nil || pid <= 1 || pid == self {
			continue
		}
		raw, err := os.ReadFile(filepath.Join("/proc", entry.Name(), "cmdline"))
		if err != nil || len(raw) == 0 {
			continue
		}
		matched := false
		for _, arg := range strings.Split(string(raw), "\x00") {
			if strings.HasPrefix(arg, secureSessionMarker) &&
				(strings.HasSuffix(arg, ".py") || strings.HasSuffix(arg, ".sh")) {
				matched = true
				break
			}
		}
		if matched {
			pids = append(pids, pid)
		}
	}
	return pids
}

func (m *secureSessionManager) hasManagedTunnel(pids []int) bool {
	tunnelPath := secureSessionContDir + "/tunnel.py"
	for _, pid := range pids {
		raw, err := os.ReadFile(fmt.Sprintf("/proc/%d/cmdline", pid))
		if err != nil || len(raw) == 0 {
			continue
		}
		for _, arg := range strings.Split(string(raw), "\x00") {
			if arg == tunnelPath {
				return true
			}
		}
	}
	return false
}

func (m *secureSessionManager) stopProcesses() {
	pids := m.findManagedPIDs()
	if len(pids) == 0 {
		return
	}
	for _, pid := range pids {
		_ = syscall.Kill(pid, syscall.SIGTERM)
	}
	deadline := time.Now().Add(8 * time.Second)
	for time.Now().Before(deadline) {
		if len(m.findManagedPIDs()) == 0 {
			return
		}
		time.Sleep(120 * time.Millisecond)
	}
	for _, pid := range m.findManagedPIDs() {
		_ = syscall.Kill(pid, syscall.SIGKILL)
	}
	time.Sleep(150 * time.Millisecond)
}

func (m *secureSessionManager) clearRunState() {
	m.mu.Lock()
	m.activeContainerID = ""
	m.lastLaunch = time.Time{}
	m.failures = 0
	m.nextAttempt = time.Time{}
	m.lastError = ""
	m.mu.Unlock()
}

func (m *secureSessionManager) createContainerConfig(gen uint64, cfg secureSessionConfig) error {
	if m.currentGen() != gen {
		return context.Canceled
	}
	m.setStatus(gen, "staging", "Staging…", true)
	if err := stageSecureSessionAssets(cfg); err != nil {
		return fmt.Errorf("stage secure session assets: %w", err)
	}
	defer os.RemoveAll(secureSessionStageDir)
	if _, err := m.dockerCLI("exec", cfg.Container, "sh", "-c",
		"umask 077; mkdir -p "+secureSessionContDir+" && chmod 700 "+secureSessionContDir); err != nil {
		return fmt.Errorf("prepare container directory: %w", err)
	}
	if _, err := m.dockerCLI("cp", secureSessionStageDir+"/.", cfg.Container+":"+secureSessionContDir); err != nil {
		return fmt.Errorf("copy scripts into container: %w", err)
	}
	if _, err := m.dockerCLI("exec", cfg.Container, "sh", "-c",
		"chmod 700 "+secureSessionContDir+" "+secureSessionContDir+"/client.sh && "+
			"chmod 600 "+secureSessionContDir+"/tunnel.py "+secureSessionContDir+"/watch.py "+
			secureSessionContDir+"/run_client.py "+secureSessionContDir+"/config.json"); err != nil {
		return fmt.Errorf("set container script permissions: %w", err)
	}
	if _, err := m.dockerCLI("exec", cfg.Container, "sh", "-c",
		"mkdir -p /root/.config/opencode/plugin/recovery-nav && "+
			"cp -a "+secureSessionContDir+"/recovery-nav/. /root/.config/opencode/plugin/recovery-nav/ && "+
			"chmod 755 /root/.config/opencode/plugin/recovery-nav && "+
			"chmod 644 /root/.config/opencode/plugin/recovery-nav/*"); err != nil {
		return fmt.Errorf("install recovery nav plugin: %w", err)
	}
	return nil
}

func (m *secureSessionManager) ensureContainerDeps(gen uint64, cfg secureSessionConfig) error {
	if m.currentGen() != gen {
		return context.Canceled
	}
	check := `for x in bash python3 openssl curl gh; do command -v "$x" >/dev/null 2>&1 || exit 42; done`
	_, err := m.dockerCLI("exec", cfg.Container, "sh", "-c", check)
	if err == nil {
		return nil
	}
	if m.currentGen() != gen {
		return context.Canceled
	}
	m.setStatus(gen, "installing", "Installing tools…", true)
	if _, err := m.dockerCLI("exec", cfg.Container, "sh", "-c",
		"apk add --no-cache "+secureSessionAutoDeps); err != nil {
		return fmt.Errorf("install container tools: %w", err)
	}
	if _, err := m.dockerCLI("exec", cfg.Container, "sh", "-c", check); err != nil {
		return fmt.Errorf("verify container tools: %w", err)
	}
	return nil
}

func (m *secureSessionManager) launchClient(gen uint64, cfg secureSessionConfig) error {
	if m.currentGen() != gen {
		return context.Canceled
	}
	m.setStatus(gen, "starting", "Starting…", true)
	cmd := "cd " + secureSessionContDir + " || exit 1; umask 077; " +
		"[ -f client.log ] && mv -f client.log client.log.1 2>/dev/null || true; " +
		"exec python3 " + secureSessionContDir + "/run_client.py >> " + secureSessionLogPath + " 2>&1"
	if _, err := m.dockerCLI("exec", "-d", "-e", "HOME=/root", "-e", "TERM=xterm-256color",
		cfg.Container, "sh", "-c", cmd); err != nil {
		m.removeContainerConfig(cfg)
		return fmt.Errorf("launch session client: %w", err)
	}
	return nil
}

func (m *secureSessionManager) readLogTail(cfg secureSessionConfig, lines, maxBytes int, timeout time.Duration) string {
	if lines <= 0 {
		lines = 80
	}
	if maxBytes <= 0 {
		maxBytes = 12000
	}
	if timeout <= 0 {
		timeout = 3 * time.Second
	}
	if !secureSessionNameRe.MatchString(cfg.Container) {
		return ""
	}
	out, err := m.dockerCLIShort(timeout, "exec", cfg.Container, "tail", "-n", fmt.Sprintf("%d", lines), secureSessionLogPath)
	if err != nil {
		return ""
	}
	return trimSecureSessionLogTail(m.removeSensitive(out), maxBytes)
}

func trimSecureSessionLogTail(out string, maxBytes int) string {
	if maxBytes > 0 && len(out) > maxBytes {
		out = out[len(out)-maxBytes:]
		if idx := strings.IndexByte(out, '\n'); idx >= 0 {
			out = out[idx+1:]
		} else {
			out = ""
		}
	}
	return strings.TrimSpace(out)
}

func (m *secureSessionManager) liveLogs(lines int) string {
	m.mu.Lock()
	cfg := normalizeSecureSessionConfig(m.cfg)
	loaded := m.loaded
	m.mu.Unlock()
	if !loaded || !secureSessionNameRe.MatchString(cfg.Container) {
		return ""
	}
	return m.readLogTail(cfg, lines, secureSessionLogMax, 5*time.Second)
}

func (m *secureSessionManager) lastLogLine(cfg secureSessionConfig) string {
	text := m.readLogTail(cfg, 10, 12000, 2*time.Second)
	if text == "" {
		return ""
	}
	lines := strings.Split(text, "\n")
	for i := len(lines) - 1; i >= 0; i-- {
		line := strings.TrimSpace(lines[i])
		if line != "" {
			if len(line) > 300 {
				line = line[:300] + "…"
			}
			return line
		}
	}
	return ""
}

func secureSessionBackoff(failures int) time.Duration {
	switch {
	case failures <= 1:
		return 5 * time.Second
	case failures == 2:
		return 15 * time.Second
	case failures == 3:
		return 30 * time.Second
	case failures == 4:
		return 60 * time.Second
	default:
		return 180 * time.Second
	}
}

func (m *secureSessionManager) scheduleFailure(gen uint64, cfg secureSessionConfig, message string) {
	detailLine := m.lastLogLine(cfg)
	m.mu.Lock()
	defer m.mu.Unlock()
	if gen != m.gen {
		return
	}
	m.failures++
	m.lastLaunch = time.Time{}
	m.activeContainerID = ""
	m.nextAttempt = time.Now().Add(secureSessionBackoff(m.failures))
	m.lastError = message
	if detailLine != "" {
		m.lastError = message + " (" + detailLine + ")"
	}
	m.state = "error"
	delay := int(time.Until(m.nextAttempt).Round(time.Second).Seconds())
	if delay < 1 {
		delay = 1
	}
	m.detail = fmt.Sprintf("%s Retrying in %ds.", redactSecureSessionText(m.lastError, cfg.GHToken, cfg.VaultKey), delay)
	m.containerRunning = true
	m.updatedAt = time.Now().UTC()
}

func (m *secureSessionManager) reconcile() {
	if m.ctx.Err() != nil {
		return
	}
	m.mu.Lock()
	gen := m.gen
	cfg := m.cfg
	loaded := m.loaded
	configErr := m.configErr
	restart := m.restartPending
	m.restartPending = false
	m.mu.Unlock()

	if restart {
		m.setStatus(gen, "stopping", "Restarting…", false)
		m.stopProcesses()
		if loaded {
			m.removeContainerConfig(cfg)
		}
		m.clearRunState()
	}

	if !loaded {
		if configErr != "" {
			m.setStatus(gen, "error", "Could not read configuration: "+configErr, false)
		} else {
			m.setStatus(gen, "disabled", "Not configured.", false)
		}
		m.stopProcesses()
		return
	}
	if !cfg.Enabled {
		m.setStatus(gen, "disabled", "Disabled.", false)
		m.stopProcesses()
		m.mu.Lock()
		m.activeContainerID = ""
		m.lastLaunch = time.Time{}
		m.nextAttempt = time.Time{}
		m.failures = 0
		m.mu.Unlock()
		return
	}
	if !cfg.complete() {
		m.setStatus(gen, "error", "Incomplete configuration.", false)
		m.stopProcesses()
		return
	}

	info, err := m.b.inspectContainer(cfg.Container)
	if err != nil {
		if isDockerNotFound(err) {
			m.setStatus(gen, "waiting", fmt.Sprintf("Waiting for OpenCode container %q to exist.", cfg.Container), false)
			m.stopProcesses()
			m.clearRunState()
			return
		}
		m.setStatus(gen, "error", "Could not inspect OpenCode container: "+m.removeSensitive(err.Error()), false)
		return
	}
	containerState := asString(info["state"])
	containerID := asString(info["id"])
	if containerState != "running" {
		m.setStatus(gen, "waiting", fmt.Sprintf("Waiting for OpenCode container %q to be running (currently %s).", cfg.Container, containerState), false)
		m.stopProcesses()
		m.clearRunState()
		return
	}
	if asString(info["agent"]) != "opencode" {
		m.setStatus(gen, "error", "OpenCode container required.", false)
		m.stopProcesses()
		m.clearRunState()
		return
	}
	m.setContainerRunning(gen, true)

	m.mu.Lock()
	activeID := m.activeContainerID
	lastLaunch := m.lastLaunch
	failures := m.failures
	nextAttempt := m.nextAttempt
	m.mu.Unlock()
	if activeID != "" && activeID != containerID {
		m.stopProcesses()
		m.clearRunState()
		lastLaunch = time.Time{}
		failures = 0
		nextAttempt = time.Time{}
		activeID = ""
	}

	pids := m.findManagedPIDs()
	now := time.Now()
	if len(pids) > 0 {
		if !m.hasManagedTunnel(pids) {
			m.setStatus(gen, "starting", "Starting…", true)
			return
		}
		m.mu.Lock()
		if m.gen == gen {
			m.activeContainerID = containerID
			if !m.lastLaunch.IsZero() && now.Sub(m.lastLaunch) > 60*time.Second {
				m.failures = 0
				m.nextAttempt = time.Time{}
				m.lastError = ""
			}
			m.state = "active"
			m.detail = "Active."
			m.containerRunning = true
			m.updatedAt = time.Now().UTC()
		}
		m.mu.Unlock()
		return
	}

	if !lastLaunch.IsZero() && now.Sub(lastLaunch) < 8*time.Second {
		m.setStatus(gen, "starting", "Starting…", true)
		return
	}
	if !lastLaunch.IsZero() {
		m.scheduleFailure(gen, cfg, "Session client exited")
		return
	}
	if !nextAttempt.IsZero() && now.Before(nextAttempt) {
		m.mu.Lock()
		detail := m.lastError
		if detail == "" {
			detail = "Waiting to retry"
		}
		delay := int(time.Until(nextAttempt).Round(time.Second).Seconds())
		if delay < 1 {
			delay = 1
		}
		m.state = "error"
		m.detail = fmt.Sprintf("%s Retrying in %ds.", redactSecureSessionText(detail, cfg.GHToken, cfg.VaultKey), delay)
		m.containerRunning = true
		m.updatedAt = time.Now().UTC()
		m.mu.Unlock()
		return
	}

	if err := m.createContainerConfig(gen, cfg); err != nil {
		if errors.Is(err, context.Canceled) || m.ctx.Err() != nil {
			return
		}
		m.scheduleFailure(gen, cfg, "Could not stage secure session files: "+err.Error())
		return
	}
	if err := m.ensureContainerDeps(gen, cfg); err != nil {
		if errors.Is(err, context.Canceled) || m.ctx.Err() != nil {
			return
		}
		m.scheduleFailure(gen, cfg, "Could not prepare container packages: "+err.Error())
		return
	}
	if err := m.launchClient(gen, cfg); err != nil {
		if errors.Is(err, context.Canceled) || m.ctx.Err() != nil {
			return
		}
		m.scheduleFailure(gen, cfg, "Could not start session client: "+err.Error())
		return
	}
	m.mu.Lock()
	if m.gen == gen {
		m.lastLaunch = time.Now()
		m.failures = failures
		m.nextAttempt = time.Time{}
		m.activeContainerID = containerID
		m.state = "starting"
		m.detail = "Starting…"
		m.containerRunning = true
		m.updatedAt = time.Now().UTC()
	}
	m.mu.Unlock()
}

type secureSessionConfigureRequest struct {
	Enabled          bool   `json:"enabled"`
	Repository       string `json:"repository"`
	Workflow         string `json:"workflow"`
	Ref              string `json:"ref"`
	Container        string `json:"container"`
	GHUser           string `json:"ghUser"`
	GHToken          string `json:"githubToken"`
	VaultKey         string `json:"vaultKey"`
	ProxyPort        int    `json:"proxyPort"`
	ClearCredentials bool   `json:"clearCredentials"`
}

func (m *secureSessionManager) updateConfig(req secureSessionConfigureRequest) error {
	m.mu.Lock()
	defer m.mu.Unlock()
	cfg := normalizeSecureSessionConfig(m.cfg)
	cfg.Enabled = req.Enabled
	cfg.Repository = strings.TrimSpace(req.Repository)
	cfg.Workflow = strings.TrimSpace(req.Workflow)
	cfg.Ref = strings.TrimSpace(req.Ref)
	cfg.Container = strings.TrimSpace(req.Container)
	cfg.GHUser = strings.TrimSpace(req.GHUser)
	cfg.ProxyPort = req.ProxyPort
	cfg = normalizeSecureSessionConfig(cfg)
	if !secureSessionProxyIDRe.MatchString(cfg.ProxyID) {
		cfg.ProxyID = generateSecureSessionProxyID()
	}
	if req.ClearCredentials {
		cfg.GHToken = ""
		cfg.VaultKey = ""
	}
	if strings.TrimSpace(req.GHToken) != "" {
		cfg.GHToken = strings.TrimSpace(req.GHToken)
	}
	if strings.TrimSpace(req.VaultKey) != "" {
		normalized, err := normalizeVaultKey(req.VaultKey)
		if err != nil {
			return err
		}
		cfg.VaultKey = normalized
	}
	if cfg.GHUser == "" && secureSessionRepoRe.MatchString(cfg.Repository) {
		cfg.GHUser = strings.SplitN(cfg.Repository, "/", 2)[0]
	}
	if err := validateSecureSessionConfig(cfg, cfg.Enabled); err != nil {
		return err
	}
	if err := writeSecureSessionConfigFile(secureSessionConfigPath, cfg); err != nil {
		return fmt.Errorf("persist config: %w", err)
	}
	m.cfg = cfg
	m.loaded = true
	m.configErr = ""
	m.gen++
	m.restartPending = true
	m.failures = 0
	m.lastLaunch = time.Time{}
	m.nextAttempt = time.Time{}
	m.lastError = ""
	m.activeContainerID = ""
	m.updatedAt = time.Now().UTC()
	if cfg.Enabled && cfg.complete() {
		m.state = "starting"
		m.detail = "Starting…"
	} else {
		m.state = "disabled"
		m.detail = "Disabled."
	}
	m.signal()
	return nil
}

type secureSessionStatusPayload struct {
	Configured       bool   `json:"configured"`
	Enabled          bool   `json:"enabled"`
	Repository       string `json:"repository"`
	Workflow         string `json:"workflow"`
	Ref              string `json:"ref"`
	Container        string `json:"container"`
	GHUser           string `json:"ghUser"`
	ProxyPort        int    `json:"proxyPort"`
	ProxyID          string `json:"proxyId,omitempty"`
	HasGithubToken   bool   `json:"hasGithubToken"`
	HasVaultKey      bool   `json:"hasVaultKey"`
	State            string `json:"state"`
	Detail           string `json:"detail"`
	ContainerRunning bool   `json:"containerRunning"`
	UpdatedAt        string `json:"updatedAt"`
}

func (m *secureSessionManager) publicStatus() secureSessionStatusPayload {
	m.mu.Lock()
	cfg := normalizeSecureSessionConfig(m.cfg)
	loaded := m.loaded
	state := m.state
	detail := m.detail
	running := m.containerRunning
	updated := m.updatedAt
	m.mu.Unlock()
	if updated.IsZero() {
		updated = time.Now().UTC()
	}
	payload := secureSessionStatusPayload{
		Configured:       loaded && cfg.complete(),
		Enabled:          loaded && cfg.Enabled && cfg.complete(),
		Repository:       cfg.Repository,
		Workflow:         cfg.Workflow,
		Ref:              cfg.Ref,
		Container:        cfg.Container,
		GHUser:           cfg.GHUser,
		ProxyPort:        cfg.ProxyPort,
		ProxyID:          cfg.ProxyID,
		HasGithubToken:   cfg.GHToken != "",
		HasVaultKey:      cfg.VaultKey != "",
		State:            state,
		Detail:           m.removeSensitive(detail),
		ContainerRunning: running,
		UpdatedAt:        updated.Format(time.RFC3339),
	}
	return payload
}

func (b *bridge) handleSecureSessionStatus(w http.ResponseWriter, r *http.Request) {
	writeJSON(w, http.StatusOK, b.secure.publicStatus())
}

func (b *bridge) handleSecureSessionLogs(w http.ResponseWriter, r *http.Request) {
	lines := 200
	if raw := strings.TrimSpace(r.URL.Query().Get("tail")); raw != "" {
		if parsed, err := strconv.Atoi(raw); err == nil && parsed > 0 {
			lines = parsed
		}
	}
	if lines > 2000 {
		lines = 2000
	}
	w.Header().Set("Content-Type", "text/plain; charset=utf-8")
	_, _ = io.WriteString(w, b.secure.liveLogs(lines))
}

func (b *bridge) handleSecureSessionConfigure(w http.ResponseWriter, r *http.Request) {
	var req secureSessionConfigureRequest
	if err := json.NewDecoder(r.Body).Decode(&req); err != nil {
		writeErr(w, http.StatusBadRequest, "invalid JSON body: "+err.Error())
		return
	}
	if err := b.secure.updateConfig(req); err != nil {
		writeErr(w, http.StatusBadRequest, err.Error())
		return
	}
	writeJSON(w, http.StatusOK, b.secure.publicStatus())
}

func (b *bridge) handleSecureSessionRestart(w http.ResponseWriter, r *http.Request) {
	b.secure.requestRestart()
	writeJSON(w, http.StatusOK, b.secure.publicStatus())
}

func (m *secureSessionManager) requestRestart() {
	m.mu.Lock()
	m.gen++
	m.restartPending = true
	m.failures = 0
	m.lastLaunch = time.Time{}
	m.nextAttempt = time.Time{}
	m.lastError = ""
	m.activeContainerID = ""
	m.state = "starting"
	m.detail = "Restarting…"
	m.updatedAt = time.Now().UTC()
	m.mu.Unlock()
	m.signal()
}
