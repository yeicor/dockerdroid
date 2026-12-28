// Command rootd is the privileged helper launched through su (Magisk, KernelSU
// or APatch) by the DockerDroid AI app. It stages the bundled real Docker binaries, starts the
// source-patched Moby dockerd, configures Android-specific networking, and
// exposes a small token-protected loopback API used by the app.
//
// Containers are real OCI containers run by containerd/runc; this helper does
// not implement a container engine or a Docker CLI clone.
package main

import (
	"context"
	"flag"
	"fmt"
	"log"
	"os"
	"os/signal"
	"path/filepath"
	"strconv"
	"strings"
	"syscall"
	"time"
)

const (
	runtimeDir = "/data/local/tmp/dockerdroid"
	binDir     = runtimeDir + "/bin"
	dataRoot   = runtimeDir + "/data"
	execRoot   = runtimeDir + "/exec"
	pluginRoot = runtimeDir + "/plugins"
	sockPath   = runtimeDir + "/docker.sock"
	dockerdPID = runtimeDir + "/dockerd.pid"
	rootdPID   = runtimeDir + "/rootd.pid"
	resolvPath = "/data/resolv.cfg"
)

var version = "2.1.0"

type config struct {
	appDir    string
	handshake string
	pidFile   string
	uid       int
	dns       string
	assetsDir string
}

func main() {
	os.Exit(run())
}

// ensureHostMountNamespace re-executes rootd inside PID 1's mount namespace when
// it was launched from an Android app process. Apps run in a private mount
// namespace; runc containers started there fail during init (exit status 2 and
// missing /proc/<pid>/ns/net for bridge sandboxes). Re-exec via toybox nsenter
// keeps the same PID and gives dockerd/containerd/runc the normal host mounts.
func ensureHostMountNamespace() error {
	selfNS, _ := os.Readlink("/proc/self/ns/mnt")
	initNS, _ := os.Readlink("/proc/1/ns/mnt")
	if selfNS == initNS {
		return nil
	}
	if os.Getenv("DOCKERDROID_HOST_MNT") == "1" {
		return fmt.Errorf("mount namespace switch failed (still %s, init is %s)", selfNS, initNS)
	}
	exe, err := os.Executable()
	if err != nil {
		return fmt.Errorf("resolve rootd executable: %w", err)
	}
	nsenter := ""
	for _, candidate := range []string{"/system/bin/nsenter", "/system/xbin/nsenter", "/vendor/bin/nsenter"} {
		if info, err := os.Stat(candidate); err == nil && !info.IsDir() {
			nsenter = candidate
			break
		}
	}
	if nsenter == "" {
		return fmt.Errorf("nsenter not found; cannot leave app mount namespace %s", selfNS)
	}
	env := append(os.Environ(), "DOCKERDROID_HOST_MNT=1")
	argv := append([]string{"nsenter", "-t", "1", "-m", "--", exe}, os.Args[1:]...)
	if err := syscall.Exec(nsenter, argv, env); err != nil {
		return fmt.Errorf("exec %s: %w", nsenter, err)
	}
	return nil
}

// escapeAppCgroup moves rootd (and therefore every process it spawns) out of
// the Android app's per-process cgroup. ActivityManager's PhantomProcessList
// scans each app's cgroup.procs and kills surplus child processes (more than
// max_phantom_processes, default 32) together with the parent app. Root
// implementations normally place su in the root cgroup already, but do it
// explicitly so rootd/dockerd/containerd and their children stay outside that
// scan even when su leaves the process in the app cgroup. Container cgroups
// are created under /sys/fs/cgroup/docker/<id>, which is also outside
// /apps/uid_*/pid_*.
func escapeAppCgroup() {
	raw, err := os.ReadFile("/proc/self/cgroup")
	if err != nil {
		log.Printf("warning: read own cgroup: %v", err)
		return
	}
	var appPath string
	for _, line := range strings.Split(string(raw), "\n") {
		if strings.HasPrefix(line, "0::") {
			appPath = strings.TrimPrefix(line, "0::")
			break
		}
	}
	if appPath == "" || !strings.HasPrefix(appPath, "/apps/") {
		return
	}
	const rootProcs = "/sys/fs/cgroup/cgroup.procs"
	if err := os.WriteFile(rootProcs, []byte(strconv.Itoa(os.Getpid())+"\n"), 0o644); err != nil {
		log.Printf("warning: could not leave app cgroup %s: %v (Android may count rootd children as phantom processes)", appPath, err)
		return
	}
	log.Printf("moved out of app cgroup %s to /sys/fs/cgroup (Android phantom-process killer will not see Docker processes)", appPath)
}

