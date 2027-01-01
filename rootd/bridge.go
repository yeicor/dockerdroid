package main

import (
	"context"
	"crypto/rand"
	"crypto/subtle"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"log"
	"net"
	"net/http"
	"os"
	"path/filepath"
	"regexp"
	"sort"
	"strconv"
	"strings"
	"sync"
	"syscall"
	"time"
)

type authCred struct {
	Registry string `json:"registry"`
	Username string `json:"username"`
	Password string `json:"password"`
}

type authStore struct {
	mu    sync.Mutex
	path  string
	creds map[string]authCred
}

func newAuthStore(path string) *authStore {
	a := &authStore{path: path, creds: map[string]authCred{}}
	if data, err := os.ReadFile(path); err == nil {
		var list []authCred
		if json.Unmarshal(data, &list) == nil {
			for _, c := range list {
				a.creds[normalizeRegistry(c.Registry)] = c
			}
		}
	}
	return a
}

type authCredentialSummary struct {
	Registry string `json:"registry"`
	Username string `json:"username"`
}

func (a *authStore) list() []authCredentialSummary {
	a.mu.Lock()
	defer a.mu.Unlock()
	out := make([]authCredentialSummary, 0, len(a.creds))
	for _, c := range a.creds {
		out = append(out, authCredentialSummary{Registry: c.Registry, Username: c.Username})
	}
	sort.Slice(out, func(i, j int) bool { return out[i].Registry < out[j].Registry })
	return out
}

func (a *authStore) set(registry, username, password string) error {
	key := normalizeRegistry(registry)
	a.mu.Lock()
	defer a.mu.Unlock()
	if username == "" && password == "" {
		delete(a.creds, key)
	} else {
		a.creds[key] = authCred{Registry: registry, Username: username, Password: password}
	}
	list := make([]authCred, 0, len(a.creds))
	for _, c := range a.creds {
		list = append(list, c)
	}
	sort.Slice(list, func(i, j int) bool { return list[i].Registry < list[j].Registry })
	data, _ := json.MarshalIndent(list, "", "  ")
	tmp := a.path + ".tmp"
	if err := os.WriteFile(tmp, data, 0o600); err != nil {
		return err
	}
	return os.Rename(tmp, a.path)
}

func normalizeRegistry(host string) string {
	h := strings.ToLower(strings.TrimSpace(host))
	h = strings.TrimPrefix(h, "https://")
	h = strings.TrimPrefix(h, "http://")
	h = strings.TrimSuffix(h, "/")
	switch h {
	case "registry-1.docker.io", "index.docker.io", "docker.io":
		return "docker.io"
	}
	if i := strings.IndexByte(h, '/'); i > 0 {
		h = h[:i]
	}
	return h
}

func registryFromRef(ref string) string {
	r := strings.TrimSpace(ref)
	r = strings.TrimPrefix(r, "docker://")
	if at := strings.IndexByte(r, '@'); at >= 0 {
		r = r[:at]
	}
	if slash := strings.IndexByte(r, '/'); slash > 0 {
		first := r[:slash]
		if strings.ContainsAny(first, ".:") || first == "localhost" {
			return normalizeRegistry(first)
		}
	}
	return "docker.io"
}

func (a *authStore) headerFor(ref string) string {
	reg := registryFromRef(ref)
	a.mu.Lock()
	c, ok := a.creds[reg]
	if !ok && reg == "docker.io" {
		c, ok = a.creds["registry-1.docker.io"]
	}
	a.mu.Unlock()
	if !ok || (c.Username == "" && c.Password == "") {
		return ""
	}
	server := reg
	if server == "docker.io" {
		server = "https://index.docker.io/v1/"
	}
	payload, _ := json.Marshal(map[string]string{
		"username":      c.Username,
		"password":      c.Password,
		"serveraddress": server,
	})
	return encodeBase64(payload)
}

type execSession struct {
	mu          sync.Mutex
	ID          string
	ContainerID string
	Title       string
	Command     string
	Tty         bool
	Running     bool
	ExitCode    int
	raw         net.Conn
}

