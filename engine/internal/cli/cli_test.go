package cli_test

import (
	"context"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"dockerdroid/engine/internal/api"
	"dockerdroid/engine/internal/cli"
	"dockerdroid/engine/internal/testutil"
)

func captureRun(t *testing.T, args ...string) (int, string, string) {
	t.Helper()
	outF, err := os.CreateTemp(t.TempDir(), "stdout-*")
	if err != nil {
		t.Fatal(err)
	}
	errF, err := os.CreateTemp(t.TempDir(), "stderr-*")
	if err != nil {
		t.Fatal(err)
	}
	oldOut, oldErr := os.Stdout, os.Stderr
	os.Stdout, os.Stderr = outF, errF
	code := cli.Run(args)
	os.Stdout, os.Stderr = oldOut, oldErr
	outF.Close()
	errF.Close()
	out, _ := os.ReadFile(outF.Name())
	errOut, _ := os.ReadFile(errF.Name())
	return code, string(out), string(errOut)
}

func TestCLIEndToEnd(t *testing.T) {
	eng, _, dir := testutil.TempEngine(t)
	sock := filepath.Join(dir, "docker.sock")
	srv, err := api.Start(eng, api.Options{
		TCPAddr:    "127.0.0.1:0",
		UnixSocket: sock,
		Token:      "test-token",
		DataDir:    eng.DataDir(),
	})
	if err != nil {
		t.Fatalf("start api: %v", err)
	}
	defer srv.Close(context.Background())
	t.Setenv("DOCKER_HOST", "unix://"+sock)
	t.Setenv("DOCKERDROID_TOKEN", "")
	t.Setenv("DOCKERDROID_DATA", "")
	t.Setenv("DOCKERDROID_PARENT_CONTAINER", "")

	testutil.BuildTestImage(t, eng, "FROM scratch\nCMD [\"/bin/sh\", \"-c\", \"echo cli-run-ok; echo cli-err >&2; exit 5\"]\n", nil)

	code, out, errOut := captureRun(t, "run", "--rm", "test/image:latest")
	if code != 5 {
		t.Fatalf("run exit = %d, stdout=%q stderr=%q", code, out, errOut)
	}
	if !strings.Contains(out, "cli-run-ok") {
		t.Fatalf("run stdout = %q", out)
	}
	if !strings.Contains(errOut, "cli-err") {
		t.Fatalf("run stderr = %q", errOut)
	}
	deadline := time.Now().Add(2 * time.Second)
	for time.Now().Before(deadline) {
		if len(eng.ListContainers(true)) == 0 {
			break
		}
		time.Sleep(20 * time.Millisecond)
	}
	if n := len(eng.ListContainers(true)); n != 0 {
		t.Fatalf("auto-remove left %d containers", n)
	}

	code, out, errOut = captureRun(t, "images")
	if code != 0 || !strings.Contains(out, "test/image") || !strings.Contains(out, "latest") {
		t.Fatalf("images: code=%d out=%q err=%q", code, out, errOut)
	}
	code, out, errOut = captureRun(t, "inspect", "test/image:latest")
	if code != 0 || !strings.Contains(out, `"Architecture": "arm64"`) || !strings.Contains(out, "DockerDroid") {
		t.Fatalf("inspect image: code=%d out=%q err=%q", code, out, errOut)
	}

	// Detached run with custom command and logs.
	code, out, errOut = captureRun(t, "run", "-d", "--name", "bg", "test/image:latest")
	if code != 0 {
		t.Fatalf("run -d: code=%d out=%q err=%q", code, out, errOut)
	}
	id := strings.TrimSpace(out)
	if len(id) != 64 {
		t.Fatalf("run -d ID = %q", id)
	}
	// Wait for bg to finish so logs contain output.
	time.Sleep(150 * time.Millisecond)
	code, out, errOut = captureRun(t, "logs", "bg")
	if code != 0 || !strings.Contains(out, "cli-run-ok") || !strings.Contains(out, "cli-err") {
		t.Fatalf("logs: code=%d out=%q err=%q", code, out, errOut)
	}
	code, out, errOut = captureRun(t, "ps", "-a", "--format", "{{.Names}} {{.State}} {{.ExitCode}}")
	if code != 0 || !strings.Contains(out, "bg exited 5") {
		t.Fatalf("ps: code=%d out=%q err=%q", code, out, errOut)
	}
	code, out, errOut = captureRun(t, "rm", "bg")
	if code != 0 || !strings.Contains(out, "bg") {
		t.Fatalf("rm: code=%d out=%q err=%q", code, out, errOut)
	}

	// Long-running container with exec and stop.
	code, out, errOut = captureRun(t, "run", "-d", "--name", "long", "test/image:latest", "/bin/sh", "-c", "sleep 30")
	if code != 0 {
		t.Fatalf("run long: code=%d out=%q err=%q", code, out, errOut)
	}
	code, out, errOut = captureRun(t, "exec", "long", "/bin/sh", "-c", "echo exec-ok")
	if code != 0 || !strings.Contains(out, "exec-ok") {
		t.Fatalf("exec: code=%d out=%q err=%q", code, out, errOut)
	}
	code, out, errOut = captureRun(t, "stop", "long")
	if code != 0 || !strings.Contains(out, "long") {
		t.Fatalf("stop: code=%d out=%q err=%q", code, out, errOut)
	}
	code, out, errOut = captureRun(t, "rm", "long")
	if code != 0 {
		t.Fatalf("rm long: code=%d out=%q err=%q", code, out, errOut)
	}

	// Platform rejection.
	code, out, errOut = captureRun(t, "run", "--platform", "linux/amd64", "alpine:latest")
	if code == 0 || !strings.Contains(errOut, "native linux/arm64") || !strings.Contains(errOut, "no emulation") {
		t.Fatalf("platform reject: code=%d out=%q err=%q", code, out, errOut)
	}

	// Build through CLI.
	ctxDir := t.TempDir()
	if err := os.WriteFile(filepath.Join(ctxDir, "Dockerfile"), []byte("FROM scratch\nCOPY sh /bin/sh\nCOPY hi.txt /hi.txt\nCMD [\"/bin/sh\", \"-c\", \"echo built-run-ok\"]\n"), 0644); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(ctxDir, "hi.txt"), []byte("hi-from-build\n"), 0644); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(ctxDir, "sh"), []byte("#!/bin/sh\n"), 0755); err != nil {
		t.Fatal(err)
	}
	code, out, errOut = captureRun(t, "build", "-t", "cli/built:latest", ctxDir)
	if code != 0 || !strings.Contains(out, "Successfully tagged cli/built:latest") {
		t.Fatalf("build: code=%d out=%q err=%q", code, out, errOut)
	}
	code, out, errOut = captureRun(t, "images", "-q")
	if code != 0 || len(strings.Fields(out)) < 2 {
		t.Fatalf("images -q: code=%d out=%q err=%q", code, out, errOut)
	}
	code, out, errOut = captureRun(t, "run", "--rm", "cli/built:latest")
	if code != 0 || !strings.Contains(out, "built-run-ok") {
		t.Fatalf("run built: code=%d out=%q err=%q", code, out, errOut)
	}

	// Volumes.
	code, out, errOut = captureRun(t, "volume", "create", "testvol")
	if code != 0 || strings.TrimSpace(out) != "testvol" {
		t.Fatalf("volume create: code=%d out=%q err=%q", code, out, errOut)
	}
	code, out, errOut = captureRun(t, "volume", "ls")
	if code != 0 || !strings.Contains(out, "testvol") {
		t.Fatalf("volume ls: code=%d out=%q err=%q", code, out, errOut)
	}
	code, out, errOut = captureRun(t, "volume", "rm", "testvol")
	if code != 0 {
		t.Fatalf("volume rm: code=%d out=%q err=%q", code, out, errOut)
	}

	// Info and version.
	code, out, errOut = captureRun(t, "info")
	if code != 0 || !strings.Contains(out, "Native Docker:      supported=false") || !strings.Contains(out, "CONFIG_PID_NS") {
		t.Fatalf("info: code=%d out=%q err=%q", code, out, errOut)
	}
	code, out, errOut = captureRun(t, "version")
	if code != 0 || !strings.Contains(out, "PRoot") || !strings.Contains(out, "Emulation:         false") {
		t.Fatalf("version: code=%d out=%q err=%q", code, out, errOut)
	}

	// Compose basic lifecycle.
	composeDir := t.TempDir()
	composeYaml := `services:
  web:
    image: test/image:latest
    command: "echo compose-hi"
    labels:
      custom.label: "1"
`
	if err := os.WriteFile(filepath.Join(composeDir, "compose.yaml"), []byte(composeYaml), 0644); err != nil {
		t.Fatal(err)
	}
	code, out, errOut = captureRun(t, "compose", "-f", filepath.Join(composeDir, "compose.yaml"), "up", "-d")
	if code != 0 || !strings.Contains(out, "Started") {
		t.Fatalf("compose up: code=%d out=%q err=%q", code, out, errOut)
	}
	time.Sleep(150 * time.Millisecond)
	code, out, errOut = captureRun(t, "compose", "-f", filepath.Join(composeDir, "compose.yaml"), "logs")
	if code != 0 || !strings.Contains(out, "compose-hi") {
		t.Fatalf("compose logs: code=%d out=%q err=%q", code, out, errOut)
	}
	code, out, errOut = captureRun(t, "compose", "-f", filepath.Join(composeDir, "compose.yaml"), "ps")
	if code != 0 || !strings.Contains(out, "web") {
		t.Fatalf("compose ps: code=%d out=%q err=%q", code, out, errOut)
	}
	code, out, errOut = captureRun(t, "compose", "-f", filepath.Join(composeDir, "compose.yaml"), "down")
	if code != 0 || !strings.Contains(out, "Removed") {
		t.Fatalf("compose down: code=%d out=%q err=%q", code, out, errOut)
	}
}
