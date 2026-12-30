package main

import (
	"reflect"
	"testing"
)

func TestNormalizeContainerName(t *testing.T) {
	got, err := normalizeContainerName("  /web-1  ")
	if err != nil || got != "web-1" {
		t.Fatalf("normalizeContainerName() = %q, %v", got, err)
	}
	for _, bad := range []string{"", "/", "bad name", "-bad", "bad/name", "a\nb"} {
		if _, err := normalizeContainerName(bad); err == nil {
			t.Fatalf("normalizeContainerName(%q) expected error", bad)
		}
	}
}

func TestNormalizeCapabilities(t *testing.T) {
	got, err := normalizeCapabilities([]string{" cap_net_admin ", "SYS_ADMIN", "NET_ADMIN", ""})
	if err != nil {
		t.Fatalf("normalizeCapabilities() error: %v", err)
	}
	want := []string{"NET_ADMIN", "SYS_ADMIN"}
	if !reflect.DeepEqual(got, want) {
		t.Fatalf("normalizeCapabilities() = %#v, want %#v", got, want)
	}
	if _, err := normalizeCapabilities([]string{"NET ADMIN"}); err == nil {
		t.Fatal("normalizeCapabilities() expected error for whitespace")
	}
}

func TestNormalizeExtraHosts(t *testing.T) {
	got, err := normalizeExtraHosts([]string{" api.local:10.0.0.5 ", "gw:host-gateway", "v6:2001:db8::1", ""})
	if err != nil {
		t.Fatalf("normalizeExtraHosts() error: %v", err)
	}
	want := []string{"api.local:10.0.0.5", "gw:host-gateway", "v6:2001:db8::1"}
	if !reflect.DeepEqual(got, want) {
		t.Fatalf("normalizeExtraHosts() = %#v, want %#v", got, want)
	}
	for _, bad := range [][]string{{"missing-ip"}, {"host:not-an-ip"}, {"bad host:10.0.0.1"}, {"host:10.0.0.1 extra"}} {
		if _, err := normalizeExtraHosts(bad); err == nil {
			t.Fatalf("normalizeExtraHosts(%#v) expected error", bad)
		}
	}
}

func TestNormalizeDNS(t *testing.T) {
	got, err := normalizeDNS([]string{" 1.1.1.1 ", "2001:4860:4860::8888", "1.1.1.1", ""})
	if err != nil {
		t.Fatalf("normalizeDNS() error: %v", err)
	}
	want := []string{"1.1.1.1", "2001:4860:4860::8888"}
	if !reflect.DeepEqual(got, want) {
		t.Fatalf("normalizeDNS() = %#v, want %#v", got, want)
	}
	if _, err := normalizeDNS([]string{"not-an-ip"}); err == nil {
		t.Fatal("normalizeDNS() expected error for invalid server")
	}
}

func TestNormalizeSysctls(t *testing.T) {
	got, err := normalizeSysctls(map[string]string{" net.ipv4.ip_forward ": "1"})
	if err != nil || got["net.ipv4.ip_forward"] != "1" {
		t.Fatalf("normalizeSysctls() = %#v, %v", got, err)
	}
	if _, err := normalizeSysctls(map[string]string{"bad key": "1"}); err == nil {
		t.Fatal("normalizeSysctls() expected error for invalid key")
	}
}

func TestNormalizeKeyValues(t *testing.T) {
	got, err := normalizeKeyValues(map[string]string{
		" com.example.key ": " value ",
		"":                  "dropped",
	})
	if err != nil {
		t.Fatalf("normalizeKeyValues() error: %v", err)
	}
	want := map[string]string{"com.example.key": "value"}
	if !reflect.DeepEqual(got, want) {
		t.Fatalf("normalizeKeyValues() = %#v, want %#v", got, want)
	}
	if _, err := normalizeKeyValues(map[string]string{"bad key": "v"}); err == nil {
		t.Fatal("normalizeKeyValues() expected error for whitespace in key")
	}
}

