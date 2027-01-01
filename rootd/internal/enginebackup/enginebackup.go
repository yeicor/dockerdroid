// Package enginebackup streams and restores a portable archive of DockerDroid's
// privileged runtime directory without the staged Docker binaries or transient
// sockets and PID files. Restores extract into a sibling staging directory and
// only swap it into place after the archive validates successfully.
package enginebackup

import (
	"archive/tar"
	"errors"
	"fmt"
	"io"
	"io/fs"
	"os"
	"path"
	"path/filepath"
	"strings"
	"syscall"
	"time"
)

// excludedTopLevel lists runtime entries regenerated on start or tied to the
// current boot and engine process. Everything else (Docker data, volumes,
// images, containers, networks, Compose projects, registry auth and secure
// session configuration) is preserved.
var excludedTopLevel = map[string]bool{
	"bin":                      true,
	"exec":                     true,
	"tmp":                      true,
	".docker":                  true,
	"docker.sock":              true,
	"dockerd.pid":              true,
	"rootd.pid":                true,
	"cacerts.pem":              true,
	".restart-containers.json": true,
}

func normalizeEntry(name string) (string, error) {
	if name == "" || strings.ContainsRune(name, 0) {
		return "", fmt.Errorf("invalid archive entry path")
	}
	if strings.HasPrefix(name, "/") {
		return "", fmt.Errorf("archive entry uses an absolute path: %q", name)
	}
	for _, segment := range strings.Split(name, "/") {
		if segment == ".." {
			return "", fmt.Errorf("archive entry escapes the runtime directory: %q", name)
		}
	}
	cleaned := path.Clean(name)
	cleaned = strings.TrimPrefix(cleaned, "./")
	if cleaned == "." || cleaned == "" {
		return "", nil
	}
	if cleaned == ".." || strings.HasPrefix(cleaned, "../") {
		return "", fmt.Errorf("archive entry escapes the runtime directory: %q", name)
	}
	return cleaned, nil
}

func validSymlink(rel, linkTarget string) error {
	if linkTarget == "" || strings.ContainsRune(linkTarget, 0) {
		return fmt.Errorf("symlink %q has an invalid target", rel)
	}
	if filepath.IsAbs(linkTarget) || path.IsAbs(linkTarget) {
		return fmt.Errorf("symlink %q uses an absolute target", rel)
	}
	joined := path.Clean(path.Join(path.Dir(rel), linkTarget))
	if joined == ".." || strings.HasPrefix(joined, "../") {
		return fmt.Errorf("symlink %q escapes the runtime directory", rel)
	}
	return nil
}

func pathWithin(root, candidate string) bool {
	if root == candidate {
		return true
	}
	rel, err := filepath.Rel(root, candidate)
	if err != nil {
		return false
	}
	return rel != ".." && !strings.HasPrefix(rel, ".."+string(os.PathSeparator))
}

// Write streams the persistent contents of runtimeDir as a tar archive.
// A missing runtime directory produces an empty (valid) archive.
func Write(w io.Writer, runtimeDir string) error {
	if strings.TrimSpace(runtimeDir) == "" {
		return errors.New("runtime directory is required")
	}
	runtimeDir = filepath.Clean(runtimeDir)
	tw := tar.NewWriter(w)
	info, err := os.Stat(runtimeDir)
	if errors.Is(err, os.ErrNotExist) {
		return tw.Close()
	}
	if err != nil {
		_ = tw.Close()
		return fmt.Errorf("stat runtime directory: %w", err)
	}
	if !info.IsDir() {
		_ = tw.Close()
		return fmt.Errorf("runtime path is not a directory")
	}
	walkErr := filepath.WalkDir(runtimeDir, func(current string, entry fs.DirEntry, walkErr error) error {
		if walkErr != nil {
			return walkErr
		}
		if current == runtimeDir {
			return nil
		}
		rel, err := filepath.Rel(runtimeDir, current)
		if err != nil {
			return err
		}
		slashRel := filepath.ToSlash(rel)
		if !strings.Contains(slashRel, "/") && excludedTopLevel[slashRel] {
			if entry.IsDir() {
				return filepath.SkipDir
			}
			return nil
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
			if err := validSymlink(slashRel, linkTarget); err != nil {
				// Non-portable links outside the runtime (for example a
				// container-created absolute link in volume data) are skipped
				// instead of making the whole backup fail.
				return nil
			}
		default:
			// Sockets, FIFOs and device nodes are not portable archive content.
			return nil
		}
		header, err := tar.FileInfoHeader(info, linkTarget)
		if err != nil {
			return err
		}
		name := slashRel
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
			return fmt.Errorf("archive %q: %w", name, copyErr)
		}
		return closeErr
	})
	if walkErr != nil {
		_ = tw.Close()
		return walkErr
	}
	return tw.Close()
}

