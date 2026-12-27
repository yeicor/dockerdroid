// Package store manages the on-disk layout and persistent JSON state of the
// DockerDroid engine.
package store

import (
	"encoding/json"
	"fmt"
	"os"
	"path/filepath"
	"regexp"
	"strings"
	"sync"

	"dockerdroid/engine/internal/model"
)

// State is the complete persistent state written to state.json.
type State struct {
	Images     []model.Image     `json:"images"`
	Containers []model.Container `json:"containers"`
	Volumes    []model.Volume    `json:"volumes"`
}

var (
	digestRe = regexp.MustCompile(`^sha256:[0-9a-f]{64}$`)
	idRe     = regexp.MustCompile(`^[a-zA-Z0-9][a-zA-Z0-9_.-]*$`)
)

type Store struct {
	Root string
	mu   sync.Mutex
}

// Open creates the directory layout under root and loads the saved state.
func Open(root string) (*Store, State, error) {
	if root == "" {
		return nil, State{}, fmt.Errorf("empty data directory")
	}
	abs, err := filepath.Abs(root)
	if err != nil {
		return nil, State{}, err
	}
	s := &Store{Root: abs}
	for _, d := range []string{
		s.Root,
		filepath.Join(s.Root, "blobs", "sha256"),
		filepath.Join(s.Root, "images"),
		filepath.Join(s.Root, "containers"),
		filepath.Join(s.Root, "volumes"),
		filepath.Join(s.Root, "tmp"),
	} {
		if err := os.MkdirAll(d, 0700); err != nil {
			return nil, State{}, fmt.Errorf("create data dir: %w", err)
		}
	}
	st, err := s.Load()
	if err != nil {
		return nil, State{}, err
	}
	return s, st, nil
}

// DigestHex validates a sha256 digest and returns its hex portion.
func DigestHex(digest string) (string, error) {
	d := strings.ToLower(strings.TrimSpace(digest))
	if !digestRe.MatchString(d) {
		return "", fmt.Errorf("invalid sha256 digest %q", digest)
	}
	return strings.TrimPrefix(d, "sha256:"), nil
}

// SafeID validates an identifier used as a directory name.
func SafeID(id string) (string, error) {
	if !idRe.MatchString(id) || strings.Contains(id, "..") {
		return "", fmt.Errorf("invalid identifier %q", id)
	}
	return id, nil
}

func (s *Store) StatePath() string { return filepath.Join(s.Root, "state.json") }

func (s *Store) BlobPath(digest string) (string, error) {
	hex, err := DigestHex(digest)
	if err != nil {
		return "", err
	}
	return filepath.Join(s.Root, "blobs", "sha256", hex), nil
}

func (s *Store) ImageDir(id string) (string, error) {
	hex, err := DigestHex(id)
	if err != nil {
		// Built images also use sha256 IDs; be strict to avoid traversal.
		return "", err
	}
	return filepath.Join(s.Root, "images", hex), nil
}

func (s *Store) ImageRootfs(id string) (string, error) {
	d, err := s.ImageDir(id)
	if err != nil {
		return "", err
	}
	return filepath.Join(d, "rootfs"), nil
}

func (s *Store) ContainerDir(id string) (string, error) {
	id, err := SafeID(id)
	if err != nil {
		return "", err
	}
	return filepath.Join(s.Root, "containers", id), nil
}

func (s *Store) ContainerRootfs(id string) (string, error) {
	d, err := s.ContainerDir(id)
	if err != nil {
		return "", err
	}
	return filepath.Join(d, "rootfs"), nil
}

func (s *Store) ContainerLog(id string) (string, error) {
	d, err := s.ContainerDir(id)
	if err != nil {
		return "", err
	}
	return filepath.Join(d, "logs", "output.log"), nil
}

func (s *Store) VolumeDir(name string) (string, error) {
	name, err := SafeID(name)
	if err != nil {
		return "", err
	}
	return filepath.Join(s.Root, "volumes", name, "_data"), nil
}

func (s *Store) ResolvConfPath() string { return filepath.Join(s.Root, "resolv.conf") }

// Load reads state.json, returning an empty state when it does not exist.
func (s *Store) Load() (State, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	return s.loadLocked()
}

func (s *Store) loadLocked() (State, error) {
	var st State
	data, err := os.ReadFile(s.StatePath())
	if err != nil {
		if os.IsNotExist(err) {
			return st, nil
		}
		return st, err
	}
	if len(data) == 0 {
		return st, nil
	}
	if err := json.Unmarshal(data, &st); err != nil {
		return st, fmt.Errorf("decode %s: %w", s.StatePath(), err)
	}
	return st, nil
}

// Save atomically replaces state.json.
func (s *Store) Save(st State) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	data, err := json.MarshalIndent(st, "", "  ")
	if err != nil {
		return err
	}
	tmp, err := os.CreateTemp(s.Root, "state.json.tmp-*")
	if err != nil {
		return err
	}
	name := tmp.Name()
	ok := false
	defer func() {
		if !ok {
			tmp.Close()
			os.Remove(name)
		}
	}()
	if _, err := tmp.Write(data); err != nil {
		return err
	}
	if err := tmp.Sync(); err != nil {
		return err
	}
	if err := tmp.Close(); err != nil {
		return err
	}
	if err := os.Chmod(name, 0600); err != nil {
		return err
	}
	if err := os.Rename(name, s.StatePath()); err != nil {
		return err
	}
	ok = true
	return nil
}
