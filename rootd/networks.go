package main

import (
	"encoding/binary"
	"encoding/json"
	"fmt"
	"net"
	"net/http"
	"net/url"
	"regexp"
	"sort"
	"strings"
	"time"
)

var networkNameRe = regexp.MustCompile(`^[A-Za-z0-9][A-Za-z0-9_.-]{0,127}$`)

type networkEndpoint struct {
	ID      string   `json:"id"`
	Name    string   `json:"name"`
	IPv4    string   `json:"ipv4"`
	IPv6    string   `json:"ipv6"`
	Aliases []string `json:"aliases"`
}

type networkIPAMConfig struct {
	Subnet  string `json:"subnet"`
	Gateway string `json:"gateway"`
	IPRange string `json:"ipRange"`
}

type networkInfo struct {
	ID         string              `json:"id"`
	Name       string              `json:"name"`
	Driver     string              `json:"driver"`
	Scope      string              `json:"scope"`
	CreatedAt  string              `json:"createdAt"`
	Internal   bool                `json:"internal"`
	Attachable bool                `json:"attachable"`
	IPv6       bool                `json:"ipv6"`
	Builtin    bool                `json:"builtin"`
	IPAM       []networkIPAMConfig `json:"ipam"`
	Endpoints  []networkEndpoint   `json:"endpoints"`
	UsedBy     []string            `json:"usedBy"`
	Labels     map[string]string   `json:"labels"`
	Options    map[string]string   `json:"options"`
	Project    string              `json:"project"`
}

type createNetworkRequest struct {
	Name       string            `json:"name"`
	Driver     string            `json:"driver"`
	Internal   bool              `json:"internal"`
	Attachable bool              `json:"attachable"`
	IPv6       bool              `json:"ipv6"`
	Subnet     string            `json:"subnet"`
	Gateway    string            `json:"gateway"`
	IPRange    string            `json:"ipRange"`
	Options    map[string]string `json:"options"`
	Labels     map[string]string `json:"labels"`
}

func isBuiltinNetwork(name string) bool {
	switch name {
	case "bridge", "host", "none":
		return true
	}
	return false
}

func normalizeCreateNetworkRequest(req createNetworkRequest) (createNetworkRequest, error) {
	req.Name = strings.TrimSpace(req.Name)
	if req.Name == "" {
		return req, fmt.Errorf("network name is required")
	}
	if !networkNameRe.MatchString(req.Name) {
		return req, fmt.Errorf("network name must start with a letter or digit and use letters, digits, '.', '-' or '_'")
	}
	if isBuiltinNetwork(req.Name) {
		return req, fmt.Errorf("'%s' is a built-in network", req.Name)
	}
	req.Driver = strings.ToLower(strings.TrimSpace(req.Driver))
	if req.Driver == "" {
		req.Driver = "bridge"
	}
	switch req.Driver {
	case "bridge", "macvlan", "ipvlan":
	default:
		return req, fmt.Errorf("unsupported network driver: use bridge, macvlan or ipvlan")
	}
	if req.IPv6 {
		return req, fmt.Errorf("IPv6 networks are not supported on this Android setup")
	}
	req.Subnet = strings.TrimSpace(req.Subnet)
	req.Gateway = strings.TrimSpace(req.Gateway)
	req.IPRange = strings.TrimSpace(req.IPRange)
	if req.Gateway != "" && req.Subnet == "" {
		return req, fmt.Errorf("subnet is required when gateway is specified")
	}
	if req.IPRange != "" && req.Subnet == "" {
		return req, fmt.Errorf("subnet is required when an IP range is specified")
	}
	if req.Subnet != "" {
		subnet, err := validateContainerSubnet(req.Subnet)
		if err != nil {
			return req, err
		}
		req.Subnet = subnet
		if req.Gateway != "" {
			if err := validateSubnetGateway(req.Subnet, req.Gateway); err != nil {
				return req, err
			}
		}
		if req.IPRange != "" {
			ipRange, err := validateSubnetIPRange(req.Subnet, req.IPRange)
			if err != nil {
				return req, err
			}
			req.IPRange = ipRange
		}
	}
	options, err := normalizeKeyValues(req.Options)
	if err != nil {
		return req, fmt.Errorf("options: %w", err)
	}
	req.Options = options
	labels, err := normalizeKeyValues(req.Labels)
	if err != nil {
		return req, fmt.Errorf("labels: %w", err)
	}
	req.Labels = labels
	return req, nil
}

