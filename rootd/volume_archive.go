package main

import (
	"archive/tar"
	"bufio"
	"compress/gzip"
	"errors"
	"fmt"
	"io"
	"io/fs"
	"log"
	"net/http"
	"net/url"
	"os"
	"path"
	"path/filepath"
	"strings"
	"syscall"
	"time"
)

const (
	maxVolumeArchiveUploadBytes int64 = 4 << 30
)

func volumeArchiveFileName(name string) string {
	return archiveFileName("volume", name)
}

func normalizeVolumeArchiveEntry(name string) (string, error) {
	if name == "" || strings.ContainsRune(name, 0) {
		return "", fmt.Errorf("invalid archive entry path")
	}
	if strings.HasPrefix(name, "/") {
		return "", fmt.Errorf("archive entry uses an absolute path: %q", name)
	}
	for _, segment := range strings.Split(name, "/") {
		if segment == ".." {
			return "", fmt.Errorf("archive entry escapes the volume: %q", name)
		}
	}
	cleaned := path.Clean(name)
	cleaned = strings.TrimPrefix(cleaned, "./")
	if cleaned == "." || cleaned == "" {
		return "", nil
	}
	if cleaned == ".." || strings.HasPrefix(cleaned, "../") {
		return "", fmt.Errorf("archive entry escapes the volume: %q", name)
	}
	return cleaned, nil
}

func validateVolumeSymlinkTarget(rel, linkTarget string) error {
	if linkTarget == "" || strings.ContainsRune(linkTarget, 0) {
		return fmt.Errorf("symlink %q has an invalid target", rel)
	}
	if filepath.IsAbs(linkTarget) || path.IsAbs(linkTarget) {
		return fmt.Errorf("symlink %q uses an absolute target", rel)
	}
	joined := path.Clean(path.Join(path.Dir(filepath.ToSlash(rel)), filepath.ToSlash(linkTarget)))
	if joined == ".." || strings.HasPrefix(joined, "../") {
		return fmt.Errorf("symlink %q escapes the volume", rel)
	}
	return nil
}

func ensureVolumeArchiveParents(root, target string) error {
	parent := filepath.Dir(target)
	rel, err := filepath.Rel(root, parent)
	if err != nil || rel == ".." || strings.HasPrefix(rel, ".."+string(os.PathSeparator)) {
		return fmt.Errorf("invalid extraction path")
	}
	if rel == "." {
		return nil
	}
	current := root
	for _, segment := range strings.Split(rel, string(os.PathSeparator)) {
		if segment == "" || segment == "." {
			continue
		}
		current = filepath.Join(current, segment)
		info, err := os.Lstat(current)
		if errors.Is(err, os.ErrNotExist) {
			if err := os.Mkdir(current, 0o755); err != nil {
				return err
			}
			continue
		}
		if err != nil {
			return err
		}
		if info.Mode()&os.ModeSymlink != 0 {
			return fmt.Errorf("refusing to extract through symlink %q", filepath.ToSlash(mustRel(root, current)))
		}
		if !info.IsDir() {
			return fmt.Errorf("extraction path component %q is not a directory", filepath.ToSlash(mustRel(root, current)))
		}
	}
	return nil
}

func mustRel(root, target string) string {
	rel, err := filepath.Rel(root, target)
	if err != nil {
		return target
	}
	return rel
}

func writeVolumeArchive(w io.Writer, root string) error {
	info, err := os.Stat(root)
	if err != nil {
		return err
	}
	if !info.IsDir() {
		return fmt.Errorf("volume data path is not a directory")
	}
	tw := tar.NewWriter(w)
	walkErr := filepath.WalkDir(root, func(current string, entry fs.DirEntry, err error) error {
		if err != nil {
			return err
		}
		if current == root {
			return nil
		}
		rel, err := filepath.Rel(root, current)
		if err != nil {
			return err
		}
		info, err := entry.Info()
		if err != nil {
			return err
		}
		mode := info.Mode()
		var linkTarget string
		switch {
		case mode.IsDir():
		case mode.IsRegular():
		case mode&os.ModeSymlink != 0:
			linkTarget, err = os.Readlink(current)
			if err != nil {
				return err
			}
		default:
			// Sockets, FIFOs and device nodes are not portable archive content.
			return nil
		}
		header, err := tar.FileInfoHeader(info, linkTarget)
		if err != nil {
			return err
		}
		name := filepath.ToSlash(rel)
		if mode.IsDir() {
			name += "/"
		}
		header.Name = name
		if err := tw.WriteHeader(header); err != nil {
			return err
		}
		if !mode.IsRegular() {
			return nil
		}
		file, err := os.Open(current)
		if err != nil {
			return err
		}
		_, copyErr := io.CopyN(tw, file, info.Size())
		closeErr := file.Close()
		if copyErr != nil {
			return fmt.Errorf("archive %q: %w", filepath.ToSlash(rel), copyErr)
		}
		return closeErr
	})
	if walkErr != nil {
		_ = tw.Close()
		return walkErr
	}
	return tw.Close()
}

