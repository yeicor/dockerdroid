package main

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"log"
	"net/url"
	"os"
	"os/exec"
	"path/filepath"
	"sort"
	"strconv"
	"strings"
	"syscall"
	"time"
)

// legacyRuntimeDir is the root-owned location used by older app versions.
// New installations keep everything inside the app's private files directory
// so uninstall / clear-storage removes it automatically; migration moves any
// existing images, volumes, credentials and configuration on first start.
const legacyRuntimeDir = "/data/local/tmp/dockerdroid"

const pendingRestartFilename = ".restart-containers.json"

// resolvPath is read by the source-patched dockerd Go resolver. It cannot be
// moved without patching the binary strings, and is removed together with the
// runtime when the app is uninstalled, its data is cleared, or the engine stops.
const resolvPath = "/data/resolv.cfg"

var (
	runtimeDir              = legacyRuntimeDir
	binDir                  = filepath.Join(runtimeDir, "bin")
	dataRoot                = filepath.Join(runtimeDir, "data")
	execRoot                = filepath.Join(runtimeDir, "exec")
	pluginRoot              = filepath.Join(runtimeDir, "plugins")
	sockPath                = filepath.Join(runtimeDir, "docker.sock")
	dockerdPID              = filepath.Join(runtimeDir, "dockerd.pid")
	rootdPID                = filepath.Join(runtimeDir, "rootd.pid")
	composeDir              = filepath.Join(runtimeDir, "compose")
	secureSessionDir        = filepath.Join(runtimeDir, "secure-session")
	secureSessionConfigPath = filepath.Join(secureSessionDir, "config.json")
	secureSessionStageDir   = filepath.Join(secureSessionDir, "stage")
	workspaceDir            = ""
)

func setRuntimePaths(dir string) {
	runtimeDir = filepath.Clean(dir)
	binDir = filepath.Join(runtimeDir, "bin")
	dataRoot = filepath.Join(runtimeDir, "data")
	execRoot = filepath.Join(runtimeDir, "exec")
	pluginRoot = filepath.Join(runtimeDir, "plugins")
	sockPath = filepath.Join(runtimeDir, "docker.sock")
	dockerdPID = filepath.Join(runtimeDir, "dockerd.pid")
	rootdPID = filepath.Join(runtimeDir, "rootd.pid")
	composeDir = filepath.Join(runtimeDir, "compose")
	secureSessionDir = filepath.Join(runtimeDir, "secure-session")
	secureSessionConfigPath = filepath.Join(secureSessionDir, "config.json")
	secureSessionStageDir = filepath.Join(secureSessionDir, "stage")
}

// migrateLegacyRuntime moves persistent Docker state from the old
// /data/local/tmp/dockerdroid directory into the app-private runtime directory
// and removes the old directory. It is safe to call on every start.
func migrateLegacyRuntime(newDir string) error {
	newDir = filepath.Clean(newDir)
	if newDir == filepath.Clean(legacyRuntimeDir) {
		return nil
	}
	info, err := os.Stat(legacyRuntimeDir)
	if errors.Is(err, os.ErrNotExist) {
		return nil
	}
	if err != nil {
		return fmt.Errorf("stat legacy runtime: %w", err)
	}
	if !info.IsDir() {
		return nil
	}
	log.Printf("migrating legacy runtime %s -> %s", legacyRuntimeDir, newDir)
	if err := os.MkdirAll(newDir, 0o700); err != nil {
		return fmt.Errorf("create runtime dir: %w", err)
	}
	_ = os.Chmod(newDir, 0o700)
	// Remember which containers were running before the legacy daemon is
	// stopped so the new engine can bring them (including OpenCode) back up.
	rememberLegacyRunningContainers(newDir)
	stopLegacyRuntime()
	unmountUnder(legacyRuntimeDir)

	legacyData := filepath.Join(legacyRuntimeDir, "data")
	newData := filepath.Join(newDir, "data")
	if _, err := os.Stat(newData); errors.Is(err, os.ErrNotExist) {
		if _, lerr := os.Stat(legacyData); lerr == nil {
			log.Printf("migrating Docker data into app-private storage")
			if err := movePath(legacyData, newData); err != nil {
				return fmt.Errorf("migrate Docker data: %w", err)
			}
		}
	}
	for _, name := range []string{"auth.json", "secure-session"} {
		src := filepath.Join(legacyRuntimeDir, name)
		dst := filepath.Join(newDir, name)
		if _, err := os.Lstat(src); err != nil {
			continue
		}
		if _, err := os.Lstat(dst); errors.Is(err, os.ErrNotExist) {
			log.Printf("migrating %s into app-private storage", name)
			if err := movePath(src, dst); err != nil {
				return fmt.Errorf("migrate %s: %w", name, err)
			}
		}
	}
	unmountUnder(legacyRuntimeDir)
	if err := os.RemoveAll(legacyRuntimeDir); err != nil {
		log.Printf("warning: remove legacy runtime dir: %v", err)
	} else {
		log.Printf("removed legacy runtime dir")
	}
	return nil
}

