// Package api exposes the engine over a token-protected loopback HTTP API and
// an unauthenticated Unix socket available inside containers.
package api

import (
	"context"
	"crypto/rand"
	"crypto/subtle"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"sync"
	"time"

	"github.com/gorilla/websocket"

	"dockerdroid/engine/internal/apitypes"
	"dockerdroid/engine/internal/engine"
)

type Options struct {
	TCPAddr    string
	UnixSocket string
	Token      string
	DataDir    string
	Version    string
}

type Handshake struct {
	Version    string `json:"version"`
	APIVersion string `json:"apiVersion"`
	ListenAddr string `json:"listenAddr"`
	Token      string `json:"token"`
	UnixSocket string `json:"unixSocket"`
	DataDir    string `json:"dataDir"`
	PID        int    `json:"pid"`
	StartedAt  string `json:"startedAt"`
}

type Server struct {
	eng         *engine.Engine
	token       string
	dataDir     string
	version     string
	tcpLis      net.Listener
	unixLis     net.Listener
	tcpServer   *http.Server
	unixServer  *http.Server
	handshake   Handshake
	handshakeMu sync.Mutex
	closeOnce   sync.Once
}

func randomToken() string {
	b := make([]byte, 32)
	if _, err := rand.Read(b); err != nil {
		return fmt.Sprintf("token-%d", time.Now().UnixNano())
	}
	return hex.EncodeToString(b)
}

// Start binds listeners, writes the handshake file and begins serving.
func Start(eng *engine.Engine, opts Options) (*Server, error) {
	if eng == nil {
		return nil, fmt.Errorf("engine is required")
	}
	token := opts.Token
	if token == "" {
		token = randomToken()
	}
	addr := opts.TCPAddr
	if addr == "" {
		addr = "127.0.0.1:0"
	}
	dataDir := opts.DataDir
	if dataDir == "" {
		dataDir = eng.DataDir()
	}
	version := opts.Version
	if version == "" {
		version = eng.Version().Version
	}
	s := &Server{eng: eng, token: token, dataDir: dataDir, version: version}

	tcpLis, err := net.Listen("tcp", addr)
	if err != nil {
		return nil, fmt.Errorf("listen %s: %w", addr, err)
	}
	s.tcpLis = tcpLis
	tcpAddr := tcpLis.Addr().String()

	if opts.UnixSocket != "" {
		if len(opts.UnixSocket) > 100 {
			tcpLis.Close()
			return nil, fmt.Errorf("unix socket path is too long: %s", opts.UnixSocket)
		}
		if err := os.MkdirAll(filepath.Dir(opts.UnixSocket), 0700); err != nil {
			tcpLis.Close()
			return nil, err
		}
		if fi, err := os.Lstat(opts.UnixSocket); err == nil {
			if fi.Mode()&os.ModeSocket != 0 {
				_ = os.Remove(opts.UnixSocket)
			} else {
				tcpLis.Close()
				return nil, fmt.Errorf("refusing to replace non-socket path %s", opts.UnixSocket)
			}
		}
		unixLis, err := net.Listen("unix", opts.UnixSocket)
		if err != nil {
			tcpLis.Close()
			return nil, fmt.Errorf("listen unix %s: %w", opts.UnixSocket, err)
		}
		_ = os.Chmod(opts.UnixSocket, 0600)
		s.unixLis = unixLis
	}

	h := Handshake{
		Version:    version,
		APIVersion: "v1",
		ListenAddr: tcpAddr,
		Token:      token,
		UnixSocket: opts.UnixSocket,
		DataDir:    dataDir,
		PID:        os.Getpid(),
		StartedAt:  time.Now().UTC().Format(time.RFC3339),
	}
	s.handshake = h
	if err := s.writeHandshake(); err != nil {
		s.closeListeners()
		return nil, err
	}

	s.tcpServer = &http.Server{Handler: s.tcpHandler()}
	go func() {
		_ = s.tcpServer.Serve(tcpLis)
	}()
	if s.unixLis != nil {
		s.unixServer = &http.Server{Handler: s.unixHandler()}
		go func() {
			_ = s.unixServer.Serve(s.unixLis)
		}()
	}
	return s, nil
}

func (s *Server) Handshake() Handshake { return s.handshake }
func (s *Server) ListenAddr() string   { return s.handshake.ListenAddr }
func (s *Server) Token() string        { return s.token }

