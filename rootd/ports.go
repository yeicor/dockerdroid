package main

import (
	"fmt"
	"net"
	"strconv"
	"strings"
)

func parsePortNumber(raw, label string) (int, error) {
	if raw == "" {
		return 0, fmt.Errorf("%s port is required", label)
	}
	for _, c := range raw {
		if c < '0' || c > '9' {
			return 0, fmt.Errorf("invalid %s port: %s", label, raw)
		}
	}
	n, err := strconv.Atoi(raw)
	if err != nil || n < 1 || n > 65535 {
		return 0, fmt.Errorf("%s port must be between 1 and 65535: %s", label, raw)
	}
	return n, nil
}

func parsePortMapping(spec string) (key string, binding map[string]string, hostProto string, wildcard bool, err error) {
	raw := strings.TrimSpace(spec)
	if raw == "" {
		return "", nil, "", false, fmt.Errorf("port mapping is required")
	}
	addr := raw
	proto := "tcp"
	if i := strings.LastIndex(raw, "/"); i >= 0 {
		addr = raw[:i]
		proto = strings.ToLower(raw[i+1:])
		if proto != "tcp" && proto != "udp" && proto != "sctp" {
			return "", nil, "", false, fmt.Errorf("invalid port protocol: %s", raw[i+1:])
		}
	}
	var hostIP, hostPort, containerPort string
	if strings.HasPrefix(addr, "[") {
		close := strings.Index(addr, "]")
		if close < 0 || close+1 >= len(addr) || addr[close+1] != ':' {
			return "", nil, "", false, fmt.Errorf("invalid port mapping: %s", spec)
		}
		hostIP = addr[1:close]
		parts := strings.Split(addr[close+2:], ":")
		if len(parts) != 2 {
			return "", nil, "", false, fmt.Errorf("invalid port mapping: %s", spec)
		}
		hostPort, containerPort = parts[0], parts[1]
	} else {
		parts := strings.Split(addr, ":")
		switch len(parts) {
		case 2:
			hostPort, containerPort = parts[0], parts[1]
		case 3:
			hostIP, hostPort, containerPort = parts[0], parts[1], parts[2]
		default:
			return "", nil, "", false, fmt.Errorf("invalid port mapping: %s", spec)
		}
	}
	if hostIP != "" {
		ip := net.ParseIP(hostIP)
		if ip == nil {
			return "", nil, "", false, fmt.Errorf("invalid host IP in port mapping: %s", hostIP)
		}
		wildcard = ip.IsUnspecified()
		hostIP = ip.String()
	} else {
		wildcard = true
	}
	hostNum, err := parsePortNumber(hostPort, "host")
	if err != nil {
		return "", nil, "", false, err
	}
	containerNum, err := parsePortNumber(containerPort, "container")
	if err != nil {
		return "", nil, "", false, err
	}
	key = fmt.Sprintf("%d/%s", containerNum, proto)
	binding = map[string]string{
		"HostIp":   hostIP,
		"HostPort": strconv.Itoa(hostNum),
	}
	return key, binding, fmt.Sprintf("%d/%s", hostNum, proto), wildcard, nil
}

func parsePortMappings(specs []string) (map[string]struct{}, map[string][]map[string]string, error) {
	exposed := map[string]struct{}{}
	bindings := map[string][]map[string]string{}
	hostSeen := map[string]bool{}
	for _, spec := range specs {
		key, binding, hostProto, wildcard, err := parsePortMapping(spec)
		if err != nil {
			return nil, nil, err
		}
		if _, ok := exposed[key]; ok {
			return nil, nil, fmt.Errorf("duplicate container port mapping: %s", key)
		}
		if wildcard {
			for seen := range hostSeen {
				if strings.HasSuffix(seen, "|"+hostProto) {
					return nil, nil, fmt.Errorf("host port conflict for %s", hostProto)
				}
			}
		} else {
			if hostSeen["*|"+hostProto] || hostSeen[binding["HostIp"]+"|"+hostProto] {
				return nil, nil, fmt.Errorf("host port conflict for %s on %s", hostProto, binding["HostIp"])
			}
		}
		hostKey := binding["HostIp"] + "|" + hostProto
		if wildcard {
			hostKey = "*|" + hostProto
		}
		hostSeen[hostKey] = true
		exposed[key] = struct{}{}
		bindings[key] = []map[string]string{binding}
	}
	return exposed, bindings, nil
}