func validateSubnetIPRange(subnet, value string) (string, error) {
	ip, ipnet, err := net.ParseCIDR(value)
	if err != nil || ip.To4() == nil || ipnet.IP.To4() == nil {
		return "", fmt.Errorf("IP range must be an IPv4 CIDR such as 172.20.5.0/24")
	}
	if !ip.Equal(ipnet.IP) {
		return "", fmt.Errorf("IP range must be a network address such as %s", ipnet.String())
	}
	_, parent, err := net.ParseCIDR(subnet)
	if err != nil {
		return "", fmt.Errorf("invalid subnet")
	}
	if !parent.Contains(ip) {
		return "", fmt.Errorf("IP range %s is outside subnet %s", value, subnet)
	}
	parentOnes, _ := parent.Mask.Size()
	rangeOnes, _ := ipnet.Mask.Size()
	if rangeOnes < parentOnes {
		return "", fmt.Errorf("IP range %s must be inside subnet %s", value, subnet)
	}
	return ipnet.String(), nil
}

// validateContainerSubnet keeps user-created bridge networks inside the
// 172.16.0.0/12 range that rootd's policy routing and MASQUERADE rules cover.
func validateContainerSubnet(value string) (string, error) {
	ip, ipnet, err := net.ParseCIDR(value)
	if err != nil || ip.To4() == nil || ipnet.IP.To4() == nil {
		return "", fmt.Errorf("subnet must be an IPv4 CIDR such as 172.20.0.0/16")
	}
	ones, bits := ipnet.Mask.Size()
	if bits != 32 || ones < 16 || ones > 30 {
		return "", fmt.Errorf("subnet prefix must be between /16 and /30")
	}
	if !ip.Equal(ipnet.IP) {
		return "", fmt.Errorf("subnet must be a network address such as %s", ipnet.String())
	}
	_, containerNet, _ := net.ParseCIDR(containerCIDR)
	if !containerNet.Contains(ip) {
		return "", fmt.Errorf("subnet must be inside %s so Android routing and NAT apply", containerCIDR)
	}
	return ipnet.String(), nil
}

func validateSubnetGateway(subnet, gateway string) error {
	ip := net.ParseIP(gateway)
	if ip == nil || ip.To4() == nil {
		return fmt.Errorf("gateway must be an IPv4 address")
	}
	_, ipnet, err := net.ParseCIDR(subnet)
	if err != nil {
		return fmt.Errorf("invalid subnet")
	}
	if !ipnet.Contains(ip) {
		return fmt.Errorf("gateway %s is outside subnet %s", gateway, subnet)
	}
	value := binary.BigEndian.Uint32(ip.To4())
	base := binary.BigEndian.Uint32(ipnet.IP.To4())
	mask := binary.BigEndian.Uint32(ipnet.Mask)
	if value == base {
		return fmt.Errorf("gateway cannot be the network address of %s", subnet)
	}
	if value == base|^mask {
		return fmt.Errorf("gateway cannot be the broadcast address of %s", subnet)
	}
	return nil
}

func stripCIDRSuffix(value string) string {
	if value == "" {
		return ""
	}
	if slash := strings.IndexByte(value, '/'); slash >= 0 {
		return value[:slash]
	}
	return value
}

