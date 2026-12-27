package engine

import (
	"context"
	"fmt"
	"io"
	"os"
	"path"
	"path/filepath"
	"regexp"
	"strconv"
	"strings"
	"sync"
	"syscall"
	"time"

	"dockerdroid/engine/internal/apitypes"
	"dockerdroid/engine/internal/archive"
	"dockerdroid/engine/internal/model"
	"dockerdroid/engine/internal/proot"
)

var (
	containerNameRe = regexp.MustCompile(`^[a-zA-Z0-9][a-zA-Z0-9_.-]*$`)
	volumeNameRe    = regexp.MustCompile(`^[a-zA-Z0-9][a-zA-Z0-9_.-]*$`)
)

type containerRun struct {
	containerID string
	proc        *managedProcess
	hub         *OutputHub
	autoRemoved bool
}

type sessionProc struct {
	info model.PTYSessionInfo
	proc *managedProcess
	hub  *OutputHub
}

type managedProcess struct {
	id     string
	p      *proot.Proc
	hub    *OutputHub
	log    *os.File
	logMu  sync.Mutex
	inMu   sync.Mutex
	stdin  io.WriteCloser
	tty    bool
	done   chan struct{}
	code   int
	waitErr error
	outWG  sync.WaitGroup
	initMu sync.Mutex
}

// Stream exposes a live/replayable output hub and stdin/resize controls.
type Stream struct {
	Hub  *OutputHub
	proc *managedProcess
}

func (s *Stream) WriteInput(data []byte) (int, error) {
	if s == nil || s.proc == nil {
		return 0, fmt.Errorf("no process")
	}
	return s.proc.WriteInput(data)
}

func (s *Stream) Resize(cols, rows int) error {
	if s == nil || s.proc == nil {
		return fmt.Errorf("no process")
	}
	return s.proc.SetSize(cols, rows)
}

func (s *Stream) Done() <-chan struct{} {
	if s == nil || s.proc == nil {
		ch := make(chan struct{})
		close(ch)
		return ch
	}
	return s.proc.done
}

func (s *Stream) ExitCode() int {
	if s == nil || s.proc == nil {
		return -1
	}
	<-s.proc.done
	s.proc.initMu.Lock()
	defer s.proc.initMu.Unlock()
	return s.proc.code
}

func (p *managedProcess) WriteInput(data []byte) (int, error) {
	p.inMu.Lock()
	defer p.inMu.Unlock()
	if p.stdin == nil {
		return 0, fmt.Errorf("stdin is not attached for this process")
	}
	select {
	case <-p.done:
		return 0, io.ErrClosedPipe
	default:
	}
	return p.stdin.Write(data)
}

func (p *managedProcess) SetSize(cols, rows int) error {
	if p == nil || p.p == nil {
		return fmt.Errorf("process not available")
	}
	if !p.tty {
		return nil
	}
	return p.p.SetSize(cols, rows)
}

func (p *managedProcess) Signal(sig syscall.Signal) error {
	if p == nil || p.p == nil {
		return fmt.Errorf("process not available")
	}
	return p.p.Signal(sig)
}

func (p *managedProcess) Kill() error {
	if p == nil || p.p == nil {
		return nil
	}
	return p.p.Kill()
}

func (p *managedProcess) writeLog(data []byte) {
	if p.log == nil || len(data) == 0 {
		return
	}
	p.logMu.Lock()
	_, _ = p.log.Write(data)
	p.logMu.Unlock()
}

func (p *managedProcess) output(stream string, data []byte) {
	if len(data) == 0 {
		return
	}
	p.hub.Write(stream, data)
	p.writeLog(data)
}

// startManaged launches a guest process and wires its output to an OutputHub
// and optional log file.
func startManaged(rt GuestRuntime, id string, spec proot.Spec, logPath string, onExit func(code int)) (*managedProcess, error) {
	var logFile *os.File
	if logPath != "" {
		if err := os.MkdirAll(filepath.Dir(logPath), 0700); err != nil {
			return nil, err
		}
		f, err := os.OpenFile(logPath, os.O_CREATE|os.O_WRONLY|os.O_APPEND, 0600)
		if err != nil {
			return nil, err
		}
		logFile = f
	}
	p, err := rt.Start(spec)
	if err != nil {
		if logFile != nil {
			logFile.Close()
		}
		return nil, err
	}
	mp := &managedProcess{
		id:   id,
		p:    p,
		hub:  NewOutputHub(),
		log:  logFile,
		tty:  spec.Tty,
		done: make(chan struct{}),
	}
	if spec.Tty {
		mp.stdin = p.Master
		mp.outWG.Add(1)
		go func() {
			defer mp.outWG.Done()
			buf := make([]byte, 32*1024)
			for {
				n, err := p.Master.Read(buf)
				if n > 0 {
					mp.output("stdout", buf[:n])
				}
				if err != nil {
					return
				}
			}
		}()
	} else {
		if p.Stdin != nil {
			mp.stdin = p.Stdin
		}
		if p.Stdout != nil {
			mp.outWG.Add(1)
			go func() {
				defer mp.outWG.Done()
				defer p.Stdout.Close()
				mp.pump(p.Stdout, "stdout")
			}()
		}
		if p.Stderr != nil {
			mp.outWG.Add(1)
			go func() {
				defer mp.outWG.Done()
				defer p.Stderr.Close()
				mp.pump(p.Stderr, "stderr")
			}()
		}
	}
	go mp.wait(onExit)
	return mp, nil
}

func (p *managedProcess) pump(r io.Reader, stream string) {
	buf := make([]byte, 32*1024)
	for {
		n, err := r.Read(buf)
		if n > 0 {
			p.output(stream, buf[:n])
		}
		if err != nil {
			return
		}
	}
}

func (p *managedProcess) wait(onExit func(int)) {
	err := p.p.Cmd.Wait()
	code := proot.ExitCode(err)
	if p.tty {
		waited := make(chan struct{})
		go func() {
			p.outWG.Wait()
			close(waited)
		}()
		select {
		case <-waited:
		case <-time.After(2 * time.Second):
			if p.p.Master != nil {
				_ = p.p.Master.Close()
			}
			<-waited
		}
	} else {
		p.outWG.Wait()
	}
	if p.p.Master != nil {
		_ = p.p.Master.Close()
	}
	if p.stdin != nil {
		if c, ok := p.stdin.(io.Closer); ok {
			_ = c.Close()
		}
	}
	p.initMu.Lock()
	p.code = code
	p.waitErr = err
	p.initMu.Unlock()
	p.hub.Close(code)
	if onExit != nil {
		onExit(code)
	}
	if p.log != nil {
		_ = p.log.Sync()
		_ = p.log.Close()
	}
	close(p.done)
}