func (s *Server) writeHandshake() error {
	s.handshakeMu.Lock()
	defer s.handshakeMu.Unlock()
	data, err := json.MarshalIndent(s.handshake, "", "  ")
	if err != nil {
		return err
	}
	path := filepath.Join(s.dataDir, "engine.json")
	tmp, err := os.CreateTemp(s.dataDir, "engine.json.tmp-*")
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

func (s *Server) closeListeners() {
	if s.tcpLis != nil {
		_ = s.tcpLis.Close()
	}
	if s.unixLis != nil {
		_ = s.unixLis.Close()
	}
}

func (s *Server) Close(ctx context.Context) error {
	s.closeOnce.Do(func() {
		if s.tcpServer != nil {
			_ = s.tcpServer.Shutdown(ctx)
		}
		if s.unixServer != nil {
			_ = s.unixServer.Shutdown(ctx)
		}
		s.closeListeners()
		if s.handshake.UnixSocket != "" {
			_ = os.Remove(s.handshake.UnixSocket)
		}
		_ = os.Remove(filepath.Join(s.dataDir, "engine.json"))
	})
	return nil
}

func (s *Server) tcpHandler() http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path == "/v1/health" {
			s.handleHealth(w, r)
			return
		}
		if !s.checkAuth(r) {
			writeError(w, http.StatusUnauthorized, "unauthorized")
			return
		}
		s.dispatch(w, r)
	})
}

func (s *Server) unixHandler() http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path == "/v1/health" {
			s.handleHealth(w, r)
			return
		}
		s.dispatch(w, r)
	})
}

func (s *Server) checkAuth(r *http.Request) bool {
	got := ""
	if h := r.Header.Get("Authorization"); strings.HasPrefix(strings.ToLower(h), "bearer ") {
		got = strings.TrimSpace(h[7:])
	}
	if got == "" {
		got = r.URL.Query().Get("token")
	}
	if got == "" {
		return false
	}
	return subtle.ConstantTimeCompare([]byte(got), []byte(s.token)) == 1
}

func (s *Server) dispatch(w http.ResponseWriter, r *http.Request) {
	mux := http.NewServeMux()
	mux.HandleFunc("GET /v1/health", s.handleHealth)
	mux.HandleFunc("GET /v1/version", s.handleVersion)
	mux.HandleFunc("GET /v1/info", s.handleInfo)
	mux.HandleFunc("POST /v1/dns", s.handleSetDNS)
	mux.HandleFunc("POST /v1/auth", s.handleAuth)

	mux.HandleFunc("POST /v1/images/pull", s.handlePull)
	mux.HandleFunc("GET /v1/images", s.handleListImages)
	mux.HandleFunc("GET /v1/images/inspect", s.handleInspectImage)
	mux.HandleFunc("POST /v1/images/tag", s.handleTagImage)
	mux.HandleFunc("POST /v1/images/remove", s.handleRemoveImages)

	mux.HandleFunc("GET /v1/containers", s.handleListContainers)
	mux.HandleFunc("POST /v1/containers", s.handleCreateContainer)
	mux.HandleFunc("GET /v1/containers/{id}", s.handleInspectContainer)
	mux.HandleFunc("DELETE /v1/containers/{id}", s.handleRemoveContainer)
	mux.HandleFunc("POST /v1/containers/{id}/start", s.handleStartContainer)
	mux.HandleFunc("POST /v1/containers/{id}/stop", s.handleStopContainer)
	mux.HandleFunc("POST /v1/containers/{id}/restart", s.handleRestartContainer)
	mux.HandleFunc("POST /v1/containers/{id}/kill", s.handleKillContainer)
	mux.HandleFunc("GET /v1/containers/{id}/logs", s.handleContainerLogs)
	mux.HandleFunc("POST /v1/containers/{id}/exec", s.handleExec)
	mux.HandleFunc("GET /v1/containers/{id}/attach", s.handleAttachContainer)

	mux.HandleFunc("GET /v1/sessions", s.handleListSessions)
	mux.HandleFunc("GET /v1/sessions/{id}", s.handleGetSession)
	mux.HandleFunc("DELETE /v1/sessions/{id}", s.handleKillSession)
	mux.HandleFunc("GET /v1/sessions/{id}/attach", s.handleAttachSession)

	mux.HandleFunc("GET /v1/volumes", s.handleListVolumes)
	mux.HandleFunc("POST /v1/volumes", s.handleCreateVolume)
	mux.HandleFunc("DELETE /v1/volumes/{name}", s.handleRemoveVolume)

	mux.HandleFunc("POST /v1/build", s.handleBuild)
	mux.HandleFunc("/", func(w http.ResponseWriter, r *http.Request) {
		writeError(w, http.StatusNotFound, "not found: "+r.Method+" "+r.URL.Path)
	})
	mux.ServeHTTP(w, r)
}

