// Command rootd is the privileged helper launched through su (Magisk, KernelSU
// or APatch) by the DockerDroid app. It stages the bundled real Docker binaries, starts the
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

	"dockerdroid/rootd/internal/containerpaths"
	"dockerdroid/rootd/internal/enginebackup"
)

var version = "2.1.0"

type config struct {
	appDir               string
	handshake            string
	pidFile              string
	uid                  int
	dns                  string
	assetsDir            string
	runtimePath          string
	workspace            string
	packageName          string
	backupEngine         bool
	restoreEngine        bool
	rewriteWorkspaceFrom string
	rewriteRuntimeFrom   string
}

func main() {
	os.Exit(run())
}

func runEngineArchive(cfg config) int {
	if cfg.backupEngine && cfg.restoreEngine {
		fmt.Fprintln(os.Stderr, "rootd: choose either --backup-engine or --restore-engine")
		return 2
	}
	if os.Geteuid() != 0 {
		fmt.Fprintln(os.Stderr, "rootd: engine archive mode requires root")
		return 1
	}
	runtime := cfg.runtimePath
	if runtime == "" {
		if cfg.appDir == "" {
			fmt.Fprintln(os.Stderr, "rootd: --backup-engine/--restore-engine require --runtime-dir or --app-dir")
			return 2
		}
		runtime = filepath.Join(cfg.appDir, "docker-engine")
	}
	runtime = filepath.Clean(runtime)
	if runtime == "/" || runtime == "." {
		fmt.Fprintf(os.Stderr, "rootd: invalid runtime directory %q\n", runtime)
		return 1
	}
	if cfg.backupEngine {
		if err := enginebackup.Write(os.Stdout, runtime); err != nil {
			fmt.Fprintf(os.Stderr, "rootd: backup engine: %v\n", err)
			return 1
		}
		return 0
	}
	if err := enginebackup.Restore(os.Stdin, runtime); err != nil {
		fmt.Fprintf(os.Stderr, "rootd: restore engine: %v\n", err)
		return 1
	}
	// Container metadata stores absolute host paths for the runtime bind
	// mounts and workspace bind mounts. A backup restored on another device
	// or under a different workspace root must rewrite those paths before the
	// daemon starts, otherwise containers fail to start or cannot find files.
	containerpaths.Rewrite(filepath.Join(runtime, "data"), []containerpaths.Remap{
		{From: cfg.rewriteRuntimeFrom, To: runtime},
		{From: cfg.rewriteWorkspaceFrom, To: cfg.workspace},
	})
	return 0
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

// ignoreSIGPIPE keeps rootd alive after the app process that reads its
// stdout/stderr exits (uninstall, clear-storage, force-stop). The watchdog can
// then stop containers and remove app-private Docker storage.
func ignoreSIGPIPE() {
	ch := make(chan os.Signal, 1)
	signal.Notify(ch, syscall.SIGPIPE)
	go func() {
		for range ch {
		}
	}()
}

func run() int {
	var cfg config
	flag.StringVar(&cfg.appDir, "app-dir", "", "app private files directory (contains docker-runtime/assets)")
	flag.StringVar(&cfg.handshake, "handshake", "", "path to write the API handshake JSON")
	flag.StringVar(&cfg.pidFile, "pid-file", "", "optional path to write rootd's PID (owned by --uid)")
	flag.IntVar(&cfg.uid, "uid", -1, "Android app uid to own generated handshake files")
	flag.StringVar(&cfg.dns, "dns", "", "comma/space separated nameservers (optional)")
	flag.StringVar(&cfg.runtimePath, "runtime-dir", "", "runtime/data directory (default <app-dir>/docker-engine)")
	flag.StringVar(&cfg.workspace, "workspace", "", "workspace root exposed through the SAF file API")
	flag.StringVar(&cfg.packageName, "package", "", "Android package name for uninstall/data-clear cleanup")
	flag.BoolVar(&cfg.backupEngine, "backup-engine", false, "stream a tar backup of the persistent runtime directory to stdout and exit")
	flag.BoolVar(&cfg.restoreEngine, "restore-engine", false, "replace the runtime directory with a tar backup read from stdin and exit")
	flag.StringVar(&cfg.rewriteWorkspaceFrom, "rewrite-workspace-from", "", "previous workspace root stored in container metadata during --restore-engine")
	flag.StringVar(&cfg.rewriteRuntimeFrom, "rewrite-runtime-from", "", "previous runtime directory stored in container metadata during --restore-engine")
	flag.Parse()
	if cfg.backupEngine || cfg.restoreEngine {
		return runEngineArchive(cfg)
	}
	if err := ensureHostMountNamespace(); err != nil {
		fmt.Fprintln(os.Stderr, "rootd: host mount namespace:", err)
		return 1
	}
	ignoreSIGPIPE()
	if cfg.appDir == "" || cfg.handshake == "" {
		fmt.Fprintln(os.Stderr, "usage: rootd --app-dir <filesDir> --handshake <engine.json> [--pid-file <file>] [--uid <uid>] [--dns <servers>] [--runtime-dir <dir>] [--workspace <dir>] [--package <pkg>]")
		return 2
	}
	cfg.assetsDir = filepath.Join(cfg.appDir, "docker-runtime", "assets")
	if cfg.runtimePath == "" {
		cfg.runtimePath = filepath.Join(cfg.appDir, "docker-engine")
	}
	cfg.runtimePath = filepath.Clean(cfg.runtimePath)
	if cfg.workspace != "" {
		workspaceDir = filepath.Clean(cfg.workspace)
	}

	log.SetPrefix("[rootd] ")
	log.SetFlags(log.LstdFlags | log.Lmicroseconds)
	log.Printf("rootd %s starting (uid=%d)", version, os.Geteuid())
	if os.Geteuid() != 0 {
		log.Printf("error: rootd must run as root (launched through su: Magisk, KernelSU or APatch)")
		return 1
	}
	escapeAppCgroup()
	// Refresh the app-visible PID marker before stopping and migrating a legacy
	// runtime: a newer rootd running from the old location watches this file to
	// detect clear-storage, and must not mistake this restart for an app reset
	// while its data is being moved. It is rewritten after migration because
	// the outgoing rootd removes this path while shutting down.
	pidFileWritten := false
	writeAppPIDFile := func() {
		if cfg.pidFile == "" {
			return
		}
		if err := writeOwnedFile(cfg.pidFile, []byte(fmt.Sprintf("%d\n", os.Getpid())), cfg.uid); err != nil {
			log.Printf("warning: write pid file: %v", err)
		} else {
			pidFileWritten = true
		}
	}
	writeAppPIDFile()
	if pidFileWritten {
		defer os.Remove(cfg.pidFile)
	}
	_ = os.Remove(cfg.handshake)
	if err := migrateLegacyRuntime(cfg.runtimePath); err != nil {
		log.Printf("error: migrate legacy runtime: %v", err)
		return 1
	}
	setRuntimePaths(cfg.runtimePath)
	if err := os.MkdirAll(runtimeDir, 0o700); err != nil {
		log.Printf("error: create runtime dir: %v", err)
		return 1
	}
	for _, dir := range []string{binDir, dataRoot, execRoot, pluginRoot, composeDir, runtimeDir + "/tmp"} {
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
	// Re-write the PID marker: a legacy rootd shut down during migration removes
	// this shared path on exit.
	writeAppPIDFile()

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
	rewriteLegacyContainerPaths(dataRoot, runtimeDir)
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
	restartPendingContainers(d, cfg.runtimePath)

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
	watchCtx, watchCancel := context.WithCancel(context.Background())
	defer watchCancel()
	watchCfg := cfg
	if !pidFileWritten {
		watchCfg.pidFile = ""
	}
	appGone := watchAppPresence(watchCtx, watchCfg)
	appDetached := false
	exitCode := 0
	select {
	case sig := <-sigCh:
		log.Printf("received %v, shutting down", sig)
	case err := <-dockerdDone:
		log.Printf("error: dockerd exited unexpectedly: %v", err)
		exitCode = 1
	case reason := <-appGone:
		log.Printf("app removed (%s), shutting down and cleaning up", reason)
		appDetached = true
	}
	if !appDetached {
		// A clear-storage or uninstall can also race with a graceful shutdown
		// signal from the Android process. Re-check the app markers so storage
		// cleanup is never skipped just because SIGTERM won the select.
		if reason := appDataRemovedReason(cfg); reason != "" {
			log.Printf("app removed (%s), cleaning up runtime", reason)
			appDetached = true
		} else if pidFileWritten && cfg.pidFile != "" {
			if _, err := os.Stat(cfg.pidFile); err != nil && os.IsNotExist(err) {
				log.Printf("app PID marker removed, cleaning up runtime")
				appDetached = true
			}
		}
	}
	watchCancel()
	netCancel()
	shutdownBridge(bridge)
	stopDockerd(dockerdCmd, dockerdDone)
	_ = os.Remove(resolvPath)
	cleanupNetworkRules()
	if appDetached {
		cleanupAppStorage(cfg)
	}
	_ = os.Remove(cfg.handshake)
	_ = os.Remove(sockPath)
	log.Printf("rootd stopped")
	return exitCode
}
