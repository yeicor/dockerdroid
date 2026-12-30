package main

import (
	"fmt"
	"regexp"
	"strings"
	"time"
)

const (
	maxTmpfsEntries     = 64
	maxDeviceEntries    = 32
	maxSecurityOpts     = 32
	maxNamespaceModeLen = 128
	maxGroupAddEntries  = 64
	maxNetworkAliases   = 32
	maxHealthcheckTests = 64
	maxHealthcheckToken = 8192
	maxLogOptions       = 64
	maxLogValueLen      = 4096
	maxCpuShares        = 262144
)

var (
	devicePermissionsRe = regexp.MustCompile(`^[rwm]{1,3}$`)
	namespaceModeRe     = regexp.MustCompile(`^[A-Za-z0-9][A-Za-z0-9._:@/-]{0,127}$`)
	stopSignalRe        = regexp.MustCompile(`^[A-Za-z0-9][A-Za-z0-9+_-]{0,31}$`)
	groupAddRe          = regexp.MustCompile(`^[A-Za-z0-9_][A-Za-z0-9_.-]{0,63}$`)
	logDriverRe         = regexp.MustCompile(`^[a-z][a-z0-9_-]{0,31}$`)
	networkAliasRe      = regexp.MustCompile(`^[A-Za-z0-9][A-Za-z0-9_.-]{0,127}$`)
)

type healthcheckRequest struct {
	Test               []string `json:"test"`
	IntervalSeconds    int      `json:"intervalSeconds"`
	TimeoutSeconds     int      `json:"timeoutSeconds"`
	StartPeriodSeconds int      `json:"startPeriodSeconds"`
	Retries            int      `json:"retries"`
}

// normalizeHealthcheck validates a create-time healthcheck without silently
// changing its semantics. Durations use seconds in the bridge API and are
// converted to Docker's nanosecond values here.
func normalizeHealthcheck(req *healthcheckRequest) (map[string]any, error) {
	if req == nil {
		return nil, nil
	}
	empty := len(req.Test) == 0 && req.IntervalSeconds == 0 && req.TimeoutSeconds == 0 &&
		req.StartPeriodSeconds == 0 && req.Retries == 0
	if empty {
		return nil, nil
	}
	if len(req.Test) == 0 {
		return nil, fmt.Errorf("healthcheck test is required")
	}
	if len(req.Test) > maxHealthcheckTests {
		return nil, fmt.Errorf("healthcheck test has too many arguments (max %d)", maxHealthcheckTests)
	}
	kind := strings.ToUpper(strings.TrimSpace(req.Test[0]))
	test := make([]string, 0, len(req.Test))
	switch kind {
	case "NONE":
		if len(req.Test) != 1 {
			return nil, fmt.Errorf("healthcheck NONE must not include a command")
		}
		test = append(test, "NONE")
	case "CMD-SHELL":
		if len(req.Test) != 2 {
			return nil, fmt.Errorf("CMD-SHELL healthcheck requires exactly one command")
		}
		command := strings.TrimSpace(req.Test[1])
		if command == "" || len(command) > maxHealthcheckToken || strings.ContainsAny(command, "\x00\r\n") {
			return nil, fmt.Errorf("invalid healthcheck command")
		}
		test = append(test, "CMD-SHELL", command)
	case "CMD":
		if len(req.Test) < 2 {
			return nil, fmt.Errorf("CMD healthcheck requires a command")
		}
		test = append(test, "CMD")
		for _, raw := range req.Test[1:] {
			token := strings.TrimSpace(raw)
			if token == "" || len(token) > maxHealthcheckToken || strings.ContainsAny(token, "\x00\r\n") {
				return nil, fmt.Errorf("invalid healthcheck command argument")
			}
			test = append(test, token)
		}
	default:
		return nil, fmt.Errorf("healthcheck test must start with CMD, CMD-SHELL or NONE")
	}
	for name, value := range map[string]int{
		"interval":     req.IntervalSeconds,
		"timeout":      req.TimeoutSeconds,
		"start period": req.StartPeriodSeconds,
	} {
		if value < 0 || value > 86400 {
			return nil, fmt.Errorf("healthcheck %s must be between 0 and 86400 seconds", name)
		}
	}
	if req.Retries < 0 || req.Retries > 1000 {
		return nil, fmt.Errorf("healthcheck retries must be between 0 and 1000")
	}
	out := map[string]any{"Test": test}
	if req.IntervalSeconds > 0 {
		out["Interval"] = int64(req.IntervalSeconds) * int64(time.Second)
	}
	if req.TimeoutSeconds > 0 {
		out["Timeout"] = int64(req.TimeoutSeconds) * int64(time.Second)
	}
	if req.StartPeriodSeconds > 0 {
		out["StartPeriod"] = int64(req.StartPeriodSeconds) * int64(time.Second)
	}
	if req.Retries > 0 {
		out["Retries"] = req.Retries
	}
	return out, nil
}

