// Package model contains the on-disk and wire data model shared by the
// DockerDroid engine, CLI and API.
package model

import (
	"encoding/json"
	"fmt"
	"strings"
	"time"
)

// Platform describes an OCI image platform.
type Platform struct {
	OS           string `json:"os"`
	Architecture string `json:"architecture"`
	Variant      string `json:"variant,omitempty"`
	OSVersion    string `json:"os.version,omitempty"`
}

func (p Platform) Normalized() Platform {
	out := Platform{
		OS:           strings.ToLower(strings.TrimSpace(p.OS)),
		Architecture: strings.ToLower(strings.TrimSpace(p.Architecture)),
		Variant:      strings.ToLower(strings.TrimSpace(p.Variant)),
		OSVersion:    p.OSVersion,
	}
	if out.OS == "" {
		out.OS = "linux"
	}
	switch out.Architecture {
	case "x86_64", "x64":
		out.Architecture = "amd64"
	case "aarch64":
		out.Architecture = "arm64"
	case "armhf", "armv7", "armv7l":
		out.Architecture = "arm"
		if out.Variant == "" {
			out.Variant = "v7"
		}
	}
	if out.Architecture == "arm64" {
		// Docker Hub indexes generally report arm64/v8; treat arm64 and
		// arm64/v8 as equivalent when matching.
		out.Variant = ""
	}
	if out.Architecture == "amd64" {
		out.Variant = ""
	}
	return out
}

func (p Platform) String() string {
	p = p.Normalized()
	if p.Architecture == "arm" && p.Variant != "" {
		return p.OS + "/" + p.Architecture + "/" + p.Variant
	}
	return p.OS + "/" + p.Architecture
}

// ParsePlatform parses strings such as "linux/arm64", "linux/arm/v7" or "arm64".
func ParsePlatform(s string) Platform {
	s = strings.TrimSpace(strings.ToLower(s))
	if s == "" {
		return Platform{}
	}
	parts := strings.Split(s, "/")
	p := Platform{OS: "linux"}
	switch len(parts) {
	case 1:
		p.Architecture = parts[0]
	case 2:
		if parts[0] == "linux" || parts[0] == "windows" {
			p.OS = parts[0]
			p.Architecture = parts[1]
		} else {
			p.Architecture = parts[0]
			p.Variant = parts[1]
		}
	case 3:
		p.OS = parts[0]
		p.Architecture = parts[1]
		p.Variant = parts[2]
	}
	return p.Normalized()
}

func (p Platform) Equal(o Platform) bool {
	a, b := p.Normalized(), o.Normalized()
	return a.OS == b.OS && a.Architecture == b.Architecture && a.Variant == b.Variant
}

func (p Platform) Matches(o Platform) bool {
	a, b := p.Normalized(), o.Normalized()
	if a.OS != b.OS || a.Architecture != b.Architecture {
		return false
	}
	if a.Architecture == "arm" && a.Variant != "" && b.Variant != "" {
		return strings.HasPrefix(a.Variant, "v") && strings.HasPrefix(b.Variant, "v") && a.Variant[:2] == b.Variant[:2]
	}
	return true
}

// StringList accepts either a JSON array of strings, a single JSON string,
// or null. Old Docker images occasionally encode Cmd/Entrypoint as a string.
type StringList []string

func (s *StringList) UnmarshalJSON(b []byte) error {
	b = []byte(strings.TrimSpace(string(b)))
	if len(b) == 0 || string(b) == "null" {
		*s = nil
		return nil
	}
	if b[0] == '"' {
		var v string
		if err := json.Unmarshal(b, &v); err != nil {
			return err
		}
		*s = []string{v}
		return nil
	}
	var v []string
	if err := json.Unmarshal(b, &v); err != nil {
		return err
	}
	*s = v
	return nil
}

type ContainerConfig struct {
	User         string                     `json:"User,omitempty"`
	ExposedPorts map[string]json.RawMessage `json:"ExposedPorts,omitempty"`
	Env          []string                   `json:"Env,omitempty"`
	Entrypoint   StringList                 `json:"Entrypoint,omitempty"`
	Cmd          StringList                 `json:"Cmd,omitempty"`
	Volumes      map[string]json.RawMessage `json:"Volumes,omitempty"`
	WorkingDir   string                     `json:"WorkingDir,omitempty"`
	Labels       map[string]string          `json:"Labels,omitempty"`
	StopSignal   string                     `json:"StopSignal,omitempty"`
	Shell        StringList                 `json:"Shell,omitempty"`
}

type RootFS struct {
	Type      string   `json:"type"`
	DiffIDs   []string `json:"diff_ids"`
	OSVersion string   `json:"os.version,omitempty"`
}

// OCIConfig is the image configuration document (application/vnd.oci.image.config.v1+json).
type OCIConfig struct {
	Created      string          `json:"created,omitempty"`
	Architecture string          `json:"architecture"`
	OS           string          `json:"os"`
	Variant      string          `json:"variant,omitempty"`
	Config       ContainerConfig `json:"config"`
	RootFS       RootFS          `json:"rootfs"`
	History      []History       `json:"history,omitempty"`
}

type History struct {
	Created    string `json:"created,omitempty"`
	CreatedBy  string `json:"created_by,omitempty"`
	Author     string `json:"author,omitempty"`
	Comment    string `json:"comment,omitempty"`
	EmptyLayer bool   `json:"empty_layer,omitempty"`
}

