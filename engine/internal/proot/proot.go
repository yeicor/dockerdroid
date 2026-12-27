// Package proot builds and executes PRoot commands. PRoot provides the
// user-space rootfs mapping used by the engine; there is no CPU emulation and
// only native ARM64 guest binaries may be executed.
package proot

import (
	"fmt"
	"io"
	"os"
	"os/exec"
	"path/filepath"
	"sort"
	"strings"
	"syscall"

	"github.com/creack/pty"
	"golang.org/x/sys/unix"

	"dockerdroid/engine/internal/model"
)

// Runtime describes the location of the Termux PRoot ARM64 binaries extracted
// into the Android app's private files directory.
type Runtime struct {
	ProotPath      string
	LoaderPath     string
	Loader32Path   string
	LibDir         string
	TmpDir         string
	DisableSeccomp bool
}

// DefaultRuntime lays out the paths used by the Android app.
func DefaultRuntime(runtimeDir, tmpDir string) *Runtime {
	return &Runtime{
		ProotPath:      filepath.Join(runtimeDir, "proot"),
		LoaderPath:     filepath.Join(runtimeDir, "loader"),
		Loader32Path:   filepath.Join(runtimeDir, "loader32"),
		LibDir:         filepath.Join(runtimeDir, "lib"),
		TmpDir:         tmpDir,
		DisableSeccomp: true,
	}
}

// Validate checks that all runtime files needed by PRoot exist.
func (r *Runtime) Validate() error {
	if r == nil {
		return fmt.Errorf("proot runtime is not configured")
	}
	var missing []string
	check := func(path string) {
		if path == "" {
			missing = append(missing, "(empty path)")
			return
		}
		fi, err := os.Stat(path)
		if err != nil {
			missing = append(missing, path)
			return
		}
		if fi.IsDir() {
			missing = append(missing, path+" (is a directory)")
		}
	}
	check(r.ProotPath)
	check(r.LoaderPath)
	check(r.Loader32Path)
	if r.LibDir == "" {
		missing = append(missing, "(empty lib dir)")
	} else {
		for _, name := range []string{"libtalloc.so.2", "libandroid-shmem.so"} {
			check(filepath.Join(r.LibDir, name))
		}
	}
	if len(missing) > 0 {
		return fmt.Errorf("missing PRoot runtime files: %s", strings.Join(missing, ", "))
	}
	return nil
}

type Spec struct {
	Rootfs    string
	Workdir   string
	UID       int
	GID       int
	Env       []string
	Args      []string
	Binds     []model.Bind
	Tty       bool
	OpenStdin bool
}

// Argv builds the complete proot argument vector (excluding argv[0]).
func (r *Runtime) Argv(spec Spec) ([]string, error) {
	if r == nil || r.ProotPath == "" {
		return nil, fmt.Errorf("proot runtime is not configured")
	}
	if spec.Rootfs == "" {
		return nil, fmt.Errorf("empty rootfs")
	}
	if len(spec.Args) == 0 || spec.Args[0] == "" {
		return nil, fmt.Errorf("empty command")
	}
	rootfs, err := filepath.Abs(spec.Rootfs)
	if err != nil {
		return nil, err
	}
	workdir := spec.Workdir
	if workdir == "" {
		workdir = "/"
	}
	if !strings.HasPrefix(workdir, "/") {
		workdir = "/" + workdir
	}
	args := []string{
		"--kill-on-exit",
		"--link2symlink",
		"--sysvipc",
		"-L",
	}
	if spec.UID == 0 && spec.GID == 0 {
		args = append(args, "-0")
	} else {
		args = append(args, fmt.Sprintf("--change-id=%d:%d", spec.UID, spec.GID))
	}
	args = append(args,
		"--rootfs="+rootfs,
		"--cwd="+workdir,
		"--bind=/dev",
		"--bind=/proc",
		"--bind=/sys",
		"--bind=/dev/urandom:/dev/random",
	)
	for _, b := range spec.Binds {
		if b.HostPath == "" || b.GuestPath == "" {
			continue
		}
		args = append(args, "--bind="+b.HostPath+":"+b.GuestPath)
	}
	args = append(args, spec.Args...)
	return args, nil
}