func writeJSON(w http.ResponseWriter, status int, v any) {
	w.Header().Set("Content-Type", "application/json")
	w.WriteHeader(status)
	_ = json.NewEncoder(w).Encode(v)
}

func writeError(w http.ResponseWriter, status int, msg string) {
	writeJSON(w, status, apitypes.ErrorResponse{Error: msg})
}

func errorStatus(err error) int {
	if err == nil {
		return http.StatusOK
	}
	msg := strings.ToLower(err.Error())
	switch {
	case strings.HasPrefix(msg, "no such"):
		return http.StatusNotFound
	case strings.Contains(msg, "conflict"), strings.Contains(msg, "already"), strings.Contains(msg, "in use"), strings.Contains(msg, "being used"):
		return http.StatusConflict
	case strings.Contains(msg, "unauthorized"):
		return http.StatusUnauthorized
	case strings.Contains(msg, "internal"):
		return http.StatusInternalServerError
	default:
		return http.StatusBadRequest
	}
}

func writeErr(w http.ResponseWriter, err error) {
	writeError(w, errorStatus(err), err.Error())
}

func readJSON(r *http.Request, dst any) error {
	defer r.Body.Close()
	dec := json.NewDecoder(io.LimitReader(r.Body, 4<<20))
	if err := dec.Decode(dst); err != nil {
		if errors.Is(err, io.EOF) {
			return fmt.Errorf("request body is empty")
		}
		return fmt.Errorf("invalid JSON body: %w", err)
	}
	return nil
}

func (s *Server) handleHealth(w http.ResponseWriter, r *http.Request) {
	writeJSON(w, http.StatusOK, map[string]any{"ok": true, "version": s.version})
}

func (s *Server) handleVersion(w http.ResponseWriter, r *http.Request) {
	writeJSON(w, http.StatusOK, s.eng.Version())
}

func (s *Server) handleInfo(w http.ResponseWriter, r *http.Request) {
	writeJSON(w, http.StatusOK, s.eng.Info())
}

func (s *Server) handleSetDNS(w http.ResponseWriter, r *http.Request) {
	var req struct {
		Servers []string `json:"servers"`
	}
	if err := readJSON(r, &req); err != nil {
		writeErr(w, err)
		return
	}
	if err := s.eng.SetDNS(req.Servers); err != nil {
		writeErr(w, err)
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{"ok": true})
}

func (s *Server) handleAuth(w http.ResponseWriter, r *http.Request) {
	var req apitypes.AuthRequest
	if err := readJSON(r, &req); err != nil {
		writeErr(w, err)
		return
	}
	if err := s.eng.SetAuth(req.Registry, req.Username, req.Password); err != nil {
		writeErr(w, err)
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{"ok": true})
}

func (s *Server) handlePull(w http.ResponseWriter, r *http.Request) {
	var req apitypes.PullRequest
	if err := readJSON(r, &req); err != nil {
		writeErr(w, err)
		return
	}
	img, status, err := s.eng.PullImage(r.Context(), req.Ref, req.Platform)
	if err != nil {
		writeErr(w, err)
		return
	}
	writeJSON(w, http.StatusOK, apitypes.PullResponse{Image: img, Status: status})
}

func (s *Server) handleListImages(w http.ResponseWriter, r *http.Request) {
	writeJSON(w, http.StatusOK, apitypes.ImagesResponse{Images: s.eng.ListImages()})
}

func (s *Server) handleInspectImage(w http.ResponseWriter, r *http.Request) {
	refStr := r.URL.Query().Get("ref")
	img, err := s.eng.FindImage(refStr)
	if err != nil {
		writeErr(w, err)
		return
	}
	writeJSON(w, http.StatusOK, apitypes.ImageResponse{Image: img})
}

func (s *Server) handleTagImage(w http.ResponseWriter, r *http.Request) {
	var req apitypes.TagRequest
	if err := readJSON(r, &req); err != nil {
		writeErr(w, err)
		return
	}
	if err := s.eng.TagImage(req.Source, req.Target); err != nil {
		writeErr(w, err)
		return
	}
	img, err := s.eng.FindImage(req.Target)
	if err != nil {
		writeErr(w, err)
		return
	}
	writeJSON(w, http.StatusOK, apitypes.ImageResponse{Image: img})
}