func (e *Engine) handleContainerExit(id string, code int) {
	var cleanup *containerRun
	var deadSessions []*managedProcess
	e.mu.Lock()
	run := e.runs[id]
	c, err := e.findContainerLocked(id)
	if err == nil {
		deadSessions = e.takeContainerSessionsLocked(c.ID)
		now := time.Now().UTC()
		c.State = "exited"
		c.ExitCode = code
		c.FinishedAt = &now
		c.Pid = 0
		stopping := e.stopping[id]
		if c.AutoRemove && !stopping {
			// Remove from persistent state immediately, but keep the run
			// (with its replayable output hub) briefly so an attaching CLI
			// can still observe the exit status.
			e.removeContainerStateLocked(c.ID)
			if run != nil {
				run.autoRemoved = true
				cleanup = run
			}
		} else {
			restart := false
			switch c.RestartPolicy {
			case "always", "unless-stopped":
				restart = !stopping
			case "on-failure":
				restart = !stopping && code != 0
			}
			if restart {
				go func(cid string) {
					time.Sleep(time.Second)
					e.mu.Lock()
					_, stillErr := e.findContainerLocked(cid)
					stopping := e.stopping[cid]
					state := ""
					if cc, err := e.findContainerLocked(cid); err == nil {
						state = cc.State
					}
					e.mu.Unlock()
					if stillErr == nil && !stopping && state != "running" {
						_, _ = e.StartContainer(cid)
					}
				}(c.ID)
			}
		}
		if err := e.saveLocked(); err != nil {
			// Persistence errors are surfaced through the log file; the
			// in-memory state is still consistent.
		}
	}
	e.mu.Unlock()
	killManagedProcesses(deadSessions)
	if cleanup != nil {
		time.AfterFunc(60*time.Second, func() {
			e.cleanupAutoRemoved(id, cleanup)
		})
	}
}

// takeContainerSessionsLocked removes and returns exec sessions belonging to
// a container so they can be killed once the engine lock is released.
func (e *Engine) takeContainerSessionsLocked(containerID string) []*managedProcess {
	var procs []*managedProcess
	for sid, sp := range e.sessions {
		if sp.info.ContainerID == containerID {
			delete(e.sessions, sid)
			if sp.proc != nil {
				procs = append(procs, sp.proc)
			}
		}
	}
	return procs
}

func killManagedProcesses(procs []*managedProcess) {
	for _, p := range procs {
		if p != nil {
			_ = p.Kill()
		}
	}
}

func (e *Engine) cleanupAutoRemoved(id string, run *containerRun) {
	e.mu.Lock()
	if cur, ok := e.runs[id]; ok && cur == run {
		delete(e.runs, id)
	}
	e.mu.Unlock()
	if dir, err := e.store.ContainerDir(id); err == nil {
		_ = archive.ForceRemoveAll(dir)
	}
}

func (e *Engine) removeContainerStateLocked(id string) {
	kept := e.state.Containers[:0]
	for _, c := range e.state.Containers {
		if c.ID != id {
			kept = append(kept, c)
		}
	}
	e.state.Containers = kept
}

func (e *Engine) resolveImageForCreate(ctx context.Context, refStr, platformStr string, pullIfMissing bool) (model.Image, error) {
	if refStr == "" {
		return model.Image{}, fmt.Errorf("image reference is required")
	}
	if strings.TrimSpace(platformStr) != "" {
		if err := validateNativePlatform(model.ParsePlatform(platformStr)); err != nil {
			return model.Image{}, err
		}
	}
	e.mu.Lock()
	img, err := e.findImageLocked(refStr)
	if err == nil {
		var cp model.Image
		cp = *img
		e.mu.Unlock()
		if err := validateNativePlatform(cp.Platform); err != nil {
			return model.Image{}, err
		}
		return cp, nil
	}
	e.mu.Unlock()
	if !pullIfMissing {
		return model.Image{}, fmt.Errorf("No such image: %s", refStr)
	}
	pulled, _, perr := e.PullImage(ctx, refStr, platformStr)
	if perr != nil {
		return model.Image{}, perr
	}
	return pulled, nil
}

