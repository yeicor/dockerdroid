package archive

import (
	"archive/tar"
	"bytes"
	"compress/gzip"
	"crypto/sha256"
	"encoding/hex"
	"os"
	"path/filepath"
	"testing"
	"time"
)

func makeLayer(t *testing.T, files map[string]string, remove []string) (string, string) {
	t.Helper()
	var buf bytes.Buffer
	tw := tar.NewWriter(&buf)
	for name, content := range files {
		hdr := &tar.Header{Name: name, Mode: 0644, Size: int64(len(content)), ModTime: time.Unix(1000, 0), Typeflag: tar.TypeReg}
		if len(content) == 0 && name[len(name)-1] == '/' {
			hdr.Typeflag = tar.TypeDir
			hdr.Mode = 0755
			hdr.Size = 0
		}
		if err := tw.WriteHeader(hdr); err != nil {
			t.Fatal(err)
		}
		if hdr.Typeflag == tar.TypeReg {
			if _, err := tw.Write([]byte(content)); err != nil {
				t.Fatal(err)
			}
		}
	}
	for _, r := range remove {
		hdr := &tar.Header{Name: r, Mode: 0644, Size: 0, Typeflag: tar.TypeReg}
		if err := tw.WriteHeader(hdr); err != nil {
			t.Fatal(err)
		}
	}
	if err := tw.Close(); err != nil {
		t.Fatal(err)
	}
	raw := buf.Bytes()
	sum := sha256.Sum256(raw)
	diffID := "sha256:" + hex.EncodeToString(sum[:])
	var gz bytes.Buffer
	gw := gzip.NewWriter(&gz)
	gw.Write(raw)
	gw.Close()
	p := filepath.Join(t.TempDir(), "layer.tar.gz")
	if err := os.WriteFile(p, gz.Bytes(), 0644); err != nil {
		t.Fatal(err)
	}
	return p, diffID
}

func TestApplyLayerWhiteoutsAndModes(t *testing.T) {
	root := t.TempDir()
	layer1, diff1 := makeLayer(t, map[string]string{
		"etc/":           "",
		"etc/os-release": "alpine\n",
		"old.txt":        "delete me",
		"dir/":           "",
		"dir/keep.txt":   "keep",
		"dir/gone.txt":   "gone",
		"link":           "",
	}, nil)
	if err := ApplyLayer(root, layer1, "application/vnd.oci.image.layer.v1.tar+gzip", diff1, nil); err != nil {
		t.Fatal(err)
	}
	layer2, diff2 := makeLayer(t, map[string]string{
		"etc/os-release":     "new\n",
		".wh.old.txt":        "",
		"dir/.wh.gone.txt":   "",
		"newdir/":            "",
		"newdir/hello.txt":   "hi",
	}, nil)
	if err := ApplyLayer(root, layer2, "application/vnd.oci.image.layer.v1.tar+gzip", diff2, nil); err != nil {
		t.Fatal(err)
	}
	if b, err := os.ReadFile(filepath.Join(root, "etc/os-release")); err != nil || string(b) != "new\n" {
		t.Fatalf("os-release = %q, %v", b, err)
	}
	if _, err := os.Stat(filepath.Join(root, "old.txt")); !os.IsNotExist(err) {
		t.Fatalf("old.txt should be removed, err=%v", err)
	}
	if _, err := os.Stat(filepath.Join(root, "dir/gone.txt")); !os.IsNotExist(err) {
		t.Fatalf("gone.txt should be removed, err=%v", err)
	}
	if b, err := os.ReadFile(filepath.Join(root, "dir/keep.txt")); err != nil || string(b) != "keep" {
		t.Fatalf("keep.txt = %q, %v", b, err)
	}
	if b, err := os.ReadFile(filepath.Join(root, "newdir/hello.txt")); err != nil || string(b) != "hi" {
		t.Fatalf("hello.txt = %q, %v", b, err)
	}
	if err := ApplyLayer(root, layer1, "application/vnd.oci.image.layer.v1.tar+gzip", "sha256:bad", nil); err == nil {
		t.Fatal("expected diffID mismatch")
	}
}

func TestResolvePathSymlinksStayInRoot(t *testing.T) {
	root := t.TempDir()
	os.MkdirAll(filepath.Join(root, "usr/lib"), 0755)
	os.MkdirAll(filepath.Join(root, "etc"), 0755)
	os.Symlink("usr/lib", filepath.Join(root, "lib"))
	os.Symlink("/usr/lib", filepath.Join(root, "abslib"))
	os.WriteFile(filepath.Join(root, "usr/lib/x"), []byte("ok"), 0644)
	for _, in := range []string{"/lib/x", "/abslib/x", "/../../lib/x"} {
		got, err := ResolvePath(root, in, true)
		if err != nil {
			t.Fatalf("ResolvePath(%q): %v", in, err)
		}
		if got != filepath.Join(root, "usr/lib/x") {
			t.Errorf("ResolvePath(%q) = %q", in, got)
		}
	}
}

func TestApplyLayerRejectsTraversal(t *testing.T) {
	root := t.TempDir()
	var buf bytes.Buffer
	tw := tar.NewWriter(&buf)
	tw.WriteHeader(&tar.Header{Name: "../escape", Mode: 0644, Size: 1})
	tw.Write([]byte("x"))
	tw.Close()
	p := filepath.Join(t.TempDir(), "bad.tar")
	os.WriteFile(p, buf.Bytes(), 0644)
	if err := ApplyLayer(root, p, "application/vnd.oci.image.layer.v1.tar", "", nil); err == nil {
		t.Fatal("expected traversal error")
	}
}
