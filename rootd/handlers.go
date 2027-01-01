package main

import (
	"bufio"
	"bytes"
	"context"
	"encoding/base64"
	"encoding/binary"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/url"
	"os"
	"path/filepath"
	"regexp"
	"strconv"
	"strings"
	"sync"
	"syscall"
	"time"

	"github.com/gorilla/websocket"
)

func (b *bridge) registerRoutes(mux *http.ServeMux) {
	mux.HandleFunc("GET /v1/info", b.handleInfo)
	mux.HandleFunc("GET /v1/images", b.handleImagesList)
	mux.HandleFunc("POST /v1/images/pull", b.handleImagesPull)
	mux.HandleFunc("POST /v1/images/remove", b.handleImagesRemove)
	mux.HandleFunc("GET /v1/containers", b.handleContainersList)
	mux.HandleFunc("POST /v1/containers", b.handleContainerCreate)
	mux.HandleFunc("GET /v1/containers/{ref}", b.handleContainerGet)
	mux.HandleFunc("POST /v1/containers/{ref}/start", b.handleContainerStart)
	mux.HandleFunc("POST /v1/containers/{ref}/stop", b.handleContainerStop)
	mux.HandleFunc("POST /v1/containers/{ref}/restart", b.handleContainerRestart)
	mux.HandleFunc("POST /v1/containers/{ref}/kill", b.handleContainerKill)
	mux.HandleFunc("POST /v1/containers/{ref}/pause", b.handleContainerPause)
	mux.HandleFunc("POST /v1/containers/{ref}/unpause", b.handleContainerUnpause)
	mux.HandleFunc("POST /v1/containers/{ref}/rename", b.handleContainerRename)
	mux.HandleFunc("POST /v1/containers/{ref}/update", b.handleContainerUpdate)
	mux.HandleFunc("POST /v1/containers/{ref}/commit", b.handleContainerCommit)
	mux.HandleFunc("DELETE /v1/containers/{ref}", b.handleContainerRemove)
	mux.HandleFunc("GET /v1/containers/{ref}/logs", b.handleContainerLogs)
	mux.HandleFunc("GET /v1/containers/{ref}/stats", b.handleContainerStats)
	mux.HandleFunc("GET /v1/containers/{ref}/top", b.handleContainerTop)
	mux.HandleFunc("POST /v1/containers/{ref}/exec", b.handleContainerExec)
	mux.HandleFunc("POST /v1/containers/{ref}/exec/run", b.handleContainerExecRun)
	mux.HandleFunc("GET /v1/containers/{ref}/changes", b.handleContainerChanges)
	mux.HandleFunc("GET /v1/containers/{ref}/export", b.handleContainerExport)
	mux.HandleFunc("GET /v1/sessions", b.handleSessionsList)
	mux.HandleFunc("GET /v1/sessions/{id}", b.handleSessionGet)
	mux.HandleFunc("DELETE /v1/sessions/{id}", b.handleSessionKill)
	mux.HandleFunc("GET /v1/sessions/{id}/attach", b.handleSessionAttach)
	mux.HandleFunc("POST /v1/dns", b.handleDNS)
	mux.HandleFunc("GET /v1/auth", b.handleAuthList)
	mux.HandleFunc("POST /v1/auth", b.handleAuth)
	mux.HandleFunc("GET /v1/secure-session/status", b.handleSecureSessionStatus)
	mux.HandleFunc("GET /v1/secure-session/logs", b.handleSecureSessionLogs)
	mux.HandleFunc("POST /v1/secure-session/configure", b.handleSecureSessionConfigure)
	mux.HandleFunc("POST /v1/secure-session/restart", b.handleSecureSessionRestart)
	mux.HandleFunc("POST /v1/shutdown", b.handleShutdown)
	b.registerImageRoutes(mux)
	b.registerBuildRoutes(mux)
	b.registerComposeRoutes(mux)
	b.registerResourceRoutes(mux)
	b.registerNetworkRoutes(mux)
	b.registerSystemRoutes(mux)
	b.registerEventRoutes(mux)
	b.registerArchiveRoutes(mux)
	b.registerFileRoutes(mux)
}

func encodeBase64(b []byte) string {
	return base64.StdEncoding.EncodeToString(b)
}

func (b *bridge) handleInfo(w http.ResponseWriter, r *http.Request) {
	var info, ver map[string]any
	if _, _, err := b.d.doJSON(8*time.Second, "GET", "/info", nil, &info); err != nil {
		writeDockerErr(w, err)
		return
	}
	_, _, _ = b.d.doJSON(5*time.Second, "GET", "/version", nil, &ver)
	engineVersion := asString(ver["Version"])
	if engineVersion == "" {
		engineVersion = b.engineVersion
	}
	apiVersion := asString(ver["ApiVersion"])
	if apiVersion == "" {
		apiVersion = b.apiVersion
	}
	running := int(asNum(info["ContainersRunning"]))
	stopped := int(asNum(info["ContainersStopped"]))
	images := int(asNum(info["Images"]))
	volumes := 0
	var volResp struct {
		Volumes []map[string]any `json:"Volumes"`
	}
	if _, _, err := b.d.doJSON(5*time.Second, "GET", "/volumes", nil, &volResp); err == nil {
		volumes = len(volResp.Volumes)
	}
	free, total := storageStats(dataRoot)
	arch := asString(info["Architecture"])
	if arch == "" {
		arch = "arm64"
	}
	osName := asString(info["OperatingSystem"])
	if osName == "" {
		osName = "Linux (Android)"
	}
	driver := asString(info["Driver"])
	if driver == "" {
		driver = "overlay2"
	}
	checks := diagnosticChecks(engineVersion, apiVersion, driver, asString(info["DockerRootDir"]), b.addr, os.Getpid())
	commitID := func(v any) string {
		return asString(asMap(v)["ID"])
	}
	minAPIVersion := asString(ver["MinAPIVersion"])
	goVersion := asString(info["GoVersion"])
	gitCommit := asString(info["GitCommit"])
	buildTime := asString(ver["BuildTime"])
	if goVersion == "" || gitCommit == "" || buildTime == "" || minAPIVersion == "" {
		for _, rawComponent := range asSlice(ver["Components"]) {
			component := asMap(rawComponent)
			if component == nil || asString(component["Name"]) != "Engine" {
				continue
			}
			details := asMap(component["Details"])
			if details == nil {
				continue
			}
			if minAPIVersion == "" {
				minAPIVersion = asString(details["MinAPIVersion"])
			}
			if goVersion == "" {
				goVersion = asString(details["GoVersion"])
			}
			if gitCommit == "" {
				gitCommit = asString(details["GitCommit"])
			}
			if buildTime == "" {
				buildTime = asString(details["BuildTime"])
			}
		}
	}
	kernelVersion := asString(info["KernelVersion"])
	writeJSON(w, http.StatusOK, map[string]any{
		"version":               engineVersion,
		"apiVersion":            apiVersion,
		"minApiVersion":         minAPIVersion,
		"goVersion":             goVersion,
		"gitCommit":             gitCommit,
		"buildTime":             buildTime,
		"kernelVersion":         kernelVersion,
		"ncpu":                  int(asNum(info["NCPU"])),
		"memoryTotalBytes":      int64(asNum(info["MemTotal"])),
		"storageDriver":         driver,
		"loggingDriver":         asString(info["LoggingDriver"]),
		"cgroupDriver":          asString(info["CgroupDriver"]),
		"cgroupVersion":         asString(info["CgroupVersion"]),
		"defaultRuntime":        asString(info["DefaultRuntime"]),
		"securityOptions":       stringSlice(info["SecurityOptions"]),
		"serverName":            asString(info["Name"]),
		"engineId":              asString(info["ID"]),
		"containerdVersion":     commitID(info["ContainerdCommit"]),
		"runcVersion":           commitID(info["RuncCommit"]),
		"initVersion":           commitID(info["InitCommit"]),
		"liveRestoreEnabled":    asBool(info["LiveRestoreEnabled"]),
		"dataDir":               dataRoot,
		"runtimeDir":            runtimeDir,
		"operatingSystem":       osName,
		"architecture":          arch,
		"nativeDockerSupported": true,
		"nativeDockerReason": "Real Docker Engine (source-patched Moby dockerd " + engineVersion + ") runs natively as root on ARM64 with overlay2 and bridge networking. " +
			"Because the stock LineageOS kernel lacks CONFIG_PID_NS/CONFIG_IPC_NS/CONFIG_SYSVIPC/CONFIG_POSIX_MQUEUE, dockerd omits PID and IPC namespaces and /dev/mqueue mounts; containers share the host PID/IPC context. " +
			"Android's iptables lacks addrtype, so dockerd runs with --iptables=false and rootd installs policy routing/NAT while docker-proxy publishes ports. " +
			"Container seccomp profiles are disabled (--seccomp-profile=unconfined) because APatch/KernelPatch su leaves the app seccomp filter chain attached when clearing seccomp mode, so applying a new profile re-activates the stale app filter. No emulation is used.",
		"hostNetworking":    false,
		"emulation":         false,
		"pidNamespace":      "shared with Android host (patched dockerd omits PID namespace)",
		"runningContainers": running,
		"stoppedContainers": stopped,
		"images":            images,
		"volumes":           volumes,
		"storageFreeBytes":  free,
		"storageTotalBytes": total,
		"checks":            checks,
		"features": []string{
			"real Moby dockerd " + engineVersion,
			"containerd + runc + overlay2",
			"native linux/arm64 only",
			"bridge networking + policy routing",
			"docker-proxy published ports",
			"docker CLI + Compose v5 + Buildx in containers",
			"nested Docker via /var/run/docker.sock",
		},
	})
}