// CreateContainer creates a container rootfs and persistent record without
// starting it.
func (e *Engine) CreateContainer(ctx context.Context, req apitypes.CreateContainerRequest) (*model.Container, error) {
	img, err := e.resolveImageForCreate(ctx, req.Image, req.Platform, req.PullIfMissing)
	if err != nil {
		return nil, err
	}
	id := newID(32)
	hostname := strings.TrimSpace(req.Hostname)
	if hostname == "" {
		hostname = id[:12]
	}
	name := strings.TrimSpace(req.Name)
	if name == "" {
		name = "container-" + id[:12]
	}
	if !containerNameRe.MatchString(name) {
		return nil, fmt.Errorf("invalid container name %q (use letters, digits, underscore, dot or dash)", name)
	}
	// Fail fast on name conflicts before copying a large rootfs.
	e.mu.Lock()
	for _, c := range e.state.Containers {
		if c.Name == name {
			e.mu.Unlock()
			return nil, fmt.Errorf("Conflict. The container name %q is already in use", name)
		}
	}
	e.mu.Unlock()

	entry := append([]string(nil), img.Config.Config.Entrypoint...)
	if req.OverrideEntrypoint {
		entry = append([]string(nil), req.Entrypoint...)
	}
	cmd := append([]string(nil), img.Config.Config.Cmd...)
	if req.OverrideCmd || len(req.Cmd) > 0 {
		cmd = append([]string(nil), req.Cmd...)
	}
	if len(entry) == 0 && len(cmd) == 0 {
		return nil, fmt.Errorf("no command specified")
	}

	env := mergeEnv(img.Config.Config.Env, req.Env)
	if !envHas(env, "PATH") {
		env = envSet(env, "PATH", "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin")
	}
	if !envHas(env, "DOCKER_HOST") {
		env = envSet(env, "DOCKER_HOST", "unix:///var/run/docker.sock")
	}
	env = envSet(env, "DOCKERDROID_PARENT_CONTAINER", id)
	env = envSet(env, "HOSTNAME", hostname)

	workdir := req.Workdir
	if workdir == "" {
		workdir = img.Config.Config.WorkingDir
	}
	if workdir == "" {
		workdir = "/"
	}
	if !strings.HasPrefix(workdir, "/") {
		workdir = "/" + workdir
	}
	workdir = path.Clean(workdir)
	if workdir == "." {
		workdir = "/"
	}

	user := req.User
	if user == "" {
		user = img.Config.Config.User
	}
	stopSignal := req.StopSignal
	if stopSignal == "" {
		stopSignal = img.Config.Config.StopSignal
	}
	if stopSignal == "" {
		stopSignal = "SIGTERM"
	}
	if _, err := parseSignal(stopSignal); err != nil {
		return nil, err
	}
	restart := strings.ToLower(strings.TrimSpace(req.RestartPolicy))
	switch restart {
	case "", "no":
		restart = ""
	case "always", "unless-stopped", "on-failure":
	default:
		return nil, fmt.Errorf("invalid restart policy %q", req.RestartPolicy)
	}
	labels := map[string]string{}
	for k, v := range img.Config.Config.Labels {
		labels[k] = v
	}
	for k, v := range req.Labels {
		labels[k] = v
	}
	if req.Agent != "" {
		labels["dockerdroid.agent"] = req.Agent
	}
	binds, volumes, err := e.resolveBinds(req.Binds, req.ParentContainer)
	if err != nil {
		return nil, err
	}
	ports, err := parsePorts(req.Ports)
	if err != nil {
		return nil, err
	}

	// Copy the image rootfs. Hold fsMu read lock so image deletion cannot
	// race with the copy.
	imageRootfs, err := e.store.ImageRootfs(img.ID)
	if err != nil {
		return nil, err
	}
	containerDir, err := e.store.ContainerDir(id)
	if err != nil {
		return nil, err
	}
	rootfs := filepath.Join(containerDir, "rootfs")
	tmpParent := filepath.Join(e.dataDir, "containers")
	if err := os.MkdirAll(tmpParent, 0700); err != nil {
		return nil, err
	}
	tmpRoot, err := os.MkdirTemp(tmpParent, ".copy-"+id[:8]+"-*")
	if err != nil {
		return nil, err
	}
	cleanupTmp := true
	defer func() {
		if cleanupTmp {
			_ = archive.ForceRemoveAll(tmpRoot)
		}
	}()
	if err := e.copyImageRootfs(imageRootfs, tmpRoot); err != nil {
		return nil, err
	}

	// Resolve user against the copied rootfs and fill HOME if absent.
	uinfo, err := resolveUser(tmpRoot, user)
	if err != nil {
		return nil, err
	}
	if !envHas(env, "HOME") {
		home := uinfo.home
		if home == "" {
			if uinfo.uid == 0 {
				home = "/root"
			} else {
				home = "/"
			}
		}
		env = envSet(env, "HOME", home)
	}

	// Populate /etc files and runtime placeholders inside the container
	// rootfs (PRoot bind mounts overlay mounts at runtime).
	if err := e.setupContainerRootfs(tmpRoot, workdir, hostname, req.Tty, req.OpenStdin); err != nil {
		return nil, err
	}

	// Prepare placeholders for user bind targets based on source type.
	for _, b := range binds {
		fi, serr := os.Stat(b.HostPath)
		isDir := serr == nil && fi.IsDir()
		if err := ensureRootfsBindTarget(tmpRoot, b.GuestPath, isDir); err != nil {
			return nil, err
		}
	}

	if err := os.MkdirAll(filepath.Dir(containerDir), 0700); err != nil {
		return nil, err
	}
	if err := os.MkdirAll(filepath.Join(containerDir, "logs"), 0700); err != nil {
		return nil, err
	}
	if err := os.Rename(tmpRoot, rootfs); err != nil {
		return nil, err
	}
	cleanupTmp = false
	cleanupDir := true
	defer func() {
		if cleanupDir {
			_ = archive.ForceRemoveAll(containerDir)
		}
	}()

	c := model.Container{
		ID:              id,
		Name:            name,
		ImageID:         img.ID,
		ImageRef:        req.Image,
		Platform:        img.Platform,
		CreatedAt:       time.Now().UTC(),
		State:           "created",
		Entrypoint:      entry,
		Cmd:             cmd,
		Env:             env,
		Workdir:         workdir,
		User:            user,
		Tty:             req.Tty,
		OpenStdin:       req.OpenStdin,
		AutoRemove:      req.AutoRemove,
		RestartPolicy:   restart,
		Ports:           ports,
		Binds:           binds,
		Labels:          labels,
		Agent:           req.Agent,
		Hostname:        hostname,
		StopSignal:      stopSignal,
		PublishAllPorts: req.PublishAllPorts,
		RequestedBinds:  append([]string(nil), req.Binds...),
	}

	e.mu.Lock()
	for _, existing := range e.state.Containers {
		if existing.Name == name {
			e.mu.Unlock()
			return nil, fmt.Errorf("Conflict. The container name %q is already in use", name)
		}
	}
	e.state.Containers = append(e.state.Containers, c)
	for _, v := range volumes {
		found := false
		for i := range e.state.Volumes {
			if e.state.Volumes[i].Name == v.Name {
				found = true
				break
			}
		}
		if !found {
			e.state.Volumes = append(e.state.Volumes, v)
		}
	}
	if err := e.saveLocked(); err != nil {
		e.mu.Unlock()
		return nil, err
	}
	cp := c
	e.mu.Unlock()
	cleanupDir = false
	return &cp, nil
}

func (e *Engine) copyImageRootfs(imageRootfs, dst string) error {
	e.fsMu.RLock()
	defer e.fsMu.RUnlock()
	if fi, err := os.Stat(imageRootfs); err != nil || !fi.IsDir() {
		if err == nil {
			err = fmt.Errorf("image rootfs is not a directory")
		}
		return fmt.Errorf("image rootfs unavailable: %w", err)
	}
	if err := os.RemoveAll(dst); err != nil {
		return err
	}
	return archive.CopyPath(imageRootfs, dst)
}

func (e *Engine) setupContainerRootfs(rootfs, workdir, hostname string, tty, openStdin bool) error {
	resolv, err := os.ReadFile(e.store.ResolvConfPath())
	if err != nil {
		resolv = []byte("nameserver 1.1.1.1\nnameserver 8.8.8.8\n")
	}
	if err := writeRootfsFile(rootfs, "/etc/resolv.conf", resolv, 0644); err != nil {
		return fmt.Errorf("configure resolv.conf: %w", err)
	}
	if err := writeRootfsFile(rootfs, "/etc/hostname", []byte(hostname+"\n"), 0644); err != nil {
		return fmt.Errorf("configure hostname: %w", err)
	}
	hosts := fmt.Sprintf("127.0.0.1\tlocalhost\n::1\tlocalhost ip6-localhost ip6-loopback\n127.0.0.1\t%s\n", hostname)
	if err := writeRootfsFile(rootfs, "/etc/hosts", []byte(hosts), 0644); err != nil {
		return fmt.Errorf("configure hosts: %w", err)
	}
	if _, err := archive.EnsureDir(rootfs, workdir, 0755); err != nil {
		return fmt.Errorf("create working directory %s: %w", workdir, err)
	}
	if err := ensureRootfsBindTarget(rootfs, "/usr/local/bin/docker", false); err != nil {
		return err
	}
	if err := ensureRootfsBindTarget(rootfs, "/var/run/docker.sock", false); err != nil {
		return err
	}
	return nil
}

func writeRootfsFile(rootfs, guest string, data []byte, mode os.FileMode) error {
	host, err := archive.ResolvePath(rootfs, guest, true)
	if err != nil {
		return err
	}
	if fi, err := os.Lstat(host); err == nil && fi.IsDir() {
		if err := archive.ForceRemoveAll(host); err != nil {
			return err
		}
	}
	if err := os.MkdirAll(filepath.Dir(host), 0755); err != nil {
		return err
	}
	if err := os.WriteFile(host, data, mode); err != nil {
		return err
	}
	return os.Chmod(host, mode)
}

func ensureRootfsBindTarget(rootfs, guest string, isDir bool) error {
	guest = path.Clean("/" + guest)
	host, err := archive.ResolvePath(rootfs, guest, false)
	if err != nil {
		return err
	}
	if fi, err := os.Lstat(host); err == nil {
		if isDir {
			if fi.IsDir() {
				return nil
			}
			// Replace a placeholder file with a directory.
			if err := archive.ForceRemoveAll(host); err != nil {
				return err
			}
		} else {
			if !fi.IsDir() {
				return nil
			}
			if err := archive.ForceRemoveAll(host); err != nil {
				return err
			}
		}
	} else if !os.IsNotExist(err) {
		return err
	}
	if err := os.MkdirAll(filepath.Dir(host), 0755); err != nil {
		return err
	}
	if isDir {
		return os.MkdirAll(host, 0755)
	}
	f, err := os.OpenFile(host, os.O_CREATE|os.O_WRONLY, 0644)
	if err != nil {
		return err
	}
	return f.Close()
}