func ensureParents(root, target string) error {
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
			if err := os.Mkdir(current, 0o700); err != nil && !errors.Is(err, os.ErrExist) {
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

func extract(root string, input io.Reader) error {
	tr := tar.NewReader(input)
	for {
		header, err := tr.Next()
		if err == io.EOF {
			return nil
		}
		if err != nil {
			return fmt.Errorf("read archive: %w", err)
		}
		if header.Typeflag == tar.TypeXHeader || header.Typeflag == tar.TypeXGlobalHeader {
			continue
		}
		rel, err := normalizeEntry(header.Name)
		if err != nil {
			return err
		}
		if rel == "" {
			continue
		}
		target := filepath.Join(root, filepath.FromSlash(rel))
		if !pathWithin(root, target) {
			return fmt.Errorf("archive entry escapes the runtime directory: %q", header.Name)
		}
		mode := os.FileMode(header.Mode) & os.ModePerm
		switch header.Typeflag {
		case tar.TypeDir:
			if mode == 0 {
				mode = 0o700
			}
			if err := ensureParents(root, target); err != nil {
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
				mode = 0o600
			}
			if err := ensureParents(root, target); err != nil {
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
			if err := validSymlink(rel, header.Linkname); err != nil {
				return err
			}
			if err := ensureParents(root, target); err != nil {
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
			linkRel, err := normalizeEntry(header.Linkname)
			if err != nil || linkRel == "" {
				return fmt.Errorf("invalid hard link target %q", header.Linkname)
			}
			linkTarget := filepath.Join(root, filepath.FromSlash(linkRel))
			if !pathWithin(root, linkTarget) {
				return fmt.Errorf("hard link target escapes the runtime directory: %q", header.Linkname)
			}
			linkInfo, err := os.Lstat(linkTarget)
			if err != nil {
				return fmt.Errorf("hard link target %q: %w", header.Linkname, err)
			}
			if !linkInfo.Mode().IsRegular() {
				return fmt.Errorf("hard link target %q is not a regular file", header.Linkname)
			}
			if err := ensureParents(root, target); err != nil {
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
			// Ignore special files; backups only contain regular files,
			// directories and links.
		}
	}
}

// Restore extracts a tar archive into a staging directory and atomically swaps
// it into runtimeDir only after the archive completes successfully. On any
// failure the existing runtime directory is left untouched.
func Restore(input io.Reader, runtimeDir string) error {
	if strings.TrimSpace(runtimeDir) == "" {
		return errors.New("runtime directory is required")
	}
	runtimeDir = filepath.Clean(runtimeDir)
	if runtimeDir == "/" || runtimeDir == "." {
		return fmt.Errorf("invalid runtime directory: %q", runtimeDir)
	}
	parent := filepath.Dir(runtimeDir)
	if err := os.MkdirAll(parent, 0o700); err != nil {
		return fmt.Errorf("create runtime parent: %w", err)
	}
	stage := runtimeDir + ".restore-tmp"
	old := runtimeDir + ".restore-old"
	if err := os.RemoveAll(stage); err != nil {
		return fmt.Errorf("remove stale staging directory: %w", err)
	}
	if err := os.RemoveAll(old); err != nil {
		return fmt.Errorf("remove stale previous runtime: %w", err)
	}
	if err := os.MkdirAll(stage, 0o700); err != nil {
		return fmt.Errorf("create staging directory: %w", err)
	}
	if err := os.Chmod(stage, 0o700); err != nil {
		_ = os.RemoveAll(stage)
		return err
	}
	if err := extract(stage, input); err != nil {
		_ = os.RemoveAll(stage)
		return err
	}
	hadOld := false
	if _, err := os.Lstat(runtimeDir); err == nil {
		if err := os.Rename(runtimeDir, old); err != nil {
			_ = os.RemoveAll(stage)
			return fmt.Errorf("stage previous runtime: %w", err)
		}
		hadOld = true
	} else if !errors.Is(err, os.ErrNotExist) {
		_ = os.RemoveAll(stage)
		return err
	}
	if err := os.Rename(stage, runtimeDir); err != nil {
		if hadOld {
			_ = os.Rename(old, runtimeDir)
		}
		_ = os.RemoveAll(stage)
		return fmt.Errorf("install restored runtime: %w", err)
	}
	_ = os.Chmod(runtimeDir, 0o700)
	if hadOld {
		_ = os.RemoveAll(old)
	}
	return nil
}