func (s *Server) handleRemoveImages(w http.ResponseWriter, r *http.Request) {
	var req apitypes.RemoveImagesRequest
	if err := readJSON(r, &req); err != nil {
		writeErr(w, err)
		return
	}
	removed, err := s.eng.RemoveImages(req.Refs, req.Force)
	if err != nil {
		if len(removed) > 0 {
			writeJSON(w, http.StatusOK, apitypes.RemoveImagesResponse{Removed: removed})
			return
		}
		writeErr(w, err)
		return
	}
	writeJSON(w, http.StatusOK, apitypes.RemoveImagesResponse{Removed: removed})
}

func (s *Server) handleListContainers(w http.ResponseWriter, r *http.Request) {
	all := r.URL.Query().Get("all") == "1" || r.URL.Query().Get("all") == "true"
	writeJSON(w, http.StatusOK, apitypes.ContainersResponse{Containers: s.eng.ListContainers(all)})
}

func (s *Server) handleCreateContainer(w http.ResponseWriter, r *http.Request) {
	var req apitypes.CreateContainerRequest
	if err := readJSON(r, &req); err != nil {
		writeErr(w, err)
		return
	}
	c, err := s.eng.CreateContainer(r.Context(), req)
	if err != nil {
		writeErr(w, err)
		return
	}
	writeJSON(w, http.StatusCreated, apitypes.ContainerResponse{Container: *c})
}

func (s *Server) handleInspectContainer(w http.ResponseWriter, r *http.Request) {
	c, err := s.eng.FindContainer(r.PathValue("id"))
	if err != nil {
		writeErr(w, err)
		return
	}
	writeJSON(w, http.StatusOK, apitypes.ContainerResponse{Container: *c})
}

func (s *Server) handleStartContainer(w http.ResponseWriter, r *http.Request) {
	c, err := s.eng.StartContainer(r.PathValue("id"))
	if err != nil {
		writeErr(w, err)
		return
	}
	writeJSON(w, http.StatusOK, apitypes.ContainerResponse{Container: *c})
}

func (s *Server) handleStopContainer(w http.ResponseWriter, r *http.Request) {
	var req apitypes.StopRequest
	if r.Body != nil {
		_ = readJSON(r, &req) // empty body allowed
	}
	c, err := s.eng.StopContainer(r.PathValue("id"), req.TimeoutSeconds, req.Signal)
	if err != nil {
		writeErr(w, err)
		return
	}
	writeJSON(w, http.StatusOK, apitypes.ContainerResponse{Container: *c})
}

func (s *Server) handleRestartContainer(w http.ResponseWriter, r *http.Request) {
	var req apitypes.StopRequest
	_ = readJSON(r, &req)
	c, err := s.eng.RestartContainer(r.PathValue("id"), req.TimeoutSeconds)
	if err != nil {
		writeErr(w, err)
		return
	}
	writeJSON(w, http.StatusOK, apitypes.ContainerResponse{Container: *c})
}

func (s *Server) handleKillContainer(w http.ResponseWriter, r *http.Request) {
	sig := r.URL.Query().Get("signal")
	if err := s.eng.KillContainer(r.PathValue("id"), sig); err != nil {
		writeErr(w, err)
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{"ok": true})
}

func (s *Server) handleRemoveContainer(w http.ResponseWriter, r *http.Request) {
	force := r.URL.Query().Get("force") == "1" || r.URL.Query().Get("force") == "true"
	volumes := r.URL.Query().Get("volumes") == "1" || r.URL.Query().Get("volumes") == "true"
	if err := s.eng.RemoveContainer(r.PathValue("id"), force, volumes); err != nil {
		writeErr(w, err)
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{"ok": true})
}

