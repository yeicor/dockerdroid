package main

import (
	"fmt"
	"strconv"
	"strings"
)

// parseRestartPolicy converts a Docker CLI-style restart policy
// (no|always|unless-stopped|on-failure[:max-retries]) into a HostConfig
// RestartPolicy object. "no" and empty specs disable restarts.
func parseRestartPolicy(spec string) (map[string]any, error) {
	raw := strings.ToLower(strings.TrimSpace(spec))
	if raw == "" || raw == "no" {
		return nil, nil
	}
	name := raw
	retries := 0
	if i := strings.IndexByte(raw, ':'); i >= 0 {
		name = raw[:i]
		val := raw[i+1:]
		if name != "on-failure" {
			return nil, fmt.Errorf("retry count is only valid for on-failure restart policy: %s", spec)
		}
		if val == "" {
			return nil, fmt.Errorf("invalid restart policy: %s", spec)
		}
		n, err := strconv.Atoi(val)
		if err != nil || n < 0 || n > 1000 {
			return nil, fmt.Errorf("invalid restart retry count: %s", val)
		}
		retries = n
	}
	switch name {
	case "always", "unless-stopped":
		return map[string]any{"Name": name}, nil
	case "on-failure":
		return map[string]any{"Name": name, "MaximumRetryCount": retries}, nil
	default:
		return nil, fmt.Errorf("invalid restart policy: %s", spec)
	}
}

// restartPolicyLabel renders a HostConfig RestartPolicy object as a compact
// string for the UI. Disabled or empty policies return "".
func restartPolicyLabel(v any) string {
	m := asMap(v)
	if m == nil {
		return ""
	}
	name := strings.ToLower(strings.TrimSpace(asString(m["Name"])))
	if name == "" || name == "no" {
		return ""
	}
	if name == "on-failure" {
		if n := int(asNum(m["MaximumRetryCount"])); n > 0 {
			return fmt.Sprintf("on-failure:%d", n)
		}
	}
	return name
}