func (s *execSession) view() map[string]any {
	s.mu.Lock()
	defer s.mu.Unlock()
	return map[string]any{
		"id":          s.ID,
		"containerId": s.ContainerID,
		"title":       s.Title,
		"command":     s.Command,
		"running":     s.Running,
		"exitCode":    s.ExitCode,
	}
}

type bridge struct {
	d             *dockerClient
	token         string
	addr          string
	ln            net.Listener
	srv           *http.Server
	auth          *authStore
	engineVersion string
	apiVersion    string
	sessionsMu    sync.Mutex
	sessions      map[string]*execSession
	secure        *secureSessionManager
}

var wsUpgraderCheck = func(r *http.Request) bool { return true }

// defaultEngineVersion is injected from scripts/runtime-pins.env at build
// time and is only used if dockerd's /version endpoint is unavailable.
var defaultEngineVersion = "unknown"

func randomToken() string {
	buf := make([]byte, 32)
	if _, err := rand.Read(buf); err != nil {
		return fmt.Sprintf("%d", time.Now().UnixNano())
	}
	return hex.EncodeToString(buf)
}

func startBridge(d *dockerClient, uid int) (*bridge, error) {
	ln, err := net.Listen("tcp4", "127.0.0.1:0")
	if err != nil {
		return nil, err
	}
	b := &bridge{
		d:          d,
		token:      randomToken(),
		addr:       ln.Addr().String(),
		ln:         ln,
		auth:       newAuthStore(filepath.Join(runtimeDir, "auth.json")),
		sessions:   map[string]*execSession{},
		apiVersion: "unknown",
	}
	var ver struct {
		Version    string `json:"Version"`
		APIVersion string `json:"ApiVersion"`
	}
	if _, _, err := d.doJSON(5*time.Second, "GET", "/version", nil, &ver); err == nil {
		if ver.Version != "" {
			b.engineVersion = ver.Version
		}
		if ver.APIVersion != "" {
			b.apiVersion = ver.APIVersion
		}
	}
	if b.engineVersion == "" || b.engineVersion == "library-import" {
		b.engineVersion = defaultEngineVersion
	}
	b.secure = newSecureSessionManager(b)
	mux := http.NewServeMux()
	b.registerRoutes(mux)
	b.srv = &http.Server{
		Handler:           b.authMiddleware(mux),
		ReadHeaderTimeout: 10 * time.Second,
	}
	go func() {
		if err := b.srv.Serve(ln); err != nil && err != http.ErrServerClosed {
			log.Printf("API bridge stopped: %v", err)
		}
	}()
	return b, nil
}

func tokenEqual(got, want string) bool {
	if len(got) != len(want) {
		return false
	}
	return subtle.ConstantTimeCompare([]byte(got), []byte(want)) == 1
}

func (b *bridge) authMiddleware(next http.Handler) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		ok := false
		auth := r.Header.Get("Authorization")
		if tokenEqual(auth, "Bearer "+b.token) {
			ok = true
		}
		if !ok && strings.HasSuffix(r.URL.Path, "/attach") && tokenEqual(r.URL.Query().Get("token"), b.token) {
			ok = true
		}
		if !ok {
			writeErr(w, http.StatusUnauthorized, "unauthorized")
			return
		}
		next.ServeHTTP(w, r)
	})
}

func shutdownBridge(b *bridge) {
	if b == nil || b.srv == nil {
		return
	}
	if b.secure != nil {
		b.secure.stop()
	}
	b.sessionsMu.Lock()
	for _, s := range b.sessions {
		s.mu.Lock()
		if s.raw != nil {
			_ = s.raw.Close()
		}
		s.mu.Unlock()
	}
	b.sessionsMu.Unlock()
	ctx, cancel := context.WithTimeout(context.Background(), 2*time.Second)
	defer cancel()
	_ = b.srv.Shutdown(ctx)
	_ = b.ln.Close()
}

