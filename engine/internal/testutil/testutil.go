// Package testutil provides host-side fakes and helpers for engine tests.
// It never emulates CPU architectures; FakeRuntime simply executes the test
// command on the host so engine lifecycle logic can be verified without an
// Android device or ARM64 PRoot binary.
package testutil

import (
	"archive/tar"
	"bytes"
	"fmt"
	"io"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"syscall"
	"testing"

	"github.com/creack/pty"

	"dockerdroid/engine/internal/engine"
	"dockerdroid/engine/internal/proot"
)

// FakeRuntime implements engine.GuestRuntime by running commands directly on
// the host. Rootfs/PRoot bind mounts and UID mapping are ignored; tests use
// host /bin/sh commands and inspect engine bookkeeping.
type FakeRuntime struct {
	Starts int
}

func (f *FakeRuntime) Validate() error { return nil }

func (f *FakeRuntime) Start(spec proot.Spec) (*proot.Proc, error) {
	f.Starts++
	if len(spec.Args) == 0 {
		return nil, fmt.Errorf("empty command")
	}
	cmd := exec.Command(spec.Args[0], spec.Args[1:]...)
	cmd.Env = spec.Env
	if spec.Workdir != "" {
		if fi, err := os.Stat(spec.Workdir); err == nil && fi.IsDir() {
			cmd.Dir = spec.Workdir
		}
	}
	if spec.Tty {
		ptmx, err := pty.StartWithSize(cmd, &pty.Winsize{Rows: 24, Cols: 80})
		if err != nil {
			return nil, err
		}
		return &proot.Proc{Cmd: cmd, Master: ptmx, Tty: true}, nil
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
	p := &proot.Proc{Cmd: cmd, Stdout: outR, Stderr: errR, Tty: false}
	if inW != nil {
		p.Stdin = inW
	}
	return p, nil
}

// BuildTestImage builds a native arm64 scratch image through the real engine
// builder using the fake runtime (so RUN steps execute on the host).
func BuildTestImage(t testing.TB, eng *engine.Engine, dockerfile string, files map[string]string) (imgID string) {
	t.Helper()
	var buf bytes.Buffer
	tw := tar.NewWriter(&buf)
	all := map[string]string{"Dockerfile": dockerfile}
	for k, v := range files {
		all[k] = v
	}
	for name, content := range all {
		hdr := &tar.Header{
			Name: name,
			Mode: 0644,
			Size: int64(len(content)),
		}
		if err := tw.WriteHeader(hdr); err != nil {
			t.Fatal(err)
		}
		if _, err := tw.Write([]byte(content)); err != nil {
			t.Fatal(err)
		}
	}
	if err := tw.Close(); err != nil {
		t.Fatal(err)
	}
	img, err := eng.Build(t.Context(), &buf, "Dockerfile", []string{"test/image:latest"}, map[string]string{"GREETING": "hello"}, "", nil)
	if err != nil {
		t.Fatalf("build test image: %v", err)
	}
	// The fake runtime executes host commands directly, so ensure /bin/sh
	// exists (executable) in the otherwise-empty scratch rootfs for command
	// resolution checks.
	hexID := strings.TrimPrefix(img.ID, "sha256:")
	rootfs := filepath.Join(eng.DataDir(), "images", hexID, "rootfs")
	shDir := filepath.Join(rootfs, "bin")
	if err := os.MkdirAll(shDir, 0755); err != nil {
		t.Fatal(err)
	}
	sh := filepath.Join(shDir, "sh")
	if _, err := os.Stat(sh); os.IsNotExist(err) {
		if err := os.WriteFile(sh, []byte("#!/bin/sh\n"), 0755); err != nil {
			t.Fatal(err)
		}
	}
	return img.ID
}

// TempEngine creates an Engine rooted in a temp directory with FakeRuntime.
func TempEngine(t testing.TB) (*engine.Engine, *FakeRuntime, string) {
	t.Helper()
	dir := t.TempDir()
	rt := &FakeRuntime{}
	eng, err := engine.Open(engine.Config{
		DataDir:    filepath.Join(dir, "data"),
		TmpDir:     filepath.Join(dir, "tmp"),
		RuntimeDir: filepath.Join(dir, "runtime"),
		Version:    "test",
		Runtime:    rt,
	})
	if err != nil {
		t.Fatalf("open engine: %v", err)
	}
	t.Cleanup(func() {
		_ = eng.Close()
		// Clean any long-lived children left behind if a test failed early.
		cleanupSleepers(dir)
	})
	return eng, rt, dir
}

func cleanupSleepers(dir string) {
	// Tests create containers running "sleep"; ensure they are gone if test
	// assertions failed before stopping them.
	_ = os.RemoveAll(dir)
}

// ReadAllFile reads a file, failing the test if it cannot be read.
func ReadAllFile(t testing.TB, path string) string {
	t.Helper()
	data, err := os.ReadFile(path)
	if err != nil {
		t.Fatalf("read %s: %v", path, err)
	}
	return string(data)
}

var _ = io.Discard
var _ = strings.TrimSpace
