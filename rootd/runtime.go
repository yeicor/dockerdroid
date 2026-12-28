package main

import (
	"bufio"
	"compress/gzip"
	"context"
	"encoding/binary"
	"errors"
	"fmt"
	"io"
	"log"
	"os"
	"os/exec"
	"path/filepath"
	"strconv"
	"strings"
	"sync"
	"syscall"
	"time"
)

type assetSpec struct {
	source string // gzip file name in <appDir>/docker-runtime/assets
	target string // binary name in binDir
}

var dockerAssets = []assetSpec{
	{"dockerd.gz", "dockerd"},
	{"containerd.gz", "containerd"},
	{"containerd-shim-runc-v2.gz", "containerd-shim-runc-v2"},
	{"runc.gz", "runc"},
	{"docker.gz", "docker"},
	{"docker-compose.gz", "docker-compose"},
	{"docker-proxy.gz", "docker-proxy"},
	{"docker-init.gz", "docker-init"},
}

func gzipUncompressedSize(f *os.File) (int64, error) {
	if _, err := f.Seek(-4, io.SeekEnd); err != nil {
		return 0, err
	}
	var buf [4]byte
	if _, err := io.ReadFull(f, buf[:]); err != nil {
		return 0, err
	}
	return int64(binary.LittleEndian.Uint32(buf[:])), nil
}

func stageAssets(assetsDir string) error {
	for _, spec := range dockerAssets {
		src := filepath.Join(assetsDir, spec.source)
		dst := filepath.Join(binDir, spec.target)
		if err := stageOne(src, dst); err != nil {
			return fmt.Errorf("%s: %w", spec.source, err)
		}
	}
	// Expose the Compose plugin to host-side CLI invocations that use
	// HOME=/data/local/tmp/dockerdroid, matching Docker's standard
	// ~/.docker/cli-plugins search path. Containers get the binary bind-mounted
	// at /usr/local/libexec/docker/cli-plugins/docker-compose instead.
	pluginDir := filepath.Join(runtimeDir, ".docker", "cli-plugins")
	if err := os.MkdirAll(pluginDir, 0o700); err != nil {
		return err
	}
	link := filepath.Join(pluginDir, "docker-compose")
	_ = os.Remove(link)
	if err := os.Symlink("../../bin/docker-compose", link); err != nil {
		return err
	}
	return nil
}

func stageOne(src, dst string) error {
	srcInfo, err := os.Stat(src)
	if err != nil {
		return err
	}
	f, err := os.Open(src)
	if err != nil {
		return err
	}
	expectedSize, sizeErr := gzipUncompressedSize(f)
	_, _ = f.Seek(0, io.SeekStart)
	if sizeErr != nil {
		_ = f.Close()
		return sizeErr
	}
	if dstInfo, err := os.Stat(dst); err == nil && dstInfo.Size() == expectedSize && !dstInfo.ModTime().Before(srcInfo.ModTime()) {
		_ = f.Close()
		return nil
	}
	log.Printf("staging %s -> %s (%d bytes)", filepath.Base(src), dst, expectedSize)
	gz, err := gzip.NewReader(f)
	if err != nil {
		_ = f.Close()
		return err
	}
	tmp := dst + ".tmp"
	out, err := os.OpenFile(tmp, os.O_CREATE|os.O_TRUNC|os.O_WRONLY, 0o755)
	if err != nil {
		_ = gz.Close()
		_ = f.Close()
		return err
	}
	_, copyErr := io.Copy(out, gz)
	closeErr := out.Close()
	gzErr := gz.Close()
	fileErr := f.Close()
	if copyErr != nil {
		_ = os.Remove(tmp)
		return copyErr
	}
	if closeErr != nil {
		_ = os.Remove(tmp)
		return closeErr
	}
	if gzErr != nil {
		_ = os.Remove(tmp)
		return gzErr
	}
	if fileErr != nil {
		_ = os.Remove(tmp)
		return fileErr
	}
	if err := os.Chmod(tmp, 0o755); err != nil {
		_ = os.Remove(tmp)
		return err
	}
	if err := os.Rename(tmp, dst); err != nil {
		_ = os.Remove(tmp)
		return err
	}
	return nil
}

