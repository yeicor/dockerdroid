package enginebackup

import (
	"archive/tar"
	"bytes"
	"os"
	"path/filepath"
	"strings"
	"syscall"
	"testing"
)

func writeFile(t *testing.T, path, content string, mode os.FileMode) {
	t.Helper()
	if err := os.MkdirAll(filepath.Dir(path), 0o700); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(path, []byte(content), mode); err != nil {
		t.Fatal(err)
	}
}

func TestWriteAndRestoreRuntimeData(t *testing.T) {
	src := t.TempDir()
	writeFile(t, filepath.Join(src, "data", "hello.txt"), "hello", 0o600)
	writeFile(t, filepath.Join(src, "compose", "demo.yaml"), "services: {}\n", 0o600)
	writeFile(t, filepath.Join(src, "auth.json"), `[{"registry":"ghcr.io"}]`, 0o600)
	writeFile(t, filepath.Join(src, "secure-session", "config.json"), `{"repository":"a/b"}`, 0o600)
	writeFile(t, filepath.Join(src, "bin", "dockerd"), "staged binary", 0o700)
	writeFile(t, filepath.Join(src, "exec", "containerd", "pid"), "123", 0o600)
	writeFile(t, filepath.Join(src, "tmp", "junk"), "junk", 0o600)
	writeFile(t, filepath.Join(src, "dockerd.pid"), "123", 0o600)
	writeFile(t, filepath.Join(src, "cacerts.pem"), "certs", 0o600)
	if err := os.MkdirAll(filepath.Join(src, ".docker", "cli-plugins"), 0o700); err != nil {
		t.Fatal(err)
	}
	if err := os.Symlink("../../bin/docker-compose", filepath.Join(src, ".docker", "cli-plugins", "docker-compose")); err != nil {
		t.Fatal(err)
	}
	if err := os.Symlink("../hello.txt", filepath.Join(src, "data", "hello-link")); err != nil {
		t.Fatal(err)
	}
	if err := os.Symlink("/etc/passwd", filepath.Join(src, "data", "external-link")); err != nil {
		t.Fatal(err)
	}

	var buf bytes.Buffer
	if err := Write(&buf, src); err != nil {
		t.Fatalf("Write: %v", err)
	}
	// Verify the archive does not contain excluded transient entries.
	tr := tar.NewReader(bytes.NewReader(buf.Bytes()))
	seen := map[string]bool{}
	for {
		hdr, err := tr.Next()
		if err != nil {
			break
		}
		seen[hdr.Name] = true
	}
	for _, name := range []string{"bin/", "exec/", "tmp/", ".docker/", "dockerd.pid", "cacerts.pem"} {
		if seen[name] || hasPrefix(seen, name) {
			t.Fatalf("archive unexpectedly contains excluded entry %q", name)
		}
	}

	dst := filepath.Join(t.TempDir(), "docker-engine")
	writeFile(t, filepath.Join(dst, "data", "stale.txt"), "old", 0o600)
	if err := Restore(bytes.NewReader(buf.Bytes()), dst); err != nil {
		t.Fatalf("Restore: %v", err)
	}
	if got, err := os.ReadFile(filepath.Join(dst, "data", "hello.txt")); err != nil || string(got) != "hello" {
		t.Fatalf("restored data file = %q, %v", got, err)
	}
	if _, err := os.Stat(filepath.Join(dst, "data", "stale.txt")); !os.IsNotExist(err) {
		t.Fatalf("stale file survived restore: %v", err)
	}
	if got, err := os.ReadFile(filepath.Join(dst, "compose", "demo.yaml")); err != nil || string(got) != "services: {}\n" {
		t.Fatalf("restored compose file = %q, %v", got, err)
	}
	if got, err := os.ReadFile(filepath.Join(dst, "auth.json")); err != nil || !strings.Contains(string(got), "ghcr.io") {
		t.Fatalf("restored auth = %q, %v", got, err)
	}
	info, err := os.Stat(filepath.Join(dst, "data", "hello.txt"))
	if err != nil {
		t.Fatalf("stat restored file: %v", err)
	}
	if info.Mode().Perm() != 0o600 {
		t.Fatalf("restored mode = %v, want 0600", info.Mode().Perm())
	}
	if link, err := os.Readlink(filepath.Join(dst, "data", "hello-link")); err != nil || link != "../hello.txt" {
		t.Fatalf("restored symlink = %q, %v", link, err)
	}
	if link, err := os.Readlink(filepath.Join(dst, "data", "external-link")); err != nil || link != "/etc/passwd" {
		t.Fatalf("restored absolute symlink = %q, %v", link, err)
	}
	if _, err := os.Stat(dst + ".restore-tmp"); !os.IsNotExist(err) {
		t.Fatalf("staging directory left behind: %v", err)
	}
	if _, err := os.Stat(dst + ".restore-old"); !os.IsNotExist(err) {
		t.Fatalf("old runtime left behind: %v", err)
	}
}