func run() int {
	if err := ensureHostMountNamespace(); err != nil {
		fmt.Fprintln(os.Stderr, "rootd: host mount namespace:", err)
		return 1
	}
	var cfg config
	flag.StringVar(&cfg.appDir, "app-dir", "", "app private files directory (contains docker-runtime/assets)")
	flag.StringVar(&cfg.handshake, "handshake", "", "path to write the API handshake JSON")
	flag.StringVar(&cfg.pidFile, "pid-file", "", "optional path to write rootd's PID (owned by --uid)")
	flag.IntVar(&cfg.uid, "uid", -1, "Android app uid to own generated handshake files")
	flag.StringVar(&cfg.dns, "dns", "", "comma/space separated nameservers (optional)")
	flag.Parse()
	if cfg.appDir == "" || cfg.handshake == "" {
		fmt.Fprintln(os.Stderr, "usage: rootd --app-dir <filesDir> --handshake <engine.json> [--uid <uid>] [--dns <servers>]")
		return 2
	}
	cfg.assetsDir = filepath.Join(cfg.appDir, "docker-runtime", "assets")

	log.SetPrefix("[rootd] ")
	log.SetFlags(log.LstdFlags | log.Lmicroseconds)
	log.Printf("rootd %s starting (uid=%d)", version, os.Geteuid())
	if os.Geteuid() != 0 {
		log.Printf("error: rootd must run as root (launched through su: Magisk, KernelSU or APatch)")
		return 1
	}
	escapeAppCgroup()
	if err := os.MkdirAll(runtimeDir, 0o700); err != nil {
		log.Printf("error: create runtime dir: %v", err)
		return 1
	}
	for _, dir := range []string{binDir, dataRoot, execRoot, pluginRoot, runtimeDir + "/tmp"} {
		if err := os.MkdirAll(dir, 0o700); err != nil {
			log.Printf("error: create %s: %v", dir, err)
			return 1
		}
		if err := os.Chmod(dir, 0o700); err != nil {
			log.Printf("warning: chmod %s: %v", dir, err)
		}
	}
	_ = os.Chmod(runtimeDir, 0o700)
	stopStaleRootd()
	_ = os.WriteFile(rootdPID, []byte(fmt.Sprintf("%d\n", os.Getpid())), 0o600)
	defer os.Remove(rootdPID)
	if cfg.pidFile != "" {
		if err := writeOwnedFile(cfg.pidFile, []byte(fmt.Sprintf("%d\n", os.Getpid())), cfg.uid); err != nil {
			log.Printf("warning: write pid file: %v", err)
		} else {
			defer os.Remove(cfg.pidFile)
		}
	}
	_ = os.Remove(cfg.handshake)

	if err := stageAssets(cfg.assetsDir); err != nil {
		log.Printf("error: stage Docker binaries: %v", err)
		return 1
	}
	ensureCACerts()
	if err := applyDNS(cfg.dns); err != nil {
		log.Printf("warning: apply DNS: %v", err)
	}
	ensureDevShm()

	if err := setupNetworkRules(); err != nil {
		log.Printf("warning: initial network setup: %v", err)
	}
	netCtx, netCancel := context.WithCancel(context.Background())
	defer netCancel()
	go networkWatchdog(netCtx)

	stopStaleDockerd()
	_ = os.Remove(sockPath)
	dockerdCmd, dockerdDone, err := startDockerd(cfg)
	if err != nil {
		log.Printf("error: start dockerd: %v", err)
		return 1
	}
	d := newDockerClient(sockPath)
	if err := waitForDocker(d, dockerdDone, 90*time.Second); err != nil {
		log.Printf("error: dockerd did not become ready: %v", err)
		stopDockerd(dockerdCmd, dockerdDone)
		return 1
	}
	log.Printf("dockerd is ready on %s", sockPath)

	bridge, err := startBridge(d, cfg.uid)
	if err != nil {
		log.Printf("error: start API bridge: %v", err)
		stopDockerd(dockerdCmd, dockerdDone)
		return 1
	}
	if err := writeHandshake(cfg.handshake, bridge, cfg.uid); err != nil {
		log.Printf("error: write handshake: %v", err)
		shutdownBridge(bridge)
		stopDockerd(dockerdCmd, dockerdDone)
		return 1
	}
	log.Printf("API bridge listening on %s", bridge.addr)

	sigCh := make(chan os.Signal, 1)
	signal.Notify(sigCh, syscall.SIGTERM, syscall.SIGINT, syscall.SIGHUP)
	exitCode := 0
	select {
	case sig := <-sigCh:
		log.Printf("received %v, shutting down", sig)
	case err := <-dockerdDone:
		log.Printf("error: dockerd exited unexpectedly: %v", err)
		exitCode = 1
	}
	netCancel()
	shutdownBridge(bridge)
	stopDockerd(dockerdCmd, dockerdDone)
	cleanupNetworkRules()
	_ = os.Remove(cfg.handshake)
	_ = os.Remove(sockPath)
	log.Printf("rootd stopped")
	return exitCode
}