// diagnosticChecks builds the /v1/info diagnostic list. Stock-kernel
// limitations that DockerDroid already works around are reported as warnings
// (ok=false, severity=warn) so the UI can distinguish them from real failures.
func diagnosticChecks(engineVersion, apiVersion, driver, rootDir, bridgeAddr string, pid int) []map[string]any {
	return []map[string]any{
		{
			"name":     "Root Docker daemon",
			"ok":       true,
			"severity": "ok",
			"detail":   fmt.Sprintf("Patched Moby dockerd %s running as root as a child of rootd (pid %d).", engineVersion, pid),
			"fix":      "",
		},
		{
			"name":     "Docker Engine API",
			"ok":       true,
			"severity": "ok",
			"detail":   fmt.Sprintf("Docker Engine API %s on %s; bridge guarded by a per-start bearer token on %s.", apiVersion, sockPath, bridgeAddr),
			"fix":      "",
		},
		{
			"name":     "Storage driver",
			"ok":       true,
			"severity": "ok",
			"detail":   fmt.Sprintf("%s on %s", driver, rootDir),
			"fix":      "",
		},
		{
			"name":     "Bridge networking & port publishing",
			"ok":       true,
			"severity": "ok",
			"detail":   "docker0 bridge, MASQUERADE + Android policy routing by rootd; published ports use docker-proxy because Android iptables lacks addrtype (dockerd --iptables=false).",
			"fix":      "",
		},
		{
			"name":     "Docker CLI, Compose, Buildx and socket inside containers",
			"ok":       true,
			"severity": "ok",
			"detail":   "Real docker CLI, Compose v5 and Buildx plugins plus /var/run/docker.sock are bind-mounted automatically by rootd.",
			"fix":      "",
		},
		{
			"name":     "PID/IPC namespace isolation",
			"ok":       false,
			"severity": "warn",
			"detail":   "Stock LineageOS ARM64 has CONFIG_PID_NS/CONFIG_IPC_NS/CONFIG_SYSVIPC/CONFIG_POSIX_MQUEUE disabled. Patched dockerd omits PID and IPC namespaces, so containers share the host PID/IPC context. DockerDroid already works around this at the cost of less isolation.",
			"fix":      "Requires a custom kernel to restore namespace isolation; Docker itself runs fine without them. Do not treat containers as a hostile-code sandbox.",
		},
		{
			"name":     "Container seccomp profiles",
			"ok":       false,
			"severity": "warn",
			"detail":   "Disabled with dockerd --seccomp-profile=unconfined. APatch/KernelPatch su clears the seccomp mode of app-spawned root processes but leaves the app's filter chain attached; installing any new OCI seccomp profile re-enables that stale filter and crashes runc init with SIGSYS on setgroups. DockerDroid already works around this at the cost of less isolation.",
			"fix":      "Containers still use mount/UTS/net/cgroup namespaces and dropped capabilities, but they are not an untrusted-code sandbox. A custom kernel/root implementation that fully detaches seccomp filters would allow re-enabling profiles.",
		},
	}
}

func imagePath(ref string) string {
	parts := strings.Split(ref, "/")
	for i := range parts {
		parts[i] = url.PathEscape(parts[i])
	}
	return strings.Join(parts, "/")
}

func (b *bridge) handleImagesList(w http.ResponseWriter, r *http.Request) {
	var list []map[string]any
	if _, _, err := b.d.doJSON(15*time.Second, "GET", "/images/json", nil, &list); err != nil {
		writeDockerErr(w, err)
		return
	}
	arr := make([]map[string]any, 0, len(list))
	for _, item := range list {
		arr = append(arr, mapImageFromList(item))
	}
	writeJSON(w, http.StatusOK, map[string]any{"images": arr})
}

func splitRefForPull(ref string) (fromImage, tag string) {
	r := strings.TrimSpace(ref)
	if strings.Contains(r, "@") {
		return r, ""
	}
	lastSlash := strings.LastIndex(r, "/")
	lastColon := strings.LastIndex(r, ":")
	if lastColon > lastSlash {
		fromImage = r[:lastColon]
		tag = r[lastColon+1:]
		if tag == "" {
			tag = "latest"
		}
		return fromImage, tag
	}
	// Match the Docker CLI, which tags bare repository names with :latest
	// before calling /images/create. Leaving the tag empty makes dockerd list
	// and pull every tag in the repository instead.
	return r, "latest"
}

func (b *bridge) pullImage(ctx context.Context, ref, platform string) error {
	ref = strings.TrimSpace(ref)
	if ref == "" {
		return errors.New("image reference is required")
	}
	platform = strings.TrimSpace(platform)
	if platform != "" && platform != "linux/arm64" && platform != "linux/aarch64" {
		return fmt.Errorf("unsupported platform %s: DockerDroid only runs native linux/arm64 images (no emulation)", platform)
	}
	fromImage, tag := splitRefForPull(ref)
	q := url.Values{}
	q.Set("fromImage", fromImage)
	if tag != "" {
		q.Set("tag", tag)
	}
	q.Set("platform", "linux/arm64")
	headers := map[string]string{}
	if auth := b.auth.headerFor(ref); auth != "" {
		headers["X-Registry-Auth"] = auth
	}
	resp, err := b.d.doRaw(ctx, "POST", "/images/create?"+q.Encode(), nil, headers)
	if err != nil {
		return err
	}
	defer resp.Body.Close()
	if resp.StatusCode < 200 || resp.StatusCode >= 300 {
		data, _ := io.ReadAll(io.LimitReader(resp.Body, 16*1024))
		return &dockerStatusError{Status: resp.StatusCode, Message: dockerErrorMessage(data, resp.StatusCode)}
	}
	dec := json.NewDecoder(resp.Body)
	for {
		var ev map[string]any
		if err := dec.Decode(&ev); err != nil {
			if err == io.EOF {
				break
			}
			return fmt.Errorf("reading pull stream: %w", err)
		}
		if msg := asString(ev["error"]); msg != "" {
			return errors.New(msg)
		}
		if ed := asMap(ev["errorDetail"]); ed != nil {
			if msg := asString(ed["message"]); msg != "" {
				return errors.New(msg)
			}
		}
	}
	return nil
}

func (b *bridge) imageInfo(ref string) map[string]any {
	var inspect map[string]any
	if _, _, err := b.d.doJSON(10*time.Second, "GET", "/images/"+imagePath(ref)+"/json", nil, &inspect); err == nil {
		return mapImageFromInspect(inspect)
	}
	var list []map[string]any
	if _, _, err := b.d.doJSON(10*time.Second, "GET", "/images/json", nil, &list); err == nil {
		norm := normalizeImageRef(ref)
		for _, item := range list {
			for _, tag := range stringSlice(item["RepoTags"]) {
				if tag == ref || tag == norm || normalizeImageRef(tag) == norm {
					return mapImageFromList(item)
				}
			}
		}
	}
	return map[string]any{
		"id":       "",
		"repoTags": []string{normalizeImageRef(ref)},
		"platform": "linux/arm64",
		"size":     int64(0),
		"created":  time.Now().UTC().Format(time.RFC3339),
		"source":   "registry",
	}
}

func (b *bridge) handleImagesPull(w http.ResponseWriter, r *http.Request) {
	var req struct {
		Ref      string `json:"ref"`
		Platform string `json:"platform"`
	}
	if err := json.NewDecoder(r.Body).Decode(&req); err != nil {
		writeErr(w, http.StatusBadRequest, "invalid JSON body: "+err.Error())
		return
	}
	if err := b.pullImage(r.Context(), req.Ref, req.Platform); err != nil {
		writeDockerErr(w, err)
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{
		"image":  b.imageInfo(req.Ref),
		"status": "pulled",
	})
}

func (b *bridge) handleImagesRemove(w http.ResponseWriter, r *http.Request) {
	var req struct {
		Refs  []string `json:"refs"`
		Force bool     `json:"force"`
	}
	if err := json.NewDecoder(r.Body).Decode(&req); err != nil {
		writeErr(w, http.StatusBadRequest, "invalid JSON body: "+err.Error())
		return
	}
	removed := make([]string, 0, len(req.Refs))
	for _, ref := range req.Refs {
		ref = strings.TrimSpace(ref)
		if ref == "" {
			continue
		}
		q := "?force=0"
		if req.Force {
			q = "?force=1"
		}
		if _, _, err := b.d.doJSON(30*time.Second, "DELETE", "/images/"+imagePath(ref)+q, nil, nil); err != nil {
			writeDockerErr(w, err)
			return
		}
		removed = append(removed, ref)
	}
	writeJSON(w, http.StatusOK, map[string]any{"removed": removed})
}

func (b *bridge) handleContainersList(w http.ResponseWriter, r *http.Request) {
	items, err := b.d.listContainers(true)
	if err != nil {
		writeDockerErr(w, err)
		return
	}
	arr := make([]map[string]any, 0, len(items))
	for _, item := range items {
		arr = append(arr, containerFromList(item))
	}
	writeJSON(w, http.StatusOK, map[string]any{"containers": arr})
}

func (b *bridge) inspectContainer(ref string) (map[string]any, error) {
	var item map[string]any
	if _, _, err := b.d.doJSON(10*time.Second, "GET", "/containers/"+url.PathEscape(ref)+"/json", nil, &item); err != nil {
		return nil, err
	}
	return containerFromInspect(item), nil
}

func (b *bridge) handleContainerGet(w http.ResponseWriter, r *http.Request) {
	ref := r.PathValue("ref")
	c, err := b.inspectContainer(ref)
	if err != nil {
		writeDockerErr(w, err)
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{"container": c})
}

type createContainerRequest struct {
	Image                  string              `json:"image"`
	Name                   string              `json:"name"`
	Hostname               string              `json:"hostname"`
	Domainname             string              `json:"domainname"`
	User                   string              `json:"user"`
	Entrypoint             []string            `json:"entrypoint"`
	OverrideEntrypoint     bool                `json:"overrideEntrypoint"`
	Cmd                    []string            `json:"cmd"`
	OverrideCmd            bool                `json:"overrideCmd"`
	Workdir                string              `json:"workdir"`
	Env                    []string            `json:"env"`
	Binds                  []string            `json:"binds"`
	Ports                  []string            `json:"ports"`
	Labels                 map[string]string   `json:"labels"`
	Agent                  string              `json:"agent"`
	PullIfMissing          bool                `json:"pullIfMissing"`
	Tty                    bool                `json:"tty"`
	OpenStdin              bool                `json:"openStdin"`
	NetworkMode            string              `json:"networkMode"`
	RestartPolicy          string              `json:"restartPolicy"`
	ReadOnlyRootfs         bool                `json:"readOnlyRootfs"`
	AutoRemove             bool                `json:"autoRemove"`
	Privileged             bool                `json:"privileged"`
	Init                   bool                `json:"init"`
	CapAdd                 []string            `json:"capAdd"`
	CapDrop                []string            `json:"capDrop"`
	MemoryBytes            int64               `json:"memoryBytes"`
	NanoCpus               int64               `json:"nanoCpus"`
	PidsLimit              int64               `json:"pidsLimit"`
	ExtraHosts             []string            `json:"extraHosts"`
	Dns                    []string            `json:"dns"`
	Sysctls                map[string]string   `json:"sysctls"`
	Tmpfs                  map[string]string   `json:"tmpfs"`
	Devices                []string            `json:"devices"`
	SecurityOpt            []string            `json:"securityOpt"`
	IpcMode                string              `json:"ipcMode"`
	PidMode                string              `json:"pidMode"`
	UtsMode                string              `json:"utsMode"`
	ShmSizeBytes           int64               `json:"shmSizeBytes"`
	StopSignal             string              `json:"stopSignal"`
	StopTimeout            int                 `json:"stopTimeout"`
	Healthcheck            *healthcheckRequest `json:"healthcheck"`
	LogDriver              string              `json:"logDriver"`
	LogOptions             map[string]string   `json:"logOptions"`
	GroupAdd               []string            `json:"groupAdd"`
	MemoryReservationBytes int64               `json:"memoryReservationBytes"`
	MemorySwapBytes        int64               `json:"memorySwapBytes"`
	CpuShares              int64               `json:"cpuShares"`
	NetworkAliases         []string            `json:"networkAliases"`
	IPv4Address            string              `json:"ipv4Address"`
	MacAddress             string              `json:"macAddress"`
	Expose                 []string            `json:"expose"`
	VolumesFrom            []string            `json:"volumesFrom"`
	CgroupnsMode           string              `json:"cgroupnsMode"`
	CpuPeriod              int64               `json:"cpuPeriod"`
	CpuQuota               int64               `json:"cpuQuota"`
	CpusetCpus             string              `json:"cpusetCpus"`
	CpusetMems             string              `json:"cpusetMems"`
	BlkioWeight            int64               `json:"blkioWeight"`
	MemorySwappiness       *int64              `json:"memorySwappiness"`
	Ulimits                []ulimitRequest     `json:"ulimits"`
	OomScoreAdj            *int64              `json:"oomScoreAdj"`
	CgroupParent           string              `json:"cgroupParent"`
	DnsSearch              []string            `json:"dnsSearch"`
	DnsOptions             []string            `json:"dnsOptions"`
}

