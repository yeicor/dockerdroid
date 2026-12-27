// Package archive implements safe extraction of OCI/Docker layers into a
// rootfs directory, rootfs path resolution that mimics chroot symlink
// semantics, and snapshot/copy helpers used by the image builder.
package archive

import (
	"archive/tar"
	"bufio"
	"compress/gzip"
	"crypto/sha256"
	"encoding/hex"
	"errors"
	"fmt"
	"io"
	"os"
	"path"
	"path/filepath"
	"sort"
	"strings"
	"time"

	"github.com/klauspost/compress/zstd"
)

// ResolvePath resolves guest inside root as if root were "/", following
// symlinks and keeping traversal confined to root. If followFinal is false the
// final path component is not followed when it is a symlink.
func ResolvePath(root, guest string, followFinal bool) (string, error) {
	if root == "" {
		return "", errors.New("empty root")
	}
	root = filepath.Clean(root)
	guest = strings.ReplaceAll(guest, "\\", "/")
	if !strings.HasPrefix(guest, "/") {
		guest = "/" + guest
	}
	guest = path.Clean(guest)

	queue := splitPath(guest)
	var resolved []string
	for budget := 0; len(queue) > 0; {
		comp := queue[0]
		queue = queue[1:]
		if comp == "" || comp == "." {
			continue
		}
		if comp == ".." {
			if len(resolved) > 0 {
				resolved = resolved[:len(resolved)-1]
			}
			continue
		}
		isFinal := len(queue) == 0
		candidate := filepath.Join(append([]string{root}, append(resolved, comp)...)...)
		fi, err := os.Lstat(candidate)
		if err != nil {
			if os.IsNotExist(err) {
				resolved = append(resolved, comp)
				continue
			}
			return "", err
		}
		if fi.Mode()&os.ModeSymlink != 0 && (!isFinal || followFinal) {
			if budget >= 64 {
				return "", fmt.Errorf("too many symlinks resolving %q", guest)
			}
			budget++
			target, err := os.Readlink(candidate)
			if err != nil {
				return "", err
			}
			target = strings.ReplaceAll(target, "\\", "/")
			var targetParts []string
			if strings.HasPrefix(target, "/") {
				resolved = nil
				targetParts = splitPath(target)
			} else {
				targetParts = splitPath(target)
			}
			queue = append(targetParts, queue...)
			continue
		}
		resolved = append(resolved, comp)
	}
	return filepath.Join(append([]string{root}, resolved...)...), nil
}

func splitPath(p string) []string {
	p = strings.TrimPrefix(p, "/")
	if p == "" {
		return nil
	}
	return strings.Split(p, "/")
}

// CleanTarName normalizes a tar entry name and rejects path traversal.
func CleanTarName(name string) (string, error) {
	name = strings.ReplaceAll(name, "\\", "/")
	name = strings.TrimPrefix(name, "/")
	for _, part := range strings.Split(name, "/") {
		if part == ".." {
			return "", fmt.Errorf("archive entry escapes root: %q", name)
		}
	}
	cleaned := path.Clean("/" + name)
	cleaned = strings.TrimPrefix(cleaned, "/")
	if cleaned == "." {
		return "", nil
	}
	return cleaned, nil
}

// EnsureDir creates guest directory inside root, following existing symlinks
// within the root, and returns the host path.
func EnsureDir(root, guest string, mode os.FileMode) (string, error) {
	host, err := ResolvePath(root, guest, true)
	if err != nil {
		return "", err
	}
	if fi, err := os.Lstat(host); err == nil {
		if fi.IsDir() {
			return host, nil
		}
		return "", fmt.Errorf("%s exists and is not a directory", guest)
	} else if !os.IsNotExist(err) {
		return "", err
	}
	if err := os.MkdirAll(host, mode); err != nil {
		return "", err
	}
	return host, nil
}

// EnsureFilePlaceholder makes sure a regular file (or empty placeholder)
// exists inside root at guest, creating parent directories as needed.
func EnsureFilePlaceholder(root, guest string, mode os.FileMode) error {
	host, err := ResolvePath(root, guest, true)
	if err != nil {
		return err
	}
	if fi, err := os.Lstat(host); err == nil {
		if fi.IsDir() {
			if err := forceRemoveAll(host); err != nil {
				return err
			}
		} else {
			return nil
		}
	} else if !os.IsNotExist(err) {
		return err
	}
	if err := os.MkdirAll(filepath.Dir(host), 0755); err != nil {
		return err
	}
	f, err := os.OpenFile(host, os.O_CREATE|os.O_WRONLY, mode)
	if err != nil {
		return err
	}
	return f.Close()
}