func stopLegacyRuntime() {
	// Give the old rootd time to stop containers and dockerd gracefully before
	// its storage is moved. The old rootd may also stop dockerd itself.
	killStalePIDFileWait(filepath.Join(legacyRuntimeDir, "rootd.pid"), 20*time.Second)
	killStalePIDFileWait(filepath.Join(legacyRuntimeDir, "dockerd.pid"), 10*time.Second)
	killStalePIDFileWait(filepath.Join(legacyRuntimeDir, "exec", "containerd", "containerd.pid"), 5*time.Second)
	stopOrphanContainers(legacyRuntimeDir)
}

func rememberLegacyRunningContainers(destDir string) {
	sock := filepath.Join(legacyRuntimeDir, "docker.sock")
	if _, err := os.Stat(sock); err != nil {
		return
	}
	d := newDockerClient(sock)
	items, err := d.listContainers(false)
	if err != nil {
		log.Printf("warning: inspect legacy running containers: %v", err)
		return
	}
	ids := make([]string, 0, len(items))
	for _, item := range items {
		id := asString(item["Id"])
		state := strings.ToLower(asString(item["State"]))
		if id == "" || (state != "" && state != "running") {
			continue
		}
		ids = append(ids, id)
	}
	if len(ids) == 0 {
		return
	}
	data, err := json.Marshal(ids)
	if err != nil {
		return
	}
	path := filepath.Join(destDir, pendingRestartFilename)
	if err := os.WriteFile(path, data, 0o600); err != nil {
		log.Printf("warning: record running containers for migration: %v", err)
		return
	}
	log.Printf("recorded %d running container(s) to restart after migration", len(ids))
}

// rewriteLegacyContainerPaths updates absolute host paths stored inside
// Docker container metadata after the runtime directory moved out of
// /data/local/tmp/dockerdroid. Bind mounts (notably the Docker socket and
// bundled CLI binaries) and named-volume mount points keep absolute paths in
// config.v2.json / hostconfig.json; without rewriting them, migrated
// containers fail with runc mount errors. Volume contents themselves are not
// touched.
func rewriteLegacyContainerPaths(dataDir, newDir string) {
	if newDir == "" || filepath.Clean(newDir) == filepath.Clean(legacyRuntimeDir) {
		return
	}
	containersDir := filepath.Join(dataDir, "containers")
	entries, err := os.ReadDir(containersDir)
	if err != nil {
		return
	}
	rewrittenFiles := 0
	rewrittenPaths := 0
	for _, entry := range entries {
		if !entry.IsDir() {
			continue
		}
		for _, name := range []string{"config.v2.json", "hostconfig.json"} {
			path := filepath.Join(containersDir, entry.Name(), name)
			data, err := os.ReadFile(path)
			if err != nil {
				continue
			}
			updated, count := replaceLegacyPrefix(data, newDir)
			if count == 0 {
				continue
			}
			if err := writeFileAtomic(path, updated, 0o600); err != nil {
				log.Printf("warning: rewrite legacy paths in %s: %v", path, err)
				continue
			}
			rewrittenFiles++
			rewrittenPaths += count
		}
	}
	if rewrittenFiles > 0 {
		log.Printf("rewrote legacy runtime paths in %d container metadata file(s) (%d references)", rewrittenFiles, rewrittenPaths)
	}
}