func (c *OCIConfig) Platform() Platform {
	return Platform{OS: c.OS, Architecture: c.Architecture, Variant: c.Variant}.Normalized()
}

type Layer struct {
	Digest    string `json:"digest"`
	MediaType string `json:"mediaType"`
	Size      int64  `json:"size"`
	DiffID    string `json:"diffID,omitempty"`
}

type Image struct {
	ID             string    `json:"id"`
	RepoTags       []string  `json:"repoTags"`
	RepoDigests    []string  `json:"repoDigests,omitempty"`
	ManifestDigest string    `json:"manifestDigest,omitempty"`
	Platform       Platform  `json:"platform"`
	Config         OCIConfig `json:"config"`
	Layers         []Layer   `json:"layers"`
	Size           int64     `json:"size"`
	Created        string    `json:"created,omitempty"`
	Source         string    `json:"source,omitempty"`
}

func (i *Image) DisplayID() string {
	id := strings.TrimPrefix(i.ID, "sha256:")
	if len(id) > 12 {
		return id[:12]
	}
	return id
}

type Bind struct {
	HostPath  string `json:"hostPath"`
	GuestPath string `json:"guestPath"`
	ReadOnly  bool   `json:"readOnly,omitempty"`
	Type      string `json:"type,omitempty"` // bind, volume, injected
}

type PortMapping struct {
	HostIP        string `json:"hostIp,omitempty"`
	HostPort      int    `json:"hostPort"`
	ContainerPort int    `json:"containerPort"`
	Protocol      string `json:"protocol"`
}

type Container struct {
	ID              string            `json:"id"`
	Name            string            `json:"name"`
	ImageID         string            `json:"imageId"`
	ImageRef        string            `json:"imageRef"`
	Platform        Platform          `json:"platform"`
	CreatedAt       time.Time         `json:"createdAt"`
	State           string            `json:"state"` // created, running, exited, dead
	ExitCode        int               `json:"exitCode"`
	ErrorMsg        string            `json:"error,omitempty"`
	StartedAt       *time.Time        `json:"startedAt,omitempty"`
	FinishedAt      *time.Time        `json:"finishedAt,omitempty"`
	Entrypoint      []string          `json:"entrypoint,omitempty"`
	Cmd             []string          `json:"cmd,omitempty"`
	Env             []string          `json:"env,omitempty"`
	Workdir         string            `json:"workdir"`
	User            string            `json:"user,omitempty"`
	Tty             bool              `json:"tty"`
	OpenStdin       bool              `json:"openStdin,omitempty"`
	AutoRemove      bool              `json:"autoRemove,omitempty"`
	RestartPolicy   string            `json:"restartPolicy,omitempty"`
	Ports           []PortMapping     `json:"ports,omitempty"`
	Binds           []Bind            `json:"binds,omitempty"`
	Labels          map[string]string `json:"labels,omitempty"`
	Agent           string            `json:"agent,omitempty"`
	Hostname        string            `json:"hostname,omitempty"`
	Pid             int               `json:"pid,omitempty"`
	StopSignal      string            `json:"stopSignal,omitempty"`
	PublishAllPorts bool              `json:"publishAllPorts,omitempty"`
	RequestedBinds  []string          `json:"requestedBinds,omitempty"`
}

func (c *Container) DisplayID() string {
	if len(c.ID) > 12 {
		return c.ID[:12]
	}
	return c.ID
}

func (c *Container) FullCommand() string {
	all := append(append([]string{}, c.Entrypoint...), c.Cmd...)
	if len(all) == 0 {
		return ""
	}
	for i, s := range all {
		if strings.ContainsAny(s, " \t\"'") {
			all[i] = fmt.Sprintf("%q", s)
		}
	}
	return strings.Join(all, " ")
}

type Volume struct {
	Name       string            `json:"name"`
	Mountpoint string            `json:"mountpoint"`
	CreatedAt  time.Time         `json:"createdAt"`
	Labels     map[string]string `json:"labels,omitempty"`
}

type ContainerSummary struct {
	ID         string            `json:"id"`
	Name       string            `json:"name"`
	Image      string            `json:"image"`
	ImageID    string            `json:"imageId"`
	Command    string            `json:"command"`
	CreatedAt  time.Time         `json:"createdAt"`
	State      string            `json:"state"`
	Status     string            `json:"status"`
	ExitCode   int               `json:"exitCode"`
	Ports      []PortMapping     `json:"ports,omitempty"`
	Platform   Platform          `json:"platform"`
	Tty        bool              `json:"tty"`
	Agent      string            `json:"agent,omitempty"`
	AutoRemove bool              `json:"autoRemove,omitempty"`
	Labels     map[string]string `json:"labels,omitempty"`
}

type PTYSessionInfo struct {
	ID          string `json:"id"`
	ContainerID string `json:"containerId,omitempty"`
	Title       string `json:"title,omitempty"`
	Command     string `json:"command,omitempty"`
	Running     bool   `json:"running"`
	ExitCode    int    `json:"exitCode"`
	Cols        int    `json:"cols"`
	Rows        int    `json:"rows"`
	CreatedAt   string `json:"createdAt,omitempty"`
}
