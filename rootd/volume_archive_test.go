package main

import (
	"archive/tar"
	"bytes"
	"compress/gzip"
	"os"
	"path/filepath"
	"strings"
	"testing"
)

func TestVolumeArchiveFileName(t *testing.T) {
	cases := map[string]string{
		"demo-data":      "volume-demo-data.tar",
		"app_uploads":    "volume-app_uploads.tar",
		"bad name/vol":   "volume-bad_name_vol.tar",
		"  dotted..name": "volume-dotted..name.tar",
	}
	for name, want := range cases {
		if got := volumeArchiveFileName(name); got != want {
			t.Fatalf("volumeArchiveFileName(%q) = %q, want %q", name, got, want)
		}
	}
}

func TestVolumeArchiveRoundTrip(t *testing.T) {
	source := t.TempDir()
	if err := os.MkdirAll(filepath.Join(source, "sub"), 0o755); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(source, "hello.txt"), []byte("hello volume\n"), 0o640); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(source, "sub", "nested.txt"), []byte("nested"), 0o600); err != nil {
		t.Fatal(err)
	}
	if err := os.Symlink("../hello.txt", filepath.Join(source, "sub", "link.txt")); err != nil {
		t.Fatal(err)
	}

	var archive bytes.Buffer
	if err := writeVolumeArchive(&archive, source); err != nil {
		t.Fatalf("writeVolumeArchive() error: %v", err)
	}

	dest := t.TempDir()
	if err := extractVolumeArchive(dest, bytes.NewReader(archive.Bytes())); err != nil {
		t.Fatalf("extractVolumeArchive() error: %v", err)
	}
	data, err := os.ReadFile(filepath.Join(dest, "hello.txt"))
	if err != nil || string(data) != "hello volume\n" {
		t.Fatalf("hello.txt = %q, %v", data, err)
	}
	data, err = os.ReadFile(filepath.Join(dest, "sub", "nested.txt"))
	if err != nil || string(data) != "nested" {
		t.Fatalf("nested.txt = %q, %v", data, err)
	}
	target, err := os.Readlink(filepath.Join(dest, "sub", "link.txt"))
	if err != nil || target != "../hello.txt" {
		t.Fatalf("link.txt target = %q, %v", target, err)
	}
}

func TestVolumeArchiveGzipInput(t *testing.T) {
	dest := t.TempDir()
	var compressed bytes.Buffer
	gz := gzip.NewWriter(&compressed)
	tw := tar.NewWriter(gz)
	content := []byte("from gzip")
	if err := tw.WriteHeader(&tar.Header{
		Name: "docs/readme.txt",
		Mode: 0o644,
		Size: int64(len(content)),
	}); err != nil {
		t.Fatal(err)
	}
	if _, err := tw.Write(content); err != nil {
		t.Fatal(err)
	}
	if err := tw.Close(); err != nil {
		t.Fatal(err)
	}
	if err := gz.Close(); err != nil {
		t.Fatal(err)
	}
	if err := extractVolumeArchive(dest, bytes.NewReader(compressed.Bytes())); err != nil {
		t.Fatalf("extractVolumeArchive(gzip) error: %v", err)
	}
	data, err := os.ReadFile(filepath.Join(dest, "docs", "readme.txt"))
	if err != nil || string(data) != "from gzip" {
		t.Fatalf("docs/readme.txt = %q, %v", data, err)
	}
}

func TestExtractVolumeArchiveRejectsUnsafeEntries(t *testing.T) {
	makeArchive := func(name, linkname string, typeflag byte) []byte {
		var buf bytes.Buffer
		tw := tar.NewWriter(&buf)
		header := &tar.Header{
			Name:     name,
			Mode:     0o644,
			Typeflag: typeflag,
			Linkname: linkname,
		}
		if typeflag == tar.TypeReg {
			content := []byte("x")
			header.Size = int64(len(content))
			if err := tw.WriteHeader(header); err != nil {
				t.Fatal(err)
			}
			if _, err := tw.Write(content); err != nil {
				t.Fatal(err)
			}
		} else if err := tw.WriteHeader(header); err != nil {
			t.Fatal(err)
		}
		if err := tw.Close(); err != nil {
			t.Fatal(err)
		}
		return buf.Bytes()
	}

	root := t.TempDir()
	unsafe := []struct {
		name     string
		archive  []byte
		contains string
	}{
		{"dotdot", makeArchive("../escape.txt", "", tar.TypeReg), "escapes"},
		{"nested dotdot", makeArchive("a/../../escape.txt", "", tar.TypeReg), "escapes"},
		{"absolute", makeArchive("/tmp/escape.txt", "", tar.TypeReg), "absolute"},
		{"symlink escape", makeArchive("link", "../../../etc/passwd", tar.TypeSymlink), "escapes"},
		{"symlink absolute", makeArchive("link", "/etc/passwd", tar.TypeSymlink), "absolute"},
		{"hard link escape", makeArchive("hard", "../escape.txt", tar.TypeLink), "hard link"},
		{"empty", makeArchive("", "", tar.TypeReg), "invalid"},
	}
	for _, tc := range unsafe {
		err := extractVolumeArchive(root, bytes.NewReader(tc.archive))
		if err == nil || !strings.Contains(err.Error(), tc.contains) {
			t.Fatalf("%s: expected error containing %q, got %v", tc.name, tc.contains, err)
		}
	}
	entries, err := os.ReadDir(root)
	if err != nil {
		t.Fatal(err)
	}
	if len(entries) != 0 {
		t.Fatalf("unsafe extraction left files: %v", entries)
	}
}

func TestExtractVolumeArchiveRefusesSymlinkParent(t *testing.T) {
	root := t.TempDir()
	outside := t.TempDir()
	if err := os.Symlink(outside, filepath.Join(root, "linkdir")); err != nil {
		t.Fatal(err)
	}
	var buf bytes.Buffer
	tw := tar.NewWriter(&buf)
	content := []byte("payload")
	if err := tw.WriteHeader(&tar.Header{
		Name: "linkdir/file.txt",
		Mode: 0o644,
		Size: int64(len(content)),
	}); err != nil {
		t.Fatal(err)
	}
	if _, err := tw.Write(content); err != nil {
		t.Fatal(err)
	}
	if err := tw.Close(); err != nil {
		t.Fatal(err)
	}
	err := extractVolumeArchive(root, bytes.NewReader(buf.Bytes()))
	if err == nil || !strings.Contains(err.Error(), "symlink") {
		t.Fatalf("expected symlink parent rejection, got %v", err)
	}
	if _, err := os.Stat(filepath.Join(outside, "file.txt")); !os.IsNotExist(err) {
		t.Fatalf("extraction escaped into symlink target: %v", err)
	}
}

func TestExtractVolumeArchiveRejectsEmptyArchive(t *testing.T) {
	var buf bytes.Buffer
	tw := tar.NewWriter(&buf)
	if err := tw.Close(); err != nil {
		t.Fatal(err)
	}
	if err := extractVolumeArchive(t.TempDir(), bytes.NewReader(buf.Bytes())); err == nil {
		t.Fatal("expected empty archive to be rejected")
	}
}
