// Command emufixture is a test-only DockerDroid loopback API fixture used by
// the hosted emulator UI smoke workflow. It serves deterministic, generic
// container/image/compose/volume/network data and a simple interactive shell
// WebSocket so the Android UI can be exercised and screenshotted without a
// real rooted ARM64 Docker daemon. It is never bundled into the app.
package main

import (
	"archive/tar"
	"bytes"
	"crypto/rand"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"flag"
	"fmt"
	"io"
	"log"
	"math"
	"net"
	"net/http"
	"os"
	"os/signal"
	"path"
	"path/filepath"
	"sort"
	"strconv"
	"strings"
	"sync"
	"syscall"
	"time"

	"dockerdroid/rootd/internal/containerpaths"
	"dockerdroid/rootd/internal/enginebackup"

	"github.com/gorilla/websocket"
)

type fixture struct {
	token      string
	listenAddr string
	runtimeDir string
	dataDir    string
	handshake  string
	pidFile    string
	uid        int
	mu         sync.Mutex
	sessions   map[string]*session
	files      map[string]*fixtureFile
	authCreds  map[string]string
	seq        int
	ws         websocket.Upgrader
	shutdown   chan struct{}
	started    time.Time
}

type session struct {
	id        string
	container string
	title     string
	command   string
	running   bool
}

func (s *session) view() map[string]any {
	return map[string]any{
		"id":          s.id,
		"containerId": s.container,
		"title":       s.title,
		"command":     s.command,
		"running":     s.running,
		"exitCode":    0,
	}
}

func main() {
	var cfg struct {
		appDir               string
		handshake            string
		pidFile              string
		uid                  int
		dns                  string
		runtimePath          string
		workspace            string
		packageName          string
		backupEngine         bool
		restoreEngine        bool
		rewriteWorkspaceFrom string
		rewriteRuntimeFrom   string
	}
	flag.StringVar(&cfg.appDir, "app-dir", "", "app private files directory")
	flag.StringVar(&cfg.handshake, "handshake", "", "path to write the API handshake JSON")
	flag.StringVar(&cfg.pidFile, "pid-file", "", "optional path to write the fixture PID")
	flag.IntVar(&cfg.uid, "uid", -1, "Android app uid to own generated files")
	flag.StringVar(&cfg.dns, "dns", "", "ignored")
	flag.StringVar(&cfg.runtimePath, "runtime-dir", "", "runtime/data directory")
	flag.StringVar(&cfg.workspace, "workspace", "", "workspace root")
	flag.StringVar(&cfg.packageName, "package", "", "Android package name")
	flag.BoolVar(&cfg.backupEngine, "backup-engine", false, "stream a tar backup of the runtime directory to stdout and exit")
	flag.BoolVar(&cfg.restoreEngine, "restore-engine", false, "replace the runtime directory with a tar backup read from stdin and exit")
	flag.StringVar(&cfg.rewriteWorkspaceFrom, "rewrite-workspace-from", "", "previous workspace root stored in container metadata during --restore-engine")
	flag.StringVar(&cfg.rewriteRuntimeFrom, "rewrite-runtime-from", "", "previous runtime directory stored in container metadata during --restore-engine")
	flag.Parse()
	runtimeDir := cfg.runtimePath
	if runtimeDir == "" && cfg.appDir != "" {
		runtimeDir = filepath.Join(cfg.appDir, "docker-engine")
	}
	if cfg.backupEngine || cfg.restoreEngine {
		if runtimeDir == "" {
			fmt.Fprintln(os.Stderr, "emufixture: --backup-engine/--restore-engine require --runtime-dir or --app-dir")
			os.Exit(2)
		}
		var err error
		if cfg.backupEngine {
			err = enginebackup.Write(os.Stdout, runtimeDir)
		} else {
			err = enginebackup.Restore(os.Stdin, runtimeDir)
			if err == nil {
				containerpaths.Rewrite(filepath.Join(runtimeDir, "data"), []containerpaths.Remap{
					{From: cfg.rewriteRuntimeFrom, To: runtimeDir},
					{From: cfg.rewriteWorkspaceFrom, To: cfg.workspace},
				})
			}
		}
		if err != nil {
			fmt.Fprintf(os.Stderr, "emufixture: engine archive: %v\n", err)
			os.Exit(1)
		}
		os.Exit(0)
	}
	if cfg.handshake == "" {
		fmt.Fprintln(os.Stderr, "usage: emufixture --handshake <engine.json> [--pid-file <file>] [--uid <uid>] [--runtime-dir <dir>]")
		os.Exit(2)
	}
	log.SetPrefix("[rootd] ")
	log.SetFlags(log.LstdFlags | log.Lmicroseconds)
	log.Printf("UI smoke fixture starting")
	if runtimeDir == "" {
		runtimeDir = filepath.Dir(cfg.handshake)
	}
	dataDir := runtimeDir

	ln, err := net.Listen("tcp4", "127.0.0.1:0")
	if err != nil {
		log.Fatalf("listen: %v", err)
	}
	tokenBytes := make([]byte, 24)
	if _, err := rand.Read(tokenBytes); err != nil {
		log.Fatalf("token: %v", err)
	}
	f := &fixture{
		token:      hex.EncodeToString(tokenBytes),
		listenAddr: ln.Addr().String(),
		runtimeDir: runtimeDir,
		dataDir:    dataDir,
		handshake:  cfg.handshake,
		pidFile:    cfg.pidFile,
		uid:        cfg.uid,
		sessions:   map[string]*session{},
		files:      defaultFixtureFiles(),
		authCreds:  map[string]string{"ghcr.io": "demo-user"},
		ws: websocket.Upgrader{
			CheckOrigin: func(r *http.Request) bool { return true },
		},
		shutdown: make(chan struct{}),
		started:  time.Now(),
	}
	_ = os.MkdirAll(runtimeDir, 0o700)
	_ = os.MkdirAll(filepath.Dir(cfg.handshake), 0o700)
	f.loadState()

	if cfg.pidFile != "" {
		if err := f.writeOwned(cfg.pidFile, []byte(fmt.Sprintf("%d\n", os.Getpid()))); err != nil {
			log.Printf("warning: write pid file: %v", err)
		}
		defer os.Remove(cfg.pidFile)
	}
	hs := map[string]any{
		"version":    "Docker 29.10.2 · UI smoke fixture",
		"apiVersion": "1.58",
		"listenAddr": f.listenAddr,
		"token":      f.token,
		"unixSocket": filepath.Join(runtimeDir, "docker.sock"),
		"dataDir":    dataDir,
		"pid":        os.Getpid(),
		"startedAt":  time.Now().UTC().Format(time.RFC3339),
	}
	raw, _ := json.MarshalIndent(hs, "", "  ")
	_ = os.Remove(cfg.handshake)
	if err := f.writeOwned(cfg.handshake, raw); err != nil {
		log.Fatalf("write handshake: %v", err)
	}
	defer os.Remove(cfg.handshake)

	mux := http.NewServeMux()
	f.routes(mux)
	srv := &http.Server{
		Handler:           f.auth(mux),
		ReadHeaderTimeout: 10 * time.Second,
	}
	go func() {
		if err := srv.Serve(ln); err != nil && err != http.ErrServerClosed {
			log.Printf("serve: %v", err)
		}
	}()
	log.Printf("dockerd is ready on %s", filepath.Join(runtimeDir, "docker.sock"))
	log.Printf("API bridge listening on %s", f.listenAddr)

	sigCh := make(chan os.Signal, 1)
	signal.Notify(sigCh, syscall.SIGTERM, syscall.SIGINT, syscall.SIGHUP)
	select {
	case sig := <-sigCh:
		log.Printf("received %v, exiting", sig)
	case <-f.shutdown:
		log.Printf("shutdown requested, exiting")
	}
	_ = srv.Close()
	_ = os.Remove(cfg.handshake)
	_ = os.Remove(cfg.pidFile)
	_ = os.Remove(filepath.Join(runtimeDir, "docker.sock"))
}

