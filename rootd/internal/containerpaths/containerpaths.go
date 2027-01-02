// Package containerpaths rewrites absolute host paths stored inside Docker
// container metadata after the runtime or workspace directory moved (legacy
// migration or backup restore). Docker keeps bind-mount sources, CLI/socket
// binds and named-volume mount points as absolute paths in config.v2.json and
// hostconfig.json; if they point at the old location containers fail with
// runc "file not found" or mount errors even though the data is intact.
package containerpaths

import (
	"log"
	"os"
	"path/filepath"
	"sort"
	"strings"
	"syscall"
)

// Remap replaces paths under From with To inside container metadata.
type Remap struct {
	From string
	To   string
}

// Rewrite updates absolute host paths stored inside Docker container metadata
// under dataDir/containers. Remaps are applied longest-prefix first with path
// boundary checks so unrelated siblings such as "<old>-extra" are untouched.
// Volume contents themselves are not touched.
func Rewrite(dataDir string, remaps []Remap) {
	cleaned := make([]Remap, 0, len(remaps))
	for _, remap := range remaps {
		if strings.TrimSpace(remap.From) == "" || strings.TrimSpace(remap.To) == "" {
			continue
		}
		from := filepath.Clean(remap.From)
		to := filepath.Clean(remap.To)
		if from == "" || to == "" || from == to || from == "." || from == "/" {
			continue
		}
		cleaned = append(cleaned, Remap{From: from, To: to})
	}
	if len(cleaned) == 0 {
		return
	}
	sort.SliceStable(cleaned, func(i, j int) bool {
		return len(cleaned[i].From) > len(cleaned[j].From)
	})
	containersDir := filepath.Join(dataDir, "containers")
	entries, err := os.ReadDir(containersDir)
	if err != nil {
		return
	}
	rewrittenFiles := 0
	rewrittenPaths := 0
	for _, entry := range entries {
		if !entry.IsDir() {
			continue
		}
		for _, name := range []string{"config.v2.json", "hostconfig.json"} {
			path := filepath.Join(containersDir, entry.Name(), name)
			data, err := os.ReadFile(path)
			if err != nil {
				continue
			}
			updated := data
			count := 0
			for _, remap := range cleaned {
				var n int
				updated, n = replacePathPrefix(updated, remap.From, remap.To)
				count += n
			}
			if count == 0 {
				continue
			}
			if err := writeFileAtomic(path, updated, 0o600); err != nil {
				log.Printf("warning: rewrite container paths in %s: %v", path, err)
				continue
			}
			rewrittenFiles++
			rewrittenPaths += count
		}
	}
	if rewrittenFiles > 0 {
		log.Printf("rewrote runtime/workspace paths in %d container metadata file(s) (%d references)", rewrittenFiles, rewrittenPaths)
	}
}

func replacePathPrefix(data []byte, old, newPath string) ([]byte, int) {
	old = filepath.Clean(old)
	newPath = filepath.Clean(newPath)
	if old == "" || old == "." || old == "/" || old == newPath {
		return data, 0
	}
	text := string(data)
	if !strings.Contains(text, old) {
		return data, 0
	}
	var b strings.Builder
	b.Grow(len(text) + len(newPath))
	count := 0
	for i := 0; i < len(text); {
		if strings.HasPrefix(text[i:], old) {
			next := i + len(old)
			if next == len(text) || strings.ContainsRune("/\"'\\ \t\r\n,]}:", rune(text[next])) {
				b.WriteString(newPath)
				i = next
				count++
				continue
			}
		}
		b.WriteByte(text[i])
		i++
	}
	if count == 0 {
		return data, 0
	}
	return []byte(b.String()), count
}

func writeFileAtomic(path string, data []byte, mode os.FileMode) error {
	info, err := os.Stat(path)
	if err == nil {
		mode = info.Mode().Perm()
	}
	tmp := path + ".dockerdroid-tmp"
	if err := os.WriteFile(tmp, data, mode); err != nil {
		return err
	}
	if info != nil {
		if st, ok := info.Sys().(*syscall.Stat_t); ok {
			_ = os.Chown(tmp, int(st.Uid), int(st.Gid))
		}
	}
	if err := os.Rename(tmp, path); err != nil {
		_ = os.Remove(tmp)
		return err
	}
	return nil
}