func extractVolumeArchive(root string, input io.Reader) error {
	info, err := os.Stat(root)
	if err != nil {
		return err
	}
	if !info.IsDir() {
		return fmt.Errorf("volume data path is not a directory")
	}

	reader := io.Reader(input)
	buffered := bufio.NewReader(input)
	if magic, peekErr := buffered.Peek(2); peekErr == nil && len(magic) == 2 && magic[0] == 0x1f && magic[1] == 0x8b {
		gz, gzipErr := gzip.NewReader(buffered)
		if gzipErr != nil {
			return fmt.Errorf("invalid gzip archive: %w", gzipErr)
		}
		defer gz.Close()
		reader = gz
	} else {
		reader = buffered
	}

	tr := tar.NewReader(reader)
	entries := 0
	for {
		header, err := tr.Next()
		if err == io.EOF {
			break
		}
		if err != nil {
			return fmt.Errorf("read archive: %w", err)
		}
		if header.Typeflag == tar.TypeXHeader || header.Typeflag == tar.TypeXGlobalHeader {
			continue
		}
		rel, err := normalizeVolumeArchiveEntry(header.Name)
		if err != nil {
			return err
		}
		if rel == "" {
			continue
		}
		target := filepath.Join(root, filepath.FromSlash(rel))
		if !pathWithin(root, target) {
			return fmt.Errorf("archive entry escapes the volume: %q", header.Name)
		}
		mode := os.FileMode(header.Mode) & os.ModePerm
		switch header.Typeflag {
		case tar.TypeDir:
			if mode == 0 {
				mode = 0o755
			}
			if err := ensureVolumeArchiveParents(root, target); err != nil {
				return err
			}
			if existing, err := os.Lstat(target); err == nil {
				if !existing.IsDir() || existing.Mode()&os.ModeSymlink != 0 {
					return fmt.Errorf("cannot replace non-directory %q with a directory", rel)
				}
			} else if errors.Is(err, os.ErrNotExist) {
				if err := os.Mkdir(target, mode); err != nil && !errors.Is(err, os.ErrExist) {
					return err
				}
			} else {
				return err
			}
			if err := os.Chmod(target, mode); err != nil {
				return err
			}
		case tar.TypeReg:
			if header.Size < 0 {
				return fmt.Errorf("archive entry %q has an invalid size", rel)
			}
			if mode == 0 {
				mode = 0o644
			}
			if err := ensureVolumeArchiveParents(root, target); err != nil {
				return err
			}
			if existing, err := os.Lstat(target); err == nil {
				if existing.IsDir() {
					return fmt.Errorf("cannot replace directory %q with a file", rel)
				}
				if err := os.Remove(target); err != nil {
					return err
				}
			} else if !errors.Is(err, os.ErrNotExist) {
				return err
			}
			file, err := os.OpenFile(
				target,
				os.O_CREATE|os.O_WRONLY|os.O_TRUNC|syscall.O_NOFOLLOW,
				mode,
			)
			if err != nil {
				return err
			}
			_, copyErr := io.CopyN(file, tr, header.Size)
			closeErr := file.Close()
			if copyErr != nil {
				return fmt.Errorf("extract %q: %w", rel, copyErr)
			}
			if closeErr != nil {
				return closeErr
			}
			if err := os.Chmod(target, mode); err != nil {
				return err
			}
			if !header.ModTime.IsZero() {
				_ = os.Chtimes(target, time.Now(), header.ModTime)
			}
		case tar.TypeSymlink:
			if err := validateVolumeSymlinkTarget(rel, header.Linkname); err != nil {
				return err
			}
			if err := ensureVolumeArchiveParents(root, target); err != nil {
				return err
			}
			if existing, err := os.Lstat(target); err == nil {
				if existing.IsDir() {
					return fmt.Errorf("cannot replace directory %q with a symlink", rel)
				}
				if err := os.Remove(target); err != nil {
					return err
				}
			} else if !errors.Is(err, os.ErrNotExist) {
				return err
			}
			if err := os.Symlink(header.Linkname, target); err != nil {
				return err
			}
		case tar.TypeLink:
			linkRel, err := normalizeVolumeArchiveEntry(header.Linkname)
			if err != nil || linkRel == "" {
				return fmt.Errorf("invalid hard link target %q", header.Linkname)
			}
			linkTarget := filepath.Join(root, filepath.FromSlash(linkRel))
			if !pathWithin(root, linkTarget) {
				return fmt.Errorf("hard link target escapes the volume: %q", header.Linkname)
			}
			linkInfo, err := os.Lstat(linkTarget)
			if err != nil {
				return fmt.Errorf("hard link target %q: %w", header.Linkname, err)
			}
			if !linkInfo.Mode().IsRegular() {
				return fmt.Errorf("hard link target %q is not a regular file", header.Linkname)
			}
			if err := ensureVolumeArchiveParents(root, target); err != nil {
				return err
			}
			if existing, err := os.Lstat(target); err == nil {
				if existing.IsDir() {
					return fmt.Errorf("cannot replace directory %q with a hard link", rel)
				}
				if err := os.Remove(target); err != nil {
					return err
				}
			} else if !errors.Is(err, os.ErrNotExist) {
				return err
			}
			if err := os.Link(linkTarget, target); err != nil {
				return err
			}
		default:
			// Skip special files; regular files, directories and links are restored.
		}
		entries++
	}
	if entries == 0 {
		return fmt.Errorf("archive contains no files")
	}
	return nil
}