func (f *fixture) writeOwned(path string, data []byte) error {
	if err := os.WriteFile(path, data, 0o600); err != nil {
		return err
	}
	if f.uid >= 0 {
		_ = os.Chown(path, f.uid, f.uid)
	}
	return nil
}

func (f *fixture) auth(next http.Handler) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		ok := r.Header.Get("Authorization") == "Bearer "+f.token
		if !ok && strings.HasSuffix(r.URL.Path, "/attach") && r.URL.Query().Get("token") == f.token {
			ok = true
		}
		if !ok {
			writeJSON(w, http.StatusUnauthorized, map[string]any{"error": "unauthorized"})
			return
		}
		next.ServeHTTP(w, r)
	})
}

func writeJSON(w http.ResponseWriter, status int, value any) {
	w.Header().Set("Content-Type", "application/json; charset=utf-8")
	w.WriteHeader(status)
	_ = json.NewEncoder(w).Encode(value)
}

func writeErr(w http.ResponseWriter, status int, message string) {
	writeJSON(w, status, map[string]any{"error": message})
}

func fakeID(prefix string) string {
	b := make([]byte, 32)
	_, _ = rand.Read(b)
	return prefix + hex.EncodeToString(b)
}

func (f *fixture) routes(mux *http.ServeMux) {
	mux.HandleFunc("GET /v1/info", f.handleInfo)
	mux.HandleFunc("GET /v1/system/df", f.handleSystemDf)
	mux.HandleFunc("GET /v1/events", f.handleEvents)
	mux.HandleFunc("GET /v1/images", f.handleImages)
	mux.HandleFunc("GET /v1/images/inspect", f.handleImageInspect)
	mux.HandleFunc("GET /v1/images/history", f.handleImageHistory)
	mux.HandleFunc("POST /v1/images/pull", f.handleImagesPull)
	mux.HandleFunc("GET /v1/containers", f.handleContainers)
	mux.HandleFunc("GET /v1/containers/{ref}", f.handleContainer)
	mux.HandleFunc("GET /v1/containers/{ref}/logs", f.handleContainerLogs)
	mux.HandleFunc("GET /v1/containers/{ref}/stats", f.handleContainerStats)
	mux.HandleFunc("GET /v1/containers/{ref}/top", f.handleContainerTop)
	mux.HandleFunc("GET /v1/containers/{ref}/archive", f.handleContainerArchiveGet)
	mux.HandleFunc("PUT /v1/containers/{ref}/archive", f.handleContainerArchivePut)
	mux.HandleFunc("POST /v1/containers/{ref}/exec", f.handleExec)
	mux.HandleFunc("GET /v1/compose/projects", f.handleCompose)
	mux.HandleFunc("GET /v1/compose/projects/{name}", f.handleComposeGet)
	mux.HandleFunc("GET /v1/compose/projects/{name}/logs", f.handleComposeLogs)
	mux.HandleFunc("POST /v1/compose/projects/{name}/start", func(w http.ResponseWriter, r *http.Request) {
		writeJSON(w, http.StatusOK, map[string]any{"output": "Started compose project " + r.PathValue("name") + "."})
	})
	mux.HandleFunc("POST /v1/compose/projects/{name}/kill", func(w http.ResponseWriter, r *http.Request) {
		writeJSON(w, http.StatusOK, map[string]any{"output": "Signaled compose project " + r.PathValue("name") + "."})
	})
	mux.HandleFunc("GET /v1/volumes", f.handleVolumes)
	mux.HandleFunc("GET /v1/volumes/{name}/archive", f.handleVolumeArchiveGet)
	mux.HandleFunc("PUT /v1/volumes/{name}/archive", f.handleVolumeArchivePut)
	mux.HandleFunc("GET /v1/networks", f.handleNetworks)
	f.registerFileRoutes(mux)
	mux.HandleFunc("GET /v1/auth", f.handleAuthList)
	mux.HandleFunc("POST /v1/auth", f.handleAuthSet)
	mux.HandleFunc("GET /v1/sessions", f.handleSessions)
	mux.HandleFunc("DELETE /v1/sessions/{id}", f.handleSessionKill)
	mux.HandleFunc("GET /v1/sessions/{id}/attach", f.handleAttach)
	mux.HandleFunc("GET /v1/secure-session/status", func(w http.ResponseWriter, r *http.Request) {
		writeJSON(w, http.StatusOK, map[string]any{
			"configured":       true,
			"enabled":          false,
			"repository":       "example/demo",
			"workflow":         "session.yml",
			"ref":              "main",
			"container":        "opencode",
			"proxyPort":        18080,
			"hasGithubToken":   true,
			"hasVaultKey":      true,
			"state":            "disabled",
			"detail":           "Disabled.",
			"containerRunning": false,
			"updatedAt":        time.Now().UTC().Format(time.RFC3339),
		})
	})
	mux.HandleFunc("GET /v1/secure-session/logs", func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "text/plain; charset=utf-8")
		_, _ = io.WriteString(w, strings.Join([]string{
			"[watch 2026-12-30 12:00:00] secure-session demo starting",
			"[watch 2026-12-30 12:00:01] secure-session relay connected",
			"[watch 2026-12-30 12:00:02] opencode service ready",
		}, "\n"))
	})
	mux.HandleFunc("POST /v1/dns", func(w http.ResponseWriter, r *http.Request) {
		writeJSON(w, http.StatusOK, map[string]any{"status": "ok"})
	})
	mux.HandleFunc("POST /v1/shutdown", func(w http.ResponseWriter, r *http.Request) {
		writeJSON(w, http.StatusOK, map[string]any{"status": "stopping"})
		go func() {
			time.Sleep(100 * time.Millisecond)
			close(f.shutdown)
		}()
	})
}

func (f *fixture) shutdownChan() <-chan struct{} { return f.shutdown }

func fixtureRegistryKey(raw string) string {
	h := strings.ToLower(strings.TrimSpace(raw))
	h = strings.TrimPrefix(h, "https://")
	h = strings.TrimPrefix(h, "http://")
	h = strings.TrimSuffix(h, "/")
	switch h {
	case "registry-1.docker.io", "index.docker.io", "docker.io":
		return "docker.io"
	}
	if i := strings.IndexByte(h, '/'); i > 0 {
		h = h[:i]
	}
	return h
}

func (f *fixture) handleAuthList(w http.ResponseWriter, r *http.Request) {
	f.mu.Lock()
	registries := make([]string, 0, len(f.authCreds))
	for registry := range f.authCreds {
		registries = append(registries, registry)
	}
	sort.Strings(registries)
	creds := make([]map[string]any, 0, len(registries))
	for _, registry := range registries {
		creds = append(creds, map[string]any{
			"registry": registry,
			"username": f.authCreds[registry],
		})
	}
	f.mu.Unlock()
	writeJSON(w, http.StatusOK, map[string]any{"credentials": creds})
}