func replaceLegacyPrefix(data []byte, newDir string) ([]byte, int) {
	old := filepath.Clean(legacyRuntimeDir)
	text := string(data)
	if !strings.Contains(text, old) {
		return data, 0
	}
	var b strings.Builder
	b.Grow(len(text) + len(newDir))
	count := 0
	for i := 0; i < len(text); {
		if strings.HasPrefix(text[i:], old) {
			next := i + len(old)
			if next == len(text) || strings.ContainsRune("/\"'\\ \t\r\n,]}", rune(text[next])) {
				b.WriteString(newDir)
				i = next
				count++
				continue
			}
		}
		b.WriteByte(text[i])
		i++
	}
	if count == 0 {
		return data, 0
	}
	return []byte(b.String()), count
}

func writeFileAtomic(path string, data []byte, mode os.FileMode) error {
	info, err := os.Stat(path)
	if err == nil {
		mode = info.Mode().Perm()
	}
	tmp := path + ".dockerdroid-tmp"
	if err := os.WriteFile(tmp, data, mode); err != nil {
		return err
	}
	if info != nil {
		if st, ok := info.Sys().(*syscall.Stat_t); ok {
			_ = os.Chown(tmp, int(st.Uid), int(st.Gid))
		}
	}
	if err := os.Rename(tmp, path); err != nil {
		_ = os.Remove(tmp)
		return err
	}
	return nil
}

func restartPendingContainers(d *dockerClient, dir string) {
	path := filepath.Join(dir, pendingRestartFilename)
	data, err := os.ReadFile(path)
	if err != nil {
		return
	}
	_ = os.Remove(path)
	var ids []string
	if err := json.Unmarshal(data, &ids); err != nil {
		log.Printf("warning: decode pending container restarts: %v", err)
		return
	}
	for _, id := range ids {
		if id == "" {
			continue
		}
		_, _, err := d.doJSON(60*time.Second, "POST", "/containers/"+url.PathEscape(id)+"/start", nil, nil)
		if err != nil {
			if strings.Contains(strings.ToLower(err.Error()), "not modified") ||
				strings.Contains(strings.ToLower(err.Error()), "already started") {
				continue
			}
			log.Printf("warning: restart migrated container %.12s: %v", id, err)
			continue
		}
		log.Printf("restarted migrated container %.12s", id)
	}
}

func movePath(src, dst string) error {
	if err := os.MkdirAll(filepath.Dir(dst), 0o700); err != nil {
		return err
	}
	if err := os.Rename(src, dst); err == nil {
		return nil
	}
	// /data/local/tmp and /data/user/0 are separate mount points of the same
	// filesystem on Android, so rename can return EXDEV. Toybox cp -a preserves
	// modes, ownership, timestamps and symlinks. Copy into a sibling temporary
	// path first so a failed copy never leaves a partial destination that would
	// skip migration on the next start.
	tmp := dst + ".migrating"
	_ = os.RemoveAll(tmp)
	cmd := exec.Command("cp", "-a", src, tmp)
	out, err := cmd.CombinedOutput()
	if err != nil {
		_ = os.RemoveAll(tmp)
		return fmt.Errorf("cp -a: %v: %s", err, strings.TrimSpace(string(out)))
	}
	if err := os.Rename(tmp, dst); err != nil {
		_ = os.RemoveAll(tmp)
		return fmt.Errorf("commit migrated path: %w", err)
	}
	if err := os.RemoveAll(src); err != nil {
		log.Printf("warning: remove migrated source %s: %v", src, err)
	}
	return nil
}