func TestBuildContainerUpdateBody(t *testing.T) {
	policy := "on-failure:2"
	memory := int64(256 * 1024 * 1024)
	nano := int64(1_500_000_000)
	body, err := buildContainerUpdateBody(containerUpdateRequest{
		RestartPolicy: &policy,
		MemoryBytes:   &memory,
		NanoCpus:      &nano,
	})
	if err != nil {
		t.Fatalf("buildContainerUpdateBody() error: %v", err)
	}
	wantPolicy := map[string]any{"Name": "on-failure", "MaximumRetryCount": 2}
	if !reflect.DeepEqual(body["RestartPolicy"], wantPolicy) ||
		body["Memory"] != memory || body["MemorySwap"] != memory || body["NanoCpus"] != nano {
		t.Fatalf("buildContainerUpdateBody() = %#v", body)
	}
	no := "no"
	body, err = buildContainerUpdateBody(containerUpdateRequest{RestartPolicy: &no})
	if err != nil {
		t.Fatalf("buildContainerUpdateBody(no) error: %v", err)
	}
	if !reflect.DeepEqual(body["RestartPolicy"], map[string]any{"Name": "no"}) {
		t.Fatalf("no restart policy body = %#v", body)
	}
	if _, err := buildContainerUpdateBody(containerUpdateRequest{}); err == nil {
		t.Fatal("expected error for empty update")
	}
	negative := int64(-1)
	if _, err := buildContainerUpdateBody(containerUpdateRequest{MemoryBytes: &negative}); err == nil {
		t.Fatal("expected error for negative memory")
	}
	badPolicy := "bogus"
	if _, err := buildContainerUpdateBody(containerUpdateRequest{RestartPolicy: &badPolicy}); err == nil {
		t.Fatal("expected error for invalid restart policy")
	}
	pids := int64(128)
	body, err = buildContainerUpdateBody(containerUpdateRequest{PidsLimit: &pids})
	if err != nil || body["PidsLimit"] != int64(128) {
		t.Fatalf("pids update body = %#v, %v", body, err)
	}
	zeroPids := int64(0)
	body, err = buildContainerUpdateBody(containerUpdateRequest{PidsLimit: &zeroPids})
	if err != nil || body["PidsLimit"] != int64(-1) {
		t.Fatalf("zero pids update body = %#v, %v", body, err)
	}
	tooLow := int64(-2)
	if _, err := buildContainerUpdateBody(containerUpdateRequest{PidsLimit: &tooLow}); err == nil {
		t.Fatal("expected error for invalid pids limit")
	}
}

func TestNormalizeExecRunRequest(t *testing.T) {
	req := execRunRequest{
		Cmd:     []string{"/bin/sh", "-c", "echo hi"},
		Workdir: " /app ",
		User:    "1000",
		Env:     []string{" A=1 ", "", "B="},
	}
	if err := normalizeExecRunRequest(&req); err != nil {
		t.Fatalf("normalizeExecRunRequest() error: %v", err)
	}
	if req.Workdir != "/app" || req.User != "1000" || !reflect.DeepEqual(req.Env, []string{"A=1", "B="}) {
		t.Fatalf("normalized request = %#v", req)
	}
	badCases := []execRunRequest{
		{},
		{Cmd: []string{"a\x00b"}},
		{Cmd: []string{"echo"}, Workdir: "relative"},
		{Cmd: []string{"echo"}, User: "bad\nuser"},
		{Cmd: []string{"echo"}, Env: []string{"NOEQUALS"}},
	}
	for _, bad := range badCases {
		if err := normalizeExecRunRequest(&bad); err == nil {
			t.Fatalf("normalizeExecRunRequest(%#v) expected error", bad)
		}
	}
}

func TestMapContainerChanges(t *testing.T) {
	got := mapContainerChanges([]map[string]any{
		{"Path": "/etc/hosts", "Kind": float64(0)},
		{"Path": "/tmp/new", "Kind": float64(1)},
		{"Path": "/old", "Kind": float64(2)},
		{"Path": "", "Kind": float64(0)},
	})
	if len(got) != 3 {
		t.Fatalf("mapContainerChanges() = %#v", got)
	}
	if got[0]["kind"] != "modified" || got[1]["kind"] != "added" || got[2]["kind"] != "deleted" {
		t.Fatalf("kinds = %#v", got)
	}
	if got[0]["path"] != "/etc/hosts" || got[0]["kindCode"] != 0 {
		t.Fatalf("first change = %#v", got[0])
	}
}

func TestMapContainerPruneResult(t *testing.T) {
	deleted, reclaimed := mapContainerPruneResult(map[string]any{
		"ContainersDeleted": []any{"old-1", "old-2"},
		"SpaceReclaimed":    float64(2048),
	})
	if !reflect.DeepEqual(deleted, []string{"old-1", "old-2"}) || reclaimed != 2048 {
		t.Fatalf("mapContainerPruneResult() = %#v, %d", deleted, reclaimed)
	}
	empty, zero := mapContainerPruneResult(map[string]any{})
	if empty == nil || len(empty) != 0 || zero != 0 {
		t.Fatalf("empty prune = %#v, %d", empty, zero)
	}
}