func ensureCACerts() {
	dst := filepath.Join(runtimeDir, "cacerts.pem")
	if info, err := os.Stat(dst); err == nil && info.Size() > 0 {
		return
	}
	var pem []byte
	for _, pattern := range []string{"/apex/com.android.conscrypt/cacerts/*", "/system/etc/security/cacerts/*"} {
		files, _ := filepath.Glob(pattern)
		for _, path := range files {
			data, err := os.ReadFile(path)
			if err == nil && len(data) > 0 {
				pem = append(pem, data...)
				if pem[len(pem)-1] != '\n' {
					pem = append(pem, '\n')
				}
			}
		}
	}
	if len(pem) == 0 {
		log.Printf("warning: no system CA certificates found; HTTPS pulls may fail")
		return
	}
	if err := os.WriteFile(dst, pem, 0o644); err != nil {
		log.Printf("warning: write CA bundle: %v", err)
	}
}

var resolvMu sync.Mutex

func discoverDNS() []string {
	seen := map[string]bool{}
	var out []string
	add := func(s string) {
		s = strings.TrimSpace(s)
		if s == "" || seen[s] {
			return
		}
		// Keep only simple IP-like strings (getprop may return multiple addresses).
		for _, field := range strings.FieldsFunc(s, func(r rune) bool { return r == ' ' || r == ',' || r == ';' }) {
			field = strings.TrimSpace(field)
			if field != "" && !seen[field] {
				seen[field] = true
				out = append(out, field)
			}
		}
	}
	for _, prop := range []string{"net.dns1", "net.dns2", "net.dns3", "net.dns4"} {
		if v, err := runCommand(2*time.Second, "getprop", prop); err == nil {
			add(v)
		}
	}
	if len(out) == 0 {
		out = []string{"1.1.1.1", "8.8.8.8"}
	}
	return out
}

func parseDNSList(raw string) []string {
	seen := map[string]bool{}
	var out []string
	for _, field := range strings.FieldsFunc(raw, func(r rune) bool {
		return r == ',' || r == ' ' || r == ';' || r == '\n' || r == '\t'
	}) {
		field = strings.TrimSpace(field)
		if field != "" && !seen[field] {
			seen[field] = true
			out = append(out, field)
		}
	}
	return out
}

func applyDNS(raw string) error {
	servers := parseDNSList(raw)
	if len(servers) == 0 {
		servers = discoverDNS()
	}
	var b strings.Builder
	for _, s := range servers {
		b.WriteString("nameserver ")
		b.WriteString(s)
		b.WriteString("\n")
	}
	resolvMu.Lock()
	defer resolvMu.Unlock()
	tmp := resolvPath + ".tmp"
	if err := os.WriteFile(tmp, []byte(b.String()), 0o644); err != nil {
		return err
	}
	if err := os.Rename(tmp, resolvPath); err != nil {
		_ = os.Remove(tmp)
		return err
	}
	log.Printf("DNS servers: %s", strings.Join(servers, ", "))
	return nil
}

func writeResolvServers(servers []string) error {
	if len(servers) == 0 {
		return errors.New("at least one nameserver is required")
	}
	var b strings.Builder
	for _, s := range servers {
		s = strings.TrimSpace(s)
		if s == "" {
			continue
		}
		b.WriteString("nameserver ")
		b.WriteString(s)
		b.WriteString("\n")
	}
	if b.Len() == 0 {
		return errors.New("at least one nameserver is required")
	}
	resolvMu.Lock()
	defer resolvMu.Unlock()
	tmp := resolvPath + ".tmp"
	if err := os.WriteFile(tmp, []byte(b.String()), 0o644); err != nil {
		return err
	}
	if err := os.Rename(tmp, resolvPath); err != nil {
		_ = os.Remove(tmp)
		return err
	}
	return nil
}

func ensureDevShm() {
	data, err := os.ReadFile("/proc/mounts")
	if err == nil {
		sc := bufio.NewScanner(strings.NewReader(string(data)))
		for sc.Scan() {
			fields := strings.Fields(sc.Text())
			if len(fields) >= 2 && fields[1] == "/dev/shm" {
				return
			}
		}
	}
	_ = os.MkdirAll("/dev/shm", 0o755)
	if _, err := runCommand(5*time.Second, "mount", "-t", "tmpfs", "-o", "size=64m", "tmpfs", "/dev/shm"); err != nil {
		log.Printf("warning: mount /dev/shm: %v", err)
	}
}

func runCommand(timeout time.Duration, name string, args ...string) (string, error) {
	ctx, cancel := context.WithTimeout(context.Background(), timeout)
	defer cancel()
	cmd := exec.CommandContext(ctx, name, args...)
	cmd.Env = append(os.Environ(), "PATH="+binDir+":/system/bin:/system/xbin:/vendor/bin:/sbin:/usr/sbin:/usr/bin")
	out, err := cmd.CombinedOutput()
	return strings.TrimSpace(string(out)), err
}

