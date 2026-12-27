// Package apitypes defines the JSON wire types shared by the daemon, the
// Docker CLI shim and tests.
package apitypes

import (
	"dockerdroid/engine/internal/model"
)

// ErrorResponse is returned for any non-2xx JSON API response.
type ErrorResponse struct {
	Error string `json:"error"`
}

type PullRequest struct {
	Ref      string `json:"ref"`
	Platform string `json:"platform,omitempty"`
}

type PullResponse struct {
	Image  model.Image `json:"image"`
	Status string      `json:"status"`
}

type ImagesResponse struct {
	Images []model.Image `json:"images"`
}

type ImageResponse struct {
	Image model.Image `json:"image"`
}

type TagRequest struct {
	Source string `json:"source"`
	Target string `json:"target"`
}

type RemoveImagesRequest struct {
	Refs  []string `json:"refs"`
	Force bool     `json:"force,omitempty"`
}

type RemoveImagesResponse struct {
	Removed []string `json:"removed"`
}

type CreateContainerRequest struct {
	Image              string            `json:"image"`
	Name               string            `json:"name,omitempty"`
	Entrypoint         []string          `json:"entrypoint,omitempty"`
	OverrideEntrypoint bool              `json:"overrideEntrypoint,omitempty"`
	Cmd                []string          `json:"cmd,omitempty"`
	OverrideCmd        bool              `json:"overrideCmd,omitempty"`
	Env                []string          `json:"env,omitempty"`
	Workdir            string            `json:"workdir,omitempty"`
	User               string            `json:"user,omitempty"`
	Tty                bool              `json:"tty,omitempty"`
	OpenStdin          bool              `json:"openStdin,omitempty"`
	AutoRemove         bool              `json:"autoRemove,omitempty"`
	RestartPolicy      string            `json:"restartPolicy,omitempty"`
	Hostname           string            `json:"hostname,omitempty"`
	Binds              []string          `json:"binds,omitempty"`
	Ports              []string          `json:"ports,omitempty"`
	Labels             map[string]string `json:"labels,omitempty"`
	PullIfMissing      bool              `json:"pullIfMissing,omitempty"`
	Platform           string            `json:"platform,omitempty"`
	Agent              string            `json:"agent,omitempty"`
	StopSignal         string            `json:"stopSignal,omitempty"`
	PublishAllPorts    bool              `json:"publishAllPorts,omitempty"`
	ParentContainer    string            `json:"parentContainer,omitempty"`
}

type ContainerResponse struct {
	Container model.Container `json:"container"`
}

type ContainersResponse struct {
	Containers []model.ContainerSummary `json:"containers"`
}

type StopRequest struct {
	TimeoutSeconds int    `json:"timeoutSeconds,omitempty"`
	Signal         string `json:"signal,omitempty"`
}

type RemoveContainerRequest struct {
	Force   bool `json:"force,omitempty"`
	Volumes bool `json:"volumes,omitempty"`
}

type ExecRequest struct {
	Cmd        []string `json:"cmd"`
	Env        []string `json:"env,omitempty"`
	Workdir    string   `json:"workdir,omitempty"`
	User       string   `json:"user,omitempty"`
	Tty        bool     `json:"tty,omitempty"`
	OpenStdin  bool     `json:"openStdin,omitempty"`
	Detach     bool     `json:"detach,omitempty"`
	Privileged bool     `json:"privileged,omitempty"`
}

type SessionResponse struct {
	Session model.PTYSessionInfo `json:"session"`
}

type SessionsResponse struct {
	Sessions []model.PTYSessionInfo `json:"sessions"`
}

type VolumeRequest struct {
	Name   string            `json:"name"`
	Labels map[string]string `json:"labels,omitempty"`
}

type VolumeResponse struct {
	Volume model.Volume `json:"volume"`
}

type VolumesResponse struct {
	Volumes []model.Volume `json:"volumes"`
}

type AuthRequest struct {
	Registry string `json:"registry"`
	Username string `json:"username"`
	Password string `json:"password"`
}

type VersionInfo struct {
	Version   string `json:"version"`
	APIVersion string `json:"apiVersion"`
	Engine    string `json:"engine"`
	Platform  string `json:"platform"`
	Emulation bool   `json:"emulation"`
}

type DiagnosticCheck struct {
	Name    string `json:"name"`
	OK      bool   `json:"ok"`
	Detail  string `json:"detail"`
	Fix     string `json:"fix,omitempty"`
}

type Info struct {
	Version               string            `json:"version"`
	DataDir               string            `json:"dataDir"`
	RuntimeDir            string            `json:"runtimeDir"`
	OperatingSystem       string            `json:"operatingSystem"`
	Architecture          string            `json:"architecture"`
	NativeDockerSupported bool              `json:"nativeDockerSupported"`
	NativeDockerReason    string            `json:"nativeDockerReason"`
	HostNetworking        bool              `json:"hostNetworking"`
	Emulation             bool              `json:"emulation"`
	PidNamespace          string            `json:"pidNamespace,omitempty"`
	RunningContainers     int               `json:"runningContainers"`
	StoppedContainers     int               `json:"stoppedContainers"`
	Images                int               `json:"images"`
	Volumes               int               `json:"volumes"`
	StorageFreeBytes      uint64            `json:"storageFreeBytes"`
	StorageTotalBytes     uint64            `json:"storageTotalBytes"`
	Checks                []DiagnosticCheck `json:"checks"`
	Features              []string          `json:"features"`
}

// WSMessage is the JSON frame used by terminal/attach WebSockets.
type WSMessage struct {
	Type    string `json:"type"`             // data, input, resize, exit, error
	Stream  string `json:"stream,omitempty"` // stdout or stderr
	Data    string `json:"data,omitempty"`   // base64 for data/input
	Code    int    `json:"code,omitempty"`
	Cols    int    `json:"cols,omitempty"`
	Rows    int    `json:"rows,omitempty"`
	Message string `json:"message,omitempty"`
}

// BuildEvent is one NDJSON line emitted by POST /v1/build.
type BuildEvent struct {
	Stream  string      `json:"stream,omitempty"` // step, log, error, done
	Message string      `json:"message,omitempty"`
	Error   string      `json:"error,omitempty"`
	Image   *model.Image `json:"image,omitempty"`
	Tags    []string    `json:"tags,omitempty"`
}