func (b *bridge) volumeArchiveRoot(w http.ResponseWriter, name string) (string, bool) {
	if !volumeNameRe.MatchString(name) {
		writeErr(w, http.StatusBadRequest, "invalid volume name")
		return "", false
	}
	var raw map[string]any
	if _, _, err := b.d.doJSON(15*time.Second, "GET", "/volumes/"+url.PathEscape(name), nil, &raw); err != nil {
		if isDockerStatus(err, http.StatusNotFound) {
			writeErr(w, http.StatusNotFound, "volume not found")
		} else {
			writeDockerErr(w, err)
		}
		return "", false
	}
	driver := asString(raw["Driver"])
	if driver == "" {
		driver = "local"
	}
	if driver != "local" {
		writeErr(w, http.StatusBadRequest, fmt.Sprintf("volume driver %q does not support archive backup or restore", driver))
		return "", false
	}
	root, err := secureJoin(filepath.Join(dataRoot, "volumes", name, "_data"), "", false)
	if err != nil {
		if errors.Is(err, os.ErrNotExist) {
			writeErr(w, http.StatusNotFound, "volume data directory not found")
		} else {
			writeFileErr(w, err)
		}
		return "", false
	}
	return root, true
}

func (b *bridge) handleVolumeArchiveGet(w http.ResponseWriter, r *http.Request) {
	name := r.PathValue("name")
	root, ok := b.volumeArchiveRoot(w, name)
	if !ok {
		return
	}
	w.Header().Set("Content-Type", "application/x-tar")
	w.Header().Set("Content-Disposition", fmt.Sprintf(`attachment; filename="%s"`, volumeArchiveFileName(name)))
	w.WriteHeader(http.StatusOK)
	if err := writeVolumeArchive(w, root); err != nil {
		log.Printf("volume archive %s: %v", name, err)
	}
}

func (b *bridge) handleVolumeArchivePut(w http.ResponseWriter, r *http.Request) {
	name := r.PathValue("name")
	root, ok := b.volumeArchiveRoot(w, name)
	if !ok {
		return
	}
	if r.ContentLength > maxVolumeArchiveUploadBytes {
		writeErr(w, http.StatusRequestEntityTooLarge, "archive is too large (maximum 4 GiB)")
		return
	}
	body := http.MaxBytesReader(w, r.Body, maxVolumeArchiveUploadBytes)
	defer body.Close()
	if err := extractVolumeArchive(root, body); err != nil {
		var maxErr *http.MaxBytesError
		if errors.As(err, &maxErr) {
			writeErr(w, http.StatusRequestEntityTooLarge, "archive is too large (maximum 4 GiB)")
			return
		}
		writeErr(w, http.StatusBadRequest, err.Error())
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{"ok": true})
}
