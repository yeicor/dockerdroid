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
	"sort"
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

func validateSymlinkTarget(rel, linkTarget string) error {
	if linkTarget == "" || strings.ContainsRune(linkTarget, 0) {
		return fmt.Errorf("symlink %q has an invalid target", rel)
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
			// Container rootfs layers legitimately contain absolute and
			// parent-escaping links (for example /etc/alternatives or /proc);
			// preserve the literal target. Extraction never follows symlinks.
			if err := validateSymlinkTarget(slashRel, linkTarget); err != nil {
				return err
			}
		case mode&os.ModeNamedPipe != 0:
		case mode&os.ModeDevice != 0:
			// Overlay2 represents deleted files as 0:0 character device
			// whiteouts, which must survive a backup or deleted layers
			// reappear as stale lower-layer files.
		default:
			// Sockets and other transient special entries are not portable.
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
		header.Xattrs = readXattrs(current)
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

type deferredDir struct {
	rel    string
	target string
	header *tar.Header
}

func tarFileMode(header *tar.Header, fallback os.FileMode) os.FileMode {
	mode := os.FileMode(header.Mode) & os.ModePerm
	if header.Mode&0o4000 != 0 {
		mode |= os.ModeSetuid
	}
	if header.Mode&0o2000 != 0 {
		mode |= os.ModeSetgid
	}
	if header.Mode&0o1000 != 0 {
		mode |= os.ModeSticky
	}
	if mode.Perm() == 0 {
		mode |= fallback
	}
	return mode
}

func headerXattrs(header *tar.Header) map[string]string {
	if len(header.Xattrs) == 0 && len(header.PAXRecords) == 0 {
		return nil
	}
	attrs := make(map[string]string, len(header.Xattrs))
	for name, value := range header.Xattrs {
		if name != "" {
			attrs[name] = value
		}
	}
	for name, value := range header.PAXRecords {
		if strings.HasPrefix(name, "SCHILY.xattr.") {
			key := strings.TrimPrefix(name, "SCHILY.xattr.")
			if key != "" {
				attrs[key] = value
			}
		}
	}
	if len(attrs) == 0 {
		return nil
	}
	return attrs
}

func applyMetadata(target string, header *tar.Header, mode os.FileMode, isSymlink bool) error {
	if err := os.Lchown(target, header.Uid, header.Gid); err != nil {
		// Unprivileged unit tests restore archives created by the same user;
		// production rootd always runs as root and must preserve ownership.
		if os.Geteuid() == 0 || !errors.Is(err, syscall.EPERM) {
			return err
		}
	}
	if !isSymlink {
		// Chown clears setuid/setgid bits, so restore the complete mode after
		// ownership.
		if err := os.Chmod(target, mode); err != nil {
			return err
		}
		if attrs := headerXattrs(header); len(attrs) > 0 {
			writeXattrs(target, attrs)
		}
		if !header.ModTime.IsZero() {
			_ = os.Chtimes(target, time.Now(), header.ModTime)
		}
	} else if attrs := headerXattrs(header); len(attrs) > 0 {
		writeXattrs(target, attrs)
	}
	return nil
}

func removeExistingTarget(rel, target string, allowDir bool) error {
	existing, err := os.Lstat(target)
	if errors.Is(err, os.ErrNotExist) {
		return nil
	}
	if err != nil {
		return err
	}
	if existing.IsDir() && existing.Mode()&os.ModeSymlink == 0 {
		if allowDir {
			return nil
		}
		return fmt.Errorf("cannot replace directory %q", rel)
	}
	return os.Remove(target)
}

func linuxDeviceNumber(major, minor int64) (int, error) {
	if major < 0 || minor < 0 || major > 1<<20 || minor > 1<<20 {
		return 0, fmt.Errorf("invalid device number %d:%d", major, minor)
	}
	dev := (uint64(major)&0xfff)<<8 |
		(uint64(major)&^uint64(0xfff))<<32 |
		(uint64(minor) & 0xff) |
		(uint64(minor)&^uint64(0xff))<<12
	return int(dev), nil
}

func extract(root string, input io.Reader) error {
	tr := tar.NewReader(input)
	var deferred []deferredDir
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
		switch header.Typeflag {
		case tar.TypeDir:
			if err := ensureParents(root, target); err != nil {
				return err
			}
			if existing, err := os.Lstat(target); err == nil {
				if !existing.IsDir() || existing.Mode()&os.ModeSymlink != 0 {
					return fmt.Errorf("cannot replace non-directory %q with a directory", rel)
				}
			} else if errors.Is(err, os.ErrNotExist) {
				// Keep directories writable while children are extracted;
				// final mode/ownership/timestamps are applied at the end.
				if err := os.Mkdir(target, 0o700); err != nil && !errors.Is(err, os.ErrExist) {
					return err
				}
			} else {
				return err
			}
			headerCopy := *header
			deferred = append(deferred, deferredDir{rel: rel, target: target, header: &headerCopy})
		case tar.TypeReg:
			if header.Size < 0 {
				return fmt.Errorf("archive entry %q has an invalid size", rel)
			}
			mode := tarFileMode(header, 0o600)
			if err := ensureParents(root, target); err != nil {
				return err
			}
			if err := removeExistingTarget(rel, target, false); err != nil {
				return err
			}
			file, err := os.OpenFile(
				target,
				os.O_CREATE|os.O_WRONLY|os.O_TRUNC|syscall.O_NOFOLLOW,
				mode.Perm(),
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
			if err := applyMetadata(target, header, mode, false); err != nil {
				return err
			}
		case tar.TypeSymlink:
			if err := validateSymlinkTarget(rel, header.Linkname); err != nil {
				return err
			}
			if err := ensureParents(root, target); err != nil {
				return err
			}
			if err := removeExistingTarget(rel, target, false); err != nil {
				return err
			}
			if err := os.Symlink(header.Linkname, target); err != nil {
				return err
			}
			if err := applyMetadata(target, header, os.ModeSymlink|0o777, true); err != nil {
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
			if err := ensureParents(root, linkTarget); err != nil {
				return err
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
			if err := removeExistingTarget(rel, target, false); err != nil {
				return err
			}
			if err := os.Link(linkTarget, target); err != nil {
				return err
			}
			if err := applyMetadata(target, header, tarFileMode(header, 0o600), false); err != nil {
				return err
			}
		case tar.TypeFifo, tar.TypeChar, tar.TypeBlock:
			mode := tarFileMode(header, 0o600)
			if err := ensureParents(root, target); err != nil {
				return err
			}
			if err := removeExistingTarget(rel, target, false); err != nil {
				return err
			}
			switch header.Typeflag {
			case tar.TypeFifo:
				if err := syscall.Mkfifo(target, uint32(mode.Perm())); err != nil {
					return fmt.Errorf("extract fifo %q: %w", rel, err)
				}
			case tar.TypeChar, tar.TypeBlock:
				dev, err := linuxDeviceNumber(header.Devmajor, header.Devminor)
				if err != nil {
					return fmt.Errorf("extract device %q: %w", rel, err)
				}
				kind := uint32(syscall.S_IFCHR)
				if header.Typeflag == tar.TypeBlock {
					kind = syscall.S_IFBLK
				}
				if err := syscall.Mknod(target, kind|uint32(mode.Perm()), dev); err != nil {
					return fmt.Errorf("extract device %q: %w", rel, err)
				}
			}
			if err := applyMetadata(target, header, mode, false); err != nil {
				return err
			}
		default:
			// Ignore unknown metadata-only entries.
		}
	}
	// Apply directory metadata after all children exist so restrictive modes,
	// ownership and mtimes are preserved without blocking extraction.
	sort.SliceStable(deferred, func(i, j int) bool {
		return len(deferred[i].rel) > len(deferred[j].rel)
	})
	for _, dir := range deferred {
		mode := tarFileMode(dir.header, 0o700)
		if err := applyMetadata(dir.target, dir.header, mode, false); err != nil {
			return err
		}
	}
	return nil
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