func mergeEnv(base, override []string) []string {
	m := map[string]string{}
	var order []string
	add := func(list []string) {
		for _, e := range list {
			i := strings.IndexByte(e, '=')
			if i <= 0 {
				continue
			}
			k := e[:i]
			if _, ok := m[k]; !ok {
				order = append(order, k)
			}
			m[k] = e[i+1:]
		}
	}
	add(base)
	add(override)
	out := make([]string, 0, len(order))
	for _, k := range order {
		out = append(out, k+"="+m[k])
	}
	return out
}

func envHas(env []string, key string) bool {
	for _, e := range env {
		if strings.HasPrefix(e, key+"=") {
			return true
		}
	}
	return false
}

func envSet(env []string, key, val string) []string {
	return mergeEnv(env, []string{key + "=" + val})
}

type userInfo struct {
	uid  int
	gid  int
	name string
	home string
}

func resolveUser(rootfs, spec string) (userInfo, error) {
	spec = strings.TrimSpace(spec)
	if spec == "" {
		return userInfo{uid: 0, gid: 0, name: "root", home: "/root"}, nil
	}
	userPart, groupPart := spec, ""
	if i := strings.IndexByte(spec, ':'); i >= 0 {
		userPart = spec[:i]
		groupPart = spec[i+1:]
	}
	passwd, _ := os.ReadFile(filepath.Join(rootfs, "etc", "passwd"))
	groups, _ := os.ReadFile(filepath.Join(rootfs, "etc", "group"))
	type pwEntry struct {
		name string
		uid  int
		gid  int
		home string
	}
	var entries []pwEntry
	for _, line := range strings.Split(string(passwd), "\n") {
		fields := strings.Split(strings.TrimSpace(line), ":")
		if len(fields) < 6 || strings.HasPrefix(fields[0], "#") {
			continue
		}
		uid, err1 := strconv.Atoi(fields[2])
		gid, err2 := strconv.Atoi(fields[3])
		if err1 != nil || err2 != nil {
			continue
		}
		entries = append(entries, pwEntry{name: fields[0], uid: uid, gid: gid, home: fields[5]})
	}
	findByName := func(name string) (pwEntry, bool) {
		for _, e := range entries {
			if e.name == name {
				return e, true
			}
		}
		return pwEntry{}, false
	}
	findByUID := func(uid int) (pwEntry, bool) {
		for _, e := range entries {
			if e.uid == uid {
				return e, true
			}
		}
		return pwEntry{}, false
	}
	var ui userInfo
	if n, err := strconv.Atoi(userPart); err == nil {
		ui.uid = n
		if e, ok := findByUID(n); ok {
			ui.name = e.name
			ui.gid = e.gid
			ui.home = e.home
		} else {
			ui.gid = 0
		}
	} else {
		e, ok := findByName(userPart)
		if !ok {
			return userInfo{}, fmt.Errorf("unable to find user %s: no matching entries in passwd file", userPart)
		}
		ui.uid, ui.gid, ui.name, ui.home = e.uid, e.gid, e.name, e.home
	}
	if groupPart != "" {
		if gid, err := strconv.Atoi(groupPart); err == nil {
			ui.gid = gid
		} else {
			found := false
			for _, line := range strings.Split(string(groups), "\n") {
				fields := strings.Split(strings.TrimSpace(line), ":")
				if len(fields) >= 3 && fields[0] == groupPart {
					if gid, err := strconv.Atoi(fields[2]); err == nil {
						ui.gid = gid
						found = true
						break
					}
				}
			}
			if !found {
				return userInfo{}, fmt.Errorf("unable to find group %s: no matching entries in group file", groupPart)
			}
		}
	}
	return ui, nil
}

func (e *Engine) resolveBinds(raw []string, parentContainer string) ([]model.Bind, []model.Volume, error) {
	var binds []model.Bind
	var volumes []model.Volume
	for _, spec := range raw {
		if strings.TrimSpace(spec) == "" {
			continue
		}
		parts := strings.Split(spec, ":")
		if len(parts) < 2 || len(parts) > 3 {
			return nil, nil, fmt.Errorf("invalid volume specification %q (expected source:target[:ro])", spec)
		}
		src := strings.TrimSpace(parts[0])
		dst := strings.TrimSpace(parts[1])
		readOnly := false
		if len(parts) == 3 {
			for _, opt := range strings.Split(parts[2], ",") {
				if strings.TrimSpace(opt) == "ro" {
					readOnly = true
				}
			}
		}
		if src == "" || dst == "" {
			return nil, nil, fmt.Errorf("invalid volume specification %q", spec)
		}
		if !strings.HasPrefix(dst, "/") {
			return nil, nil, fmt.Errorf("invalid mount path %q: mount path must be absolute", dst)
		}
		dst = path.Clean(dst)
		isVolume := !strings.HasPrefix(src, "/") && !strings.HasPrefix(src, ".") && !strings.Contains(src, "/")
		if isVolume {
			if !volumeNameRe.MatchString(src) || strings.Contains(src, "..") {
				return nil, nil, fmt.Errorf("invalid volume name %q", src)
			}
			hostDir, err := e.store.VolumeDir(src)
			if err != nil {
				return nil, nil, err
			}
			if err := os.MkdirAll(hostDir, 0700); err != nil {
				return nil, nil, fmt.Errorf("create volume %s: %w", src, err)
			}
			binds = append(binds, model.Bind{HostPath: hostDir, GuestPath: dst, ReadOnly: readOnly, Type: "volume"})
			volumes = append(volumes, model.Volume{
				Name:       src,
				Mountpoint: hostDir,
				CreatedAt:  time.Now().UTC(),
			})
			continue
		}
		if !strings.HasPrefix(src, "/") {
			return nil, nil, fmt.Errorf("invalid bind source %q: relative paths are not supported; use an absolute path or a named volume", src)
		}
		hostPath := path.Clean(src)
		var err error
		if parentContainer != "" {
			hostPath, err = e.translateParentPath(parentContainer, hostPath)
			if err != nil {
				return nil, nil, err
			}
		} else {
			hostPath = filepath.FromSlash(hostPath)
		}
		if _, err := os.Stat(hostPath); err != nil {
			if os.IsNotExist(err) {
				if mkerr := os.MkdirAll(hostPath, 0755); mkerr != nil {
					return nil, nil, fmt.Errorf("bind source %s: %w", src, mkerr)
				}
			} else {
				return nil, nil, fmt.Errorf("bind source %s: %w", src, err)
			}
		}
		binds = append(binds, model.Bind{HostPath: hostPath, GuestPath: dst, ReadOnly: readOnly, Type: "bind"})
	}
	return binds, volumes, nil
}