func (f *fixture) handleAuthSet(w http.ResponseWriter, r *http.Request) {
	var req struct {
		Registry string `json:"registry"`
		Username string `json:"username"`
		Password string `json:"password"`
	}
	if err := json.NewDecoder(r.Body).Decode(&req); err != nil {
		writeErr(w, http.StatusBadRequest, "invalid JSON body: "+err.Error())
		return
	}
	if strings.TrimSpace(req.Registry) == "" {
		writeErr(w, http.StatusBadRequest, "registry is required")
		return
	}
	key := fixtureRegistryKey(req.Registry)
	f.mu.Lock()
	if req.Username == "" && req.Password == "" {
		delete(f.authCreds, key)
	} else {
		f.authCreds[key] = req.Username
	}
	if err := f.saveStateLocked(); err != nil {
		log.Printf("warning: write fixture state: %v", err)
	}
	f.mu.Unlock()
	writeJSON(w, http.StatusOK, map[string]any{"ok": true})
}

func (f *fixture) handleInfo(w http.ResponseWriter, r *http.Request) {
	writeJSON(w, http.StatusOK, map[string]any{
		"version":               "29.10.2 (UI fixture)",
		"dataDir":               f.dataDir,
		"runtimeDir":            f.runtimeDir,
		"operatingSystem":       "Linux (Android emulator UI fixture)",
		"architecture":          "arm64 (fixture)",
		"nativeDockerSupported": true,
		"nativeDockerReason":    "UI smoke fixture only: deterministic API responses for the hosted emulator screenshot workflow. No Docker Engine or ARM64 binaries run in this emulated environment.",
		"hostNetworking":        false,
		"emulation":             false,
		"pidNamespace":          "fixture (no daemon running)",
		"runningContainers":     3,
		"stoppedContainers":     2,
		"images":                5,
		"volumes":               4,
		"storageFreeBytes":      int64(24) * 1024 * 1024 * 1024,
		"storageTotalBytes":     int64(128) * 1024 * 1024 * 1024,
		"checks": []map[string]any{
			{
				"name":     "UI smoke fixture",
				"ok":       true,
				"severity": "ok",
				"detail":   "Emulator-only fixture serving generic demo data; no Docker daemon runs here.",
				"fix":      "",
			},
			{
				"name":     "Fixture API",
				"ok":       true,
				"severity": "ok",
				"detail":   "Deterministic authenticated loopback responses for UI tests and screenshots.",
				"fix":      "",
			},
			{
				"name":     "Fixture storage",
				"ok":       true,
				"severity": "ok",
				"detail":   "Static usage values; no images or containers are stored.",
				"fix":      "",
			},
			{
				"name":     "Fixture terminal",
				"ok":       true,
				"severity": "ok",
				"detail":   "WebSocket shell echoes a few demo commands; logs come from examples.",
				"fix":      "",
			},
		},
		"features": []string{
			"generic demo data for UI smoke tests",
			"no real Docker daemon in CI",
			"shell/log WebSocket examples",
		},
	})
}

func (f *fixture) handleSystemDf(w http.ResponseWriter, r *http.Request) {
	writeJSON(w, http.StatusOK, map[string]any{
		"usage": map[string]any{
			"layersSize":      int64(1100) * 1024 * 1024,
			"images":          5,
			"imageBytes":      int64(1400) * 1024 * 1024,
			"containers":      5,
			"containerBytes":  int64(180) * 1024 * 1024,
			"volumes":         4,
			"volumeBytes":     int64(620) * 1024 * 1024,
			"buildCache":      12,
			"buildCacheBytes": int64(430) * 1024 * 1024,
		},
	})
}

func fixtureEvent(
	now time.Time,
	ago time.Duration,
	eventType, action, actorID, actorName, image string,
	extra map[string]string,
) map[string]any {
	when := now.Add(-ago)
	attrs := map[string]string{}
	for key, value := range extra {
		attrs[key] = value
	}
	if actorName != "" {
		attrs["name"] = actorName
	}
	if image != "" {
		attrs["image"] = image
	}
	return map[string]any{
		"type":       eventType,
		"action":     action,
		"actorId":    actorID,
		"actorName":  actorName,
		"image":      image,
		"scope":      "local",
		"time":       when.Unix(),
		"timeNano":   when.UnixNano(),
		"attributes": attrs,
	}
}

func fixtureDockerEvents(now time.Time) []map[string]any {
	return []map[string]any{
		fixtureEvent(now, 25*time.Second, "container", "start", webID, "web", "ghcr.io/example/web:2.4", map[string]string{
			"com.docker.compose.project": "demo-app",
			"com.docker.compose.service": "web",
		}),
		fixtureEvent(now, 28*time.Second, "container", "start", apiID, "api", "ghcr.io/example/api:2.4", map[string]string{
			"com.docker.compose.project": "demo-app",
			"com.docker.compose.service": "api",
		}),
		fixtureEvent(now, 31*time.Second, "container", "start", dbID, "db", "postgres:17-alpine", map[string]string{
			"com.docker.compose.project": "demo-app",
			"com.docker.compose.service": "db",
		}),
		fixtureEvent(now, 6*time.Minute, "network", "connect", "net-demo-default", "demo_default", "", map[string]string{
			"container":                  "api",
			"com.docker.compose.project": "demo-app",
		}),
		fixtureEvent(now, 14*time.Minute, "image", "pull", "sha256:333333333333", "postgres:17-alpine", "postgres:17-alpine", nil),
		fixtureEvent(now, 21*time.Minute, "volume", "create", "vol-demo-pgdata", "demo-app_pgdata", "", map[string]string{
			"com.docker.compose.project": "demo-app",
		}),
		fixtureEvent(now, 38*time.Minute, "container", "die", backupID, "backup", "alpine:3.20", map[string]string{
			"exitCode": "0",
		}),
		fixtureEvent(now, 42*time.Minute, "container", "stop", backupID, "backup", "alpine:3.20", nil),
		fixtureEvent(now, 47*time.Minute, "image", "tag", "sha256:111111111111", "ghcr.io/example/web:2.4", "ghcr.io/example/web:2.4", nil),
		fixtureEvent(now, 3*time.Hour, "container", "create", toolsID, "tools-runner", "alpine:3.20", map[string]string{
			"com.docker.compose.project": "scratch",
			"com.docker.compose.service": "runner",
		}),
		fixtureEvent(now, 7*time.Hour, "image", "pull", "sha256:555555555555", "alpine:3.20", "alpine:3.20", nil),
	}
}

func (f *fixture) handleEvents(w http.ResponseWriter, r *http.Request) {
	const (
		fixtureDefaultWindowSeconds = 2 * 60 * 60
		fixtureDefaultLimit         = 150
		fixtureMaxLimit             = 500
	)
	now := time.Now()
	until := now.Unix()
	since := until - fixtureDefaultWindowSeconds
	q := r.URL.Query()
	if raw := strings.TrimSpace(q.Get("since")); raw != "" {
		if n, err := strconv.ParseInt(raw, 10, 64); err == nil && n >= 0 {
			since = n
		}
	}
	limit := fixtureDefaultLimit
	if raw := strings.TrimSpace(q.Get("limit")); raw != "" {
		if n, err := strconv.Atoi(raw); err == nil && n > 0 && n <= fixtureMaxLimit {
			limit = n
		}
	}
	all := fixtureDockerEvents(now)
	out := make([]map[string]any, 0, len(all))
	for _, event := range all {
		ts, _ := event["time"].(int64)
		if ts >= since && ts <= until {
			out = append(out, event)
		}
	}
	if len(out) > limit {
		out = out[:limit]
	}
	writeJSON(w, http.StatusOK, map[string]any{
		"events": out,
		"since":  since,
		"until":  until,
	})
}