func TestContainerInspectControlFields(t *testing.T) {
	c := containerFromInspect(map[string]any{
		"Id":   "abc",
		"Name": "/demo",
		"Config": map[string]any{
			"Image":      "alpine:3.20",
			"Hostname":   "demo-host",
			"User":       "1000:1000",
			"WorkingDir": "/app",
			"Env":        []any{"A=1", "B=2"},
			"Labels":     map[string]any{"app": "demo"},
		},
		"State": map[string]any{
			"Status":  "running",
			"Running": true,
			"Health":  map[string]any{"Status": "healthy"},
		},
		"HostConfig": map[string]any{
			"Memory":         float64(268435456),
			"NanoCpus":       float64(500000000),
			"ReadonlyRootfs": true,
			"AutoRemove":     true,
			"Privileged":     true,
			"Init":           true,
			"NetworkMode":    "demo-net",
			"CapAdd":         []any{"NET_ADMIN"},
			"CapDrop":        []any{"ALL"},
		},
		"NetworkSettings": map[string]any{
			"Networks": map[string]any{
				"demo-net": map[string]any{
					"IPAddress":         "172.20.0.2",
					"GlobalIPv6Address": "",
				},
			},
		},
	})
	if c["hostname"] != "demo-host" || c["user"] != "1000:1000" || c["workingDir"] != "/app" {
		t.Fatalf("config fields = %#v", c)
	}
	if c["health"] != "healthy" || c["memoryBytes"] != int64(268435456) ||
		c["nanoCpus"] != int64(500000000) || c["readOnlyRootfs"] != true ||
		c["autoRemove"] != true || c["privileged"] != true || c["init"] != true ||
		c["networkMode"] != "demo-net" {
		t.Fatalf("host fields = %#v", c)
	}
	if !reflect.DeepEqual(c["env"], []string{"A=1", "B=2"}) ||
		!reflect.DeepEqual(c["labels"], map[string]string{"app": "demo"}) ||
		!reflect.DeepEqual(c["networks"], map[string]string{"demo-net": "172.20.0.2"}) {
		t.Fatalf("inspect collections = %#v", c)
	}
}

func TestNormalizeCreateNetworkRequestOptionsAndRange(t *testing.T) {
	req, err := normalizeCreateNetworkRequest(createNetworkRequest{
		Name:    "app-net",
		Driver:  "bridge",
		Subnet:  "172.20.0.0/16",
		IPRange: "172.20.5.0/24",
		Options: map[string]string{" com.docker.network.bridge.name ": "br-app "},
		Labels:  map[string]string{"owner": "test"},
	})
	if err != nil {
		t.Fatalf("normalizeCreateNetworkRequest() error: %v", err)
	}
	if req.IPRange != "172.20.5.0/24" || req.Options["com.docker.network.bridge.name"] != "br-app" ||
		req.Labels["owner"] != "test" {
		t.Fatalf("normalized request = %#v", req)
	}
	if _, err := normalizeCreateNetworkRequest(createNetworkRequest{
		Name: "app-net", Subnet: "172.20.0.0/16", IPRange: "172.21.0.0/24",
	}); err == nil {
		t.Fatal("expected error for IP range outside subnet")
	}
	if _, err := normalizeCreateNetworkRequest(createNetworkRequest{
		Name: "app-net", IPRange: "172.20.5.0/24",
	}); err == nil {
		t.Fatal("expected error for IP range without subnet")
	}
}

func TestMapSystemUsage(t *testing.T) {
	usage := mapSystemUsage(map[string]any{
		"LayersSize": float64(1000),
		"Images": []any{
			map[string]any{"Size": float64(300)},
			map[string]any{"Size": float64(200)},
		},
		"Containers": []any{
			map[string]any{"SizeRw": float64(40)},
		},
		"Volumes": []any{
			map[string]any{"UsageData": map[string]any{"Size": float64(75)}},
			map[string]any{"UsageData": map[string]any{"Size": float64(-1)}},
		},
		"BuildCache": []any{
			map[string]any{"Size": float64(55)},
		},
	})
	if usage.LayersSize != 1000 || usage.Images != 2 || usage.ImageBytes != 500 ||
		usage.Containers != 1 || usage.ContainerBytes != 40 ||
		usage.Volumes != 2 || usage.VolumeBytes != 75 ||
		usage.BuildCache != 1 || usage.BuildCacheBytes != 55 {
		t.Fatalf("mapSystemUsage() = %#v", usage)
	}
}

func TestBuildPruneFilters(t *testing.T) {
	got, err := buildPruneFilters(true, 1024)
	if err != nil {
		t.Fatalf("buildPruneFilters() error: %v", err)
	}
	want := `{"all":{"true":true},"keep-storage":{"1024":true}}`
	if got != want {
		t.Fatalf("buildPruneFilters() = %s, want %s", got, want)
	}
	got, err = buildPruneFilters(false, 0)
	if err != nil || got != `{}` {
		t.Fatalf("buildPruneFilters(false,0) = %q, %v", got, err)
	}
	if _, err := buildPruneFilters(false, -1); err == nil {
		t.Fatal("expected error for negative keep storage")
	}
}

func TestMapBuildPruneResult(t *testing.T) {
	deleted, reclaimed := mapBuildPruneResult(map[string]any{
		"CachesDeleted":  []any{"abc", "def"},
		"SpaceReclaimed": float64(4096),
	})
	if len(deleted) != 2 || deleted[0] != "abc" || reclaimed != 4096 {
		t.Fatalf("mapBuildPruneResult() = %#v, %d", deleted, reclaimed)
	}
}