func writeOwnedFile(path string, data []byte, uid int) error {
	tmp := path + ".tmp"
	if err := os.WriteFile(tmp, data, 0o600); err != nil {
		return err
	}
	if uid >= 0 {
		_ = os.Chown(tmp, uid, uid)
	}
	if err := os.Rename(tmp, path); err != nil {
		_ = os.Remove(tmp)
		return err
	}
	return os.Chmod(path, 0o600)
}

func writeHandshake(path string, b *bridge, uid int) error {
	hs := map[string]any{
		"version":    "Docker " + b.engineVersion + " (source-patched Moby dockerd)",
		"apiVersion": b.apiVersion,
		"listenAddr": b.addr,
		"token":      b.token,
		"unixSocket": sockPath,
		"dataDir":    dataRoot,
		"pid":        os.Getpid(),
		"startedAt":  time.Now().UTC().Format(time.RFC3339),
	}
	data, err := json.MarshalIndent(hs, "", "  ")
	if err != nil {
		return err
	}
	return writeOwnedFile(path, data, uid)
}

func writeJSON(w http.ResponseWriter, status int, v any) {
	w.Header().Set("Content-Type", "application/json; charset=utf-8")
	w.WriteHeader(status)
	_ = json.NewEncoder(w).Encode(v)
}

func writeErr(w http.ResponseWriter, status int, message string) {
	writeJSON(w, status, map[string]any{"error": message})
}

func writeDockerErr(w http.ResponseWriter, err error) {
	status := http.StatusInternalServerError
	var de *dockerStatusError
	if errorsAs(err, &de) {
		if de.Status >= 400 && de.Status < 600 {
			status = de.Status
		}
	}
	writeErr(w, status, err.Error())
}

func errorsAs(err error, target **dockerStatusError) bool {
	if err == nil {
		return false
	}
	if de, ok := err.(*dockerStatusError); ok {
		*target = de
		return true
	}
	return false
}

// Mapping helpers for Docker Engine JSON.

func asMap(v any) map[string]any {
	if m, ok := v.(map[string]any); ok {
		return m
	}
	return nil
}

func asSlice(v any) []any {
	if s, ok := v.([]any); ok {
		return s
	}
	return nil
}

func asString(v any) string {
	if s, ok := v.(string); ok {
		return s
	}
	return ""
}

func asBool(v any) bool {
	if b, ok := v.(bool); ok {
		return b
	}
	return false
}

func asNum(v any) float64 {
	switch n := v.(type) {
	case float64:
		return n
	case json.Number:
		f, _ := n.Float64()
		return f
	case int:
		return float64(n)
	case int64:
		return float64(n)
	}
	return 0
}

func stringSlice(v any) []string {
	arr := asSlice(v)
	out := make([]string, 0, len(arr))
	for _, item := range arr {
		if s, ok := item.(string); ok {
			out = append(out, s)
		}
	}
	return out
}

func stringMap(v any) map[string]string {
	out := map[string]string{}
	for k, val := range asMap(v) {
		if s, ok := val.(string); ok {
			out[k] = s
		}
	}
	return out
}

func normalizeKeyValues(values map[string]string) (map[string]string, error) {
	out := map[string]string{}
	for rawKey, rawValue := range values {
		key := strings.TrimSpace(rawKey)
		if key == "" {
			continue
		}
		if len(key) > 255 {
			return nil, fmt.Errorf("key is too long: %s", key)
		}
		if strings.ContainsAny(key, " \t\r\n=") {
			return nil, fmt.Errorf("invalid key: %s", key)
		}
		out[key] = strings.TrimSpace(rawValue)
	}
	return out, nil
}

var exitCodeRe = regexp.MustCompile(`\((\d+)\)`)

func parseExitCode(status string) int {
	if m := exitCodeRe.FindStringSubmatch(status); len(m) == 2 {
		if n, err := strconv.Atoi(m[1]); err == nil {
			return n
		}
	}
	return 0
}