// ForceRemoveAll removes path even if directories inside are read-only.
func ForceRemoveAll(path string) error { return forceRemoveAll(path) }

func forceRemoveAll(p string) error {
	fi, err := os.Lstat(p)
	if err != nil {
		if os.IsNotExist(err) {
			return nil
		}
		return err
	}
	if fi.IsDir() {
		_ = os.Chmod(p, 0700)
		entries, err := os.ReadDir(p)
		if err != nil {
			return err
		}
		for _, e := range entries {
			if err := forceRemoveAll(filepath.Join(p, e.Name())); err != nil {
				return err
			}
		}
		return os.Remove(p)
	}
	_ = os.Chmod(p, 0600)
	return os.Remove(p)
}

// ApplyLayer extracts a compressed or raw layer tarball into root,
// processing OCI whiteouts. If expectedDiffID is non-empty the sha256 of the
// uncompressed tar stream is verified.
func ApplyLayer(root, blobPath, mediaType, expectedDiffID string, progress func(int64)) error {
	f, err := os.Open(blobPath)
	if err != nil {
		return err
	}
	defer f.Close()

	br := bufio.NewReaderSize(f, 64*1024)
	var comp io.Reader = br
	magic, _ := br.Peek(4)
	mt := strings.ToLower(mediaType)
	switch {
	case strings.Contains(mt, "zstd") || (len(magic) >= 4 && magic[0] == 0x28 && magic[1] == 0xb5 && magic[2] == 0x2f && magic[3] == 0xfd):
		zr, err := zstd.NewReader(br, zstd.WithDecoderConcurrency(1))
		if err != nil {
			return fmt.Errorf("zstd layer: %w", err)
		}
		defer zr.Close()
		comp = zr
	case strings.Contains(mt, "gzip") || (len(magic) >= 2 && magic[0] == 0x1f && magic[1] == 0x8b):
		gr, err := gzip.NewReader(br)
		if err != nil {
			return fmt.Errorf("gzip layer: %w", err)
		}
		defer gr.Close()
		comp = gr
	default:
		comp = br
	}

	var counter *countingReader
	if progress != nil {
		counter = &countingReader{r: comp, cb: progress}
		comp = counter
	}
	hasher := sha256.New()
	tee := io.TeeReader(comp, hasher)
	tarReader := tar.NewReader(tee)

	type dirMode struct {
		path string
		mode os.FileMode
		mtime time.Time
	}
	var pendingDirs []dirMode
	var totalExtracted int64

	for {
		hdr, err := tarReader.Next()
		if err == io.EOF {
			break
		}
		if err != nil {
			return fmt.Errorf("read layer tar: %w", err)
		}
		name, err := CleanTarName(hdr.Name)
		if err != nil {
			return err
		}
		if name == "" {
			continue
		}
		base := path.Base(name)
		parent := path.Dir(name)
		if parent == "." {
			parent = ""
		}

		// OCI whiteout handling.
		if base == ".wh..wh..opq" {
			dirHost, err := ResolvePath(root, "/"+parent, true)
			if err != nil {
				return err
			}
			if fi, err := os.Lstat(dirHost); err == nil && fi.IsDir() {
				entries, err := os.ReadDir(dirHost)
				if err != nil {
					return err
				}
				for _, e := range entries {
					if err := forceRemoveAll(filepath.Join(dirHost, e.Name())); err != nil {
						return err
					}
				}
			}
			continue
		}
		if strings.HasPrefix(base, ".wh.") {
			target := strings.TrimPrefix(base, ".wh.")
			if target == "" || target == ".wh..wh..plnk" || target == ".wh..wh..opq" || strings.HasPrefix(target, ".wh.") {
				continue
			}
			guest := "/" + path.Join(parent, target)
			host, err := ResolvePath(root, guest, false)
			if err != nil {
				return err
			}
			if err := forceRemoveAll(host); err != nil {
				return err
			}
			continue
		}

		switch hdr.Typeflag {
		case tar.TypeDir:
			host, err := ResolvePath(root, "/"+name, true)
			if err != nil {
				return err
			}
			if fi, err := os.Lstat(host); err == nil {
				if !fi.IsDir() {
					if err := forceRemoveAll(host); err != nil {
						return err
					}
					if err := os.MkdirAll(host, 0755); err != nil {
						return err
					}
				}
			} else if os.IsNotExist(err) {
				if err := os.MkdirAll(host, 0755); err != nil {
					return err
				}
			} else {
				return err
			}
			mode := os.FileMode(hdr.Mode) & (os.ModePerm | os.ModeSetuid | os.ModeSetgid | os.ModeSticky)
			if mode == 0 {
				mode = 0755
			}
			pendingDirs = append(pendingDirs, dirMode{path: host, mode: mode, mtime: hdr.ModTime})

		case tar.TypeReg, tar.TypeRegA:
			parentHost, err := ResolvePath(root, "/"+parent, true)
			if err != nil {
				return err
			}
			if err := os.MkdirAll(parentHost, 0755); err != nil {
				return err
			}
			host := filepath.Join(parentHost, base)
			if fi, err := os.Lstat(host); err == nil {
				if fi.IsDir() || fi.Mode()&os.ModeSymlink != 0 {
					if err := forceRemoveAll(host); err != nil {
						return err
					}
				}
			}
			f, err := os.OpenFile(host, os.O_CREATE|os.O_WRONLY|os.O_TRUNC, 0600)
			if err != nil {
				return err
			}
			n, copyErr := io.Copy(f, tarReader)
			closeErr := f.Close()
			if copyErr != nil {
				return copyErr
			}
			if closeErr != nil {
				return closeErr
			}
			totalExtracted += n
			mode := os.FileMode(hdr.Mode) & (os.ModePerm | os.ModeSetuid | os.ModeSetgid | os.ModeSticky)
			if mode == 0 {
				mode = 0644
			}
			if err := os.Chmod(host, mode); err != nil {
				return err
			}
			if !hdr.ModTime.IsZero() {
				_ = os.Chtimes(host, hdr.ModTime, hdr.ModTime)
			}

		case tar.TypeSymlink:
			parentHost, err := ResolvePath(root, "/"+parent, true)
			if err != nil {
				return err
			}
			if err := os.MkdirAll(parentHost, 0755); err != nil {
				return err
			}
			host := filepath.Join(parentHost, base)
			if err := forceRemoveAll(host); err != nil {
				return err
			}
			if err := os.Symlink(hdr.Linkname, host); err != nil {
				return fmt.Errorf("symlink %s -> %s: %w", name, hdr.Linkname, err)
			}

		case tar.TypeLink:
			targetName, err := CleanTarName(hdr.Linkname)
			if err != nil {
				return err
			}
			targetHost, err := ResolvePath(root, "/"+targetName, false)
			if err != nil {
				return err
			}
			parentHost, err := ResolvePath(root, "/"+parent, true)
			if err != nil {
				return err
			}
			if err := os.MkdirAll(parentHost, 0755); err != nil {
				return err
			}
			host := filepath.Join(parentHost, base)
			if err := forceRemoveAll(host); err != nil {
				return err
			}
			if err := os.Link(targetHost, host); err != nil {
				// Some layers hardlink a path created through a symlinked
				// directory; fall back to copying the file contents.
				if data, rerr := os.ReadFile(targetHost); rerr == nil {
					if werr := os.WriteFile(host, data, 0644); werr != nil {
						return werr
					}
				} else {
					return fmt.Errorf("hardlink %s -> %s: %w", name, hdr.Linkname, err)
				}
			}

		case tar.TypeFifo:
			parentHost, err := ResolvePath(root, "/"+parent, true)
			if err != nil {
				return err
			}
			if err := os.MkdirAll(parentHost, 0755); err != nil {
				return err
			}
			host := filepath.Join(parentHost, base)
			_ = forceRemoveAll(host)
			// Non-root cannot always mknod; FIFOs via Mkfifo are allowed.
			_ = mkfifo(host, 0600)
		case tar.TypeChar, tar.TypeBlock:
			// Device nodes are provided by the runtime's /dev bind mount.
		case tar.TypeXHeader, tar.TypeXGlobalHeader, tar.TypeGNULongName, tar.TypeGNULongLink:
			// Handled internally by archive/tar.
		default:
			// Ignore unknown entry types.
		}
	}

	// Drain remaining stream so the diffID covers all bytes.
	if _, err := io.Copy(io.Discard, tee); err != nil {
		return fmt.Errorf("drain layer: %w", err)
	}
	if expectedDiffID != "" {
		got := "sha256:" + hex.EncodeToString(hasher.Sum(nil))
		if !strings.EqualFold(got, expectedDiffID) {
			return fmt.Errorf("layer diffID mismatch: got %s, want %s", got, expectedDiffID)
		}
	}
	// Apply directory modes from deepest to shallowest so restrictive modes
	// do not prevent children from being extracted.
	sort.SliceStable(pendingDirs, func(i, j int) bool {
		return len(pendingDirs[i].path) > len(pendingDirs[j].path)
	})
	for _, d := range pendingDirs {
		_ = os.Chmod(d.path, d.mode)
		if !d.mtime.IsZero() {
			_ = os.Chtimes(d.path, d.mtime, d.mtime)
		}
	}
	return nil
}