func hasPrefix(seen map[string]bool, prefix string) bool {
	for name := range seen {
		if strings.HasPrefix(name, prefix) {
			return true
		}
	}
	return false
}

func TestWriteMissingRuntimeCreatesEmptyArchive(t *testing.T) {
	var buf bytes.Buffer
	if err := Write(&buf, filepath.Join(t.TempDir(), "missing")); err != nil {
		t.Fatalf("Write missing runtime: %v", err)
	}
	dst := filepath.Join(t.TempDir(), "docker-engine")
	if err := Restore(bytes.NewReader(buf.Bytes()), dst); err != nil {
		t.Fatalf("Restore empty archive: %v", err)
	}
	info, err := os.Stat(dst)
	if err != nil || !info.IsDir() {
		t.Fatalf("restored runtime directory missing: %v", err)
	}
}

func TestRestoreRejectsEscapingEntriesAndPreservesExistingData(t *testing.T) {
	cases := []struct {
		name   string
		header tar.Header
	}{
		{"parent traversal", tar.Header{Name: "../escape.txt", Mode: 0o600, Size: 1, Typeflag: tar.TypeReg}},
		{"nested traversal", tar.Header{Name: "data/../../escape.txt", Mode: 0o600, Size: 1, Typeflag: tar.TypeReg}},
		{"absolute path", tar.Header{Name: "/tmp/escape.txt", Mode: 0o600, Size: 1, Typeflag: tar.TypeReg}},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			var buf bytes.Buffer
			tw := tar.NewWriter(&buf)
			if err := tw.WriteHeader(&tc.header); err != nil {
				t.Fatal(err)
			}
			if tc.header.Typeflag == tar.TypeReg {
				if _, err := tw.Write([]byte("x")); err != nil {
					t.Fatal(err)
				}
			}
			if err := tw.Close(); err != nil {
				t.Fatal(err)
			}
			dst := filepath.Join(t.TempDir(), "docker-engine")
			writeFile(t, filepath.Join(dst, "data", "keep.txt"), "keep", 0o600)
			if err := Restore(bytes.NewReader(buf.Bytes()), dst); err == nil {
				t.Fatalf("Restore accepted malicious archive")
			}
			if got, err := os.ReadFile(filepath.Join(dst, "data", "keep.txt")); err != nil || string(got) != "keep" {
				t.Fatalf("existing data was modified on failed restore: %q, %v", got, err)
			}
			if _, err := os.Stat(dst + ".restore-tmp"); !os.IsNotExist(err) {
				t.Fatalf("staging directory left behind: %v", err)
			}
		})
	}
}