var capabilityRe = regexp.MustCompile(`^[A-Z][A-Z0-9_]*$`)
var hostnameRe = regexp.MustCompile(`^[A-Za-z0-9][A-Za-z0-9.-]{0,252}$`)

func normalizeContainerName(name string) (string, error) {
	name = strings.TrimSpace(strings.TrimPrefix(strings.TrimSpace(name), "/"))
	if name == "" {
		return "", fmt.Errorf("container name is required")
	}
	if !containerNameRe.MatchString(name) {
		return "", fmt.Errorf("container name must start with a letter or digit and use letters, digits, '.', '-' or '_'")
	}
	return name, nil
}

func normalizeCapabilities(values []string) ([]string, error) {
	out := make([]string, 0, len(values))
	seen := map[string]bool{}
	for _, raw := range values {
		capName := strings.ToUpper(strings.TrimSpace(raw))
		if capName == "" {
			continue
		}
		if strings.HasPrefix(capName, "CAP_") {
			capName = strings.TrimPrefix(capName, "CAP_")
		}
		if !capabilityRe.MatchString(capName) {
			return nil, fmt.Errorf("invalid capability %q", raw)
		}
		if !seen[capName] {
			seen[capName] = true
			out = append(out, capName)
		}
	}
	return out, nil
}

func validateHostname(hostname string) error {
	if !hostnameRe.MatchString(hostname) {
		return fmt.Errorf("hostname must start with a letter or digit and use letters, digits, '.' or '-'")
	}
	return nil
}

func normalizeExtraHosts(values []string) ([]string, error) {
	out := make([]string, 0, len(values))
	seen := map[string]bool{}
	for _, raw := range values {
		spec := strings.TrimSpace(raw)
		if spec == "" {
			continue
		}
		if strings.ContainsAny(spec, " \t\r\n") {
			return nil, fmt.Errorf("extra host %q must not contain whitespace", raw)
		}
		host, ip, ok := strings.Cut(spec, ":")
		host = strings.TrimSpace(host)
		ip = strings.TrimSpace(ip)
		if !ok || host == "" || ip == "" {
			return nil, fmt.Errorf("extra host %q must be host:ip", raw)
		}
		if !hostnameRe.MatchString(host) {
			return nil, fmt.Errorf("invalid extra host name %q", host)
		}
		if ip != "host-gateway" {
			check := strings.TrimSuffix(strings.TrimPrefix(ip, "["), "]")
			if net.ParseIP(check) == nil {
				return nil, fmt.Errorf("invalid extra host IP %q", ip)
			}
		}
		normalized := host + ":" + ip
		if !seen[normalized] {
			seen[normalized] = true
			out = append(out, normalized)
		}
	}
	return out, nil
}

func normalizeDNS(values []string) ([]string, error) {
	out := make([]string, 0, len(values))
	seen := map[string]bool{}
	for _, raw := range values {
		server := strings.TrimSpace(raw)
		if server == "" {
			continue
		}
		if net.ParseIP(server) == nil {
			return nil, fmt.Errorf("invalid DNS server %q", raw)
		}
		if !seen[server] {
			seen[server] = true
			out = append(out, server)
		}
	}
	return out, nil
}

func normalizeSysctls(values map[string]string) (map[string]string, error) {
	out, err := normalizeKeyValues(values)
	if err != nil {
		return nil, err
	}
	for key, value := range out {
		if strings.ContainsAny(key, "\x00\r\n") || strings.ContainsAny(value, "\x00\r\n") {
			return nil, fmt.Errorf("invalid sysctl %q", key)
		}
	}
	return out, nil
}

func bindDestination(spec string) string {
	parts := strings.Split(spec, ":")
	if len(parts) >= 2 {
		return parts[1]
	}
	return ""
}

func envHasKey(env []string, key string) bool {
	prefix := key + "="
	for _, e := range env {
		if strings.HasPrefix(e, prefix) {
			return true
		}
	}
	return false
}

