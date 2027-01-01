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
	"sort"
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
	{"docker-buildx.gz", "docker-buildx"},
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
	// Expose the CLI plugins to host-side CLI invocations that use
	// HOME=<runtimeDir>, matching Docker's standard ~/.docker/cli-plugins
	// search path. Containers get the binaries bind-mounted at
	// /usr/local/libexec/docker/cli-plugins instead.
	pluginDir := filepath.Join(runtimeDir, ".docker", "cli-plugins")
	if err := os.MkdirAll(pluginDir, 0o700); err != nil {
		return err
	}
	for _, name := range []string{"docker-compose", "docker-buildx"} {
		link := filepath.Join(pluginDir, name)
		_ = os.Remove(link)
		if err := os.Symlink("../../bin/"+name, link); err != nil {
			return err
		}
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

func normalizeResolvServers(servers []string, fallback func() []string) []string {
	seen := map[string]bool{}
	var out []string
	for _, s := range servers {
		s = strings.TrimSpace(s)
		if s == "" || seen[s] {
			continue
		}
		seen[s] = true
		out = append(out, s)
	}
	if len(out) == 0 && fallback != nil {
		for _, s := range fallback() {
			s = strings.TrimSpace(s)
			if s == "" || seen[s] {
				continue
			}
			seen[s] = true
			out = append(out, s)
		}
	}
	return out
}

func writeResolvServers(servers []string) error {
	servers = normalizeResolvServers(servers, discoverDNS)
	if len(servers) == 0 {
		return errors.New("at least one nameserver is required")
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
	killStalePIDFileWait(path, 3*time.Second)
}

func killStalePIDFileWait(path string, wait time.Duration) {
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
	log.Printf("stopping stale process pid %d from %s", pid, path)
	_ = syscall.Kill(pid, syscall.SIGTERM)
	deadline := time.Now().Add(wait)
	for time.Now().Before(deadline) {
		if err := syscall.Kill(pid, 0); err != nil {
			return
		}
		time.Sleep(100 * time.Millisecond)
	}
	log.Printf("process pid %d did not stop in %s; sending SIGKILL", pid, wait)
	_ = syscall.Kill(pid, syscall.SIGKILL)
	killDeadline := time.Now().Add(2 * time.Second)
	for time.Now().Before(killDeadline) {
		if err := syscall.Kill(pid, 0); err != nil {
			return
		}
		time.Sleep(100 * time.Millisecond)
	}
}

func runBestEffort(timeout time.Duration, name string, args ...string) error {
	ctx, cancel := context.WithTimeout(context.Background(), timeout)
	defer cancel()
	cmd := exec.CommandContext(ctx, name, args...)
	cmd.Env = append(os.Environ(), "PATH=/system/bin:/system/xbin:/vendor/bin:/sbin:/usr/sbin:/usr/bin")
	out, err := cmd.CombinedOutput()
	if err != nil {
		return fmt.Errorf("%v: %s", err, strings.TrimSpace(string(out)))
	}
	return nil
}

func stopStaleRootd() {
	killStalePIDFile(rootdPID)
}

func stopStaleDockerd() {
	killStalePIDFile(dockerdPID)
	killStalePIDFile(filepath.Join(execRoot, "containerd", "containerd.pid"))
	stopOrphanContainers(runtimeDir)
}

type procStatInfo struct {
	ppid  int
	start uint64
	state byte
}

// readProcStat reads the small subset of /proc/<pid>/stat needed to verify
// process identity before signalling. Fields are parsed relative to the last
// ')' so process names containing spaces or parentheses are handled.
func readProcStat(pid int) (procStatInfo, bool) {
	data, err := os.ReadFile(filepath.Join("/proc", strconv.Itoa(pid), "stat"))
	if err != nil {
		return procStatInfo{}, false
	}
	text := string(data)
	idx := strings.LastIndexByte(text, ')')
	if idx < 0 || idx+1 >= len(text) {
		return procStatInfo{}, false
	}
	fields := strings.Fields(text[idx+1:])
	if len(fields) < 20 || len(fields[0]) == 0 {
		return procStatInfo{}, false
	}
	ppid, err := strconv.Atoi(fields[1])
	if err != nil {
		return procStatInfo{}, false
	}
	start, err := strconv.ParseUint(fields[19], 10, 64)
	if err != nil {
		return procStatInfo{}, false
	}
	return procStatInfo{ppid: ppid, start: start, state: fields[0][0]}, true
}

func processMatchesPath(pid int, want string) bool {
	if exe, err := os.Readlink(filepath.Join("/proc", strconv.Itoa(pid), "exe")); err == nil {
		exe = strings.TrimSuffix(exe, " (deleted)")
		if filepath.Clean(exe) == want {
			return true
		}
	}
	// Fall back to argv[0] when /proc/<pid>/exe is inaccessible. Keep only
	// the executable path; never log raw process arguments.
	data, err := os.ReadFile(filepath.Join("/proc", strconv.Itoa(pid), "cmdline"))
	if err != nil || len(data) == 0 {
		return false
	}
	arg0 := string(data)
	if i := strings.IndexByte(arg0, 0); i >= 0 {
		arg0 = arg0[:i]
	}
	arg0 = strings.TrimSuffix(arg0, " (deleted)")
	return filepath.Clean(arg0) == want
}

func inDockerCgroup(pid int) bool {
	data, err := os.ReadFile(filepath.Join("/proc", strconv.Itoa(pid), "cgroup"))
	if err != nil {
		return false
	}
	for _, line := range strings.Split(string(data), "\n") {
		// cgroup v2 lines are "0::/path"; v1 lines are "id:controllers:/path".
		parts := strings.SplitN(line, ":", 3)
		if len(parts) != 3 {
			continue
		}
		path := parts[2]
		if strings.HasPrefix(path, "/docker/") && len(path) > len("/docker/") {
			return true
		}
	}
	return false
}

func procPIDs() []int {
	entries, err := os.ReadDir("/proc")
	if err != nil {
		return nil
	}
	pids := make([]int, 0, len(entries))
	for _, entry := range entries {
		if !entry.IsDir() {
			continue
		}
		pid, err := strconv.Atoi(entry.Name())
		if err == nil && pid > 1 {
			pids = append(pids, pid)
		}
	}
	return pids
}

func procTargetAlive(pid int, start uint64) bool {
	info, ok := readProcStat(pid)
	if !ok || info.start != start {
		return false
	}
	return info.state != 'Z' && info.state != 'X'
}

// stopOrphanContainers terminates leftover container processes and
// containerd-shim-runc-v2 processes belonging to the given runtime
// directories. It is needed when clear-storage or uninstall unlinks the
// Docker socket before dockerd is asked to stop its containers, so the API
// path cannot reach them and killing dockerd/containerd leaves orphan shims
// (with live container children) parented to init.
//
// Safety: only shims whose executable path matches
// <runtime>/bin/containerd-shim-runc-v2 are selected, plus processes in this
// daemon's /docker/<id> cgroups; the rootd process itself and PID 1 are never
// targeted. Each PID's /proc start time is recorded so recycled PIDs cannot be
// signalled after the process exits.
func stopOrphanContainers(dirs ...string) {
	wantShims := map[string]bool{}
	for _, dir := range dirs {
		if dir == "" {
			continue
		}
		wantShims[filepath.Join(filepath.Clean(dir), "bin", "containerd-shim-runc-v2")] = true
	}
	pids := procPIDs()
	procs := make(map[int]procStatInfo, len(pids))
	children := make(map[int][]int, len(pids))
	roots := map[int]bool{}
	self := os.Getpid()
	for _, pid := range pids {
		info, ok := readProcStat(pid)
		if !ok {
			continue
		}
		procs[pid] = info
		children[info.ppid] = append(children[info.ppid], pid)
		if pid == self {
			continue
		}
		if inDockerCgroup(pid) {
			roots[pid] = true
			continue
		}
		for want := range wantShims {
			if processMatchesPath(pid, want) {
				roots[pid] = true
				break
			}
		}
	}
	// Include descendants so container processes are terminated even if they
	// escaped the Docker cgroup or their shim is already gone.
	queue := make([]int, 0, len(roots))
	for pid := range roots {
		queue = append(queue, pid)
	}
	for len(queue) > 0 {
		pid := queue[0]
		queue = queue[1:]
		for _, child := range children[pid] {
			if child <= 1 || child == self || roots[child] {
				continue
			}
			roots[child] = true
			queue = append(queue, child)
		}
	}
	targets := make(map[int]uint64, len(roots))
	for pid := range roots {
		if pid <= 1 || pid == self {
			continue
		}
		info, ok := procs[pid]
		if !ok || info.state == 'Z' || info.state == 'X' {
			continue
		}
		targets[pid] = info.start
	}
	if len(targets) > 0 {
		sorted := make([]int, 0, len(targets))
		for pid := range targets {
			sorted = append(sorted, pid)
		}
		sort.Ints(sorted)
		log.Printf("stopping %d orphan container process(es)", len(sorted))
		for _, pid := range sorted {
			if procTargetAlive(pid, targets[pid]) {
				_ = syscall.Kill(pid, syscall.SIGTERM)
			}
		}
		deadline := time.Now().Add(time.Second)
		for time.Now().Before(deadline) {
			alive := false
			for pid, start := range targets {
				if procTargetAlive(pid, start) {
					alive = true
					break
				}
			}
			if !alive {
				break
			}
			time.Sleep(100 * time.Millisecond)
		}
		for _, pid := range sorted {
			if procTargetAlive(pid, targets[pid]) {
				_ = syscall.Kill(pid, syscall.SIGKILL)
			}
		}
		killDeadline := time.Now().Add(time.Second)
		for time.Now().Before(killDeadline) {
			alive := false
			for pid, start := range targets {
				if procTargetAlive(pid, start) {
					alive = true
					break
				}
			}
			if !alive {
				break
			}
			time.Sleep(100 * time.Millisecond)
		}
	}
	cleanupDockerCgroups()
}

// cleanupDockerCgroups removes empty container cgroup directories left behind
// when a container's shim died without containerd reaping the cgroup. Populated
// or unrelated directories are left alone.
func cleanupDockerCgroups() {
	const root = "/sys/fs/cgroup/docker"
	entries, err := os.ReadDir(root)
	if err != nil {
		return
	}
	for _, entry := range entries {
		if !entry.IsDir() {
			continue
		}
		_ = os.Remove(filepath.Join(root, entry.Name()))
	}
}

func androidOSName(release string) string {
	release = strings.TrimSpace(release)
	if release == "" {
		return "Android"
	}
	return "Android " + release
}

func startDockerd(cfg config) (*exec.Cmd, chan error, error) {
	androidRelease, _ := runCommand(2*time.Second, "getprop", "ro.build.version.release")
	androidRelease = strings.TrimSpace(androidRelease)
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
	// Do not give dockerd the app's stdout pipe directly: when the app process
	// is uninstalled or its data cleared, the read end closes and a Go child
	// such as dockerd would die from SIGPIPE on its next log line. Instead
	// forward its output through an internal pipe drained by rootd, which keeps
	// running (with SIGPIPE ignored) to perform watchdog cleanup.
	outRead, outWrite, pipeErr := os.Pipe()
	if pipeErr == nil {
		cmd.Stdout = outWrite
		cmd.Stderr = outWrite
	} else {
		cmd.Stdout = os.Stdout
		cmd.Stderr = os.Stderr
	}
	cmd.Env = []string{
		"PATH=" + binDir + ":/system/bin:/system/xbin:/vendor/bin",
		"HOME=" + runtimeDir,
		"TMPDIR=" + runtimeDir + "/tmp",
		"DOCKER_RAMDISK=1",
		"SSL_CERT_FILE=" + filepath.Join(runtimeDir, "cacerts.pem"),
		"DOCKERDROID_PLUGIN_ROOT=" + pluginRoot,
		"DOCKERDROID_RESOLV_CONF=" + resolvPath,
		// Android has no /etc/os-release; provide the host OS name/version
		// for Moby /info instead of logging a warning on every request.
		"DOCKERDROID_OS_NAME=" + androidOSName(androidRelease),
		"DOCKERDROID_OS_VERSION=" + androidRelease,
	}
	cmd.SysProcAttr = &syscall.SysProcAttr{Setpgid: true}
	if err := cmd.Start(); err != nil {
		if outRead != nil {
			_ = outRead.Close()
		}
		if outWrite != nil {
			_ = outWrite.Close()
		}
		return nil, nil, err
	}
	if outRead != nil {
		_ = outWrite.Close()
		go func() {
			defer outRead.Close()
			_, _ = io.Copy(bestEffortLogWriter{dst: os.Stdout}, outRead)
		}()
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

// bestEffortLogWriter copies child output to the app pipe but never aborts the
// copy on EPIPE, so dockerd can always be drained after the app disappears.
type bestEffortLogWriter struct {
	dst io.Writer
}

func (w bestEffortLogWriter) Write(p []byte) (int, error) {
	_, _ = w.dst.Write(p)
	return len(p), nil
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
	stopOrphanContainers(runtimeDir)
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