func image(id, tag string, size int64, created string) map[string]any {
	return map[string]any{
		"id":       id,
		"repoTags": []string{tag},
		"platform": map[string]any{"os": "linux", "architecture": "arm64"},
		"size":     size,
		"created":  created,
		"source":   "registry",
	}
}

func fixtureImages() []map[string]any {
	return []map[string]any{
		image("sha256:1111111111111111111111111111111111111111111111111111111111111111", "ghcr.io/example/web:2.4", 68*1024*1024, "2026-12-20T10:15:00Z"),
		image("sha256:2222222222222222222222222222222222222222222222222222222222222222", "ghcr.io/example/api:2.4", 112*1024*1024, "2026-12-20T10:12:00Z"),
		image("sha256:3333333333333333333333333333333333333333333333333333333333333333", "postgres:17-alpine", 276*1024*1024, "2026-12-18T08:40:00Z"),
		image("sha256:4444444444444444444444444444444444444444444444444444444444444444", "redis:7-alpine", 42*1024*1024, "2026-12-18T08:38:00Z"),
		image("sha256:5555555555555555555555555555555555555555555555555555555555555555", "alpine:3.20", 8*1024*1024, "2026-12-15T12:05:00Z"),
	}
}

func (f *fixture) handleImages(w http.ResponseWriter, r *http.Request) {
	writeJSON(w, http.StatusOK, map[string]any{"images": fixtureImages()})
}

func fixtureImage(ref string) map[string]any {
	images := fixtureImages()
	for _, img := range images {
		id := fmt.Sprint(img["id"])
		if ref == id || strings.TrimPrefix(id, "sha256:") == strings.TrimPrefix(ref, "sha256:") {
			return img
		}
		for _, tag := range img["repoTags"].([]string) {
			if tag == ref {
				return img
			}
		}
	}
	return images[0]
}

func fixtureImageDetail(img map[string]any) map[string]any {
	id := fmt.Sprint(img["id"])
	tags := img["repoTags"].([]string)
	return map[string]any{
		"id":           id,
		"repoTags":     tags,
		"repoDigests":  []string{strings.SplitN(tags[0], ":", 2)[0] + "@sha256:" + strings.TrimPrefix(id, "sha256:")},
		"created":      img["created"],
		"size":         img["size"],
		"architecture": "arm64",
		"os":           "linux",
		"variant":      "",
		"author":       "DockerDroid fixture",
		"comment":      "",
		"config": map[string]any{
			"entrypoint":   []string{"/usr/local/bin/demo"},
			"cmd":          []string{"--serve"},
			"workingDir":   "/app",
			"user":         "1000:1000",
			"exposedPorts": []string{"8080/tcp"},
			"labels":       map[string]string{"org.opencontainers.image.title": "Demo web"},
		},
	}
}

func (f *fixture) handleImageInspect(w http.ResponseWriter, r *http.Request) {
	ref := strings.TrimSpace(r.URL.Query().Get("ref"))
	if ref == "" {
		writeErr(w, http.StatusBadRequest, "image reference is required")
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{"image": fixtureImageDetail(fixtureImage(ref))})
}

func (f *fixture) handleImageHistory(w http.ResponseWriter, r *http.Request) {
	ref := strings.TrimSpace(r.URL.Query().Get("ref"))
	if ref == "" {
		writeErr(w, http.StatusBadRequest, "image reference is required")
		return
	}
	img := fixtureImage(ref)
	id := fmt.Sprint(img["id"])
	tags := img["repoTags"].([]string)
	writeJSON(w, http.StatusOK, map[string]any{"history": []map[string]any{
		{
			"id":        id,
			"createdAt": "2026-12-20T10:15:00Z",
			"createdBy": "CMD [\"/usr/local/bin/demo\", \"--serve\"]",
			"tags":      tags,
			"size":      int64(4 * 1024 * 1024),
			"comment":   "",
		},
		{
			"id":        "sha256:abababababababababababababababababababababababababababababababab",
			"createdAt": "2026-12-20T10:14:00Z",
			"createdBy": "RUN /bin/sh -c apk add --no-cache ca-certificates",
			"tags":      []string{},
			"size":      int64(64 * 1024 * 1024),
			"comment":   "",
		},
	}})
}

func (f *fixture) handleImagesPull(w http.ResponseWriter, r *http.Request) {
	var req struct {
		Ref      string `json:"ref"`
		Platform string `json:"platform"`
	}
	if err := json.NewDecoder(r.Body).Decode(&req); err != nil {
		writeErr(w, http.StatusBadRequest, "invalid JSON body: "+err.Error())
		return
	}
	if strings.TrimSpace(req.Ref) == "" {
		writeErr(w, http.StatusBadRequest, "image reference is required")
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{
		"image":  fixtureImage(req.Ref),
		"status": "pulled",
	})
}

func mount(kind, name, source, dest, mode string, rw bool) map[string]any {
	return map[string]any{
		"type":        kind,
		"name":        name,
		"source":      source,
		"destination": dest,
		"mode":        mode,
		"rw":          rw,
	}
}

func container(id, name, image, state, status string, exitCode int, created string, composeProject, composeService string, ports []string, mounts []map[string]any, networks map[string]string, entrypoint, cmd []string) map[string]any {
	labels := map[string]string{}
	if composeProject != "" {
		labels["com.docker.compose.project"] = composeProject
		labels["com.docker.compose.service"] = composeService
	}
	return map[string]any{
		"id":             id,
		"name":           name,
		"image":          image,
		"imageRef":       image,
		"command":        strings.Join(append(append([]string{}, entrypoint...), cmd...), " "),
		"cmd":            cmd,
		"entrypoint":     entrypoint,
		"state":          state,
		"status":         status,
		"exitCode":       exitCode,
		"createdAt":      created,
		"agent":          "",
		"composeProject": composeProject,
		"composeService": composeService,
		"ports":          ports,
		"mounts":         mounts,
		"networks":       networks,
		"labels":         labels,
		"health":         "",
		"restartCount":   0,
		"restartPolicy":  "unless-stopped",
		"createdBy":      "DockerDroid",
		"startedAt":      "",
		"finishedAt":     "",
	}
}

const (
	webID    = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
	apiID    = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"
	dbID     = "cccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccc"
	backupID = "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd"
	toolsID  = "eeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeee"
)