func (b *bridge) handleContainerCreate(w http.ResponseWriter, r *http.Request) {
	var req createContainerRequest
	if err := json.NewDecoder(r.Body).Decode(&req); err != nil {
		writeErr(w, http.StatusBadRequest, "invalid JSON body: "+err.Error())
		return
	}
	req.Image = strings.TrimSpace(req.Image)
	if req.Image == "" {
		writeErr(w, http.StatusBadRequest, "image is required")
		return
	}
	var exposedPorts map[string]struct{}
	var portBindings map[string][]map[string]string
	if len(req.Ports) > 0 {
		var err error
		exposedPorts, portBindings, err = parsePortMappings(req.Ports)
		if err != nil {
			writeErr(w, http.StatusBadRequest, err.Error())
			return
		}
	}
	restartPolicy, err := parseRestartPolicy(req.RestartPolicy)
	if err != nil {
		writeErr(w, http.StatusBadRequest, err.Error())
		return
	}
	name := strings.TrimSpace(req.Name)
	if name != "" {
		var err error
		name, err = normalizeContainerName(name)
		if err != nil {
			writeErr(w, http.StatusBadRequest, err.Error())
			return
		}
	}
	hostname := strings.TrimSpace(req.Hostname)
	if hostname != "" {
		if err := validateHostname(hostname); err != nil {
			writeErr(w, http.StatusBadRequest, err.Error())
			return
		}
	}
	domainname, err := normalizeDomainname(req.Domainname)
	if err != nil {
		writeErr(w, http.StatusBadRequest, err.Error())
		return
	}
	capAdd, err := normalizeCapabilities(req.CapAdd)
	if err != nil {
		writeErr(w, http.StatusBadRequest, "capAdd: "+err.Error())
		return
	}
	capDrop, err := normalizeCapabilities(req.CapDrop)
	if err != nil {
		writeErr(w, http.StatusBadRequest, "capDrop: "+err.Error())
		return
	}
	extraHosts, err := normalizeExtraHosts(req.ExtraHosts)
	if err != nil {
		writeErr(w, http.StatusBadRequest, "extraHosts: "+err.Error())
		return
	}
	dnsServers, err := normalizeDNS(req.Dns)
	if err != nil {
		writeErr(w, http.StatusBadRequest, "dns: "+err.Error())
		return
	}
	dnsSearch, err := normalizeDnsSearch(req.DnsSearch)
	if err != nil {
		writeErr(w, http.StatusBadRequest, "dnsSearch: "+err.Error())
		return
	}
	dnsOptions, err := normalizeDnsOptions(req.DnsOptions)
	if err != nil {
		writeErr(w, http.StatusBadRequest, "dnsOptions: "+err.Error())
		return
	}
	ulimits, err := normalizeUlimits(req.Ulimits)
	if err != nil {
		writeErr(w, http.StatusBadRequest, "ulimits: "+err.Error())
		return
	}
	cgroupParent, err := normalizeCgroupParent(req.CgroupParent)
	if err != nil {
		writeErr(w, http.StatusBadRequest, err.Error())
		return
	}
	if req.OomScoreAdj != nil {
		if err := validateOomScoreAdj(*req.OomScoreAdj); err != nil {
			writeErr(w, http.StatusBadRequest, err.Error())
			return
		}
	}
	sysctls, err := normalizeSysctls(req.Sysctls)
	if err != nil {
		writeErr(w, http.StatusBadRequest, "sysctls: "+err.Error())
		return
	}
	tmpfs, err := normalizeTmpfs(req.Tmpfs)
	if err != nil {
		writeErr(w, http.StatusBadRequest, "tmpfs: "+err.Error())
		return
	}
	devices, err := normalizeDevices(req.Devices)
	if err != nil {
		writeErr(w, http.StatusBadRequest, "devices: "+err.Error())
		return
	}
	securityOpts, err := normalizeSecurityOpts(req.SecurityOpt)
	if err != nil {
		writeErr(w, http.StatusBadRequest, "securityOpt: "+err.Error())
		return
	}
	ipcMode, err := normalizeNamespaceMode("ipcMode", req.IpcMode)
	if err != nil {
		writeErr(w, http.StatusBadRequest, err.Error())
		return
	}
	pidMode, err := normalizeNamespaceMode("pidMode", req.PidMode)
	if err != nil {
		writeErr(w, http.StatusBadRequest, err.Error())
		return
	}
	utsMode, err := normalizeNamespaceMode("utsMode", req.UtsMode)
	if err != nil {
		writeErr(w, http.StatusBadRequest, err.Error())
		return
	}
	stopSignal, err := normalizeStopSignal(req.StopSignal)
	if err != nil {
		writeErr(w, http.StatusBadRequest, err.Error())
		return
	}
	healthcheck, err := normalizeHealthcheck(req.Healthcheck)
	if err != nil {
		writeErr(w, http.StatusBadRequest, "healthcheck: "+err.Error())
		return
	}
	logConfig, err := normalizeLogConfig(req.LogDriver, req.LogOptions)
	if err != nil {
		writeErr(w, http.StatusBadRequest, err.Error())
		return
	}
	groupAdd, err := normalizeGroupAdd(req.GroupAdd)
	if err != nil {
		writeErr(w, http.StatusBadRequest, "groupAdd: "+err.Error())
		return
	}
	networkAliases, err := normalizeNetworkAliases(req.NetworkAliases)
	if err != nil {
		writeErr(w, http.StatusBadRequest, "networkAliases: "+err.Error())
		return
	}
	ipv4Address := strings.TrimSpace(req.IPv4Address)
	if ipv4Address != "" {
		ip := net.ParseIP(ipv4Address)
		if ip == nil || ip.To4() == nil {
			writeErr(w, http.StatusBadRequest, "ipv4Address must be a valid IPv4 address")
			return
		}
	}
	macAddress, err := normalizeMacAddress(req.MacAddress)
	if err != nil {
		writeErr(w, http.StatusBadRequest, err.Error())
		return
	}
	exposePorts, _, err := normalizeExposeSpecs(req.Expose)
	if err != nil {
		writeErr(w, http.StatusBadRequest, "expose: "+err.Error())
		return
	}
	volumesFrom, err := normalizeVolumesFrom(req.VolumesFrom)
	if err != nil {
		writeErr(w, http.StatusBadRequest, "volumesFrom: "+err.Error())
		return
	}
	cgroupnsMode, err := normalizeCgroupnsMode(req.CgroupnsMode)
	if err != nil {
		writeErr(w, http.StatusBadRequest, err.Error())
		return
	}
	networkMode := strings.TrimSpace(req.NetworkMode)
	if len(networkAliases) > 0 || ipv4Address != "" {
		if networkMode == "" || networkMode == "bridge" || networkMode == "host" || networkMode == "none" ||
			strings.HasPrefix(networkMode, "container:") {
			writeErr(w, http.StatusBadRequest, "network aliases and a static IPv4 address require a user-defined network")
			return
		}
	}
	if macAddress != "" && (networkMode == "host" || networkMode == "none" || strings.HasPrefix(networkMode, "container:")) {
		writeErr(w, http.StatusBadRequest, "a MAC address requires a bridge or user-defined network")
		return
	}
	if req.ShmSizeBytes < 0 {
		writeErr(w, http.StatusBadRequest, "shared memory size cannot be negative")
		return
	}
	if req.StopTimeout < 0 || req.StopTimeout > 86400 {
		writeErr(w, http.StatusBadRequest, "stop timeout must be between 0 and 86400 seconds")
		return
	}
	if req.MemoryBytes < 0 {
		writeErr(w, http.StatusBadRequest, "memory limit cannot be negative")
		return
	}
	if req.MemoryReservationBytes < 0 {
		writeErr(w, http.StatusBadRequest, "memory reservation cannot be negative")
		return
	}
	if req.MemorySwapBytes < -1 {
		writeErr(w, http.StatusBadRequest, "memory swap must be positive or -1 for unlimited")
		return
	}
	if req.MemoryBytes > 0 && req.MemoryReservationBytes > req.MemoryBytes {
		writeErr(w, http.StatusBadRequest, "memory reservation cannot exceed the memory limit")
		return
	}
	if req.MemorySwapBytes > 0 && req.MemoryBytes == 0 {
		writeErr(w, http.StatusBadRequest, "memory limit is required when setting memory swap")
		return
	}
	if req.MemorySwapBytes > 0 && req.MemoryBytes > 0 && req.MemorySwapBytes < req.MemoryBytes {
		writeErr(w, http.StatusBadRequest, "memory swap must be at least the memory limit (or -1 for unlimited)")
		return
	}
	if err := validateCpuShares(req.CpuShares); err != nil {
		writeErr(w, http.StatusBadRequest, err.Error())
		return
	}
	if req.NanoCpus < 0 {
		writeErr(w, http.StatusBadRequest, "CPU limit cannot be negative")
		return
	}
	if err := validateCpuPeriod(req.CpuPeriod); err != nil {
		writeErr(w, http.StatusBadRequest, err.Error())
		return
	}
	if err := validateCpuQuota(req.CpuQuota); err != nil {
		writeErr(w, http.StatusBadRequest, err.Error())
		return
	}
	cpusetCpus, err := normalizeCpuset("CPU set", req.CpusetCpus)
	if err != nil {
		writeErr(w, http.StatusBadRequest, err.Error())
		return
	}
	cpusetMems, err := normalizeCpuset("memory node set", req.CpusetMems)
	if err != nil {
		writeErr(w, http.StatusBadRequest, err.Error())
		return
	}
	if err := validateBlkioWeight(req.BlkioWeight); err != nil {
		writeErr(w, http.StatusBadRequest, err.Error())
		return
	}
	if req.MemorySwappiness != nil {
		if err := validateMemorySwappiness(*req.MemorySwappiness); err != nil {
			writeErr(w, http.StatusBadRequest, err.Error())
			return
		}
	}
	if req.PidsLimit < 0 {
		writeErr(w, http.StatusBadRequest, "PIDs limit cannot be negative")
		return
	}
	if req.PullIfMissing {
		if _, _, err := b.d.doJSON(10*time.Second, "GET", "/images/"+imagePath(normalizeImageRef(req.Image))+"/json", nil, nil); err != nil {
			if isDockerNotFound(err) {
				if err := b.pullImage(r.Context(), req.Image, ""); err != nil {
					writeDockerErr(w, err)
					return
				}
			}
		}
	}
	binds := append([]string{}, req.Binds...)
	haveDest := map[string]bool{}
	for _, spec := range binds {
		if dest := bindDestination(spec); dest != "" {
			haveDest[dest] = true
		}
	}
	injected := []struct {
		spec string
		dest string
	}{
		{filepath.Join(binDir, "docker") + ":/usr/local/bin/docker:ro", "/usr/local/bin/docker"},
		{filepath.Join(binDir, "docker-compose") + ":/usr/local/libexec/docker/cli-plugins/docker-compose:ro", "/usr/local/libexec/docker/cli-plugins/docker-compose"},
		{filepath.Join(binDir, "docker-buildx") + ":/usr/local/libexec/docker/cli-plugins/docker-buildx:ro", "/usr/local/libexec/docker/cli-plugins/docker-buildx"},
		{sockPath + ":/var/run/docker.sock", "/var/run/docker.sock"},
	}
	for _, inj := range injected {
		if !haveDest[inj.dest] {
			binds = append(binds, inj.spec)
		}
	}
	env := append([]string{}, req.Env...)
	if !envHasKey(env, "DOCKER_HOST") {
		env = append(env, "DOCKER_HOST=unix:///var/run/docker.sock")
	}
	labels := map[string]string{}
	for k, v := range req.Labels {
		labels[k] = v
	}
	if req.Agent != "" {
		labels["dockerdroid.agent"] = req.Agent
	}
	hostConfig := map[string]any{"Binds": binds}
	if networkMode != "" {
		hostConfig["NetworkMode"] = networkMode
	}
	if len(portBindings) > 0 {
		hostConfig["PortBindings"] = portBindings
	}
	if restartPolicy != nil {
		hostConfig["RestartPolicy"] = restartPolicy
	}
	if req.ReadOnlyRootfs {
		hostConfig["ReadonlyRootfs"] = true
	}
	if req.AutoRemove {
		hostConfig["AutoRemove"] = true
	}
	if req.Privileged {
		hostConfig["Privileged"] = true
	}
	if req.Init {
		hostConfig["Init"] = true
	}
	if len(capAdd) > 0 {
		hostConfig["CapAdd"] = capAdd
	}
	if len(capDrop) > 0 {
		hostConfig["CapDrop"] = capDrop
	}
	if req.MemoryBytes > 0 {
		hostConfig["Memory"] = req.MemoryBytes
	}
	if req.MemoryReservationBytes > 0 {
		hostConfig["MemoryReservation"] = req.MemoryReservationBytes
	}
	if req.MemorySwapBytes != 0 {
		hostConfig["MemorySwap"] = req.MemorySwapBytes
	}
	if req.CpuShares > 0 {
		hostConfig["CpuShares"] = req.CpuShares
	}
	if req.NanoCpus > 0 {
		hostConfig["NanoCpus"] = req.NanoCpus
	}
	if req.CpuPeriod > 0 {
		hostConfig["CpuPeriod"] = req.CpuPeriod
	}
	if req.CpuQuota != 0 {
		hostConfig["CpuQuota"] = req.CpuQuota
	}
	if cpusetCpus != "" {
		hostConfig["CpusetCpus"] = cpusetCpus
	}
	if cpusetMems != "" {
		hostConfig["CpusetMems"] = cpusetMems
	}
	if req.BlkioWeight > 0 {
		hostConfig["BlkioWeight"] = req.BlkioWeight
	}
	if req.MemorySwappiness != nil {
		hostConfig["MemorySwappiness"] = *req.MemorySwappiness
	}
	if len(volumesFrom) > 0 {
		hostConfig["VolumesFrom"] = volumesFrom
	}
	if cgroupnsMode != "" {
		hostConfig["CgroupnsMode"] = cgroupnsMode
	}
	if req.PidsLimit > 0 {
		hostConfig["PidsLimit"] = req.PidsLimit
	}
	if len(groupAdd) > 0 {
		hostConfig["GroupAdd"] = groupAdd
	}
	if logConfig != nil {
		hostConfig["LogConfig"] = logConfig
	}
	if len(extraHosts) > 0 {
		hostConfig["ExtraHosts"] = extraHosts
	}
	if len(dnsServers) > 0 {
		hostConfig["Dns"] = dnsServers
	}
	if len(dnsSearch) > 0 {
		hostConfig["DnsSearch"] = dnsSearch
	}
	if len(dnsOptions) > 0 {
		hostConfig["DnsOptions"] = dnsOptions
	}
	if len(ulimits) > 0 {
		hostConfig["Ulimits"] = ulimits
	}
	if req.OomScoreAdj != nil {
		hostConfig["OomScoreAdj"] = *req.OomScoreAdj
	}
	if cgroupParent != "" {
		hostConfig["CgroupParent"] = cgroupParent
	}
	if len(sysctls) > 0 {
		hostConfig["Sysctls"] = sysctls
	}
	if len(tmpfs) > 0 {
		hostConfig["Tmpfs"] = tmpfs
	}
	if len(devices) > 0 {
		hostConfig["Devices"] = devices
	}
	if len(securityOpts) > 0 {
		hostConfig["SecurityOpt"] = securityOpts
	}
	if ipcMode != "" {
		hostConfig["IpcMode"] = ipcMode
	}
	if pidMode != "" {
		hostConfig["PidMode"] = pidMode
	}
	if utsMode != "" {
		hostConfig["UTSMode"] = utsMode
	}
	if req.ShmSizeBytes > 0 {
		hostConfig["ShmSize"] = req.ShmSizeBytes
	}
	body := map[string]any{
		"Image":      req.Image,
		"Tty":        req.Tty,
		"OpenStdin":  req.OpenStdin,
		"Env":        env,
		"Labels":     labels,
		"HostConfig": hostConfig,
	}
	if healthcheck != nil {
		body["Healthcheck"] = healthcheck
	}
	if stopSignal != "" {
		body["StopSignal"] = stopSignal
	}
	if req.StopTimeout > 0 {
		body["StopTimeout"] = req.StopTimeout
	}
	if len(networkAliases) > 0 || ipv4Address != "" || macAddress != "" {
		endpoint := map[string]any{}
		if len(networkAliases) > 0 {
			endpoint["Aliases"] = networkAliases
		}
		if ipv4Address != "" {
			endpoint["IPv4Address"] = ipv4Address
		}
		if macAddress != "" {
			endpoint["MacAddress"] = macAddress
		}
		endpointNetwork := networkMode
		if endpointNetwork == "" || endpointNetwork == "default" {
			endpointNetwork = "bridge"
		}
		body["NetworkingConfig"] = map[string]any{
			"EndpointsConfig": map[string]any{endpointNetwork: endpoint},
		}
	}
	if len(exposedPorts) == 0 && len(exposePorts) > 0 {
		exposedPorts = exposePorts
	} else {
		for key := range exposePorts {
			exposedPorts[key] = struct{}{}
		}
	}
	if len(exposedPorts) > 0 {
		body["ExposedPorts"] = exposedPorts
	}
	if req.OverrideEntrypoint {
		if req.Entrypoint == nil {
			body["Entrypoint"] = []string{}
		} else {
			body["Entrypoint"] = req.Entrypoint
		}
	}
	if req.OverrideCmd && req.Cmd != nil {
		body["Cmd"] = req.Cmd
	}
	if req.Workdir != "" {
		body["WorkingDir"] = req.Workdir
	}
	if hostname != "" {
		body["Hostname"] = hostname
	}
	if domainname != "" {
		body["Domainname"] = domainname
	}
	if strings.TrimSpace(req.User) != "" {
		body["User"] = strings.TrimSpace(req.User)
	}
	path := "/containers/create"
	if name != "" {
		path += "?name=" + url.QueryEscape(name)
	}
	var resp struct {
		Id       string   `json:"Id"`
		Warnings []string `json:"Warnings"`
	}
	if _, _, err := b.d.doJSON(60*time.Second, "POST", path, body, &resp); err != nil {
		writeDockerErr(w, err)
		return
	}
	c, err := b.inspectContainer(resp.Id)
	if err != nil {
		writeDockerErr(w, err)
		return
	}
	writeJSON(w, http.StatusCreated, map[string]any{"container": c})
}