func mapNetworkFromRaw(raw map[string]any) networkInfo {
	name := asString(raw["Name"])
	labels := stringMap(raw["Labels"])
	ipamConfig := []networkIPAMConfig{}
	if ipam := asMap(raw["IPAM"]); ipam != nil {
		for _, item := range asSlice(ipam["Config"]) {
			cfg := asMap(item)
			if cfg == nil {
				continue
			}
			subnet := asString(cfg["Subnet"])
			gateway := asString(cfg["Gateway"])
			ipRange := asString(cfg["IPRange"])
			if subnet == "" && gateway == "" && ipRange == "" {
				continue
			}
			ipamConfig = append(ipamConfig, networkIPAMConfig{
				Subnet:  subnet,
				Gateway: gateway,
				IPRange: ipRange,
			})
		}
	}
	endpoints := []networkEndpoint{}
	if containers := asMap(raw["Containers"]); containers != nil {
		for id, rawEndpoint := range containers {
			ep := asMap(rawEndpoint)
			if ep == nil {
				continue
			}
			endpoints = append(endpoints, networkEndpoint{
				ID:      id,
				Name:    asString(ep["Name"]),
				IPv4:    stripCIDRSuffix(asString(ep["IPv4Address"])),
				IPv6:    stripCIDRSuffix(asString(ep["IPv6Address"])),
				Aliases: stringSlice(ep["Aliases"]),
			})
		}
		sort.Slice(endpoints, func(i, j int) bool {
			return strings.ToLower(endpoints[i].Name) < strings.ToLower(endpoints[j].Name)
		})
	}
	usedBy := make([]string, 0, len(endpoints))
	for _, ep := range endpoints {
		name := ep.Name
		if name == "" {
			name = ep.ID
			if len(name) > 12 {
				name = name[:12]
			}
		}
		usedBy = append(usedBy, name)
	}
	return networkInfo{
		ID:         asString(raw["Id"]),
		Name:       name,
		Driver:     asString(raw["Driver"]),
		Scope:      asString(raw["Scope"]),
		CreatedAt:  asString(raw["Created"]),
		Internal:   asBool(raw["Internal"]),
		Attachable: asBool(raw["Attachable"]),
		IPv6:       asBool(raw["EnableIPv6"]),
		Builtin:    isBuiltinNetwork(name),
		IPAM:       ipamConfig,
		Endpoints:  endpoints,
		UsedBy:     usedBy,
		Labels:     labels,
		Options:    stringMap(raw["Options"]),
		Project:    labels["com.docker.compose.project"],
	}
}

func sortNetworks(items []networkInfo) {
	rank := func(name string) int {
		switch name {
		case "bridge":
			return 0
		case "host":
			return 1
		case "none":
			return 2
		}
		return 3
	}
	sort.Slice(items, func(i, j int) bool {
		ri, rj := rank(items[i].Name), rank(items[j].Name)
		if ri != rj {
			return ri < rj
		}
		return strings.ToLower(items[i].Name) < strings.ToLower(items[j].Name)
	})
}

type networkEndpointRequest struct {
	Container   string   `json:"container"`
	IPv4Address string   `json:"ipv4Address"`
	Aliases     []string `json:"aliases"`
	Force       bool     `json:"force"`
}

func normalizeNetworkEndpointRequest(req networkEndpointRequest) (networkEndpointRequest, error) {
	req.Container = strings.TrimSpace(req.Container)
	if req.Container == "" {
		return req, fmt.Errorf("container is required")
	}
	if !networkNameRe.MatchString(req.Container) {
		return req, fmt.Errorf("invalid container name or id")
	}
	req.IPv4Address = strings.TrimSpace(req.IPv4Address)
	if req.IPv4Address != "" {
		ip := net.ParseIP(req.IPv4Address)
		if ip == nil || ip.To4() == nil {
			return req, fmt.Errorf("endpoint IPv4 address is invalid")
		}
	}
	aliases, err := normalizeNetworkAliases(req.Aliases)
	if err != nil {
		return req, err
	}
	req.Aliases = aliases
	return req, nil
}

func (b *bridge) registerNetworkRoutes(mux *http.ServeMux) {
	mux.HandleFunc("GET /v1/networks", b.handleNetworksList)
	mux.HandleFunc("POST /v1/networks", b.handleNetworkCreate)
	mux.HandleFunc("POST /v1/networks/prune", b.handleNetworksPrune)
	mux.HandleFunc("DELETE /v1/networks/{name}", b.handleNetworkRemove)
	mux.HandleFunc("POST /v1/networks/{name}/connect", b.handleNetworkConnect)
	mux.HandleFunc("POST /v1/networks/{name}/disconnect", b.handleNetworkDisconnect)
}