// translateParentPath maps a path as seen inside a parent container (guest
// path) to the corresponding host path, using the parent's bind mappings or
// its rootfs.
func (e *Engine) translateParentPath(parentRef, guestPath string) (string, error) {
	e.mu.Lock()
	parent, err := e.findContainerLocked(parentRef)
	if err != nil {
		e.mu.Unlock()
		return "", fmt.Errorf("parent container %s: %w", parentRef, err)
	}
	var cp model.Container
	cp = *parent
	e.mu.Unlock()
	guestPath = path.Clean("/" + guestPath)
	// Find the longest matching guest bind path.
	bestLen := -1
	bestHost := ""
	for _, b := range cp.Binds {
		gp := path.Clean("/" + b.GuestPath)
		if guestPath == gp || strings.HasPrefix(guestPath, gp+"/") {
			if len(gp) > bestLen {
				bestLen = len(gp)
				bestHost = b.HostPath
			}
		}
	}
	if bestLen >= 0 {
		rel := ""
		for _, b := range cp.Binds {
			gp := path.Clean("/" + b.GuestPath)
			if len(gp) == bestLen && (guestPath == gp || strings.HasPrefix(guestPath, gp+"/")) {
				rel = strings.TrimPrefix(guestPath, gp)
				rel = strings.TrimPrefix(rel, "/")
				break
			}
		}
		if rel == "" {
			return bestHost, nil
		}
		return filepath.Join(bestHost, filepath.FromSlash(rel)), nil
	}
	// Otherwise resolve the path inside the parent rootfs so the child
	// shares the parent's file tree.
	parentRoot, err := e.store.ContainerRootfs(cp.ID)
	if err != nil {
		return "", err
	}
	host, err := archive.ResolvePath(parentRoot, guestPath, true)
	if err != nil {
		return "", err
	}
	if _, err := os.Stat(host); os.IsNotExist(err) {
		if mkerr := os.MkdirAll(host, 0755); mkerr != nil {
			return "", fmt.Errorf("create bind source %s in parent container: %w", guestPath, mkerr)
		}
	}
	return host, nil
}

// resolveExecArgs resolves argv[0] against the container rootfs PATH (or
// workdir for relative paths) and returns an absolute guest path. This is
// required because PRoot executes commands by path and does not search the
// guest rootfs PATH itself.
func resolveExecArgs(rootfs, workdir string, env []string, args []string) ([]string, error) {
	if len(args) == 0 || args[0] == "" {
		return args, nil
	}
	if workdir == "" {
		workdir = "/"
	}
	if !strings.HasPrefix(workdir, "/") {
		workdir = "/" + workdir
	}
	workdir = path.Clean(workdir)
	executable := func(guest string) bool {
		host, err := archive.ResolvePath(rootfs, guest, true)
		if err != nil {
			return false
		}
		fi, err := os.Stat(host)
		if err != nil || !fi.Mode().IsRegular() {
			return false
		}
		return fi.Mode()&0111 != 0
	}
	name := args[0]
	if strings.Contains(name, "/") {
		candidate := name
		if !strings.HasPrefix(candidate, "/") {
			candidate = path.Join(workdir, candidate)
		}
		candidate = path.Clean(candidate)
		if !executable(candidate) {
			return nil, fmt.Errorf("exec: %q: executable file not found in $PATH", name)
		}
		out := append([]string(nil), args...)
		out[0] = candidate
		return out, nil
	}
	pathVal := ""
	for _, e := range env {
		if strings.HasPrefix(e, "PATH=") {
			pathVal = strings.TrimPrefix(e, "PATH=")
		}
	}
	if pathVal == "" {
		pathVal = "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
	}
	for _, dir := range strings.Split(pathVal, ":") {
		if dir == "" {
			dir = "."
		}
		candidate := dir
		if !strings.HasPrefix(candidate, "/") {
			candidate = path.Join(workdir, candidate)
		}
		candidate = path.Clean(path.Join(candidate, name))
		if executable(candidate) {
			out := append([]string(nil), args...)
			out[0] = candidate
			return out, nil
		}
	}
	return nil, fmt.Errorf("exec: %q: executable file not found in $PATH", name)
}

func parsePorts(raw []string) ([]model.PortMapping, error) {
	var out []model.PortMapping
	for _, spec := range raw {
		s := strings.TrimSpace(spec)
		if s == "" {
			continue
		}
		proto := "tcp"
		if i := strings.LastIndexByte(s, '/'); i >= 0 {
			proto = strings.ToLower(s[i+1:])
			s = s[:i]
		}
		if proto != "tcp" && proto != "udp" {
			return nil, fmt.Errorf("invalid protocol %q in port mapping %q", proto, spec)
		}
		hostIP := ""
		// Bracket IPv6 notation: [::1]:8080:80
		if strings.HasPrefix(s, "[") {
			end := strings.IndexByte(s, ']')
			if end < 0 {
				return nil, fmt.Errorf("invalid port mapping %q", spec)
			}
			hostIP = s[1:end]
			rest := strings.TrimPrefix(s[end+1:], ":")
			if rest == s[end+1:] || rest == "" {
				return nil, fmt.Errorf("invalid port mapping %q", spec)
			}
			parts := strings.Split(rest, ":")
			if len(parts) != 2 {
				return nil, fmt.Errorf("invalid port mapping %q", spec)
			}
			hp, err1 := strconv.Atoi(parts[0])
			cp, err2 := strconv.Atoi(parts[1])
			if err1 != nil || err2 != nil || hp < 1 || hp > 65535 || cp < 1 || cp > 65535 {
				return nil, fmt.Errorf("invalid port mapping %q", spec)
			}
			out = append(out, model.PortMapping{HostIP: hostIP, HostPort: hp, ContainerPort: cp, Protocol: proto})
			continue
		}
		parts := strings.Split(s, ":")
		var hostPort, containerPort int
		switch len(parts) {
		case 1:
			p, err := strconv.Atoi(parts[0])
			if err != nil || p < 1 || p > 65535 {
				return nil, fmt.Errorf("invalid port mapping %q", spec)
			}
			hostPort, containerPort = p, p
		case 2:
			hp, err1 := strconv.Atoi(parts[0])
			cp, err2 := strconv.Atoi(parts[1])
			if err1 != nil || err2 != nil || hp < 1 || hp > 65535 || cp < 1 || cp > 65535 {
				return nil, fmt.Errorf("invalid port mapping %q", spec)
			}
			hostPort, containerPort = hp, cp
		case 3:
			hostIP = parts[0]
			hp, err1 := strconv.Atoi(parts[1])
			cp, err2 := strconv.Atoi(parts[2])
			if err1 != nil || err2 != nil || hp < 1 || hp > 65535 || cp < 1 || cp > 65535 {
				return nil, fmt.Errorf("invalid port mapping %q", spec)
			}
			hostPort, containerPort = hp, cp
		default:
			return nil, fmt.Errorf("invalid port mapping %q", spec)
		}
		out = append(out, model.PortMapping{HostIP: hostIP, HostPort: hostPort, ContainerPort: containerPort, Protocol: proto})
	}
	return out, nil
}

