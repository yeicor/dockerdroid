// Command dockerdroid-engine is both the container engine daemon and the
// Docker-compatible CLI shim. When the executable is invoked as "docker" (as
// injected at /usr/local/bin/docker inside containers) it behaves as a client
// and talks to the engine's Unix socket; otherwise it starts the daemon with
// "serve".
package main

import (
	"context"
	"flag"
	"fmt"
	"os"
	"os/signal"
	"path/filepath"
	"strings"
	"syscall"
	"time"

	"dockerdroid/engine/internal/api"
	"dockerdroid/engine/internal/cli"
	"dockerdroid/engine/internal/engine"
)

var version = "1.0.0"

func main() {
	os.Exit(run(os.Args))
}

func run(argv []string) int {
	base := strings.ToLower(filepath.Base(argv[0]))
	if base == "docker" || base == "docker-cli" || base == "dockerdroid-docker" {
		return cli.Run(argv[1:])
	}
	if len(argv) < 2 {
		usage()
		return 2
	}
	switch argv[1] {
	case "serve", "daemon":
		return runServe(argv[2:])
	case "docker", "cli":
		return cli.Run(argv[2:])
	case "version", "--version", "-v":
		fmt.Printf("dockerdroid-engine %s (native linux/arm64 PRoot runtime, no emulation)\n", version)
		return 0
	case "help", "--help", "-h":
		usage()
		return 0
	default:
		fmt.Fprintf(os.Stderr, "unknown command %q\n\n", argv[1])
		usage()
		return 2
	}
}

func usage() {
	fmt.Print(`dockerdroid-engine - native ARM64 PRoot container engine and Docker CLI shim

Usage:
  dockerdroid-engine serve [OPTIONS]
  dockerdroid-engine docker COMMAND [ARGS...]
  dockerdroid-engine version

Serve options:
  --data-dir DIR       Engine data directory (required)
  --runtime-dir DIR    Directory containing proot, loader, loader32 and lib/
  --tmp-dir DIR        PRoot temporary directory (default <data-dir>/tmp)
  --socket PATH        Unix socket exposed to containers (default <data-dir>/docker.sock)
  --listen ADDR        Loopback TCP API address (default 127.0.0.1:0)
  --token TOKEN        API bearer token (default: random, written to engine.json)
  --dns SERVERS        Comma-separated nameservers for generated resolv.conf
  --engine-binary PATH Path bind-mounted at /usr/local/bin/docker (default self)
  --version            Print version

The daemon writes a handshake file <data-dir>/engine.json containing the
listen address, bearer token, Unix socket path and PID. The TCP API requires
the bearer token; the Unix socket is unauthenticated because containers are
same-UID sandboxes on Android and need unmodified docker CLI access.
`)
}

func runServe(args []string) int {
	fs := flag.NewFlagSet("serve", flag.ContinueOnError)
	fs.SetOutput(os.Stderr)
	dataDir := fs.String("data-dir", os.Getenv("DOCKERDROID_DATA"), "engine data directory")
	runtimeDir := fs.String("runtime-dir", os.Getenv("DOCKERDROID_RUNTIME"), "PRoot runtime directory")
	tmpDir := fs.String("tmp-dir", os.Getenv("DOCKERDROID_TMP"), "PRoot temp directory")
	socket := fs.String("socket", os.Getenv("DOCKERDROID_SOCKET"), "Unix socket path")
	listen := fs.String("listen", "127.0.0.1:0", "TCP API listen address")
	token := fs.String("token", os.Getenv("DOCKERDROID_TOKEN"), "API bearer token")
	dns := fs.String("dns", os.Getenv("DOCKERDROID_DNS"), "comma-separated DNS servers")
	engineBinary := fs.String("engine-binary", "", "engine binary to expose as /usr/local/bin/docker")
	showVersion := fs.Bool("version", false, "print version")
	if err := fs.Parse(args); err != nil {
		if err == flag.ErrHelp {
			return 0
		}
		return 2
	}
	if *showVersion {
		fmt.Printf("dockerdroid-engine %s\n", version)
		return 0
	}
	if *dataDir == "" {
		fmt.Fprintln(os.Stderr, "error: --data-dir (or DOCKERDROID_DATA) is required")
		return 2
	}
	absData, err := filepath.Abs(*dataDir)
	if err != nil {
		fmt.Fprintln(os.Stderr, "error:", err)
		return 1
	}
	if *runtimeDir == "" {
		*runtimeDir = filepath.Join(absData, "runtime")
	}
	if *tmpDir == "" {
		*tmpDir = filepath.Join(absData, "tmp")
	}
	if *socket == "" {
		*socket = filepath.Join(absData, "docker.sock")
	}
	if err := os.MkdirAll(absData, 0700); err != nil {
		fmt.Fprintln(os.Stderr, "error: create data dir:", err)
		return 1
	}
	var dnsList []string
	if strings.TrimSpace(*dns) != "" {
		dnsList = strings.FieldsFunc(*dns, func(r rune) bool { return r == ',' || r == ' ' || r == ';' })
	}
	cfg := engine.Config{
		DataDir:      absData,
		RuntimeDir:   *runtimeDir,
		TmpDir:       *tmpDir,
		DockerSocket: *socket,
		EngineBinary: *engineBinary,
		DNS:          dnsList,
		Version:      version,
	}
	eng, err := engine.Open(cfg)
	if err != nil {
		fmt.Fprintln(os.Stderr, "error: open engine:", err)
		return 1
	}
	defer eng.Close()

	srv, err := api.Start(eng, api.Options{
		TCPAddr:    *listen,
		UnixSocket: *socket,
		Token:      *token,
		DataDir:    absData,
		Version:    version,
	})
	if err != nil {
		fmt.Fprintln(os.Stderr, "error: start API server:", err)
		return 1
	}
	h := srv.Handshake()
	fmt.Printf("dockerdroid-engine %s ready: listen=%s socket=%s data=%s pid=%d\n", version, h.ListenAddr, h.UnixSocket, absData, os.Getpid())
	os.Stdout.Sync()

	sigCh := make(chan os.Signal, 2)
	signal.Notify(sigCh, syscall.SIGINT, syscall.SIGTERM)
	sig := <-sigCh
	fmt.Fprintf(os.Stderr, "dockerdroid-engine: received %s, shutting down\n", sig)
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	_ = srv.Close(ctx)
	_ = eng.Close()
	return 0
}