func (f *fixture) containers() []map[string]any {
	return []map[string]any{
		container(
			webID, "web", "ghcr.io/example/web:2.4", "running", "Up 18 minutes", 0,
			"2026-12-30T09:10:00Z", "demo-app", "web",
			[]string{"8080->80/tcp"},
			[]map[string]any{
				mount("volume", "demo-app_uploads", "/var/lib/docker/volumes/demo-app_uploads/_data", "/var/www/uploads", "z", true),
			},
			map[string]string{"demo_default": "172.20.0.3"},
			[]string{"/docker-entrypoint.sh"}, []string{"nginx", "-g", "daemon off;"},
		),
		container(
			apiID, "api", "ghcr.io/example/api:2.4", "running", "Up 18 minutes", 0,
			"2026-12-30T09:10:00Z", "demo-app", "api",
			[]string{"3000->3000/tcp"},
			nil,
			map[string]string{"demo_default": "172.20.0.2"},
			nil, []string{"node", "server.js"},
		),
		container(
			dbID, "db", "postgres:17-alpine", "running", "Up 18 minutes", 0,
			"2026-12-30T09:10:00Z", "demo-app", "db",
			[]string{"5432/tcp"},
			[]map[string]any{
				mount("volume", "demo-app_pgdata", "/var/lib/docker/volumes/demo-app_pgdata/_data", "/var/lib/postgresql/data", "z", true),
			},
			map[string]string{"demo_default": "172.20.0.4"},
			nil, []string{"postgres"},
		),
		container(
			backupID, "backup", "alpine:3.20", "exited", "Exited (0) 2 hours ago", 0,
			"2026-12-29T22:15:00Z", "", "",
			nil,
			[]map[string]any{
				mount("volume", "backup-archive", "/var/lib/docker/volumes/backup-archive/_data", "/archive", "z", true),
			},
			map[string]string{"bridge": "172.17.0.2"},
			nil, []string{"sh", "-c", "tar czf /archive/snapshot.tgz /data"},
		),
		container(
			toolsID, "tools-runner", "alpine:3.20", "exited", "Exited (0) yesterday", 0,
			"2026-12-29T18:00:00Z", "scratch", "runner",
			nil,
			[]map[string]any{
				mount("volume", "scratch_work", "/var/lib/docker/volumes/scratch_work/_data", "/work", "z", true),
			},
			map[string]string{"scratch_default": "172.21.0.2"},
			nil, []string{"sh", "-c", "echo hello"},
		),
	}
}

func (f *fixture) handleContainers(w http.ResponseWriter, r *http.Request) {
	writeJSON(w, http.StatusOK, map[string]any{"containers": f.containers()})
}

func (f *fixture) handleContainer(w http.ResponseWriter, r *http.Request) {
	ref := r.PathValue("ref")
	for _, c := range f.containers() {
		if c["id"] == ref || c["name"] == ref {
			writeJSON(w, http.StatusOK, map[string]any{"container": c})
			return
		}
	}
	writeErr(w, http.StatusNotFound, "container not found")
}

func (f *fixture) fixtureContainer(ref string) (map[string]any, bool) {
	for _, c := range f.containers() {
		if c["id"] == ref || c["name"] == ref {
			return c, true
		}
	}
	return nil, false
}

func (f *fixture) handleContainerStats(w http.ResponseWriter, r *http.Request) {
	c, ok := f.fixtureContainer(r.PathValue("ref"))
	if !ok {
		writeErr(w, http.StatusNotFound, "container not found")
		return
	}
	name, _ := c["name"].(string)
	weight := 1.0
	switch name {
	case "api":
		weight = 1.8
	case "db":
		weight = 1.3
	case "web":
		weight = 1.0
	default:
		weight = 0.5
	}
	seconds := time.Since(f.started).Seconds()
	cpu := 4.0*weight + 2.5*weight*math.Sin(seconds/3.0)
	memLimit := int64(512) * 1024 * 1024
	memUsage := int64((72.0+18.0*math.Sin(seconds/5.0))*weight) * 1024 * 1024
	if memUsage < 0 {
		memUsage = 0
	}
	writeJSON(w, http.StatusOK, map[string]any{
		"stats": map[string]any{
			"cpuPercent":    math.Round(cpu*100) / 100,
			"memoryUsage":   memUsage,
			"memoryLimit":   memLimit,
			"memoryPercent": math.Round(float64(memUsage)/float64(memLimit)*10000) / 100,
			"networkRx":     int64(seconds*48*1024) + 16*1024,
			"networkTx":     int64(seconds*24*1024) + 8*1024,
			"blockRead":     int64(seconds*12*1024) + 4*1024,
			"blockWrite":    int64(seconds*18*1024) + 8*1024,
			"pids":          3,
		},
	})
}

func (f *fixture) handleContainerTop(w http.ResponseWriter, r *http.Request) {
	c, ok := f.fixtureContainer(r.PathValue("ref"))
	if !ok {
		writeErr(w, http.StatusNotFound, "container not found")
		return
	}
	name, _ := c["name"].(string)
	cmd := "nginx -g daemon off;"
	worker := "nginx: worker process"
	switch name {
	case "api":
		cmd, worker = "node server.js", "node server.js"
	case "db":
		cmd, worker = "postgres", "postgres: checkpointer"
	default:
		if name != "web" {
			cmd, worker = "sh", "sleep 3600"
		}
	}
	writeJSON(w, http.StatusOK, map[string]any{
		"processes": map[string]any{
			"titles": []string{"UID", "PID", "PPID", "C", "STIME", "TTY", "TIME", "CMD"},
			"processes": [][]string{
				{"root", "1", "0", "0", "09:10", "?", "00:00:01", cmd},
				{"root", "18", "1", "0", "09:10", "?", "00:00:00", worker},
				{"root", "42", "1", "0", "09:10", "?", "00:00:00", "/bin/sh"},
			},
		},
	})
}

func writeFixtureLogStream(w http.ResponseWriter, r *http.Request, text string) {
	follow := r.URL.Query().Get("follow") == "1" || r.URL.Query().Get("follow") == "true"
	w.Header().Set("Content-Type", "text/plain; charset=utf-8")
	if !follow {
		_, _ = w.Write([]byte(text))
		return
	}
	// Follow connections send the requested initial tail (unless tail=0) and
	// then stay open until the client disconnects, matching rootd's stream API.
	if r.URL.Query().Get("tail") == "0" {
		text = ""
	}
	flusher, _ := w.(http.Flusher)
	w.Header().Set("Cache-Control", "no-cache")
	w.WriteHeader(http.StatusOK)
	if flusher != nil {
		flusher.Flush()
	}
	if text != "" {
		_, _ = w.Write([]byte(text))
		if flusher != nil {
			flusher.Flush()
		}
	}
	<-r.Context().Done()
}

func (f *fixture) handleContainerLogs(w http.ResponseWriter, r *http.Request) {
	ref := r.PathValue("ref")
	name := ref
	for _, c := range f.containers() {
		if c["id"] == ref || c["name"] == ref {
			name = c["name"].(string)
			break
		}
	}
	var text string
	switch name {
	case "web":
		text = "2026-12-30T09:10:01Z [web] starting nginx 1.27\n" +
			"2026-12-30T09:10:01Z [web] listening on 0.0.0.0:80\n" +
			"2026-12-30T09:11:12Z [web] GET /health 200 2ms\n" +
			"2026-12-30T09:12:04Z [web] GET /api/status 200 8ms\n" +
			"2026-12-30T09:13:40Z [web] GET /assets/app.css 200 1ms\n"
	default:
		text = fmt.Sprintf("2026-12-30T09:10:01Z [%s] container started\n2026-12-30T09:10:02Z [%s] ready\n", name, name)
	}
	writeFixtureLogStream(w, r, text)
}