func normalizeGroupAdd(values []string) ([]string, error) {
	out := make([]string, 0, len(values))
	seen := map[string]bool{}
	for _, raw := range values {
		group := strings.TrimSpace(raw)
		if group == "" {
			continue
		}
		if !groupAddRe.MatchString(group) {
			return nil, fmt.Errorf("invalid supplementary group %q", raw)
		}
		if seen[group] {
			continue
		}
		seen[group] = true
		if len(out) >= maxGroupAddEntries {
			return nil, fmt.Errorf("too many supplementary groups (max %d)", maxGroupAddEntries)
		}
		out = append(out, group)
	}
	return out, nil
}

func normalizeLogConfig(driver string, options map[string]string) (map[string]any, error) {
	drv := strings.TrimSpace(driver)
	if drv == "" {
		if len(options) > 0 {
			return nil, fmt.Errorf("log driver is required when log options are set")
		}
		return nil, nil
	}
	if !logDriverRe.MatchString(drv) {
		return nil, fmt.Errorf("invalid log driver %q", driver)
	}
	if len(options) > maxLogOptions {
		return nil, fmt.Errorf("too many log options (max %d)", maxLogOptions)
	}
	opts, err := normalizeKeyValues(options)
	if err != nil {
		return nil, fmt.Errorf("log option: %w", err)
	}
	for key, value := range opts {
		if strings.ContainsAny(key, "\x00\r\n") || strings.ContainsAny(value, "\x00\r\n") || len(value) > maxLogValueLen {
			return nil, fmt.Errorf("invalid log option %q", key)
		}
	}
	cfg := map[string]any{"Type": drv}
	if len(opts) > 0 {
		cfg["Config"] = opts
	}
	return cfg, nil
}

func normalizeNetworkAliases(values []string) ([]string, error) {
	out := make([]string, 0, len(values))
	seen := map[string]bool{}
	for _, raw := range values {
		alias := strings.TrimSpace(raw)
		if alias == "" {
			continue
		}
		if !networkAliasRe.MatchString(alias) {
			return nil, fmt.Errorf("invalid network alias %q", raw)
		}
		if seen[alias] {
			continue
		}
		seen[alias] = true
		if len(out) >= maxNetworkAliases {
			return nil, fmt.Errorf("too many network aliases (max %d)", maxNetworkAliases)
		}
		out = append(out, alias)
	}
	return out, nil
}

func validateCpuShares(value int64) error {
	if value < 0 || value == 1 || value > maxCpuShares {
		return fmt.Errorf("CPU shares must be 0 (default) or between 2 and %d", maxCpuShares)
	}
	return nil
}

// normalizeTmpfs validates path[:options] style entries keyed by mount path.
func normalizeTmpfs(values map[string]string) (map[string]string, error) {
	out := make(map[string]string, len(values))
	for rawPath, rawOptions := range values {
		path := strings.TrimSpace(rawPath)
		if path == "" {
			continue
		}
		if len(path) > 512 || !strings.HasPrefix(path, "/") || strings.ContainsAny(path, "\x00\r\n") {
			return nil, fmt.Errorf("tmpfs path %q must be an absolute path", rawPath)
		}
		opts := strings.TrimSpace(rawOptions)
		if len(opts) > 256 || strings.ContainsAny(opts, "\x00\r\n") {
			return nil, fmt.Errorf("invalid tmpfs options for %s", path)
		}
		if len(out) >= maxTmpfsEntries {
			return nil, fmt.Errorf("too many tmpfs mounts (max %d)", maxTmpfsEntries)
		}
		out[path] = opts
	}
	return out, nil
}