func isDockerStatus(err error, status int) bool {
	var de *dockerStatusError
	return errors.As(err, &de) && de.Status == status
}

func (b *bridge) respondContainer(w http.ResponseWriter, ref string) {
	c, err := b.inspectContainer(ref)
	if err != nil {
		writeDockerErr(w, err)
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{"container": c})
}

func (b *bridge) handleContainerStart(w http.ResponseWriter, r *http.Request) {
	ref := r.PathValue("ref")
	_, _, err := b.d.doJSON(90*time.Second, "POST", "/containers/"+url.PathEscape(ref)+"/start", nil, nil)
	if err != nil && !isDockerStatus(err, http.StatusNotModified) {
		writeDockerErr(w, err)
		return
	}
	b.respondContainer(w, ref)
}

func (b *bridge) handleContainerStop(w http.ResponseWriter, r *http.Request) {
	ref := r.PathValue("ref")
	var req struct {
		TimeoutSeconds int `json:"timeoutSeconds"`
	}
	_ = json.NewDecoder(r.Body).Decode(&req)
	if req.TimeoutSeconds < 0 {
		req.TimeoutSeconds = 10
	}
	path := fmt.Sprintf("/containers/%s/stop?t=%d", url.PathEscape(ref), req.TimeoutSeconds)
	_, _, err := b.d.doJSON(90*time.Second, "POST", path, nil, nil)
	if err != nil && !isDockerStatus(err, http.StatusNotModified) {
		writeDockerErr(w, err)
		return
	}
	b.respondContainer(w, ref)
}

func (b *bridge) handleContainerRestart(w http.ResponseWriter, r *http.Request) {
	ref := r.PathValue("ref")
	var req struct {
		TimeoutSeconds int `json:"timeoutSeconds"`
	}
	_ = json.NewDecoder(r.Body).Decode(&req)
	if req.TimeoutSeconds < 0 {
		req.TimeoutSeconds = 10
	}
	path := fmt.Sprintf("/containers/%s/restart?t=%d", url.PathEscape(ref), req.TimeoutSeconds)
	if _, _, err := b.d.doJSON(120*time.Second, "POST", path, nil, nil); err != nil {
		writeDockerErr(w, err)
		return
	}
	b.respondContainer(w, ref)
}

func (b *bridge) containerAction(w http.ResponseWriter, ref, action string) {
	if _, _, err := b.d.doJSON(30*time.Second, "POST", "/containers/"+url.PathEscape(ref)+"/"+action, nil, nil); err != nil {
		if isDockerStatus(err, http.StatusConflict) || isContainerStateConflict(err) {
			writeErr(w, http.StatusConflict, err.Error())
			return
		}
		writeDockerErr(w, err)
		return
	}
	b.respondContainer(w, ref)
}

func isContainerStateConflict(err error) bool {
	msg := strings.ToLower(err.Error())
	return strings.Contains(msg, "is not paused") ||
		strings.Contains(msg, "is already paused") ||
		strings.Contains(msg, "is not running")
}

func (b *bridge) handleContainerPause(w http.ResponseWriter, r *http.Request) {
	b.containerAction(w, r.PathValue("ref"), "pause")
}

func (b *bridge) handleContainerUnpause(w http.ResponseWriter, r *http.Request) {
	b.containerAction(w, r.PathValue("ref"), "unpause")
}

func (b *bridge) handleContainerKill(w http.ResponseWriter, r *http.Request) {
	ref := r.PathValue("ref")
	path := "/containers/" + url.PathEscape(ref) + "/kill"
	if signal := r.URL.Query().Get("signal"); signal != "" {
		path += "?signal=" + url.QueryEscape(signal)
	}
	if _, _, err := b.d.doJSON(30*time.Second, "POST", path, nil, nil); err != nil {
		writeDockerErr(w, err)
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{"ok": true})
}

func (b *bridge) handleContainerRename(w http.ResponseWriter, r *http.Request) {
	ref := r.PathValue("ref")
	var req struct {
		Name string `json:"name"`
	}
	if err := json.NewDecoder(r.Body).Decode(&req); err != nil {
		writeErr(w, http.StatusBadRequest, "invalid JSON body: "+err.Error())
		return
	}
	name, err := normalizeContainerName(req.Name)
	if err != nil {
		writeErr(w, http.StatusBadRequest, err.Error())
		return
	}
	path := "/containers/" + url.PathEscape(ref) + "/rename?name=" + url.QueryEscape(name)
	if _, _, err := b.d.doJSON(30*time.Second, "POST", path, nil, nil); err != nil {
		if isDockerStatus(err, http.StatusConflict) {
			writeErr(w, http.StatusConflict, "a container with that name already exists")
			return
		}
		writeDockerErr(w, err)
		return
	}
	b.respondContainer(w, name)
}

type containerUpdateRequest struct {
	RestartPolicy          *string `json:"restartPolicy"`
	MemoryBytes            *int64  `json:"memoryBytes"`
	MemoryReservationBytes *int64  `json:"memoryReservationBytes"`
	MemorySwapBytes        *int64  `json:"memorySwapBytes"`
	CpuShares              *int64  `json:"cpuShares"`
	NanoCpus               *int64  `json:"nanoCpus"`
	PidsLimit              *int64  `json:"pidsLimit"`
	CpuPeriod              *int64  `json:"cpuPeriod"`
	CpuQuota               *int64  `json:"cpuQuota"`
	CpusetCpus             *string `json:"cpusetCpus"`
	CpusetMems             *string `json:"cpusetMems"`
	BlkioWeight            *int64  `json:"blkioWeight"`
	MemorySwappiness       *int64  `json:"memorySwappiness"`
}

func buildContainerUpdateBody(req containerUpdateRequest) (map[string]any, error) {
	body := map[string]any{}
	if req.RestartPolicy != nil {
		policy, err := parseRestartPolicy(*req.RestartPolicy)
		if err != nil {
			return nil, err
		}
		if policy == nil {
			policy = map[string]any{"Name": "no"}
		}
		body["RestartPolicy"] = policy
	}
	if req.MemoryBytes != nil {
		if *req.MemoryBytes < 0 {
			return nil, fmt.Errorf("memory limit cannot be negative")
		}
		body["Memory"] = *req.MemoryBytes
		body["MemorySwap"] = *req.MemoryBytes
	}
	if req.MemoryReservationBytes != nil {
		if *req.MemoryReservationBytes < 0 {
			return nil, fmt.Errorf("memory reservation cannot be negative")
		}
		if req.MemoryBytes != nil && *req.MemoryReservationBytes > *req.MemoryBytes {
			return nil, fmt.Errorf("memory reservation cannot exceed the memory limit")
		}
		body["MemoryReservation"] = *req.MemoryReservationBytes
	}
	if req.MemorySwapBytes != nil {
		if *req.MemorySwapBytes < -1 {
			return nil, fmt.Errorf("memory swap must be positive or -1 for unlimited")
		}
		if req.MemoryBytes != nil {
			if *req.MemorySwapBytes > 0 && *req.MemoryBytes == 0 {
				return nil, fmt.Errorf("memory limit is required when setting memory swap")
			}
			if *req.MemorySwapBytes > 0 && *req.MemoryBytes > 0 && *req.MemorySwapBytes < *req.MemoryBytes {
				return nil, fmt.Errorf("memory swap must be at least the memory limit (or -1 for unlimited)")
			}
		}
		body["MemorySwap"] = *req.MemorySwapBytes
	}
	if req.CpuShares != nil {
		if err := validateCpuShares(*req.CpuShares); err != nil {
			return nil, err
		}
		body["CpuShares"] = *req.CpuShares
	}
	if req.NanoCpus != nil {
		if *req.NanoCpus < 0 {
			return nil, fmt.Errorf("CPU limit cannot be negative")
		}
		body["NanoCpus"] = *req.NanoCpus
	}
	if req.PidsLimit != nil {
		if *req.PidsLimit < -1 {
			return nil, fmt.Errorf("PIDs limit must be positive or -1 for unlimited")
		}
		limit := *req.PidsLimit
		if limit == 0 {
			limit = -1
		}
		body["PidsLimit"] = limit
	}
	if req.CpuPeriod != nil {
		if err := validateCpuPeriod(*req.CpuPeriod); err != nil {
			return nil, err
		}
		body["CpuPeriod"] = *req.CpuPeriod
	}
	if req.CpuQuota != nil {
		if err := validateCpuQuota(*req.CpuQuota); err != nil {
			return nil, err
		}
		body["CpuQuota"] = *req.CpuQuota
	}
	if req.CpusetCpus != nil {
		cpuset, err := normalizeCpuset("CPU set", *req.CpusetCpus)
		if err != nil {
			return nil, err
		}
		body["CpusetCpus"] = cpuset
	}
	if req.CpusetMems != nil {
		mems, err := normalizeCpuset("memory node set", *req.CpusetMems)
		if err != nil {
			return nil, err
		}
		body["CpusetMems"] = mems
	}
	if req.BlkioWeight != nil {
		if err := validateBlkioWeight(*req.BlkioWeight); err != nil {
			return nil, err
		}
		body["BlkioWeight"] = *req.BlkioWeight
	}
	if req.MemorySwappiness != nil {
		if err := validateMemorySwappiness(*req.MemorySwappiness); err != nil {
			return nil, err
		}
		body["MemorySwappiness"] = *req.MemorySwappiness
	}
	if len(body) == 0 {
		return nil, fmt.Errorf("no update fields provided")
	}
	return body, nil
}