func (f *fixture) hasContainer(ref string) bool {
	for _, c := range f.containers() {
		if c["id"] == ref || c["name"] == ref {
			return true
		}
	}
	return false
}

func fixtureArchivePath(raw string) (string, error) {
	raw = strings.TrimSpace(raw)
	if raw == "" || !strings.HasPrefix(raw, "/") || strings.ContainsRune(raw, 0) {
		return "", fmt.Errorf("container path must be absolute (start with /)")
	}
	return path.Clean(raw), nil
}

func fixtureArchiveName(ref, archivePath string) string {
	base := path.Base(archivePath)
	if base == "/" || base == "." || base == "" {
		base = "root"
	}
	sanitize := func(value string) string {
		var b strings.Builder
		for _, ch := range value {
			switch {
			case ch >= 'a' && ch <= 'z', ch >= 'A' && ch <= 'Z', ch >= '0' && ch <= '9', ch == '.', ch == '-', ch == '_':
				b.WriteRune(ch)
			default:
				b.WriteByte('_')
			}
		}
		return strings.Trim(b.String(), "_.-")
	}
	return fmt.Sprintf("container-%s-%s.tar", sanitize(ref), sanitize(base))
}

func (f *fixture) handleContainerArchiveGet(w http.ResponseWriter, r *http.Request) {
	ref := r.PathValue("ref")
	if !f.hasContainer(ref) {
		writeErr(w, http.StatusNotFound, "container not found")
		return
	}
	archivePath, err := fixtureArchivePath(r.URL.Query().Get("path"))
	if err != nil {
		writeErr(w, http.StatusBadRequest, err.Error())
		return
	}
	base := path.Base(archivePath)
	if base == "/" || base == "." {
		base = "root"
	}
	var buf bytes.Buffer
	tw := tar.NewWriter(&buf)
	content := []byte("DockerDroid UI fixture archive for " + archivePath + "\n")
	if err := tw.WriteHeader(&tar.Header{
		Name:    base,
		Mode:    0o644,
		Size:    int64(len(content)),
		ModTime: time.Unix(1767085800, 0),
	}); err != nil {
		writeErr(w, http.StatusInternalServerError, err.Error())
		return
	}
	if _, err := tw.Write(content); err != nil {
		writeErr(w, http.StatusInternalServerError, err.Error())
		return
	}
	if err := tw.Close(); err != nil {
		writeErr(w, http.StatusInternalServerError, err.Error())
		return
	}
	w.Header().Set("Content-Type", "application/x-tar")
	w.Header().Set("Content-Disposition", fmt.Sprintf(`attachment; filename="%s"`, fixtureArchiveName(ref, archivePath)))
	w.WriteHeader(http.StatusOK)
	_, _ = w.Write(buf.Bytes())
}

func (f *fixture) handleContainerArchivePut(w http.ResponseWriter, r *http.Request) {
	ref := r.PathValue("ref")
	if !f.hasContainer(ref) {
		writeErr(w, http.StatusNotFound, "container not found")
		return
	}
	archivePath, err := fixtureArchivePath(r.URL.Query().Get("path"))
	if err != nil {
		writeErr(w, http.StatusBadRequest, err.Error())
		return
	}
	if _, err := io.Copy(io.Discard, r.Body); err != nil {
		writeErr(w, http.StatusBadRequest, err.Error())
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{"ok": true, "path": archivePath})
}

func (f *fixture) handleCompose(w http.ResponseWriter, r *http.Request) {
	writeJSON(w, http.StatusOK, map[string]any{"projects": []map[string]any{
		{
			"name":       "demo-app",
			"status":     "running",
			"managed":    true,
			"configFile": filepath.Join(f.runtimeDir, "compose", "demo-app.yaml"),
			"running":    3,
			"paused":     0,
			"total":      3,
			"services":   []string{"api", "db", "web"},
			"updatedAt":  1767085800000,
		},
		{
			"name":       "scratch",
			"status":     "stopped",
			"managed":    true,
			"configFile": filepath.Join(f.runtimeDir, "compose", "scratch.yaml"),
			"running":    0,
			"paused":     0,
			"total":      1,
			"services":   []string{"runner"},
			"updatedAt":  1767031200000,
		},
	}})
}

const demoCompose = `services:
  web:
    image: ghcr.io/example/web:2.4
    ports:
      - "8080:80"
    volumes:
      - uploads:/var/www/uploads
    depends_on:
      - api
  api:
    image: ghcr.io/example/api:2.4
    ports:
      - "3000:3000"
    environment:
      DATABASE_URL: postgres://app:app@db:5432/app
    depends_on:
      - db
  db:
    image: postgres:17-alpine
    environment:
      POSTGRES_USER: app
      POSTGRES_PASSWORD: app
      POSTGRES_DB: app
    volumes:
      - pgdata:/var/lib/postgresql/data

volumes:
  pgdata:
  uploads:
`

func (f *fixture) handleComposeGet(w http.ResponseWriter, r *http.Request) {
	name := r.PathValue("name")
	projects := []map[string]any{
		{
			"name": "demo-app", "status": "running", "managed": true,
			"configFile": filepath.Join(f.runtimeDir, "compose", "demo-app.yaml"),
			"running":    3, "paused": 0, "total": 3,
			"services": []string{"api", "db", "web"}, "updatedAt": 1767085800000,
			"content": demoCompose,
		},
		{
			"name": "scratch", "status": "stopped", "managed": true,
			"configFile": filepath.Join(f.runtimeDir, "compose", "scratch.yaml"),
			"running":    0, "paused": 0, "total": 1,
			"services": []string{"runner"}, "updatedAt": 1767031200000,
			"content": "services:\n  runner:\n    image: alpine:3.20\n    command: echo hello\n",
		},
	}
	for _, p := range projects {
		if p["name"] == name {
			content := p["content"]
			delete(p, "content")
			writeJSON(w, http.StatusOK, map[string]any{"project": p, "content": content})
			return
		}
	}
	writeErr(w, http.StatusNotFound, "compose project not found")
}

func (f *fixture) handleComposeLogs(w http.ResponseWriter, r *http.Request) {
	name := r.PathValue("name")
	writeFixtureLogStream(w, r, fmt.Sprintf(
		"2026-12-30T09:10:01Z [%s] project started\n"+
			"2026-12-30T09:10:02Z [web] listening on 0.0.0.0:80\n"+
			"2026-12-30T09:10:02Z [api] connected to database\n"+
			"2026-12-30T09:10:03Z [db] database system is ready to accept connections\n",
		name,
	))
}