func unixToRFC3339(v any) string {
	n := int64(asNum(v))
	if n <= 0 {
		return ""
	}
	return time.Unix(n, 0).UTC().Format(time.RFC3339)
}

func mapImageFromList(m map[string]any) map[string]any {
	id := asString(m["Id"])
	tags := stringSlice(m["RepoTags"])
	digests := stringSlice(m["RepoDigests"])
	source := ""
	if len(digests) > 0 {
		source = "registry"
	}
	return map[string]any{
		"id":       id,
		"repoTags": tags,
		"platform": "linux/arm64",
		"size":     int64(asNum(m["Size"])),
		"created":  unixToRFC3339(m["Created"]),
		"source":   source,
	}
}

func mapImageFromInspect(m map[string]any) map[string]any {
	id := asString(m["Id"])
	tags := stringSlice(m["RepoTags"])
	digests := stringSlice(m["RepoDigests"])
	source := ""
	if len(digests) > 0 {
		source = "registry"
	}
	osName := asString(m["Os"])
	arch := asString(m["Architecture"])
	if osName == "" {
		osName = "linux"
	}
	if arch == "" {
		arch = "arm64"
	}
	created := asString(m["Created"])
	if created == "" {
		created = unixToRFC3339(m["Created"])
	}
	return map[string]any{
		"id":       id,
		"repoTags": tags,
		"platform": osName + "/" + arch,
		"size":     int64(asNum(m["Size"])),
		"created":  created,
		"source":   source,
	}
}

func containerWire(id, name, image, command, state, status string, exitCode int, created string, labels map[string]string, entrypoint, cmd []string) map[string]any {
	agent := ""
	composeProject := ""
	composeService := ""
	if labels != nil {
		agent = labels["dockerdroid.agent"]
		composeProject = labels["com.docker.compose.project"]
		composeService = labels["com.docker.compose.service"]
	}
	if state == "" {
		state = "exited"
	}
	return map[string]any{
		"id":             id,
		"name":           name,
		"image":          image,
		"imageRef":       image,
		"command":        command,
		"cmd":            cmd,
		"entrypoint":     entrypoint,
		"state":          strings.ToLower(state),
		"status":         status,
		"exitCode":       exitCode,
		"createdAt":      created,
		"agent":          agent,
		"composeProject": composeProject,
		"composeService": composeService,
	}
}

func containerMounts(v any) []map[string]any {
	entries := asSlice(v)
	out := make([]map[string]any, 0, len(entries))
	for _, raw := range entries {
		m := asMap(raw)
		if m == nil {
			continue
		}
		out = append(out, map[string]any{
			"type":        asString(m["Type"]),
			"name":        asString(m["Name"]),
			"source":      asString(m["Source"]),
			"destination": asString(m["Destination"]),
			"mode":        asString(m["Mode"]),
			"rw":          asBool(m["RW"]),
		})
	}
	return out
}

func formatPortBinding(hostIP, hostPort string, private int, proto string) string {
	if proto == "" {
		proto = "tcp"
	}
	if hostPort == "" {
		return fmt.Sprintf("%d/%s", private, proto)
	}
	prefix := ""
	if hostIP != "" && hostIP != "0.0.0.0" && hostIP != "::" {
		prefix = hostIP + ":"
	}
	return fmt.Sprintf("%s%s->%d/%s", prefix, hostPort, private, proto)
}

func appendUniquePort(out []string, seen map[string]bool, port string) []string {
	if !seen[port] {
		seen[port] = true
		out = append(out, port)
	}
	return out
}

func containerPortsFromList(v any) []string {
	entries := asSlice(v)
	out := make([]string, 0, len(entries))
	seen := map[string]bool{}
	for _, raw := range entries {
		p := asMap(raw)
		if p == nil {
			continue
		}
		private := int(asNum(p["PrivatePort"]))
		if private <= 0 {
			continue
		}
		public := int(asNum(p["PublicPort"]))
		hostPort := ""
		if public > 0 {
			hostPort = strconv.Itoa(public)
		}
		out = appendUniquePort(out, seen, formatPortBinding(asString(p["IP"]), hostPort, private, asString(p["Type"])))
	}
	sort.Strings(out)
	return out
}