func (b *bridge) handleContainerUpdate(w http.ResponseWriter, r *http.Request) {
	ref := r.PathValue("ref")
	var req containerUpdateRequest
	if err := json.NewDecoder(r.Body).Decode(&req); err != nil {
		writeErr(w, http.StatusBadRequest, "invalid JSON body: "+err.Error())
		return
	}
	body, err := buildContainerUpdateBody(req)
	if err != nil {
		writeErr(w, http.StatusBadRequest, err.Error())
		return
	}
	path := "/containers/" + url.PathEscape(ref) + "/update"
	if _, _, err := b.d.doJSON(60*time.Second, "POST", path, body, nil); err != nil {
		writeDockerErr(w, err)
		return
	}
	b.respondContainer(w, ref)
}

func (b *bridge) handleContainerCommit(w http.ResponseWriter, r *http.Request) {
	ref := r.PathValue("ref")
	var req struct {
		Repo    string `json:"repo"`
		Tag     string `json:"tag"`
		Message string `json:"message"`
		Author  string `json:"author"`
		Pause   *bool  `json:"pause"`
	}
	if err := json.NewDecoder(r.Body).Decode(&req); err != nil {
		writeErr(w, http.StatusBadRequest, "invalid JSON body: "+err.Error())
		return
	}
	tag := strings.TrimSpace(req.Tag)
	if tag == "" {
		tag = "latest"
	}
	target := strings.TrimSpace(req.Repo) + ":" + tag
	repo, normalizedTag, err := splitImageTagTarget(target)
	if err != nil {
		writeErr(w, http.StatusBadRequest, err.Error())
		return
	}
	pause := true
	if req.Pause != nil {
		pause = *req.Pause
	}
	q := url.Values{}
	q.Set("container", ref)
	q.Set("repo", repo)
	q.Set("tag", normalizedTag)
	if msg := strings.TrimSpace(req.Message); msg != "" {
		q.Set("comment", msg)
	}
	if author := strings.TrimSpace(req.Author); author != "" {
		q.Set("author", author)
	}
	if !pause {
		q.Set("pause", "0")
	}
	var raw map[string]any
	if _, _, err := b.d.doJSON(120*time.Second, "POST", "/commit?"+q.Encode(), nil, &raw); err != nil {
		writeDockerErr(w, err)
		return
	}
	imageRef := repo + ":" + normalizedTag
	writeJSON(w, http.StatusOK, map[string]any{"image": b.imageInfo(imageRef), "id": asString(raw["Id"])})
}

func (b *bridge) handleContainerRemove(w http.ResponseWriter, r *http.Request) {
	ref := r.PathValue("ref")
	force := "0"
	if r.URL.Query().Get("force") == "1" || r.URL.Query().Get("force") == "true" {
		force = "1"
	}
	vols := "0"
	if r.URL.Query().Get("volumes") == "1" || r.URL.Query().Get("volumes") == "true" {
		vols = "1"
	}
	path := fmt.Sprintf("/containers/%s?force=%s&v=%s", url.PathEscape(ref), force, vols)
	if _, _, err := b.d.doJSON(90*time.Second, "DELETE", path, nil, nil); err != nil {
		writeDockerErr(w, err)
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{"ok": true})
}

func demuxDockerLogs(data []byte) string {
	var out bytes.Buffer
	i := 0
	for i+8 <= len(data) {
		if data[i] > 2 || data[i+1] != 0 || data[i+2] != 0 || data[i+3] != 0 {
			return string(data)
		}
		size := int(binary.BigEndian.Uint32(data[i+4 : i+8]))
		if size < 0 || i+8+size > len(data) {
			return string(data)
		}
		out.Write(data[i+8 : i+8+size])
		i += 8 + size
	}
	if i == len(data) {
		return out.String()
	}
	return string(data)
}

func (b *bridge) containerLogsText(ctx context.Context, ref, tail string, timestamps bool) (string, error) {
	if tail == "" {
		tail = "200"
	}
	ts := "0"
	if timestamps {
		ts = "1"
	}
	path := fmt.Sprintf("/containers/%s/logs?stdout=1&stderr=1&timestamps=%s&tail=%s", url.PathEscape(ref), ts, url.QueryEscape(tail))
	resp, err := b.d.doRaw(ctx, "GET", path, nil, nil)
	if err != nil {
		return "", err
	}
	defer resp.Body.Close()
	data, err := io.ReadAll(resp.Body)
	if err != nil {
		return "", err
	}
	if resp.StatusCode < 200 || resp.StatusCode >= 300 {
		return "", &dockerStatusError{Status: resp.StatusCode, Message: dockerErrorMessage(data, resp.StatusCode)}
	}
	text := demuxDockerLogs(data)
	var inspect struct {
		Config struct {
			Tty bool `json:"Tty"`
		} `json:"Config"`
	}
	if _, _, err := b.d.doJSON(5*time.Second, "GET", "/containers/"+url.PathEscape(ref)+"/json", nil, &inspect); err == nil && inspect.Config.Tty {
		text = string(data)
	}
	return text, nil
}

func (b *bridge) handleContainerLogs(w http.ResponseWriter, r *http.Request) {
	ref := r.PathValue("ref")
	tail := r.URL.Query().Get("tail")
	if tail == "" {
		tail = "200"
	}
	timestamps := r.URL.Query().Get("timestamps") == "1" || r.URL.Query().Get("timestamps") == "true"
	if r.URL.Query().Get("follow") == "1" || r.URL.Query().Get("follow") == "true" {
		b.streamContainerLogs(w, r, ref, tail, timestamps)
		return
	}
	ctx, cancel := context.WithTimeout(r.Context(), 30*time.Second)
	defer cancel()
	text, err := b.containerLogsText(ctx, ref, tail, timestamps)
	if err != nil {
		writeDockerErr(w, err)
		return
	}
	w.Header().Set("Content-Type", "text/plain; charset=utf-8")
	_, _ = io.WriteString(w, text)
}

func (b *bridge) streamContainerLogs(w http.ResponseWriter, r *http.Request, ref, tail string, timestamps bool) {
	ts := "0"
	if timestamps {
		ts = "1"
	}
	path := fmt.Sprintf("/containers/%s/logs?stdout=1&stderr=1&timestamps=%s&tail=%s&follow=1", url.PathEscape(ref), ts, url.QueryEscape(tail))
	resp, err := b.d.doRaw(r.Context(), "GET", path, nil, nil)
	if err != nil {
		writeDockerErr(w, err)
		return
	}
	defer resp.Body.Close()
	if resp.StatusCode < 200 || resp.StatusCode >= 300 {
		data, _ := io.ReadAll(io.LimitReader(resp.Body, 4096))
		writeDockerErr(w, &dockerStatusError{Status: resp.StatusCode, Message: dockerErrorMessage(data, resp.StatusCode)})
		return
	}
	flusher, ok := w.(http.Flusher)
	if !ok {
		writeErr(w, http.StatusInternalServerError, "streaming unsupported")
		return
	}
	var inspect struct {
		Config struct {
			Tty bool `json:"Tty"`
		} `json:"Config"`
	}
	tty := false
	if _, _, err := b.d.doJSON(5*time.Second, "GET", "/containers/"+url.PathEscape(ref)+"/json", nil, &inspect); err == nil {
		tty = inspect.Config.Tty
	}
	var reader io.Reader = resp.Body
	if !tty {
		reader = &dockerStreamReader{r: bufio.NewReaderSize(resp.Body, 32*1024)}
	}
	w.Header().Set("Content-Type", "text/plain; charset=utf-8")
	w.Header().Set("Cache-Control", "no-cache")
	w.Header().Set("X-Accel-Buffering", "no")
	w.WriteHeader(http.StatusOK)
	flusher.Flush()
	buf := make([]byte, 32*1024)
	for {
		n, err := reader.Read(buf)
		if n > 0 {
			if _, werr := w.Write(buf[:n]); werr != nil {
				return
			}
			flusher.Flush()
		}
		if err != nil {
			return
		}
	}
}

type execRequest struct {
	Cmd       []string `json:"cmd"`
	Tty       bool     `json:"tty"`
	OpenStdin bool     `json:"openStdin"`
	Workdir   string   `json:"workdir"`
	Env       []string `json:"env"`
	User      string   `json:"user"`
}

func normalizeExecRequest(req *execRequest) error {
	if len(req.Cmd) == 0 {
		return errors.New("cmd is required")
	}
	if len(req.Cmd) > maxExecRunArgs {
		return fmt.Errorf("too many command arguments (max %d)", maxExecRunArgs)
	}
	for i, arg := range req.Cmd {
		if strings.ContainsRune(arg, 0) || len(arg) > maxExecArgLen {
			return fmt.Errorf("invalid command argument %d", i)
		}
	}
	req.Workdir = strings.TrimSpace(req.Workdir)
	if req.Workdir != "" {
		if len(req.Workdir) > 1024 || strings.ContainsAny(req.Workdir, "\x00\r\n") ||
			!strings.HasPrefix(req.Workdir, "/") {
			return errors.New("workdir must be an absolute path")
		}
	}
	req.User = strings.TrimSpace(req.User)
	if strings.ContainsAny(req.User, "\x00\r\n") || len(req.User) > 128 {
		return errors.New("invalid user")
	}
	if len(req.Env) > maxExecEnvEntries {
		return fmt.Errorf("too many environment entries (max %d)", maxExecEnvEntries)
	}
	env := make([]string, 0, len(req.Env))
	for _, raw := range req.Env {
		entry := strings.TrimSpace(raw)
		if entry == "" {
			continue
		}
		if strings.ContainsAny(entry, "\x00\r\n") || len(entry) > maxExecArgLen {
			return errors.New("invalid environment entry")
		}
		if eq := strings.IndexByte(entry, '='); eq <= 0 {
			return fmt.Errorf("environment entry must be KEY=VALUE: %s", entry)
		}
		env = append(env, entry)
	}
	req.Env = env
	return nil
}