func (s *Server) handleContainerLogs(w http.ResponseWriter, r *http.Request) {
	path, err := s.eng.ContainerLogPath(r.PathValue("id"))
	if err != nil {
		writeErr(w, err)
		return
	}
	follow := r.URL.Query().Get("follow") == "1" || r.URL.Query().Get("follow") == "true"
	tailStr := r.URL.Query().Get("tail")
	containerID := r.PathValue("id")
	f, err := os.Open(path)
	if err != nil {
		if os.IsNotExist(err) {
			w.Header().Set("Content-Type", "text/plain; charset=utf-8")
			w.WriteHeader(http.StatusOK)
			return
		}
		writeErr(w, err)
		return
	}
	defer f.Close()
	if tailStr != "" && tailStr != "all" {
		if n, err := strconv.Atoi(tailStr); err == nil && n >= 0 {
			if off, err := tailOffset(f, n); err == nil {
				_, _ = f.Seek(off, io.SeekStart)
			}
		}
	}
	w.Header().Set("Content-Type", "text/plain; charset=utf-8")
	w.WriteHeader(http.StatusOK)
	flusher, _ := w.(http.Flusher)
	buf := make([]byte, 32*1024)
	copyAll := func() {
		for {
			n, err := f.Read(buf)
			if n > 0 {
				_, _ = w.Write(buf[:n])
				if flusher != nil {
					flusher.Flush()
				}
			}
			if err != nil {
				return
			}
		}
	}
	copyAll()
	if !follow {
		return
	}
	ticker := time.NewTicker(200 * time.Millisecond)
	defer ticker.Stop()
	emptyTicks := 0
	for {
		select {
		case <-r.Context().Done():
			return
		case <-ticker.C:
			n, _ := f.Read(buf)
			if n > 0 {
				emptyTicks = 0
				_, _ = w.Write(buf[:n])
				if flusher != nil {
					flusher.Flush()
				}
				continue
			}
			emptyTicks++
			if emptyTicks >= 2 {
				c, err := s.eng.FindContainer(containerID)
				if err != nil || c.State != "running" {
					// Final drain in case data was written just before exit.
					copyAll()
					return
				}
			}
		}
	}
}

func tailOffset(f *os.File, lines int) (int64, error) {
	if lines == 0 {
		fi, err := f.Stat()
		if err != nil {
			return 0, err
		}
		return fi.Size(), nil
	}
	fi, err := f.Stat()
	if err != nil {
		return 0, err
	}
	size := fi.Size()
	if size == 0 {
		return 0, nil
	}
	bufSize := int64(32 * 1024)
	if bufSize > size {
		bufSize = size
	}
	pos := size
	count := 0
	chunk := make([]byte, bufSize)
	for pos > 0 {
		start := pos - bufSize
		if start < 0 {
			start = 0
		}
		n, err := f.ReadAt(chunk[:pos-start], start)
		if err != nil && err != io.EOF {
			return 0, err
		}
		for i := n - 1; i >= 0; i-- {
			if chunk[i] == '\n' {
				count++
				if count > lines {
					return start + int64(i) + 1, nil
				}
			}
		}
		pos = start
	}
	return 0, nil
}

func (s *Server) handleExec(w http.ResponseWriter, r *http.Request) {
	var req apitypes.ExecRequest
	if err := readJSON(r, &req); err != nil {
		writeErr(w, err)
		return
	}
	info, err := s.eng.Exec(r.PathValue("id"), req)
	if err != nil {
		writeErr(w, err)
		return
	}
	writeJSON(w, http.StatusCreated, apitypes.SessionResponse{Session: info})
}

func (s *Server) handleListSessions(w http.ResponseWriter, r *http.Request) {
	writeJSON(w, http.StatusOK, apitypes.SessionsResponse{Sessions: s.eng.ListSessions()})
}

func (s *Server) handleGetSession(w http.ResponseWriter, r *http.Request) {
	info, err := s.eng.GetSession(r.PathValue("id"))
	if err != nil {
		writeErr(w, err)
		return
	}
	writeJSON(w, http.StatusOK, apitypes.SessionResponse{Session: info})
}

func (s *Server) handleKillSession(w http.ResponseWriter, r *http.Request) {
	if err := s.eng.KillSession(r.PathValue("id")); err != nil {
		writeErr(w, err)
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{"ok": true})
}

func (s *Server) handleListVolumes(w http.ResponseWriter, r *http.Request) {
	writeJSON(w, http.StatusOK, apitypes.VolumesResponse{Volumes: s.eng.ListVolumes()})
}

func (s *Server) handleCreateVolume(w http.ResponseWriter, r *http.Request) {
	var req apitypes.VolumeRequest
	if err := readJSON(r, &req); err != nil {
		writeErr(w, err)
		return
	}
	v, err := s.eng.CreateVolume(req.Name, req.Labels)
	if err != nil {
		writeErr(w, err)
		return
	}
	writeJSON(w, http.StatusCreated, apitypes.VolumeResponse{Volume: v})
}

func (s *Server) handleRemoveVolume(w http.ResponseWriter, r *http.Request) {
	if err := s.eng.RemoveVolume(r.PathValue("name")); err != nil {
		writeErr(w, err)
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{"ok": true})
}