func (b *bridge) inspectNetwork(ref string) (networkInfo, bool) {
	if ref == "" {
		return networkInfo{}, false
	}
	var raw map[string]any
	if _, _, err := b.d.doJSON(10*time.Second, "GET", "/networks/"+url.PathEscape(ref), nil, &raw); err != nil {
		return networkInfo{}, false
	}
	info := mapNetworkFromRaw(raw)
	if info.Name == "" {
		return networkInfo{}, false
	}
	return info, true
}

func (b *bridge) handleNetworksList(w http.ResponseWriter, r *http.Request) {
	var list []map[string]any
	if _, _, err := b.d.doJSON(15*time.Second, "GET", "/networks", nil, &list); err != nil {
		writeDockerErr(w, err)
		return
	}
	out := make([]networkInfo, 0, len(list))
	for _, raw := range list {
		info := mapNetworkFromRaw(raw)
		if info.Name == "" {
			continue
		}
		// The list endpoint can omit live container endpoints; inspect gives
		// full IPAM, labels and connected containers for the UI.
		if detail, ok := b.inspectNetwork(info.ID); ok {
			info = detail
		}
		out = append(out, info)
	}
	sortNetworks(out)
	writeJSON(w, http.StatusOK, map[string]any{"networks": out})
}

func (b *bridge) handleNetworkCreate(w http.ResponseWriter, r *http.Request) {
	var req createNetworkRequest
	if err := json.NewDecoder(r.Body).Decode(&req); err != nil {
		writeErr(w, http.StatusBadRequest, "invalid JSON body: "+err.Error())
		return
	}
	req, err := normalizeCreateNetworkRequest(req)
	if err != nil {
		writeErr(w, http.StatusBadRequest, err.Error())
		return
	}
	labels := req.Labels
	if labels == nil {
		labels = map[string]string{}
	}
	labels["dockerdroid.created"] = "true"
	body := map[string]any{
		"Name":           req.Name,
		"Driver":         req.Driver,
		"Internal":       req.Internal,
		"Attachable":     req.Attachable,
		"CheckDuplicate": true,
		"Labels":         labels,
	}
	if len(req.Options) > 0 {
		body["Options"] = req.Options
	}
	if req.Subnet != "" {
		cfg := map[string]any{"Subnet": req.Subnet}
		if req.Gateway != "" {
			cfg["Gateway"] = req.Gateway
		}
		if req.IPRange != "" {
			cfg["IPRange"] = req.IPRange
		}
		body["IPAM"] = map[string]any{
			"Driver": "default",
			"Config": []map[string]any{cfg},
		}
	}
	var raw map[string]any
	if _, _, err := b.d.doJSON(60*time.Second, "POST", "/networks/create", body, &raw); err != nil {
		if isDockerStatus(err, http.StatusConflict) {
			writeErr(w, http.StatusConflict, "network already exists or conflicts with an existing subnet")
			return
		}
		writeDockerErr(w, err)
		return
	}
	id := asString(raw["Id"])
	if info, ok := b.inspectNetwork(id); ok {
		writeJSON(w, http.StatusOK, map[string]any{"network": info})
		return
	}
	info := networkInfo{
		ID:         id,
		Name:       req.Name,
		Driver:     req.Driver,
		Scope:      "local",
		Internal:   req.Internal,
		Attachable: req.Attachable,
		Builtin:    false,
		IPAM:       []networkIPAMConfig{},
		Endpoints:  []networkEndpoint{},
		UsedBy:     []string{},
		Labels:     labels,
		Options:    req.Options,
	}
	if info.Options == nil {
		info.Options = map[string]string{}
	}
	if req.Subnet != "" {
		info.IPAM = []networkIPAMConfig{{Subnet: req.Subnet, Gateway: req.Gateway, IPRange: req.IPRange}}
	}
	writeJSON(w, http.StatusOK, map[string]any{"network": info})
}