func killStalePIDFile(path string) {
	data, err := os.ReadFile(path)
	if err != nil {
		return
	}
	pid, err := strconv.Atoi(strings.TrimSpace(string(data)))
	if err != nil || pid <= 1 || pid == os.Getpid() {
		return
	}
	if err := syscall.Kill(pid, 0); err != nil {
		return
	}
	log.Printf("killing stale process pid %d from %s", pid, path)
	_ = syscall.Kill(pid, syscall.SIGTERM)
	deadline := time.Now().Add(3 * time.Second)
	for time.Now().Before(deadline) {
		if err := syscall.Kill(pid, 0); err != nil {
			return
		}
		time.Sleep(100 * time.Millisecond)
	}
	_ = syscall.Kill(pid, syscall.SIGKILL)
}

func stopStaleRootd() {
	killStalePIDFile(rootdPID)
}

func stopStaleDockerd() {
	killStalePIDFile(dockerdPID)
	killStalePIDFile(filepath.Join(execRoot, "containerd", "containerd.pid"))
}

func startDockerd(cfg config) (*exec.Cmd, chan error, error) {
	args := []string{
		"--data-root", dataRoot,
		"--exec-root", execRoot,
		"--pidfile", dockerdPID,
		"--host", "unix://" + sockPath,
		"--storage-driver=overlay2",
		"--bridge=docker0",
		"--iptables=false",
		"--ip6tables=false",
		"--ip-forward=true",
		"--ip-masq=true",
		"--userland-proxy=true",
		// APatch/KernelPatch su clears the seccomp mode of app-spawned root
		// processes but leaves the app's seccomp filter chain attached. Applying
		// a new OCI seccomp profile (even an allow-all one) re-enables that
		// stale filter, so runc init dies with SIGSYS on setgroups. Do not
		// install seccomp filters in containers; security isolation is already
		// limited by the shared PID/IPC namespaces on this kernel.
		"--seccomp-profile=unconfined",
	}
	cmd := exec.Command(filepath.Join(binDir, "dockerd"), args...)
	cmd.Stdout = os.Stdout
	cmd.Stderr = os.Stderr
	cmd.Env = []string{
		"PATH=" + binDir + ":/system/bin:/system/xbin:/vendor/bin",
		"HOME=" + runtimeDir,
		"TMPDIR=" + runtimeDir + "/tmp",
		"DOCKER_RAMDISK=1",
		"SSL_CERT_FILE=" + filepath.Join(runtimeDir, "cacerts.pem"),
		"DOCKERDROID_PLUGIN_ROOT=" + pluginRoot,
		"DOCKERDROID_RESOLV_CONF=" + resolvPath,
	}
	cmd.SysProcAttr = &syscall.SysProcAttr{Setpgid: true}
	if err := cmd.Start(); err != nil {
		return nil, nil, err
	}
	done := make(chan error, 1)
	go func() {
		done <- cmd.Wait()
		close(done)
	}()
	return cmd, done, nil
}

func waitForDocker(d *dockerClient, done <-chan error, timeout time.Duration) error {
	deadline := time.Now().Add(timeout)
	for time.Now().Before(deadline) {
		select {
		case err, ok := <-done:
			if ok && err != nil {
				return fmt.Errorf("dockerd exited: %w", err)
			}
			return errors.New("dockerd exited during startup")
		default:
		}
		if _, err := os.Stat(sockPath); err == nil {
			if err := d.ping(); err == nil {
				_ = os.Chmod(sockPath, 0o600)
				return nil
			}
		}
		time.Sleep(250 * time.Millisecond)
	}
	return fmt.Errorf("timed out after %s", timeout)
}

func stopDockerd(cmd *exec.Cmd, done <-chan error) {
	if cmd == nil || cmd.Process == nil {
		return
	}
	// Ask the Docker daemon to stop any running containers first.
	d := newDockerClient(sockPath)
	stopRunningContainers(d)
	pid := cmd.Process.Pid
	_ = syscall.Kill(pid, syscall.SIGTERM)
	select {
	case <-done:
	case <-time.After(5 * time.Second):
		_ = syscall.Kill(pid, syscall.SIGKILL)
		select {
		case <-done:
		case <-time.After(2 * time.Second):
		}
	}
	killStalePIDFile(filepath.Join(execRoot, "containerd", "containerd.pid"))
}

func stopRunningContainers(d *dockerClient) {
	items, err := d.listContainers(true)
	if err != nil {
		return
	}
	for _, item := range items {
		id, _ := item["Id"].(string)
		state, _ := item["State"].(string)
		if id != "" && strings.EqualFold(state, "running") {
			_, _, _ = d.doJSON(10*time.Second, "POST", "/containers/"+id+"/kill?signal=SIGKILL", nil, nil)
		}
	}
}