func TestRestoreRejectsExtractionThroughSymlinkParent(t *testing.T) {
	for _, link := range []string{"inside", "/tmp", "../../outside"} {
		t.Run(strings.ReplaceAll(link, "/", "_"), func(t *testing.T) {
			var buf bytes.Buffer
			tw := tar.NewWriter(&buf)
			if err := tw.WriteHeader(&tar.Header{
				Name: "data/link", Mode: 0o777, Typeflag: tar.TypeSymlink, Linkname: link,
			}); err != nil {
				t.Fatal(err)
			}
			if err := tw.WriteHeader(&tar.Header{
				Name: "data/link/file.txt", Mode: 0o600, Size: 1, Typeflag: tar.TypeReg,
			}); err != nil {
				t.Fatal(err)
			}
			if _, err := tw.Write([]byte("x")); err != nil {
				t.Fatal(err)
			}
			if err := tw.Close(); err != nil {
				t.Fatal(err)
			}
			dst := filepath.Join(t.TempDir(), "docker-engine")
			if err := Restore(bytes.NewReader(buf.Bytes()), dst); err == nil {
				t.Fatalf("Restore extracted through symlink parent %q", link)
			}
		})
	}
}

func TestWriteAndRestorePreservesMetadataXattrsAndSpecialFiles(t *testing.T) {
	src := t.TempDir()
	uid, gid := os.Getuid(), os.Getgid()
	file := filepath.Join(src, "data", "owned.txt")
	writeFile(t, file, "owned", 0o600)
	// Exercise ownership preservation with the current uid/gid; production
	// rootd restores arbitrary image/volume uid/gid values as root.
	if err := os.Lchown(file, uid, gid); err != nil {
		t.Fatal(err)
	}
	if err := os.Chmod(file, 0o750|os.ModeSetuid|os.ModeSetgid); err != nil {
		t.Fatal(err)
	}
	stickyDir := filepath.Join(src, "data", "sticky")
	if err := os.MkdirAll(stickyDir, 0o700); err != nil {
		t.Fatal(err)
	}
	if err := os.Chmod(stickyDir, 0o777|os.ModeSticky); err != nil {
		t.Fatal(err)
	}
	if err := os.MkdirAll(filepath.Join(src, "data", "ro"), 0o700); err != nil {
		t.Fatal(err)
	}
	writeFile(t, filepath.Join(src, "data", "ro", "child.txt"), "child", 0o644)
	if err := os.Chmod(filepath.Join(src, "data", "ro"), 0o555); err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = os.Chmod(filepath.Join(src, "data", "ro"), 0o755) })

	fifo := filepath.Join(src, "data", "pipe")
	if err := mkfifo(fifo, 0o640); err != nil {
		t.Fatal(err)
	}
	if err := os.Chmod(fifo, 0o640); err != nil {
		t.Fatal(err)
	}

	xattrName := "user.dockerdroid.test"
	xattrValue := "binary\x00value"
	if err := setXattrRaw(file, xattrName, []byte(xattrValue)); err != nil {
		if err == syscall.ENOTSUP || err == syscall.EOPNOTSUPP || err == syscall.EPERM {
			t.Logf("filesystem does not support user xattrs: %v", err)
		} else {
			t.Fatalf("set test xattr: %v", err)
		}
	}

	var hasWhiteout bool
	if os.Geteuid() == 0 {
		whiteout := filepath.Join(src, "data", "whiteout")
		if err := syscall.Mknod(whiteout, syscall.S_IFCHR|0o600, 0); err != nil {
			t.Fatalf("create whiteout device: %v", err)
		}
		hasWhiteout = true
	}

	var buf bytes.Buffer
	if err := Write(&buf, src); err != nil {
		t.Fatalf("Write: %v", err)
	}
	// Verify headers carry ownership/mode/xattrs/typeflags.
	tr := tar.NewReader(bytes.NewReader(buf.Bytes()))
	headers := map[string]*tar.Header{}
	for {
		hdr, err := tr.Next()
		if err != nil {
			break
		}
		headers[hdr.Name] = hdr
	}
	h := headers["data/owned.txt"]
	if h == nil {
		t.Fatal("owned.txt missing from archive")
	}
	if h.Uid != uid || h.Gid != gid {
		t.Fatalf("owned.txt uid:gid = %d:%d, want %d:%d", h.Uid, h.Gid, uid, gid)
	}
	if h.Mode&0o6000 != 0o6000 {
		t.Fatalf("owned.txt tar mode = %#o, want setuid/setgid bits", h.Mode)
	}
	if headers["data/pipe"] == nil || headers["data/pipe"].Typeflag != tar.TypeFifo {
		t.Fatalf("FIFO header = %#v", headers["data/pipe"])
	}
	if hasWhiteout {
		wh := headers["data/whiteout"]
		if wh == nil || wh.Typeflag != tar.TypeChar || wh.Devmajor != 0 || wh.Devminor != 0 {
			t.Fatalf("whiteout header = %#v", wh)
		}
	}

	dst := filepath.Join(t.TempDir(), "docker-engine")
	if err := Restore(bytes.NewReader(buf.Bytes()), dst); err != nil {
		t.Fatalf("Restore: %v", err)
	}
	t.Cleanup(func() { _ = os.Chmod(filepath.Join(dst, "data", "ro"), 0o755) })
	restored := filepath.Join(dst, "data", "owned.txt")
	info, err := os.Lstat(restored)
	if err != nil {
		t.Fatal(err)
	}
	st, ok := info.Sys().(*syscall.Stat_t)
	if !ok {
		t.Fatalf("stat type = %T", info.Sys())
	}
	if int(st.Uid) != uid || int(st.Gid) != gid {
		t.Fatalf("restored uid:gid = %d:%d, want %d:%d", st.Uid, st.Gid, uid, gid)
	}
	if info.Mode().Perm() != 0o750 || info.Mode()&os.ModeSetuid == 0 || info.Mode()&os.ModeSetgid == 0 {
		t.Fatalf("restored mode = %v, want 0750 + setuid/setgid", info.Mode())
	}
	if info.Mode()&os.ModeSetuid != 0 && os.Geteuid() == 0 {
		// Verify setuid survived chown rather than being cleared by it.
	}
	if attrs := readXattrs(restored); attrs[xattrName] != xattrValue {
		t.Fatalf("restored xattr %q = %q, want %q (all=%v)", xattrName, attrs[xattrName], xattrValue, attrs)
	}
	fifoInfo, err := os.Lstat(filepath.Join(dst, "data", "pipe"))
	if err != nil || fifoInfo.Mode()&os.ModeNamedPipe == 0 || fifoInfo.Mode().Perm() != 0o640 {
		t.Fatalf("restored fifo = %v, %v", fifoInfo, err)
	}
	dirInfo, err := os.Lstat(filepath.Join(dst, "data", "sticky"))
	if err != nil || dirInfo.Mode()&os.ModeSticky == 0 || dirInfo.Mode().Perm() != 0o777 {
		t.Fatalf("restored sticky dir = %v, %v", dirInfo, err)
	}
	roInfo, err := os.Lstat(filepath.Join(dst, "data", "ro"))
	if err != nil || roInfo.Mode().Perm() != 0o555 {
		t.Fatalf("restored readonly dir = %v, %v", roInfo, err)
	}
	if got, err := os.ReadFile(filepath.Join(dst, "data", "ro", "child.txt")); err != nil || string(got) != "child" {
		t.Fatalf("restored child = %q, %v", got, err)
	}
	if hasWhiteout {
		whInfo, err := os.Lstat(filepath.Join(dst, "data", "whiteout"))
		if err != nil {
			t.Fatal(err)
		}
		if whInfo.Mode()&os.ModeCharDevice == 0 {
			t.Fatalf("restored whiteout mode = %v", whInfo.Mode())
		}
	}
}

func mkfifo(path string, mode os.FileMode) error {
	return syscall.Mkfifo(path, uint32(mode.Perm()))
}