func (b *bridge) handleContainerExec(w http.ResponseWriter, r *http.Request) {
	ref := r.PathValue("ref")
	var req execRequest
	if err := json.NewDecoder(r.Body).Decode(&req); err != nil {
		writeErr(w, http.StatusBadRequest, "invalid JSON body: "+err.Error())
		return
	}
	if len(req.Cmd) == 0 {
		writeErr(w, http.StatusBadRequest, "cmd is required")
		return
	}
	if err := normalizeExecRequest(&req); err != nil {
		writeErr(w, http.StatusBadRequest, err.Error())
		return
	}
	body := map[string]any{
		"AttachStdin":  req.OpenStdin,
		"AttachStdout": true,
		"AttachStderr": true,
		"Tty":          req.Tty,
		"Cmd":          req.Cmd,
	}
	if req.Workdir != "" {
		body["WorkingDir"] = req.Workdir
	}
	if len(req.Env) > 0 {
		body["Env"] = req.Env
	}
	if user := strings.TrimSpace(req.User); user != "" {
		body["User"] = user
	}
	var resp struct {
		Id string `json:"Id"`
	}
	if _, _, err := b.d.doJSON(20*time.Second, "POST", "/containers/"+url.PathEscape(ref)+"/exec", body, &resp); err != nil {
		writeDockerErr(w, err)
		return
	}
	if resp.Id == "" {
		writeErr(w, http.StatusInternalServerError, "Docker did not return an exec id")
		return
	}
	sess := &execSession{
		ID:          resp.Id,
		ContainerID: ref,
		Title:       strings.Join(req.Cmd, " "),
		Command:     strings.Join(req.Cmd, " "),
		Tty:         req.Tty,
		Running:     false,
		ExitCode:    0,
	}
	b.sessionsMu.Lock()
	b.sessions[sess.ID] = sess
	b.sessionsMu.Unlock()
	writeJSON(w, http.StatusCreated, map[string]any{"session": sess.view()})
}

const (
	maxExecRunArgs     = 64
	maxExecArgLen      = 8192
	maxExecEnvEntries  = 64
	maxExecOutputBytes = 2 << 20
	execRunTimeout     = 120 * time.Second
)

type execRunRequest struct {
	Cmd     []string `json:"cmd"`
	Workdir string   `json:"workdir"`
	Env     []string `json:"env"`
	User    string   `json:"user"`
}

func normalizeExecRunRequest(req *execRunRequest) error {
	if len(req.Cmd) == 0 {
		return errors.New("cmd is required")
	}
	if len(req.Cmd) > maxExecRunArgs {
		return fmt.Errorf("too many command arguments (max %d)", maxExecRunArgs)
	}
	for i, arg := range req.Cmd {
		if strings.ContainsRune(arg, 0) || len(arg) > maxExecArgLen {
			return fmt.Errorf("invalid command argument %d", i)
		}
	}
	req.Workdir = strings.TrimSpace(req.Workdir)
	if req.Workdir != "" {
		if len(req.Workdir) > 1024 || strings.ContainsAny(req.Workdir, "\x00\r\n") ||
			!strings.HasPrefix(req.Workdir, "/") {
			return errors.New("workdir must be an absolute path")
		}
	}
	req.User = strings.TrimSpace(req.User)
	if strings.ContainsAny(req.User, "\x00\r\n") || len(req.User) > 128 {
		return errors.New("invalid user")
	}
	if len(req.Env) > maxExecEnvEntries {
		return fmt.Errorf("too many environment entries (max %d)", maxExecEnvEntries)
	}
	env := make([]string, 0, len(req.Env))
	for _, raw := range req.Env {
		entry := strings.TrimSpace(raw)
		if entry == "" {
			continue
		}
		if strings.ContainsAny(entry, "\x00\r\n") || len(entry) > maxExecArgLen {
			return errors.New("invalid environment entry")
		}
		if eq := strings.IndexByte(entry, '='); eq <= 0 {
			return fmt.Errorf("environment entry must be KEY=VALUE: %s", entry)
		}
		env = append(env, entry)
	}
	req.Env = env
	return nil
}

func (b *bridge) handleContainerExecRun(w http.ResponseWriter, r *http.Request) {
	ref := r.PathValue("ref")
	var req execRunRequest
	if err := json.NewDecoder(io.LimitReader(r.Body, 64*1024)).Decode(&req); err != nil {
		writeErr(w, http.StatusBadRequest, "invalid JSON body: "+err.Error())
		return
	}
	if err := normalizeExecRunRequest(&req); err != nil {
		writeErr(w, http.StatusBadRequest, err.Error())
		return
	}
	body := map[string]any{
		"AttachStdin":  false,
		"AttachStdout": true,
		"AttachStderr": true,
		"Tty":          false,
		"Cmd":          req.Cmd,
	}
	if req.Workdir != "" {
		body["WorkingDir"] = req.Workdir
	}
	if len(req.Env) > 0 {
		body["Env"] = req.Env
	}
	if req.User != "" {
		body["User"] = req.User
	}
	var created struct {
		Id string `json:"Id"`
	}
	if _, _, err := b.d.doJSON(20*time.Second, "POST", "/containers/"+url.PathEscape(ref)+"/exec", body, &created); err != nil {
		writeDockerErr(w, err)
		return
	}
	if created.Id == "" {
		writeErr(w, http.StatusInternalServerError, "Docker did not return an exec id")
		return
	}
	raw, br, err := b.dialExecStart(created.Id, false)
	if err != nil {
		writeDockerErr(w, err)
		return
	}
	_ = raw.SetDeadline(time.Now().Add(execRunTimeout))
	stream := &dockerStreamReader{r: br}
	data, readErr := io.ReadAll(io.LimitReader(stream, maxExecOutputBytes+1))
	truncated := len(data) > maxExecOutputBytes
	if truncated {
		data = data[:maxExecOutputBytes]
	}
	exitCode := 0
	if truncated {
		b.killExecProcess(created.Id)
		exitCode = -1
	} else if readErr != nil {
		if info, ierr := b.inspectExec(created.Id); ierr == nil && !info.Running {
			exitCode = info.ExitCode
		} else {
			b.killExecProcess(created.Id)
			exitCode = -1
		}
	} else {
		exitCode = b.waitExecExit(created.Id, 5*time.Second)
		if exitCode < 0 {
			b.killExecProcess(created.Id)
		}
	}
	_ = raw.Close()
	writeJSON(w, http.StatusOK, map[string]any{
		"output":    strings.ToValidUTF8(string(data), "\uFFFD"),
		"exitCode":  exitCode,
		"truncated": truncated,
	})
}

func containerChangeKind(code int) string {
	switch code {
	case 0:
		return "modified"
	case 1:
		return "added"
	case 2:
		return "deleted"
	default:
		return "changed"
	}
}

func mapContainerChanges(raw []map[string]any) []map[string]any {
	out := make([]map[string]any, 0, len(raw))
	for _, item := range raw {
		path := asString(item["Path"])
		if path == "" {
			continue
		}
		code := int(asNum(item["Kind"]))
		out = append(out, map[string]any{
			"path":     path,
			"kind":     containerChangeKind(code),
			"kindCode": code,
		})
	}
	return out
}

func archiveFileName(prefix, ref string) string {
	var b strings.Builder
	for _, ch := range strings.TrimSpace(ref) {
		switch {
		case ch >= 'a' && ch <= 'z', ch >= 'A' && ch <= 'Z', ch >= '0' && ch <= '9', ch == '.', ch == '-', ch == '_':
			b.WriteRune(ch)
		default:
			b.WriteByte('_')
		}
		if b.Len() >= 80 {
			break
		}
	}
	name := strings.Trim(b.String(), "._-")
	if name == "" {
		name = "archive"
	}
	return prefix + "-" + name + ".tar"
}

func (b *bridge) handleContainerChanges(w http.ResponseWriter, r *http.Request) {
	ref := r.PathValue("ref")
	var raw []map[string]any
	if _, _, err := b.d.doJSON(30*time.Second, "GET", "/containers/"+url.PathEscape(ref)+"/changes", nil, &raw); err != nil {
		writeDockerErr(w, err)
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{"changes": mapContainerChanges(raw)})
}

func (b *bridge) handleContainerExport(w http.ResponseWriter, r *http.Request) {
	ref := r.PathValue("ref")
	ctx, cancel := context.WithTimeout(r.Context(), 15*time.Minute)
	defer cancel()
	resp, err := b.d.doRaw(ctx, "GET", "/containers/"+url.PathEscape(ref)+"/export", nil, nil)
	if err != nil {
		writeDockerErr(w, err)
		return
	}
	defer resp.Body.Close()
	if resp.StatusCode < 200 || resp.StatusCode >= 300 {
		data, _ := io.ReadAll(io.LimitReader(resp.Body, 16*1024))
		writeDockerErr(w, &dockerStatusError{Status: resp.StatusCode, Message: dockerErrorMessage(data, resp.StatusCode)})
		return
	}
	w.Header().Set("Content-Type", "application/x-tar")
	w.Header().Set("Content-Disposition", fmt.Sprintf(`attachment; filename="%s"`, archiveFileName("container", ref)))
	w.WriteHeader(http.StatusOK)
	_, _ = io.Copy(w, resp.Body)
}

func (b *bridge) getSession(id string) *execSession {
	b.sessionsMu.Lock()
	defer b.sessionsMu.Unlock()
	return b.sessions[id]
}

func (b *bridge) handleSessionsList(w http.ResponseWriter, r *http.Request) {
	b.sessionsMu.Lock()
	arr := make([]map[string]any, 0, len(b.sessions))
	for _, s := range b.sessions {
		arr = append(arr, s.view())
	}
	b.sessionsMu.Unlock()
	writeJSON(w, http.StatusOK, map[string]any{"sessions": arr})
}

func (b *bridge) handleSessionGet(w http.ResponseWriter, r *http.Request) {
	s := b.getSession(r.PathValue("id"))
	if s == nil {
		writeErr(w, http.StatusNotFound, "session not found")
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{"session": s.view()})
}