var signalNames = map[string]syscall.Signal{
	"HUP": syscall.SIGHUP, "INT": syscall.SIGINT, "QUIT": syscall.SIGQUIT,
	"ILL": syscall.SIGILL, "TRAP": syscall.SIGTRAP, "ABRT": syscall.SIGABRT,
	"BUS": syscall.SIGBUS, "FPE": syscall.SIGFPE, "KILL": syscall.SIGKILL,
	"USR1": syscall.SIGUSR1, "SEGV": syscall.SIGSEGV, "USR2": syscall.SIGUSR2,
	"PIPE": syscall.SIGPIPE, "ALRM": syscall.SIGALRM, "TERM": syscall.SIGTERM,
	"CHLD": syscall.SIGCHLD, "CONT": syscall.SIGCONT, "STOP": syscall.SIGSTOP,
	"TSTP": syscall.SIGTSTP, "TTIN": syscall.SIGTTIN, "TTOU": syscall.SIGTTOU,
	"URG": syscall.SIGURG, "WINCH": syscall.SIGWINCH, "IO": syscall.SIGIO,
	"SYS": syscall.SIGSYS,
}

func parseSignal(s string) (syscall.Signal, error) {
	s = strings.ToUpper(strings.TrimSpace(s))
	if s == "" {
		return syscall.SIGTERM, nil
	}
	if n, err := strconv.Atoi(s); err == nil {
		if n >= 1 && n <= 64 {
			return syscall.Signal(n), nil
		}
		return 0, fmt.Errorf("invalid signal %q", s)
	}
	s = strings.TrimPrefix(s, "SIG")
	if sig, ok := signalNames[s]; ok {
		return sig, nil
	}
	if s == "EXIT" {
		return syscall.SIGTERM, nil
	}
	return 0, fmt.Errorf("unknown signal %q", s)
}

func (e *Engine) findContainerLocked(refStr string) (*model.Container, error) {
	s := strings.TrimSpace(refStr)
	s = strings.TrimPrefix(s, "/")
	if s == "" {
		return nil, fmt.Errorf("container reference is required")
	}
	for i := range e.state.Containers {
		if e.state.Containers[i].ID == s || e.state.Containers[i].Name == s {
			return &e.state.Containers[i], nil
		}
	}
	var match *model.Container
	for i := range e.state.Containers {
		if strings.HasPrefix(e.state.Containers[i].ID, s) {
			if match != nil {
				return nil, fmt.Errorf("container reference %q is ambiguous", refStr)
			}
			match = &e.state.Containers[i]
		}
	}
	if match != nil {
		return match, nil
	}
	return nil, fmt.Errorf("No such container: %s", refStr)
}

func (e *Engine) FindContainer(refStr string) (*model.Container, error) {
	e.mu.Lock()
	defer e.mu.Unlock()
	c, err := e.findContainerLocked(refStr)
	if err != nil {
		return nil, err
	}
	cp := *c
	return &cp, nil
}

func (e *Engine) ListContainers(all bool) []model.ContainerSummary {
	e.mu.Lock()
	defer e.mu.Unlock()
	out := make([]model.ContainerSummary, 0, len(e.state.Containers))
	for _, c := range e.state.Containers {
		if !all && c.State != "running" {
			continue
		}
		status := "Created"
		switch c.State {
		case "running":
			status = "Up"
		case "exited":
			status = fmt.Sprintf("Exited (%d)", c.ExitCode)
		case "dead":
			status = "Dead"
		}
		out = append(out, model.ContainerSummary{
			ID:         c.ID,
			Name:       c.Name,
			Image:      e.imageDisplayNameLocked(c.ImageID, c.ImageRef),
			ImageID:    c.ImageID,
			Command:    c.FullCommand(),
			CreatedAt:  c.CreatedAt,
			State:      c.State,
			Status:     status,
			ExitCode:   c.ExitCode,
			Ports:      c.Ports,
			Platform:   c.Platform,
			Tty:        c.Tty,
			Agent:      c.Agent,
			AutoRemove: c.AutoRemove,
			Labels:     c.Labels,
		})
	}
	return out
}

func (e *Engine) imageDisplayNameLocked(imageID, fallback string) string {
	for _, img := range e.state.Images {
		if img.ID == imageID {
			if len(img.RepoTags) > 0 {
				return img.RepoTags[0]
			}
			for _, d := range img.RepoDigests {
				return d
			}
			return img.DisplayID()
		}
	}
	if fallback != "" {
		return fallback
	}
	return imageID
}

func (e *Engine) injectedBinds(c *model.Container) ([]model.Bind, error) {
	binds := make([]model.Bind, 0, len(c.Binds)+2)
	binds = append(binds, c.Binds...)
	if e.engineBinary != "" {
		if fi, err := os.Stat(e.engineBinary); err == nil && !fi.IsDir() {
			binds = append(binds, model.Bind{
				HostPath:  e.engineBinary,
				GuestPath: "/usr/local/bin/docker",
				ReadOnly:  true,
				Type:      "injected",
			})
		}
	}
	if e.cfg.DockerSocket != "" {
		if fi, err := os.Stat(e.cfg.DockerSocket); err == nil && fi.Mode()&os.ModeSocket != 0 {
			binds = append(binds, model.Bind{
				HostPath:  e.cfg.DockerSocket,
				GuestPath: "/var/run/docker.sock",
				Type:      "injected",
			})
		}
	}
	return binds, nil
}

// StartContainer launches the container's main process under PRoot.
func (e *Engine) StartContainer(id string) (*model.Container, error) {
	e.mu.Lock()
	c, err := e.findContainerLocked(id)
	if err != nil {
		e.mu.Unlock()
		return nil, err
	}
	if c.State == "running" {
		if run, ok := e.runs[c.ID]; ok && run != nil && run.proc != nil {
			select {
			case <-run.proc.done:
				// Process already exited; allow restarting below after exit
				// handler updates state.
			default:
				e.mu.Unlock()
				return nil, fmt.Errorf("container %s is already running", c.Name)
			}
		}
	}
	rootfs, err := e.store.ContainerRootfs(c.ID)
	if err != nil {
		e.mu.Unlock()
		return nil, err
	}
	if fi, err := os.Stat(rootfs); err != nil || !fi.IsDir() {
		e.mu.Unlock()
		return nil, fmt.Errorf("container rootfs is missing; recreate the container")
	}
	uinfo, err := resolveUser(rootfs, c.User)
	if err != nil {
		e.mu.Unlock()
		return nil, err
	}
	env := append([]string(nil), c.Env...)
	if c.Tty && !envHas(env, "TERM") {
		env = envSet(env, "TERM", "xterm-256color")
	}
	binds, err := e.injectedBinds(c)
	if err != nil {
		e.mu.Unlock()
		return nil, err
	}
	args := append(append([]string(nil), c.Entrypoint...), c.Cmd...)
	if len(args) == 0 {
		e.mu.Unlock()
		return nil, fmt.Errorf("container has no command configured")
	}
	args, err = resolveExecArgs(rootfs, c.Workdir, env, args)
	if err != nil {
		e.mu.Unlock()
		return nil, err
	}
	logPath, err := e.store.ContainerLog(c.ID)
	if err != nil {
		e.mu.Unlock()
		return nil, err
	}
	spec := proot.Spec{
		Rootfs:    rootfs,
		Workdir:   c.Workdir,
		UID:       uinfo.uid,
		GID:       uinfo.gid,
		Env:       env,
		Args:      args,
		Binds:     binds,
		Tty:       c.Tty,
		OpenStdin: c.OpenStdin || c.Tty,
	}
	delete(e.stopping, c.ID)
	mp, err := startManaged(e.rt, c.ID, spec, logPath, func(code int) {
		e.handleContainerExit(c.ID, code)
	})
	if err != nil {
		c.ErrorMsg = err.Error()
		_ = e.saveLocked()
		e.mu.Unlock()
		return nil, err
	}
	now := time.Now().UTC()
	c.State = "running"
	c.StartedAt = &now
	c.FinishedAt = nil
	c.ExitCode = 0
	c.ErrorMsg = ""
	if mp.p != nil && mp.p.Cmd != nil && mp.p.Cmd.Process != nil {
		c.Pid = mp.p.Cmd.Process.Pid
	}
	run := &containerRun{containerID: c.ID, proc: mp, hub: mp.hub}
	e.runs[c.ID] = run
	if err := e.saveLocked(); err != nil {
		e.mu.Unlock()
		return nil, err
	}
	cp := *c
	e.mu.Unlock()
	return &cp, nil
}