type countingReader struct {
	r  io.Reader
	cb func(int64)
	n  int64
}

func (c *countingReader) Read(p []byte) (int, error) {
	n, err := c.r.Read(p)
	if n > 0 {
		c.n += int64(n)
		c.cb(c.n)
	}
	return n, err
}

// SnapshotTar writes the full contents of root as a tar stream.
func SnapshotTar(root string, w io.Writer) error {
	tw := tar.NewWriter(w)
	defer tw.Close()
	return filepath.Walk(root, func(p string, info os.FileInfo, err error) error {
		if err != nil {
			return err
		}
		if p == root {
			return nil
		}
		rel, err := filepath.Rel(root, p)
		if err != nil {
			return err
		}
		rel = filepath.ToSlash(rel)
		if info.Mode()&os.ModeSocket != 0 {
			return nil
		}
		link := ""
		if info.Mode()&os.ModeSymlink != 0 {
			link, err = os.Readlink(p)
			if err != nil {
				return err
			}
		}
		hdr, err := tar.FileInfoHeader(info, link)
		if err != nil {
			return err
		}
		hdr.Name = rel
		hdr.Uid = 0
		hdr.Gid = 0
		hdr.Uname = ""
		hdr.Gname = ""
		if info.IsDir() && !strings.HasSuffix(hdr.Name, "/") {
			hdr.Name += "/"
		}
		if err := tw.WriteHeader(hdr); err != nil {
			return err
		}
		if info.Mode().IsRegular() {
			f, err := os.Open(p)
			if err != nil {
				return err
			}
			_, err = io.Copy(tw, f)
			closeErr := f.Close()
			if err != nil {
				return err
			}
			if closeErr != nil {
				return closeErr
			}
		}
		return nil
	})
}