func (b *bridge) handleNetworkRemove(w http.ResponseWriter, r *http.Request) {
	name := r.PathValue("name")
	if !networkNameRe.MatchString(name) {
		writeErr(w, http.StatusBadRequest, "invalid network name")
		return
	}
	if isBuiltinNetwork(name) {
		writeErr(w, http.StatusBadRequest, "built-in network cannot be removed")
		return
	}
	path := "/networks/" + url.PathEscape(name)
	if _, _, err := b.d.doJSON(60*time.Second, "DELETE", path, nil, nil); err != nil {
		if isDockerStatus(err, http.StatusNotFound) {
			writeErr(w, http.StatusNotFound, "network not found")
			return
		}
		if isDockerStatus(err, http.StatusForbidden) || isDockerStatus(err, http.StatusConflict) {
			writeErr(w, http.StatusConflict, "network is in use or cannot be removed: "+err.Error())
			return
		}
		writeDockerErr(w, err)
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{"ok": true})
}

func (b *bridge) handleNetworksPrune(w http.ResponseWriter, r *http.Request) {
	var resp struct {
		NetworksDeleted []string `json:"NetworksDeleted"`
	}
	if _, _, err := b.d.doJSON(120*time.Second, "POST", "/networks/prune", nil, &resp); err != nil {
		writeDockerErr(w, err)
		return
	}
	deleted := resp.NetworksDeleted
	if deleted == nil {
		deleted = []string{}
	}
	writeJSON(w, http.StatusOK, map[string]any{"deleted": deleted})
}

func (b *bridge) handleNetworkConnect(w http.ResponseWriter, r *http.Request) {
	name := r.PathValue("name")
	if !networkNameRe.MatchString(name) {
		writeErr(w, http.StatusBadRequest, "invalid network name")
		return
	}
	if name == "host" || name == "none" {
		writeErr(w, http.StatusBadRequest, "containers cannot be connected to the host or none network")
		return
	}
	var req networkEndpointRequest
	if err := json.NewDecoder(r.Body).Decode(&req); err != nil {
		writeErr(w, http.StatusBadRequest, "invalid JSON body: "+err.Error())
		return
	}
	req, err := normalizeNetworkEndpointRequest(req)
	if err != nil {
		writeErr(w, http.StatusBadRequest, err.Error())
		return
	}
	body := map[string]any{"Container": req.Container}
	if req.IPv4Address != "" || len(req.Aliases) > 0 {
		endpoint := map[string]any{}
		if req.IPv4Address != "" {
			endpoint["IPv4Address"] = req.IPv4Address
		}
		if len(req.Aliases) > 0 {
			endpoint["Aliases"] = req.Aliases
		}
		body["EndpointConfig"] = endpoint
	}
	path := "/networks/" + url.PathEscape(name) + "/connect"
	if _, _, err := b.d.doJSON(60*time.Second, "POST", path, body, nil); err != nil {
		writeDockerErr(w, err)
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{"ok": true})
}

func (b *bridge) handleNetworkDisconnect(w http.ResponseWriter, r *http.Request) {
	name := r.PathValue("name")
	if !networkNameRe.MatchString(name) {
		writeErr(w, http.StatusBadRequest, "invalid network name")
		return
	}
	var req networkEndpointRequest
	if err := json.NewDecoder(r.Body).Decode(&req); err != nil {
		writeErr(w, http.StatusBadRequest, "invalid JSON body: "+err.Error())
		return
	}
	req, err := normalizeNetworkEndpointRequest(req)
	if err != nil {
		writeErr(w, http.StatusBadRequest, err.Error())
		return
	}
	body := map[string]any{"Container": req.Container, "Force": req.Force}
	path := "/networks/" + url.PathEscape(name) + "/disconnect"
	if _, _, err := b.d.doJSON(60*time.Second, "POST", path, body, nil); err != nil {
		writeDockerErr(w, err)
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{"ok": true})
}