func containerPortsFromInspect(m map[string]any) []string {
	ns := asMap(m["NetworkSettings"])
	ports := asMap(ns["Ports"])
	if len(ports) == 0 {
		ports = asMap(asMap(m["HostConfig"])["PortBindings"])
	}
	out := make([]string, 0, len(ports))
	seen := map[string]bool{}
	keys := make([]string, 0, len(ports))
	for key := range ports {
		keys = append(keys, key)
	}
	sort.Strings(keys)
	for _, key := range keys {
		parts := strings.SplitN(key, "/", 2)
		private, err := strconv.Atoi(parts[0])
		if err != nil || private <= 0 {
			continue
		}
		proto := "tcp"
		if len(parts) == 2 && parts[1] != "" {
			proto = parts[1]
		}
		bindings := asSlice(ports[key])
		if len(bindings) == 0 {
			out = appendUniquePort(out, seen, formatPortBinding("", "", private, proto))
			continue
		}
		for _, raw := range bindings {
			b := asMap(raw)
			if b == nil {
				continue
			}
			hostPort := asString(b["HostPort"])
			if hostPort == "" {
				continue
			}
			out = appendUniquePort(out, seen, formatPortBinding(asString(b["HostIp"]), hostPort, private, proto))
		}
	}
	sort.Strings(out)
	return out
}

func containerFromList(item map[string]any) map[string]any {
	names := stringSlice(item["Names"])
	name := ""
	if len(names) > 0 {
		name = strings.TrimPrefix(names[0], "/")
	}
	labels := stringMap(item["Labels"])
	status := asString(item["Status"])
	state := strings.ToLower(asString(item["State"]))
	if state == "" {
		state = "exited"
	}
	c := containerWire(
		asString(item["Id"]),
		name,
		asString(item["Image"]),
		asString(item["Command"]),
		state,
		status,
		parseExitCode(status),
		unixToRFC3339(item["Created"]),
		labels,
		nil,
		nil,
	)
	c["mounts"] = containerMounts(item["Mounts"])
	c["ports"] = containerPortsFromList(item["Ports"])
	return c
}