// unmountUnder lazily detaches any leftover container mounts below dir. A
// stopped dockerd normally unmounts everything itself, but a previously killed
// daemon can leave overlay/bind mounts that would keep the directory busy.
func unmountUnder(dir string) {
	dir = filepath.Clean(dir)
	data, err := os.ReadFile("/proc/self/mountinfo")
	if err != nil {
		return
	}
	var mounts []string
	for _, line := range strings.Split(string(data), "\n") {
		fields := strings.Fields(line)
		if len(fields) < 5 {
			continue
		}
		mp := unescapeMountPath(fields[4])
		if mp == dir || strings.HasPrefix(mp, dir+"/") {
			mounts = append(mounts, mp)
		}
	}
	if len(mounts) == 0 {
		return
	}
	sort.Slice(mounts, func(i, j int) bool { return len(mounts[i]) > len(mounts[j]) })
	for _, mp := range mounts {
		if err := runBestEffort(5*time.Second, "umount", "-l", mp); err != nil {
			log.Printf("warning: unmount %s: %v", mp, err)
		}
	}
}

func unescapeMountPath(raw string) string {
	var b strings.Builder
	for i := 0; i < len(raw); i++ {
		if raw[i] == '\\' && i+3 < len(raw) {
			if v, err := strconv.ParseUint(raw[i+1:i+4], 8, 8); err == nil {
				b.WriteByte(byte(v))
				i += 3
				continue
			}
		}
		b.WriteByte(raw[i])
	}
	return b.String()
}

func packageInstalled(pkg string) bool {
	if pkg == "" {
		return true
	}
	data, err := os.ReadFile("/data/system/packages.list")
	if err != nil {
		// If the package database cannot be read, do not treat that as an
		// uninstall signal.
		return true
	}
	prefix := pkg + " "
	for _, line := range strings.Split(string(data), "\n") {
		if strings.HasPrefix(line, prefix) {
			return true
		}
	}
	return false
}

func appDataRemovedReason(cfg config) string {
	if cfg.appDir != "" {
		if _, err := os.Stat(cfg.appDir); errors.Is(err, os.ErrNotExist) {
			return "app data directory removed"
		}
	}
	if cfg.packageName != "" && !packageInstalled(cfg.packageName) {
		return "app package uninstalled"
	}
	return ""
}

// watchAppPresence returns a channel that fires when the app is uninstalled,
// its storage is cleared, or its rootd PID marker disappears for several
// seconds. This closes the gap left by Android: an uninstall has no callback
// for a root process that was moved out of the app cgroup.
func watchAppPresence(ctx context.Context, cfg config) <-chan string {
	out := make(chan string, 1)
	go func() {
		ticker := time.NewTicker(time.Second)
		defer ticker.Stop()
		missingPID := 0
		for {
			select {
			case <-ctx.Done():
				return
			case <-ticker.C:
			}
			if reason := appDataRemovedReason(cfg); reason != "" {
				select {
				case out <- reason:
				default:
				}
				return
			}
			if cfg.pidFile != "" {
				if _, err := os.Stat(cfg.pidFile); errors.Is(err, os.ErrNotExist) {
					missingPID++
					if missingPID >= 3 {
						select {
						case out <- "engine PID marker removed":
						default:
						}
						return
					}
				} else {
					missingPID = 0
				}
			}
		}
	}()
	return out
}

func cleanupAppStorage(cfg config) {
	stopOrphanContainers(runtimeDir, legacyRuntimeDir)
	for _, dir := range []string{runtimeDir, legacyRuntimeDir} {
		if dir == "" {
			continue
		}
		unmountUnder(dir)
		if err := os.RemoveAll(dir); err != nil {
			log.Printf("warning: remove %s: %v", dir, err)
		}
	}
	_ = os.Remove(resolvPath)
	if cfg.appDir != "" {
		if cfg.packageName != "" && !packageInstalled(cfg.packageName) {
			// On uninstall the platform normally removes the whole package data
			// directory; clean it explicitly if busy runtime mounts prevented
			// that before rootd stopped.
			if err := os.RemoveAll(filepath.Dir(cfg.appDir)); err != nil {
				log.Printf("warning: remove app data after uninstall: %v", err)
			}
		} else if err := os.RemoveAll(cfg.appDir); err != nil {
			log.Printf("warning: remove app files after clear: %v", err)
		}
	}
}