func envMap(env []string) (map[string]string, []string) {
	m := map[string]string{}
	var order []string
	for _, e := range env {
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
	return m, order
}

func envFromMap(m map[string]string, order []string) []string {
	seen := map[string]bool{}
	out := make([]string, 0, len(m)+8)
	for _, k := range order {
		if v, ok := m[k]; ok && !seen[k] {
			out = append(out, k+"="+v)
			seen[k] = true
		}
	}
	// Add any keys that were injected directly into the map after the
	// original ordering was recorded.
	var extra []string
	for k := range m {
		if !seen[k] && k != "LD_LIBRARY_PATH" {
			extra = append(extra, k)
		}
	}
	sort.Strings(extra)
	for _, k := range extra {
		out = append(out, k+"="+m[k])
		seen[k] = true
	}
	if !seen["LD_LIBRARY_PATH"] {
		if v, ok := m["LD_LIBRARY_PATH"]; ok {
			out = append(out, "LD_LIBRARY_PATH="+v)
		}
	}
	return out
}

// Env computes the environment passed to the PRoot process. PRoot's own
// runtime variables are always authoritative. The bundled proot/libtalloc/
// libandroid-shmem ELFs have DT_RUNPATH rewritten to $ORIGIN-relative paths
// (see scripts/fetch-assets.sh), so the Android linker resolves them from
// runtime/lib without relying on LD_LIBRARY_PATH. LD_LIBRARY_PATH is still
// prefixed with the library directory as a fallback while preserving any
// container entries.
func (r *Runtime) Env(containerEnv []string) []string {
	m, _ := envMap(containerEnv)
	libPath := ""
	if r != nil {
		libPath = r.LibDir
	}
	if old := m["LD_LIBRARY_PATH"]; old != "" {
		if libPath != "" {
			m["LD_LIBRARY_PATH"] = libPath + ":" + old
		}
	} else if libPath != "" {
		m["LD_LIBRARY_PATH"] = libPath
	}
	if r != nil {
		m["PROOT_LOADER"] = r.LoaderPath
		m["PROOT_LOADER_32"] = r.Loader32Path
		m["PROOT_TMP_DIR"] = r.TmpDir
		if r.DisableSeccomp {
			m["PROOT_NO_SECCOMP"] = "1"
		} else {
			delete(m, "PROOT_NO_SECCOMP")
		}
	}
	// Build deterministic output: container env order first, then injected
	// variables sorted. Ensure added keys (PROOT_*, LD_LIBRARY_PATH) appear.
	_, order := envMap(containerEnv)
	var out []string
	seen := map[string]bool{}
	for _, k := range order {
		if v, ok := m[k]; ok && !seen[k] {
			out = append(out, k+"="+v)
			seen[k] = true
		}
	}
	var rest []string
	for k := range m {
		if !seen[k] {
			rest = append(rest, k)
		}
	}
	sort.Strings(rest)
	for _, k := range rest {
		out = append(out, k+"="+m[k])
	}
	return out
}

// Proc is a started PRoot guest process.
type Proc struct {
	Cmd    *exec.Cmd
	Master *os.File // PTY master, non-nil when spec.Tty is true
	Stdout io.ReadCloser
	Stderr io.ReadCloser
	Stdin  io.WriteCloser
	Tty    bool
}

// Start launches the process. It does not tie the process lifetime to any
// request context; callers manage stopping via Signal/Kill.
func (r *Runtime) Start(spec Spec) (*Proc, error) {
	if err := r.Validate(); err != nil {
		return nil, err
	}
	argv, err := r.Argv(spec)
	if err != nil {
		return nil, err
	}
	if err := os.MkdirAll(r.TmpDir, 0700); err != nil {
		return nil, fmt.Errorf("create PRoot tmp dir: %w", err)
	}
	cmd := exec.Command(r.ProotPath, argv...)
	cmd.Env = r.Env(spec.Env)

	if spec.Tty {
		ws := &pty.Winsize{Rows: 24, Cols: 80}
		ptmx, err := pty.StartWithSize(cmd, ws)
		if err != nil {
			return nil, err
		}
		return &Proc{Cmd: cmd, Master: ptmx, Tty: true}, nil
	}

	outR, outW, err := os.Pipe()
	if err != nil {
		return nil, err
	}
	errR, errW, err := os.Pipe()
	if err != nil {
		outR.Close()
		outW.Close()
		return nil, err
	}
	cmd.Stdout = outW
	cmd.Stderr = errW
	var inW *os.File
	if spec.OpenStdin {
		inR, w, err := os.Pipe()
		if err != nil {
			outR.Close()
			outW.Close()
			errR.Close()
			errW.Close()
			return nil, err
		}
		cmd.Stdin = inR
		inW = w
		defer inR.Close()
	}
	cmd.SysProcAttr = &syscall.SysProcAttr{Setpgid: true}
	if err := cmd.Start(); err != nil {
		outR.Close()
		outW.Close()
		errR.Close()
		errW.Close()
		if inW != nil {
			inW.Close()
		}
		return nil, err
	}
	outW.Close()
	errW.Close()
	if inW == nil {
		return &Proc{Cmd: cmd, Stdout: outR, Stderr: errR, Tty: false}, nil
	}
	return &Proc{Cmd: cmd, Stdout: outR, Stderr: errR, Stdin: inW, Tty: false}, nil
}

func (p *Proc) SetSize(cols, rows int) error {
	if p == nil || p.Master == nil {
		return fmt.Errorf("not a TTY process")
	}
	if cols <= 0 || rows <= 0 {
		return nil
	}
	return pty.Setsize(p.Master, &pty.Winsize{Cols: uint16(cols), Rows: uint16(rows)})
}

// Signal delivers sig to the process group led by the PRoot process.
func (p *Proc) Signal(sig syscall.Signal) error {
	if p == nil || p.Cmd == nil || p.Cmd.Process == nil {
		return fmt.Errorf("process not started")
	}
	pid := p.Cmd.Process.Pid
	if err := unix.Kill(-pid, sig); err != nil {
		if err2 := p.Cmd.Process.Signal(sig); err2 != nil {
			return err
		}
	}
	return nil
}

func (p *Proc) Kill() error {
	if p == nil || p.Cmd == nil || p.Cmd.Process == nil {
		return nil
	}
	pid := p.Cmd.Process.Pid
	if err := unix.Kill(-pid, syscall.SIGKILL); err != nil {
		return p.Cmd.Process.Kill()
	}
	return nil
}

// ExitCode extracts a shell-style exit code from cmd.Wait()'s error.
func ExitCode(err error) int {
	if err == nil {
		return 0
	}
	if ee, ok := err.(*exec.ExitError); ok {
		if ws, ok := ee.Sys().(syscall.WaitStatus); ok {
			if ws.Signaled() {
				return 128 + int(ws.Signal())
			}
			return ws.ExitStatus()
		}
		if code := ee.ExitCode(); code >= 0 {
			return code
		}
	}
	return 1
}