func containerFromInspect(m map[string]any) map[string]any {
	cfg := asMap(m["Config"])
	if cfg == nil {
		cfg = map[string]any{}
	}
	st := asMap(m["State"])
	if st == nil {
		st = map[string]any{}
	}
	labels := stringMap(cfg["Labels"])
	entry := stringSlice(cfg["Entrypoint"])
	cmd := stringSlice(cfg["Cmd"])
	all := append(append([]string{}, entry...), cmd...)
	name := strings.TrimPrefix(asString(m["Name"]), "/")
	state := asString(st["Status"])
	if state == "" {
		if asBool(st["Running"]) {
			state = "running"
		} else {
			state = "exited"
		}
	}
	status := state
	if state == "running" {
		status = "Up"
	} else if state == "paused" {
		status = "Paused"
	} else if state == "exited" {
		status = fmt.Sprintf("Exited (%d)", int(asNum(st["ExitCode"])))
	}
	created := asString(m["Created"])
	c := containerWire(
		asString(m["Id"]),
		name,
		asString(cfg["Image"]),
		strings.Join(all, " "),
		state,
		status,
		int(asNum(st["ExitCode"])),
		created,
		labels,
		entry,
		cmd,
	)
	c["mounts"] = containerMounts(m["Mounts"])
	c["ports"] = containerPortsFromInspect(m)
	started := asString(st["StartedAt"])
	if strings.HasPrefix(started, "0001-01-01") {
		started = ""
	}
	finished := asString(st["FinishedAt"])
	if strings.HasPrefix(finished, "0001-01-01") {
		finished = ""
	}
	c["startedAt"] = started
	c["finishedAt"] = finished
	c["restartCount"] = int(asNum(m["RestartCount"]))
	hostConfig := asMap(m["HostConfig"])
	c["restartPolicy"] = restartPolicyLabel(hostConfig["RestartPolicy"])
	c["labels"] = labels
	c["env"] = stringSlice(cfg["Env"])
	c["user"] = asString(cfg["User"])
	c["workingDir"] = asString(cfg["WorkingDir"])
	c["hostname"] = asString(cfg["Hostname"])
	c["domainname"] = asString(cfg["Domainname"])
	c["tty"] = asBool(cfg["Tty"])
	c["openStdin"] = asBool(cfg["OpenStdin"])
	exposedKeys := make([]string, 0)
	if exposed := asMap(cfg["ExposedPorts"]); len(exposed) > 0 {
		for key := range exposed {
			exposedKeys = append(exposedKeys, key)
		}
		sort.Strings(exposedKeys)
	}
	c["exposedPorts"] = exposedKeys
	healthState := asMap(st["Health"])
	c["health"] = asString(healthState["Status"])
	healthLogs := make([]map[string]any, 0)
	if healthState != nil {
		rawLogs := asSlice(healthState["Log"])
		if len(rawLogs) > 20 {
			rawLogs = rawLogs[len(rawLogs)-20:]
		}
		for _, rawEntry := range rawLogs {
			entry := asMap(rawEntry)
			if entry == nil {
				continue
			}
			healthLogs = append(healthLogs, map[string]any{
				"start":    asString(entry["Start"]),
				"end":      asString(entry["End"]),
				"exitCode": int(asNum(entry["ExitCode"])),
				"output":   asString(entry["Output"]),
			})
		}
	}
	c["healthLog"] = healthLogs
	healthcheck := asMap(cfg["Healthcheck"])
	if healthcheck != nil {
		c["healthcheckTest"] = stringSlice(healthcheck["Test"])
		c["healthcheckIntervalSeconds"] = int64(asNum(healthcheck["Interval"])) / int64(time.Second)
		c["healthcheckTimeoutSeconds"] = int64(asNum(healthcheck["Timeout"])) / int64(time.Second)
		c["healthcheckStartPeriodSeconds"] = int64(asNum(healthcheck["StartPeriod"])) / int64(time.Second)
		c["healthcheckRetries"] = int(asNum(healthcheck["Retries"]))
	}
	c["oomKilled"] = asBool(st["OOMKilled"])
	c["error"] = asString(st["Error"])
	c["pid"] = int(asNum(st["Pid"]))
	c["imageId"] = asString(m["Image"])
	c["memoryBytes"] = int64(asNum(hostConfig["Memory"]))
	c["memoryReservationBytes"] = int64(asNum(hostConfig["MemoryReservation"]))
	c["memorySwapBytes"] = int64(asNum(hostConfig["MemorySwap"]))
	c["cpuShares"] = int64(asNum(hostConfig["CpuShares"]))
	c["nanoCpus"] = int64(asNum(hostConfig["NanoCpus"]))
	c["cpuPeriod"] = int64(asNum(hostConfig["CpuPeriod"]))
	c["cpuQuota"] = int64(asNum(hostConfig["CpuQuota"]))
	c["cpusetCpus"] = asString(hostConfig["CpusetCpus"])
	c["cpusetMems"] = asString(hostConfig["CpusetMems"])
	c["blkioWeight"] = int64(asNum(hostConfig["BlkioWeight"]))
	if v, ok := hostConfig["MemorySwappiness"]; ok && v != nil {
		c["memorySwappiness"] = int(asNum(v))
	} else {
		c["memorySwappiness"] = -1
	}
	c["cgroupnsMode"] = asString(hostConfig["CgroupnsMode"])
	c["volumesFrom"] = stringSlice(hostConfig["VolumesFrom"])
	c["pidsLimit"] = int64(asNum(hostConfig["PidsLimit"]))
	c["groupAdd"] = stringSlice(hostConfig["GroupAdd"])
	if logConfig := asMap(hostConfig["LogConfig"]); logConfig != nil {
		c["logDriver"] = asString(logConfig["Type"])
		c["logOptions"] = stringMap(logConfig["Config"])
	}
	c["extraHosts"] = stringSlice(hostConfig["ExtraHosts"])
	c["dns"] = stringSlice(hostConfig["Dns"])
	c["dnsSearch"] = stringSlice(hostConfig["DnsSearch"])
	c["dnsOptions"] = stringSlice(hostConfig["DnsOptions"])
	c["ulimits"] = mapUlimits(hostConfig["Ulimits"])
	c["oomScoreAdj"] = int(asNum(hostConfig["OomScoreAdj"]))
	c["cgroupParent"] = asString(hostConfig["CgroupParent"])
	c["sysctls"] = stringMap(hostConfig["Sysctls"])
	c["tmpfs"] = stringMap(hostConfig["Tmpfs"])
	c["devices"] = mapDeviceSpecs(hostConfig["Devices"])
	c["securityOpt"] = stringSlice(hostConfig["SecurityOpt"])
	c["ipcMode"] = asString(hostConfig["IpcMode"])
	c["pidMode"] = asString(hostConfig["PidMode"])
	c["utsMode"] = asString(hostConfig["UTSMode"])
	c["shmSizeBytes"] = int64(asNum(hostConfig["ShmSize"]))
	c["stopSignal"] = asString(cfg["StopSignal"])
	c["stopTimeout"] = int(asNum(cfg["StopTimeout"]))
	c["readOnlyRootfs"] = asBool(hostConfig["ReadonlyRootfs"])
	c["autoRemove"] = asBool(hostConfig["AutoRemove"])
	c["privileged"] = asBool(hostConfig["Privileged"])
	c["init"] = asBool(hostConfig["Init"])
	c["networkMode"] = asString(hostConfig["NetworkMode"])
	c["capAdd"] = stringSlice(hostConfig["CapAdd"])
	c["capDrop"] = stringSlice(hostConfig["CapDrop"])
	networkAddresses := map[string]string{}
	networkAliases := map[string][]string{}
	networkSettings := asMap(m["NetworkSettings"])
	networkMap := asMap(networkSettings["Networks"])
	networkNames := make([]string, 0, len(networkMap))
	for netName := range networkMap {
		networkNames = append(networkNames, netName)
	}
	sort.Strings(networkNames)
	macAddress := asString(cfg["MacAddress"])
	for _, netName := range networkNames {
		net := asMap(networkMap[netName])
		if net == nil {
			continue
		}
		parts := []string{}
		if ipv4 := asString(net["IPAddress"]); ipv4 != "" {
			parts = append(parts, ipv4)
		}
		if ipv6 := asString(net["GlobalIPv6Address"]); ipv6 != "" {
			parts = append(parts, ipv6)
		}
		if len(parts) > 0 {
			networkAddresses[netName] = strings.Join(parts, " · ")
		}
		if aliases := stringSlice(net["Aliases"]); len(aliases) > 0 {
			networkAliases[netName] = aliases
		}
		if macAddress == "" {
			macAddress = asString(net["MacAddress"])
		}
	}
	c["macAddress"] = macAddress
	c["networks"] = networkAddresses
	c["networkAliases"] = networkAliases
	return c
}

func storageStats(path string) (free, total int64) {
	var st syscall.Statfs_t
	if err := syscall.Statfs(path, &st); err != nil {
		return 0, 0
	}
	total = int64(st.Blocks) * int64(st.Bsize)
	free = int64(st.Bavail) * int64(st.Bsize)
	return
}

func normalizeImageRef(ref string) string {
	r := strings.TrimSpace(ref)
	if r == "" || strings.Contains(r, "@") {
		return r
	}
	lastSlash := strings.LastIndex(r, "/")
	lastColon := strings.LastIndex(r, ":")
	if lastColon <= lastSlash {
		return r + ":latest"
	}
	return r
}