func (s *Server) handleBuild(w http.ResponseWriter, r *http.Request) {
	q := r.URL.Query()
	tags := q["tag"]
	dockerfile := q.Get("dockerfile")
	if dockerfile == "" {
		dockerfile = "Dockerfile"
	}
	platform := q.Get("platform")
	buildArgs := map[string]string{}
	for _, ba := range q["buildarg"] {
		if i := strings.IndexByte(ba, '='); i > 0 {
			buildArgs[ba[:i]] = ba[i+1:]
		}
	}
	w.Header().Set("Content-Type", "application/x-ndjson")
	w.WriteHeader(http.StatusOK)
	flusher, _ := w.(http.Flusher)
	var mu sync.Mutex
	enc := json.NewEncoder(w)
	emit := func(ev apitypes.BuildEvent) {
		mu.Lock()
		defer mu.Unlock()
		_ = enc.Encode(ev)
		if flusher != nil {
			flusher.Flush()
		}
	}
	img, err := s.eng.Build(r.Context(), r.Body, dockerfile, tags, buildArgs, platform, emit)
	if err != nil {
		emit(apitypes.BuildEvent{Stream: "error", Error: err.Error()})
		return
	}
	emit(apitypes.BuildEvent{Stream: "done", Image: &img, Tags: tags})
}

func (s *Server) handleAttachContainer(w http.ResponseWriter, r *http.Request) {
	stream, err := s.eng.AttachContainer(r.PathValue("id"))
	if err != nil {
		writeErr(w, err)
		return
	}
	s.serveAttach(w, r, stream)
}

func (s *Server) handleAttachSession(w http.ResponseWriter, r *http.Request) {
	stream, err := s.eng.AttachSession(r.PathValue("id"))
	if err != nil {
		writeErr(w, err)
		return
	}
	s.serveAttach(w, r, stream)
}

var upgrader = websocket.Upgrader{
	ReadBufferSize:  32 * 1024,
	WriteBufferSize: 32 * 1024,
	CheckOrigin:     func(r *http.Request) bool { return true },
}

func (s *Server) serveAttach(w http.ResponseWriter, r *http.Request, stream *engine.Stream) {
	conn, err := upgrader.Upgrade(w, r, nil)
	if err != nil {
		return
	}
	defer conn.Close()
	hist, sub, subErr := stream.Hub.Subscribe()
	writeMsg := func(msg apitypes.WSMessage) error {
		return conn.WriteJSON(msg)
	}
	sendFrame := func(fr engine.Frame) error {
		return writeMsg(apitypes.WSMessage{
			Type:   "data",
			Stream: fr.Stream,
			Data:   base64.StdEncoding.EncodeToString(fr.Data),
		})
	}
	for _, fr := range hist {
		if err := sendFrame(fr); err != nil {
			return
		}
	}
	if subErr != nil {
		_ = writeMsg(apitypes.WSMessage{Type: "exit", Code: stream.Hub.ExitCode()})
		_ = conn.WriteMessage(websocket.CloseMessage, websocket.FormatCloseMessage(websocket.CloseNormalClosure, ""))
		return
	}
	defer stream.Hub.Unsubscribe(sub)

	readerDone := make(chan struct{})
	go func() {
		defer close(readerDone)
		for {
			var msg apitypes.WSMessage
			if err := conn.ReadJSON(&msg); err != nil {
				return
			}
			switch msg.Type {
			case "input":
				data, err := base64.StdEncoding.DecodeString(msg.Data)
				if err != nil || len(data) == 0 {
					continue
				}
				_, _ = stream.WriteInput(data)
			case "resize":
				if msg.Cols > 0 && msg.Rows > 0 {
					_ = stream.Resize(msg.Cols, msg.Rows)
				}
			}
		}
	}()

	writeErr := func(err error) bool {
		return writeMsg(apitypes.WSMessage{Type: "error", Message: err.Error()}) == nil
	}
	_ = writeErr
	for {
		select {
		case <-readerDone:
			return
		case fr, ok := <-sub.C:
			if !ok {
				_ = writeMsg(apitypes.WSMessage{Type: "exit", Code: stream.Hub.ExitCode()})
				_ = conn.WriteMessage(websocket.CloseMessage, websocket.FormatCloseMessage(websocket.CloseNormalClosure, ""))
				return
			}
			if err := sendFrame(fr); err != nil {
				return
			}
		}
	}
}