// StopContainer sends the stop signal and waits for the process to exit.
func (e *Engine) StopContainer(id string, timeoutSeconds int, signalName string) (*model.Container, error) {
	e.mu.Lock()
	c, err := e.findContainerLocked(id)
	if err != nil {
		e.mu.Unlock()
		return nil, err
	}
	run := e.runs[c.ID]
	if c.State != "running" || run == nil || run.proc == nil {
		cp := *c
		e.mu.Unlock()
		return &cp, nil
	}
	e.stopping[c.ID] = true
	timeout := timeoutSeconds
	if timeout <= 0 {
		timeout = 10
	}
	sigName := signalName
	if sigName == "" {
		sigName = c.StopSignal
	}
	sig, err := parseSignal(sigName)
	if err != nil {
		delete(e.stopping, c.ID)
		e.mu.Unlock()
		return nil, err
	}
	proc := run.proc
	started := c.StartedAt
	_ = started
	e.mu.Unlock()

	_ = proc.Signal(sig)
	select {
	case <-proc.done:
	case <-time.After(time.Duration(timeout) * time.Second):
		_ = proc.Kill()
		select {
		case <-proc.done:
		case <-time.After(3 * time.Second):
			return nil, fmt.Errorf("timed out waiting for container %s to stop", id)
		}
	}
	e.mu.Lock()
	defer e.mu.Unlock()
	if c2, err := e.findContainerLocked(id); err == nil {
		cp := *c2
		return &cp, nil
	}
	return nil, fmt.Errorf("No such container: %s", id)
}

// KillContainer delivers a signal to a running container.
func (e *Engine) KillContainer(id, signalName string) error {
	e.mu.Lock()
	c, err := e.findContainerLocked(id)
	if err != nil {
		e.mu.Unlock()
		return err
	}
	run := e.runs[c.ID]
	if c.State != "running" || run == nil || run.proc == nil {
		e.mu.Unlock()
		return fmt.Errorf("container %s is not running", c.Name)
	}
	if signalName == "" {
		signalName = "KILL"
	}
	sig, err := parseSignal(signalName)
	if err != nil {
		e.mu.Unlock()
		return err
	}
	proc := run.proc
	e.mu.Unlock()
	if err := proc.Signal(sig); err != nil {
		return err
	}
	if sig == syscall.SIGKILL {
		select {
		case <-proc.done:
		case <-time.After(2 * time.Second):
		}
	}
	return nil
}

// RestartContainer stops (if needed) and starts a container.
func (e *Engine) RestartContainer(id string, timeoutSeconds int) (*model.Container, error) {
	if _, err := e.StopContainer(id, timeoutSeconds, ""); err != nil {
		return nil, err
	}
	return e.StartContainer(id)
}

// RemoveContainer deletes a container record and its rootfs.
func (e *Engine) RemoveContainer(id string, force, removeVolumes bool) error {
	e.mu.Lock()
	c, err := e.findContainerLocked(id)
	if err != nil {
		e.mu.Unlock()
		return err
	}
	cid := c.ID
	run := e.runs[cid]
	running := c.State == "running"
	if running && run != nil && run.proc != nil {
		select {
		case <-run.proc.done:
			running = false
		default:
		}
	}
	if running && !force {
		e.mu.Unlock()
		return fmt.Errorf("You cannot remove a running container %s. Stop the container before attempting removal or force remove", cid)
	}
	e.stopping[cid] = true
	var proc *managedProcess
	if run != nil {
		proc = run.proc
	}
	dbinds := append([]model.Bind(nil), c.Binds...)
	deadSessions := e.takeContainerSessionsLocked(cid)
	e.mu.Unlock()
	killManagedProcesses(deadSessions)

	if running && proc != nil {
		_ = proc.Kill()
		select {
		case <-proc.done:
		case <-time.After(5 * time.Second):
			return fmt.Errorf("timed out waiting for container %s to stop", id)
		}
	}
	e.mu.Lock()
	if c2, err := e.findContainerLocked(cid); err == nil {
		e.removeContainerStateLocked(c2.ID)
	}
	delete(e.runs, cid)
	delete(e.stopping, cid)
	errSave := e.saveLocked()
	e.mu.Unlock()
	if errSave != nil {
		return errSave
	}
	if removeVolumes {
		for _, b := range dbinds {
			if b.Type == "volume" {
				name := filepath.Base(filepath.Dir(b.HostPath))
				_ = e.RemoveVolume(name)
			}
		}
	}
	if dir, err := e.store.ContainerDir(cid); err == nil {
		_ = archive.ForceRemoveAll(dir)
	}
	return nil
}

// ContainerLogPath resolves the container's combined log file.
func (e *Engine) ContainerLogPath(id string) (string, error) {
	c, err := e.FindContainer(id)
	if err != nil {
		return "", err
	}
	return e.store.ContainerLog(c.ID)
}

// AttachContainer returns a replayable stream for a container.
func (e *Engine) AttachContainer(id string) (*Stream, error) {
	e.mu.Lock()
	defer e.mu.Unlock()
	s := strings.TrimPrefix(strings.TrimSpace(id), "/")
	if s == "" {
		return nil, fmt.Errorf("container reference is required")
	}
	// Resolve names and ID prefixes to a concrete container ID first.
	if c, err := e.findContainerLocked(id); err == nil {
		s = c.ID
	}
	run := e.runs[s]
	if run == nil {
		for cid, r := range e.runs {
			if strings.HasPrefix(cid, s) {
				if run != nil {
					return nil, fmt.Errorf("container reference %q is ambiguous", id)
				}
				run = r
			}
		}
	}
	if run == nil {
		if c, err := e.findContainerLocked(id); err == nil {
			if c.State == "created" {
				return nil, fmt.Errorf("container %s is not running", c.Name)
			}
		}
		return nil, fmt.Errorf("container %s is not attached to a live process", id)
	}
	return &Stream{Hub: run.hub, proc: run.proc}, nil
}

// ListVolumes returns all volumes.
func (e *Engine) ListVolumes() []model.Volume {
	e.mu.Lock()
	defer e.mu.Unlock()
	out := make([]model.Volume, len(e.state.Volumes))
	copy(out, e.state.Volumes)
	return out
}