// CopyFile copies a regular file preserving mode.
func CopyFile(src, dst string, mode os.FileMode) error {
	in, err := os.Open(src)
	if err != nil {
		return err
	}
	defer in.Close()
	if err := os.MkdirAll(filepath.Dir(dst), 0755); err != nil {
		return err
	}
	out, err := os.OpenFile(dst, os.O_CREATE|os.O_WRONLY|os.O_TRUNC, mode&os.ModePerm)
	if err != nil {
		return err
	}
	if _, err := io.Copy(out, in); err != nil {
		out.Close()
		return err
	}
	if err := out.Close(); err != nil {
		return err
	}
	return os.Chmod(dst, mode&(os.ModePerm|os.ModeSetuid|os.ModeSetgid|os.ModeSticky))
}

// CopyPath copies src (file, symlink, or directory tree) to dst.
func CopyPath(src, dst string) error {
	return copyPath(src, dst, map[string]bool{})
}

func copyPath(src, dst string, seen map[string]bool) error {
	fi, err := os.Lstat(src)
	if err != nil {
		return err
	}
	switch {
	case fi.Mode()&os.ModeSymlink != 0:
		target, err := os.Readlink(src)
		if err != nil {
			return err
		}
		_ = forceRemoveAll(dst)
		if err := os.MkdirAll(filepath.Dir(dst), 0755); err != nil {
			return err
		}
		return os.Symlink(target, dst)
	case fi.IsDir():
		if err := os.MkdirAll(dst, 0755); err != nil {
			return err
		}
		entries, err := os.ReadDir(src)
		if err != nil {
			return err
		}
		for _, e := range entries {
			if err := copyPath(filepath.Join(src, e.Name()), filepath.Join(dst, e.Name()), seen); err != nil {
				return err
			}
		}
		return os.Chmod(dst, fi.Mode()&(os.ModePerm|os.ModeSetuid|os.ModeSetgid|os.ModeSticky))
	case fi.Mode().IsRegular():
		return CopyFile(src, dst, fi.Mode())
	default:
		return nil
	}
}