type dockerExecInspect struct {
	ID       string `json:"ID"`
	Running  bool   `json:"Running"`
	ExitCode int    `json:"ExitCode"`
	Pid      int    `json:"Pid"`
}

func (b *bridge) inspectExec(id string) (dockerExecInspect, error) {
	var out dockerExecInspect
	_, _, err := b.d.doJSON(5*time.Second, "GET", "/exec/"+url.PathEscape(id)+"/json", nil, &out)
	return out, err
}

func (b *bridge) killExecProcess(id string) {
	info, err := b.inspectExec(id)
	if err != nil {
		return
	}
	if info.Pid > 1 {
		_ = syscall.Kill(info.Pid, syscall.SIGKILL)
	}
}

func (b *bridge) waitExecExit(id string, timeout time.Duration) int {
	deadline := time.Now().Add(timeout)
	code := -1
	for {
		info, err := b.inspectExec(id)
		if err == nil {
			if !info.Running {
				return info.ExitCode
			}
			code = -1
		}
		if time.Now().After(deadline) {
			return code
		}
		time.Sleep(60 * time.Millisecond)
	}
}

func (b *bridge) handleSessionKill(w http.ResponseWriter, r *http.Request) {
	id := r.PathValue("id")
	b.sessionsMu.Lock()
	sess := b.sessions[id]
	delete(b.sessions, id)
	b.sessionsMu.Unlock()
	if sess != nil {
		sess.mu.Lock()
		raw := sess.raw
		sess.mu.Unlock()
		b.killExecProcess(id)
		if raw != nil {
			_ = raw.Close()
		}
		sess.mu.Lock()
		sess.Running = false
		sess.ExitCode = -1
		sess.raw = nil
		sess.mu.Unlock()
	}
	writeJSON(w, http.StatusOK, map[string]any{"ok": true})
}

func (b *bridge) handleContainerExecKillAlias(w http.ResponseWriter, r *http.Request) {
	writeErr(w, http.StatusNotFound, "not found")
}

func (b *bridge) handleDNS(w http.ResponseWriter, r *http.Request) {
	var req struct {
		Servers []string `json:"servers"`
	}
	if err := json.NewDecoder(r.Body).Decode(&req); err != nil {
		writeErr(w, http.StatusBadRequest, "invalid JSON body: "+err.Error())
		return
	}
	if err := writeResolvServers(req.Servers); err != nil {
		writeErr(w, http.StatusBadRequest, err.Error())
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{"ok": true})
}

func (b *bridge) handleAuthList(w http.ResponseWriter, r *http.Request) {
	creds := b.auth.list()
	if creds == nil {
		creds = []authCredentialSummary{}
	}
	writeJSON(w, http.StatusOK, map[string]any{"credentials": creds})
}

func (b *bridge) handleAuth(w http.ResponseWriter, r *http.Request) {
	var req struct {
		Registry string `json:"registry"`
		Username string `json:"username"`
		Password string `json:"password"`
	}
	if err := json.NewDecoder(r.Body).Decode(&req); err != nil {
		writeErr(w, http.StatusBadRequest, "invalid JSON body: "+err.Error())
		return
	}
	if strings.TrimSpace(req.Registry) == "" {
		writeErr(w, http.StatusBadRequest, "registry is required")
		return
	}
	if err := b.auth.set(req.Registry, req.Username, req.Password); err != nil {
		writeErr(w, http.StatusInternalServerError, err.Error())
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{"ok": true})
}

func (b *bridge) handleShutdown(w http.ResponseWriter, r *http.Request) {
	writeJSON(w, http.StatusOK, map[string]any{"ok": true})
	go func() {
		time.Sleep(150 * time.Millisecond)
		_ = syscall.Kill(os.Getpid(), syscall.SIGTERM)
	}()
}

var wsUpgrader = websocket.Upgrader{
	ReadBufferSize:  32 * 1024,
	WriteBufferSize: 32 * 1024,
	CheckOrigin:     wsUpgraderCheck,
}

type wsInMessage struct {
	Type string `json:"type"`
	Data string `json:"data"`
	Cols int    `json:"cols"`
	Rows int    `json:"rows"`
}

func (b *bridge) dialExecStart(id string, tty bool) (net.Conn, *bufio.Reader, error) {
	raw, err := net.Dial("unix", sockPath)
	if err != nil {
		return nil, nil, err
	}
	body := fmt.Sprintf(`{"Detach":false,"Tty":%t}`, tty)
	req := fmt.Sprintf(
		"POST %s/exec/%s/start HTTP/1.1\r\n"+
			"Host: docker\r\n"+
			"User-Agent: Docker-Client\r\n"+
			"Content-Type: application/json\r\n"+
			"Connection: Upgrade\r\n"+
			"Upgrade: tcp\r\n"+
			"Content-Length: %d\r\n\r\n%s",
		dockerAPIPrefix, url.PathEscape(id), len(body), body,
	)
	if _, err := io.WriteString(raw, req); err != nil {
		_ = raw.Close()
		return nil, nil, err
	}
	br := bufio.NewReaderSize(raw, 32*1024)
	statusLine, err := br.ReadString('\n')
	if err != nil {
		_ = raw.Close()
		return nil, nil, err
	}
	statusLine = strings.TrimSpace(statusLine)
	fields := strings.Fields(statusLine)
	code := 0
	if len(fields) >= 2 {
		code, _ = strconv.Atoi(fields[1])
	}
	if code != http.StatusSwitchingProtocols && code != http.StatusOK {
		// Drain headers and return the daemon error message.
		for {
			line, err := br.ReadString('\n')
			if err != nil || strings.TrimSpace(line) == "" {
				break
			}
		}
		data, _ := io.ReadAll(io.LimitReader(br, 4096))
		_ = raw.Close()
		return nil, nil, fmt.Errorf("Docker exec start failed (HTTP %d): %s", code, dockerErrorMessage(data, code))
	}
	// Consume response headers up to the blank line, preserving any bytes
	// already buffered in br as the start of the exec stream.
	for {
		line, err := br.ReadString('\n')
		if err != nil {
			_ = raw.Close()
			return nil, nil, err
		}
		if strings.TrimSpace(line) == "" {
			break
		}
	}
	return raw, br, nil
}

func (b *bridge) resizeExec(id string, cols, rows int) {
	if cols <= 0 || rows <= 0 {
		return
	}
	q := url.Values{}
	q.Set("h", strconv.Itoa(rows))
	q.Set("w", strconv.Itoa(cols))
	_, _, _ = b.d.doJSON(5*time.Second, "POST", "/exec/"+url.PathEscape(id)+"/resize?"+q.Encode(), nil, nil)
}

// dockerStreamReader strips Docker's 8-byte multiplexed stream headers from
// non-TTY exec output.
type dockerStreamReader struct {
	r         *bufio.Reader
	remaining int
}

func (d *dockerStreamReader) Read(p []byte) (int, error) {
	if len(p) == 0 {
		return 0, nil
	}
	for d.remaining == 0 {
		var hdr [8]byte
		if _, err := io.ReadFull(d.r, hdr[:]); err != nil {
			return 0, err
		}
		d.remaining = int(binary.BigEndian.Uint32(hdr[4:8]))
	}
	if len(p) > d.remaining {
		p = p[:d.remaining]
	}
	n, err := d.r.Read(p)
	d.remaining -= n
	return n, err
}

func (b *bridge) handleSessionAttach(w http.ResponseWriter, r *http.Request) {
	id := r.PathValue("id")
	sess := b.getSession(id)
	if sess == nil {
		writeErr(w, http.StatusNotFound, "session not found")
		return
	}
	sess.mu.Lock()
	already := sess.Running
	tty := sess.Tty
	sess.mu.Unlock()
	if already {
		writeErr(w, http.StatusConflict, "session is already attached")
		return
	}
	conn, err := wsUpgrader.Upgrade(w, r, nil)
	if err != nil {
		return
	}
	defer conn.Close()
	var writeMu sync.Mutex
	send := func(v any) error {
		writeMu.Lock()
		defer writeMu.Unlock()
		return conn.WriteJSON(v)
	}
	sendErr := func(msg string) {
		_ = send(map[string]any{"type": "error", "message": msg})
	}
	raw, br, err := b.dialExecStart(id, tty)
	if err != nil {
		sendErr(err.Error())
		return
	}
	sess.mu.Lock()
	sess.Running = true
	sess.ExitCode = 0
	sess.raw = raw
	sess.mu.Unlock()
	var rawMu sync.Mutex
	writeRaw := func(data []byte) error {
		rawMu.Lock()
		defer rawMu.Unlock()
		_, err := raw.Write(data)
		return err
	}
	closeRaw := func() {
		rawMu.Lock()
		_ = raw.Close()
		rawMu.Unlock()
	}
	var stream io.Reader = br
	if !tty {
		stream = &dockerStreamReader{r: br}
	}
	dockerDone := make(chan struct{})
	go func() {
		defer close(dockerDone)
		buf := make([]byte, 32*1024)
		for {
			n, err := stream.Read(buf)
			if n > 0 {
				if send(map[string]any{
					"type": "data",
					"data": base64.StdEncoding.EncodeToString(buf[:n]),
				}) != nil {
					return
				}
			}
			if err != nil {
				return
			}
		}
	}()
	wsClosed := make(chan struct{})
	go func() {
		defer close(wsClosed)
		for {
			var msg wsInMessage
			if err := conn.ReadJSON(&msg); err != nil {
				return
			}
			switch msg.Type {
			case "input":
				data, err := base64.StdEncoding.DecodeString(msg.Data)
				if err != nil || len(data) == 0 {
					continue
				}
				if err := writeRaw(data); err != nil {
					return
				}
			case "resize":
				if msg.Cols > 0 && msg.Rows > 0 {
					go b.resizeExec(id, msg.Cols, msg.Rows)
				}
			}
		}
	}()
	finalCode := -1
	select {
	case <-dockerDone:
		info, ierr := b.inspectExec(id)
		if ierr == nil && info.Running {
			b.killExecProcess(id)
			finalCode = -1
		} else if ierr == nil {
			finalCode = info.ExitCode
		}
		_ = send(map[string]any{"type": "exit", "code": finalCode})
	case <-wsClosed:
		info, ierr := b.inspectExec(id)
		if ierr == nil && info.Running {
			b.killExecProcess(id)
		}
		closeRaw()
		select {
		case <-dockerDone:
		case <-time.After(3 * time.Second):
		}
	}
	sess.mu.Lock()
	sess.Running = false
	sess.ExitCode = finalCode
	sess.raw = nil
	sess.mu.Unlock()
	closeRaw()
	_ = conn.WriteControl(websocket.CloseMessage, websocket.FormatCloseMessage(websocket.CloseNormalClosure, ""), time.Now().Add(time.Second))
}