// CreateVolume creates (or returns) a named volume.
func (e *Engine) CreateVolume(name string, labels map[string]string) (model.Volume, error) {
	name = strings.TrimSpace(name)
	if name == "" {
		name = newID(12)
	}
	if !volumeNameRe.MatchString(name) || strings.Contains(name, "..") {
		return model.Volume{}, fmt.Errorf("invalid volume name %q", name)
	}
	e.mu.Lock()
	defer e.mu.Unlock()
	for _, v := range e.state.Volumes {
		if v.Name == name {
			return v, nil
		}
	}
	dir, err := e.store.VolumeDir(name)
	if err != nil {
		return model.Volume{}, err
	}
	if err := os.MkdirAll(dir, 0700); err != nil {
		return model.Volume{}, err
	}
	v := model.Volume{Name: name, Mountpoint: dir, CreatedAt: time.Now().UTC(), Labels: labels}
	e.state.Volumes = append(e.state.Volumes, v)
	if err := e.saveLocked(); err != nil {
		return model.Volume{}, err
	}
	return v, nil
}

// RemoveVolume removes a named volume if it is not in use.
func (e *Engine) RemoveVolume(name string) error {
	e.mu.Lock()
	for _, c := range e.state.Containers {
		for _, b := range c.Binds {
			if b.Type == "volume" {
				vn := filepath.Base(filepath.Dir(b.HostPath))
				if vn == name {
					e.mu.Unlock()
					return fmt.Errorf("volume %s is in use by container %s", name, c.Name)
				}
			}
		}
	}
	found := -1
	for i, v := range e.state.Volumes {
		if v.Name == name {
			found = i
			break
		}
	}
	if found < 0 {
		e.mu.Unlock()
		return fmt.Errorf("No such volume: %s", name)
	}
	e.state.Volumes = append(e.state.Volumes[:found], e.state.Volumes[found+1:]...)
	err := e.saveLocked()
	e.mu.Unlock()
	if err != nil {
		return err
	}
	if dir, err := e.store.VolumeDir(name); err == nil {
		_ = archive.ForceRemoveAll(filepath.Dir(dir))
	}
	return nil
}

// Exec creates and starts a new exec session inside a running container.
func (e *Engine) Exec(containerRef string, req apitypes.ExecRequest) (model.PTYSessionInfo, error) {
	if len(req.Cmd) == 0 {
		return model.PTYSessionInfo{}, fmt.Errorf("exec requires a command")
	}
	e.mu.Lock()
	c, err := e.findContainerLocked(containerRef)
	if err != nil {
		e.mu.Unlock()
		return model.PTYSessionInfo{}, err
	}
	run := e.runs[c.ID]
	if c.State != "running" || run == nil || run.proc == nil {
		e.mu.Unlock()
		return model.PTYSessionInfo{}, fmt.Errorf("container %s is not running", c.Name)
	}
	select {
	case <-run.proc.done:
		e.mu.Unlock()
		return model.PTYSessionInfo{}, fmt.Errorf("container %s is not running", c.Name)
	default:
	}
	rootfs, err := e.store.ContainerRootfs(c.ID)
	if err != nil {
		e.mu.Unlock()
		return model.PTYSessionInfo{}, err
	}
	userSpec := req.User
	if userSpec == "" {
		userSpec = c.User
	}
	uinfo, err := resolveUser(rootfs, userSpec)
	if err != nil {
		e.mu.Unlock()
		return model.PTYSessionInfo{}, err
	}
	workdir := req.Workdir
	if workdir == "" {
		workdir = c.Workdir
	}
	if workdir == "" {
		workdir = "/"
	}
	if !strings.HasPrefix(workdir, "/") {
		workdir = "/" + workdir
	}
	workdir = path.Clean(workdir)
	env := mergeEnv(c.Env, req.Env)
	if req.Tty && !envHas(env, "TERM") {
		env = envSet(env, "TERM", "xterm-256color")
	}
	binds, err := e.injectedBinds(c)
	if err != nil {
		e.mu.Unlock()
		return model.PTYSessionInfo{}, err
	}
	execArgs, err := resolveExecArgs(rootfs, workdir, env, append([]string(nil), req.Cmd...))
	if err != nil {
		e.mu.Unlock()
		return model.PTYSessionInfo{}, err
	}
	spec := proot.Spec{
		Rootfs:    rootfs,
		Workdir:   workdir,
		UID:       uinfo.uid,
		GID:       uinfo.gid,
		Env:       env,
		Args:      execArgs,
		Binds:     binds,
		Tty:       req.Tty,
		OpenStdin: req.OpenStdin || req.Tty,
	}
	sid := newID(16)
	info := model.PTYSessionInfo{
		ID:          sid,
		ContainerID: c.ID,
		Title:       strings.Join(req.Cmd, " "),
		Command:     strings.Join(req.Cmd, " "),
		Running:     true,
		Cols:        80,
		Rows:        24,
		CreatedAt:   time.Now().UTC().Format(time.RFC3339),
	}
	if info.Title == "" {
		info.Title = "exec"
	}
	mp, err := startManaged(e.rt, sid, spec, "", func(code int) {
		e.handleSessionExit(sid, code)
	})
	if err != nil {
		e.mu.Unlock()
		return model.PTYSessionInfo{}, err
	}
	sp := &sessionProc{info: info, proc: mp, hub: mp.hub}
	e.sessions[sid] = sp
	e.mu.Unlock()
	return info, nil
}

func (e *Engine) handleSessionExit(id string, code int) {
	e.mu.Lock()
	if sp, ok := e.sessions[id]; ok {
		sp.info.Running = false
		sp.info.ExitCode = code
	}
	e.mu.Unlock()
}

func (e *Engine) ListSessions() []model.PTYSessionInfo {
	e.mu.Lock()
	defer e.mu.Unlock()
	out := make([]model.PTYSessionInfo, 0, len(e.sessions))
	for _, sp := range e.sessions {
		out = append(out, sp.info)
	}
	return out
}

func (e *Engine) GetSession(id string) (model.PTYSessionInfo, error) {
	e.mu.Lock()
	defer e.mu.Unlock()
	sp, ok := e.sessions[id]
	if !ok {
		return model.PTYSessionInfo{}, fmt.Errorf("No such session: %s", id)
	}
	return sp.info, nil
}

// AttachSession returns a stream for an exec session.
func (e *Engine) AttachSession(id string) (*Stream, error) {
	e.mu.Lock()
	defer e.mu.Unlock()
	sp, ok := e.sessions[id]
	if !ok {
		return nil, fmt.Errorf("No such session: %s", id)
	}
	return &Stream{Hub: sp.hub, proc: sp.proc}, nil
}

// KillSession terminates an exec session and removes it from the session list.
func (e *Engine) KillSession(id string) error {
	e.mu.Lock()
	sp, ok := e.sessions[id]
	if !ok {
		e.mu.Unlock()
		return fmt.Errorf("No such session: %s", id)
	}
	proc := sp.proc
	delete(e.sessions, id)
	e.mu.Unlock()
	if proc != nil {
		_ = proc.Kill()
		select {
		case <-proc.done:
		case <-time.After(2 * time.Second):
		}
	}
	return nil
}