// normalizeDevices parses host:container[:permissions] specs into Docker
// DeviceMapping objects. Permissions default to Docker's "rwm".
func normalizeDevices(values []string) ([]map[string]any, error) {
	out := make([]map[string]any, 0, len(values))
	seen := map[string]bool{}
	for _, raw := range values {
		spec := strings.TrimSpace(raw)
		if spec == "" {
			continue
		}
		if strings.ContainsAny(spec, " \t\r\n\x00") {
			return nil, fmt.Errorf("device %q must not contain whitespace", raw)
		}
		parts := strings.Split(spec, ":")
		if len(parts) < 2 || len(parts) > 3 {
			return nil, fmt.Errorf("device %q must be host:container[:permissions]", raw)
		}
		hostPath := strings.TrimSpace(parts[0])
		containerPath := strings.TrimSpace(parts[1])
		perms := "rwm"
		if len(parts) == 3 {
			perms = strings.TrimSpace(parts[2])
		}
		if !strings.HasPrefix(hostPath, "/") || !strings.HasPrefix(containerPath, "/") {
			return nil, fmt.Errorf("device %q paths must be absolute", raw)
		}
		if len(hostPath) > 512 || len(containerPath) > 512 {
			return nil, fmt.Errorf("device %q path is too long", raw)
		}
		if !devicePermissionsRe.MatchString(perms) {
			return nil, fmt.Errorf("device %q permissions must use r, w and m", raw)
		}
		key := hostPath + ":" + containerPath
		if seen[key] {
			continue
		}
		seen[key] = true
		if len(out) >= maxDeviceEntries {
			return nil, fmt.Errorf("too many devices (max %d)", maxDeviceEntries)
		}
		out = append(out, map[string]any{
			"PathOnHost":        hostPath,
			"PathInContainer":   containerPath,
			"CgroupPermissions": perms,
		})
	}
	return out, nil
}

func normalizeSecurityOpts(values []string) ([]string, error) {
	out := make([]string, 0, len(values))
	seen := map[string]bool{}
	for _, raw := range values {
		opt := strings.TrimSpace(raw)
		if opt == "" {
			continue
		}
		if len(opt) > 256 || strings.ContainsAny(opt, " \t\r\n\x00") {
			return nil, fmt.Errorf("invalid security option %q", raw)
		}
		if seen[opt] {
			continue
		}
		seen[opt] = true
		if len(out) >= maxSecurityOpts {
			return nil, fmt.Errorf("too many security options (max %d)", maxSecurityOpts)
		}
		out = append(out, opt)
	}
	return out, nil
}

func normalizeNamespaceMode(field, value string) (string, error) {
	mode := strings.TrimSpace(value)
	if mode == "" {
		return "", nil
	}
	if len(mode) > maxNamespaceModeLen || !namespaceModeRe.MatchString(mode) {
		return "", fmt.Errorf("invalid %s %q", field, value)
	}
	return mode, nil
}

func normalizeStopSignal(value string) (string, error) {
	signal := strings.TrimSpace(value)
	if signal == "" {
		return "", nil
	}
	if !stopSignalRe.MatchString(signal) {
		return "", fmt.Errorf("invalid stop signal %q", value)
	}
	return signal, nil
}

func mapDeviceSpecs(raw any) []string {
	out := make([]string, 0)
	for _, entry := range asSlice(raw) {
		m := asMap(entry)
		if m == nil {
			continue
		}
		host := asString(m["PathOnHost"])
		containerPath := asString(m["PathInContainer"])
		if host == "" && containerPath == "" {
			continue
		}
		perms := asString(m["CgroupPermissions"])
		spec := host + ":" + containerPath
		if perms != "" && perms != "rwm" {
			spec += ":" + perms
		}
		out = append(out, spec)
	}
	return out
}