func (f *fixture) handleVolumes(w http.ResponseWriter, r *http.Request) {
	writeJSON(w, http.StatusOK, map[string]any{"volumes": []map[string]any{
		{
			"name": "backup-archive", "driver": "local",
			"mountpoint": "/var/lib/docker/volumes/backup-archive/_data",
			"createdAt":  "2026-12-29T22:00:00Z",
			"labels":     map[string]string{},
			"options":    map[string]string{},
			"scope":      "local", "project": "", "inUse": true,
			"usedBy": []string{"backup"},
		},
		{
			"name": "build-cache", "driver": "local",
			"mountpoint": "/var/lib/docker/volumes/build-cache/_data",
			"createdAt":  "2026-12-20T10:00:00Z",
			"labels":     map[string]string{},
			"options":    map[string]string{},
			"scope":      "local", "project": "", "inUse": false,
			"usedBy": []string{},
		},
		{
			"name": "demo-app_pgdata", "driver": "local",
			"mountpoint": "/var/lib/docker/volumes/demo-app_pgdata/_data",
			"createdAt":  "2026-12-30T09:10:00Z",
			"labels":     map[string]string{"com.docker.compose.project": "demo-app", "com.docker.compose.volume": "pgdata"},
			"options":    map[string]string{},
			"scope":      "local", "project": "demo-app", "inUse": true,
			"usedBy": []string{"db"},
		},
		{
			"name": "demo-app_uploads", "driver": "local",
			"mountpoint": "/var/lib/docker/volumes/demo-app_uploads/_data",
			"createdAt":  "2026-12-30T09:10:00Z",
			"labels":     map[string]string{"com.docker.compose.project": "demo-app", "com.docker.compose.volume": "uploads"},
			"options":    map[string]string{},
			"scope":      "local", "project": "demo-app", "inUse": true,
			"usedBy": []string{"web"},
		},
	}})
}

func fixtureVolumeExists(name string) bool {
	switch name {
	case "backup-archive", "build-cache", "demo-app_pgdata", "demo-app_uploads":
		return true
	default:
		return false
	}
}

func fixtureVolumeArchiveName(name string) string {
	var b strings.Builder
	for _, ch := range name {
		switch {
		case ch >= 'a' && ch <= 'z', ch >= 'A' && ch <= 'Z', ch >= '0' && ch <= '9', ch == '.', ch == '-', ch == '_':
			b.WriteRune(ch)
		default:
			b.WriteByte('_')
		}
	}
	base := strings.Trim(b.String(), "._-")
	if base == "" {
		base = "archive"
	}
	return "volume-" + base + ".tar"
}

func (f *fixture) handleVolumeArchiveGet(w http.ResponseWriter, r *http.Request) {
	name := r.PathValue("name")
	if !fixtureVolumeExists(name) {
		writeErr(w, http.StatusNotFound, "volume not found")
		return
	}
	prefix := "/volumes/" + name
	now := time.Unix(1767085800, 0)
	var buf bytes.Buffer
	tw := tar.NewWriter(&buf)
	f.mu.Lock()
	paths := make([]string, 0)
	for p := range f.files {
		if strings.HasPrefix(p, prefix+"/") {
			paths = append(paths, p)
		}
	}
	sort.Strings(paths)
	for _, p := range paths {
		item := f.files[p]
		rel := strings.TrimPrefix(p, prefix+"/")
		header := &tar.Header{
			Name:    rel,
			Mode:    0o644,
			ModTime: now,
		}
		if item.isDir {
			header.Name += "/"
			header.Mode = 0o755
			header.Typeflag = tar.TypeDir
		} else {
			header.Size = int64(len(item.data))
		}
		if err := tw.WriteHeader(header); err != nil {
			f.mu.Unlock()
			writeErr(w, http.StatusInternalServerError, err.Error())
			return
		}
		if !item.isDir {
			if _, err := tw.Write(item.data); err != nil {
				f.mu.Unlock()
				writeErr(w, http.StatusInternalServerError, err.Error())
				return
			}
		}
	}
	f.mu.Unlock()
	if err := tw.Close(); err != nil {
		writeErr(w, http.StatusInternalServerError, err.Error())
		return
	}
	w.Header().Set("Content-Type", "application/x-tar")
	w.Header().Set("Content-Disposition", fmt.Sprintf(`attachment; filename="%s"`, fixtureVolumeArchiveName(name)))
	w.WriteHeader(http.StatusOK)
	_, _ = w.Write(buf.Bytes())
}

func (f *fixture) handleVolumeArchivePut(w http.ResponseWriter, r *http.Request) {
	name := r.PathValue("name")
	if !fixtureVolumeExists(name) {
		writeErr(w, http.StatusNotFound, "volume not found")
		return
	}
	body := http.MaxBytesReader(w, r.Body, 4<<30)
	defer body.Close()
	tr := tar.NewReader(body)
	prefix := "/volumes/" + name
	count := 0
	f.mu.Lock()
	defer f.mu.Unlock()
	for {
		header, err := tr.Next()
		if err == io.EOF {
			break
		}
		if err != nil {
			writeErr(w, http.StatusBadRequest, "read archive: "+err.Error())
			return
		}
		rel := path.Clean("/" + header.Name)
		rel = strings.TrimPrefix(rel, "/")
		if rel == "" || rel == "." || strings.HasPrefix(rel, "../") || strings.Contains("/"+rel+"/", "/../") {
			writeErr(w, http.StatusBadRequest, "invalid archive entry")
			return
		}
		target := prefix + "/" + rel
		switch header.Typeflag {
		case tar.TypeDir:
			f.files[target] = &fixtureFile{isDir: true, mtime: time.Now().UnixMilli()}
		case tar.TypeReg:
			data, err := io.ReadAll(io.LimitReader(tr, header.Size+1))
			if err != nil {
				writeErr(w, http.StatusBadRequest, err.Error())
				return
			}
			parent := path.Dir(target)
			for parent != "/" && parent != "" {
				if _, ok := f.files[parent]; !ok {
					f.files[parent] = &fixtureFile{isDir: true, mtime: time.Now().UnixMilli()}
				}
				parent = path.Dir(parent)
			}
			f.files[target] = &fixtureFile{data: data, mtime: time.Now().UnixMilli()}
		default:
			continue
		}
		count++
	}
	if count == 0 {
		writeErr(w, http.StatusBadRequest, "archive contains no files")
		return
	}
	if err := f.saveStateLocked(); err != nil {
		log.Printf("warning: write fixture state: %v", err)
	}
	writeJSON(w, http.StatusOK, map[string]any{"ok": true})
}

func (f *fixture) handleNetworks(w http.ResponseWriter, r *http.Request) {
	writeJSON(w, http.StatusOK, map[string]any{"networks": []map[string]any{
		{
			"id": fakeID("net-"), "name": "bridge", "driver": "bridge", "scope": "local",
			"createdAt": "2026-12-20T10:00:00Z", "builtin": true,
			"ipam":      []map[string]any{{"subnet": "172.17.0.0/16", "gateway": "172.17.0.1"}},
			"endpoints": []map[string]any{}, "usedBy": []string{}, "labels": map[string]string{}, "options": map[string]string{},
		},
		{
			"id": fakeID("net-"), "name": "host", "driver": "host", "scope": "local",
			"createdAt": "2026-12-20T10:00:00Z", "builtin": true,
			"ipam": []map[string]any{}, "endpoints": []map[string]any{}, "usedBy": []string{},
			"labels": map[string]string{}, "options": map[string]string{},
		},
		{
			"id": fakeID("net-"), "name": "none", "driver": "null", "scope": "local",
			"createdAt": "2026-12-20T10:00:00Z", "builtin": true,
			"ipam": []map[string]any{}, "endpoints": []map[string]any{}, "usedBy": []string{},
			"labels": map[string]string{}, "options": map[string]string{},
		},
		{
			"id": fakeID("net-"), "name": "demo_default", "driver": "bridge", "scope": "local",
			"createdAt": "2026-12-30T09:10:00Z", "attachable": true,
			"ipam": []map[string]any{{"subnet": "172.20.0.0/16", "gateway": "172.20.0.1"}},
			"endpoints": []map[string]any{
				{"id": webID, "name": "web", "ipv4": "172.20.0.3", "aliases": []string{"web", "frontend"}},
				{"id": apiID, "name": "api", "ipv4": "172.20.0.2", "aliases": []string{"api"}},
				{"id": dbID, "name": "db", "ipv4": "172.20.0.4", "aliases": []string{"db", "database"}},
			},
			"usedBy":  []string{"api", "db", "web"},
			"labels":  map[string]string{"com.docker.compose.project": "demo-app", "com.docker.compose.network": "default"},
			"options": map[string]string{}, "project": "demo-app",
		},
		{
			"id": fakeID("net-"), "name": "scratch_default", "driver": "bridge", "scope": "local",
			"createdAt": "2026-12-29T18:00:00Z", "attachable": true,
			"ipam":      []map[string]any{{"subnet": "172.21.0.0/16", "gateway": "172.21.0.1"}},
			"endpoints": []map[string]any{},
			"usedBy":    []string{},
			"labels":    map[string]string{"com.docker.compose.project": "scratch", "com.docker.compose.network": "default"},
			"options":   map[string]string{}, "project": "scratch",
		},
	}})
}

