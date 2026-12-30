package main

import (
	"fmt"
	"regexp"
	"strings"
)

const (
	maxTmpfsEntries     = 64
	maxDeviceEntries    = 32
	maxSecurityOpts     = 32
	maxNamespaceModeLen = 128
)

var (
	devicePermissionsRe = regexp.MustCompile(`^[rwm]{1,3}$`)
	namespaceModeRe     = regexp.MustCompile(`^[A-Za-z0-9][A-Za-z0-9._:@/-]{0,127}$`)
	stopSignalRe        = regexp.MustCompile(`^[A-Za-z0-9][A-Za-z0-9+_-]{0,31}$`)
)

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