func (f *fixture) handleExec(w http.ResponseWriter, r *http.Request) {
	ref := r.PathValue("ref")
	var req struct {
		Cmd  []string `json:"cmd"`
		Tty  bool     `json:"tty"`
		User string   `json:"user"`
	}
	_ = json.NewDecoder(r.Body).Decode(&req)
	title := strings.Join(req.Cmd, " ")
	if title == "" {
		title = "/bin/sh"
	}
	f.mu.Lock()
	f.seq++
	id := fmt.Sprintf("fixture-exec-%d", f.seq)
	sess := &session{
		id:        id,
		container: ref,
		title:     title,
		command:   title,
		running:   false,
	}
	f.sessions[id] = sess
	f.mu.Unlock()
	writeJSON(w, http.StatusCreated, map[string]any{"session": sess.view()})
}

func (f *fixture) handleSessions(w http.ResponseWriter, r *http.Request) {
	f.mu.Lock()
	out := make([]map[string]any, 0, len(f.sessions))
	for _, s := range f.sessions {
		out = append(out, s.view())
	}
	f.mu.Unlock()
	writeJSON(w, http.StatusOK, map[string]any{"sessions": out})
}

func (f *fixture) handleSessionKill(w http.ResponseWriter, r *http.Request) {
	id := r.PathValue("id")
	f.mu.Lock()
	delete(f.sessions, id)
	f.mu.Unlock()
	writeJSON(w, http.StatusOK, map[string]any{"status": "killed"})
}

func (f *fixture) handleAttach(w http.ResponseWriter, r *http.Request) {
	id := r.PathValue("id")
	f.mu.Lock()
	sess := f.sessions[id]
	if sess != nil {
		sess.running = true
	}
	f.mu.Unlock()
	if sess == nil {
		writeErr(w, http.StatusNotFound, "session not found")
		return
	}
	conn, err := f.ws.Upgrade(w, r, nil)
	if err != nil {
		return
	}
	defer conn.Close()
	defer func() {
		f.mu.Lock()
		sess.running = false
		f.mu.Unlock()
	}()
	var writeMu sync.Mutex
	send := func(v any) error {
		writeMu.Lock()
		defer writeMu.Unlock()
		return conn.WriteJSON(v)
	}
	sendData := func(text string) {
		_ = send(map[string]any{"type": "data", "data": base64.StdEncoding.EncodeToString([]byte(text))})
	}
	containerName := "web"
	for _, c := range f.containers() {
		if c["id"] == sess.container || c["name"] == sess.container {
			containerName = c["name"].(string)
			break
		}
	}
	prompt := fmt.Sprintf("\x1b[32mroot@%s\x1b[0m:/# ", containerName)
	sendData("\x1b[90mDockerDroid demo shell\x1b[0m\r\n" + prompt)
	var line strings.Builder
	for {
		var msg struct {
			Type string `json:"type"`
			Data string `json:"data"`
			Cols int    `json:"cols"`
			Rows int    `json:"rows"`
		}
		if err := conn.ReadJSON(&msg); err != nil {
			return
		}
		if msg.Type != "input" || msg.Data == "" {
			continue
		}
		raw, err := base64.StdEncoding.DecodeString(msg.Data)
		if err != nil {
			continue
		}
		for _, ch := range string(raw) {
			switch ch {
			case '\r', '\n':
				cmd := strings.TrimSpace(line.String())
				line.Reset()
				sendData("\r\n")
				switch cmd {
				case "echo ui-smoke":
					sendData("ui-smoke\r\n")
				case "ls":
					sendData("\x1b[1;34mbin\x1b[0m  \x1b[1;34metc\x1b[0m  \x1b[1;36mhome\x1b[0m  \x1b[1;34mproc\x1b[0m  \x1b[1;33mtmp\x1b[0m  \x1b[1;34musr\x1b[0m  \x1b[1;34mvar\x1b[0m\r\n")
				case "uname", "uname -a":
					sendData("\x1b[1;32mLinux\x1b[0m web \x1b[1;33m6.6.30-aarch64\x1b[0m #1 SMP aarch64 \x1b[1;36mGNU/Linux\x1b[0m\r\n")
				case "neofetch":
					sendData("\x1b[1;36m    .--.      \x1b[0m\x1b[1;37mDockerDroid\x1b[0m\r\n" +
						"\x1b[1;36m   |o_o |     \x1b[0m\x1b[1;33mContainer:\x1b[0m \x1b[32mweb (nginx 1.27.3)\x1b[0m\r\n" +
						"\x1b[1;36m   |:_/ |     \x1b[0m\x1b[1;33mOS:       \x1b[0m \x1b[32mDebian GNU/Linux 12\x1b[0m\r\n" +
						"\x1b[1;36m  //   \\ \\    \x1b[0m\x1b[1;33mKernel:   \x1b[0m \x1b[32m6.6.30-aarch64\x1b[0m\r\n" +
						"\x1b[1;36m (|     | )   \x1b[0m\x1b[1;33mUptime:   \x1b[0m \x1b[32m18 minutes\x1b[0m\r\n" +
						"\x1b[1;36m/\\_   _/\\    \x1b[0m\x1b[1;33mMemory:   \x1b[0m \x1b[32m87 MiB / 512 MiB\x1b[0m\r\n")
				case "nginx -v":
					sendData("\x1b[1;32mnginx version: nginx/1.27.3\x1b[0m\r\n")
				case "ps":
					sendData("\x1b[1;37mPID   USER  COMMAND\x1b[0m\r\n" +
						"\x1b[1;32m    1\x1b[0m \x1b[33mroot\x1b[0m  \x1b[36mnginx: master process\x1b[0m\r\n" +
						"\x1b[1;32m   18\x1b[0m \x1b[33mnginx\x1b[0m \x1b[36mnginx: worker process\x1b[0m\r\n")
				case "":
				default:
					sendData(cmd + "\r\n")
				}
				sendData(prompt)
			case 127, 8:
				if line.Len() > 0 {
					value := line.String()
					line.Reset()
					line.WriteString(value[:len(value)-1])
					sendData("\b \b")
				}
			default:
				if ch >= 32 {
					line.WriteRune(ch)
					sendData(string(ch))
				}
			}
		}
	}
}
