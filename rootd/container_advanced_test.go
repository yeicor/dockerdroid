package main

import (
	"reflect"
	"strings"
	"testing"
	"time"
)

func TestNormalizeHealthcheck(t *testing.T) {
	got, err := normalizeHealthcheck(&healthcheckRequest{
		Test:               []string{"cmd-shell", " curl -f http://localhost/ || exit 1 "},
		IntervalSeconds:    30,
		TimeoutSeconds:     5,
		StartPeriodSeconds: 10,
		Retries:            3,
	})
	if err != nil {
		t.Fatalf("normalizeHealthcheck() error = %v", err)
	}
	want := map[string]any{
		"Test":        []string{"CMD-SHELL", "curl -f http://localhost/ || exit 1"},
		"Interval":    int64(30) * int64(time.Second),
		"Timeout":     int64(5) * int64(time.Second),
		"StartPeriod": int64(10) * int64(time.Second),
		"Retries":     3,
	}
	if !reflect.DeepEqual(got, want) {
		t.Fatalf("normalizeHealthcheck() = %#v, want %#v", got, want)
	}
	cmd, err := normalizeHealthcheck(&healthcheckRequest{Test: []string{"CMD", "pgrep", "nginx"}})
	if err != nil || !reflect.DeepEqual(cmd["Test"], []string{"CMD", "pgrep", "nginx"}) {
		t.Fatalf("CMD healthcheck = %#v, %v", cmd, err)
	}
	none, err := normalizeHealthcheck(&healthcheckRequest{Test: []string{"NONE"}})
	if err != nil || !reflect.DeepEqual(none, map[string]any{"Test": []string{"NONE"}}) {
		t.Fatalf("NONE healthcheck = %#v, %v", none, err)
	}
	if empty, err := normalizeHealthcheck(&healthcheckRequest{}); err != nil || empty != nil {
		t.Fatalf("empty healthcheck = %#v, %v", empty, err)
	}
	for _, bad := range []*healthcheckRequest{
		{IntervalSeconds: 10},
		{Test: []string{"bogus", "echo"}},
		{Test: []string{"CMD-SHELL"}},
		{Test: []string{"CMD-SHELL", "echo", "extra"}},
		{Test: []string{"CMD"}},
		{Test: []string{"NONE", "extra"}},
		{Test: []string{"CMD-SHELL", "echo"}, IntervalSeconds: -1},
		{Test: []string{"CMD-SHELL", "echo"}, Retries: 1001},
	} {
		if _, err := normalizeHealthcheck(bad); err == nil {
			t.Fatalf("normalizeHealthcheck(%#v) expected error", bad)
		}
	}
}

func TestNormalizeLogConfigAndGroupsAndAliases(t *testing.T) {
	cfg, err := normalizeLogConfig("json-file", map[string]string{
		" max-size ": "10m",
		"max-file":   "3",
	})
	if err != nil {
		t.Fatalf("normalizeLogConfig() error = %v", err)
	}
	want := map[string]any{
		"Type":   "json-file",
		"Config": map[string]string{"max-size": "10m", "max-file": "3"},
	}
	if !reflect.DeepEqual(cfg, want) {
		t.Fatalf("normalizeLogConfig() = %#v, want %#v", cfg, want)
	}
	if cfg, err := normalizeLogConfig("", nil); err != nil || cfg != nil {
		t.Fatalf("empty log config = %#v, %v", cfg, err)
	}
	for _, driver := range []string{"Upper", "bad driver", "-x"} {
		if _, err := normalizeLogConfig(driver, nil); err == nil {
			t.Fatalf("log driver %q expected error", driver)
		}
	}
	if _, err := normalizeLogConfig("", map[string]string{"a": "b"}); err == nil {
		t.Fatal("expected error for options without driver")
	}

	groups, err := normalizeGroupAdd([]string{" audio ", "1000", "audio", ""})
	if err != nil || !reflect.DeepEqual(groups, []string{"audio", "1000"}) {
		t.Fatalf("normalizeGroupAdd() = %#v, %v", groups, err)
	}
	if _, err := normalizeGroupAdd([]string{"bad group"}); err == nil {
		t.Fatal("expected invalid group error")
	}

	aliases, err := normalizeNetworkAliases([]string{" web ", "api.local", "web", ""})
	if err != nil || !reflect.DeepEqual(aliases, []string{"web", "api.local"}) {
		t.Fatalf("normalizeNetworkAliases() = %#v, %v", aliases, err)
	}
	if _, err := normalizeNetworkAliases([]string{"-bad"}); err == nil {
		t.Fatal("expected invalid alias error")
	}
}

func TestValidateCpuShares(t *testing.T) {
	for _, value := range []int64{0, 2, 512, 262144} {
		if err := validateCpuShares(value); err != nil {
			t.Fatalf("validateCpuShares(%d) error = %v", value, err)
		}
	}
	for _, value := range []int64{-1, 1, 262145} {
		if err := validateCpuShares(value); err == nil {
			t.Fatalf("validateCpuShares(%d) expected error", value)
		}
	}
}

func TestContainerInspectAdvancedFields(t *testing.T) {
	c := containerFromInspect(map[string]any{
		"Id":    "abc",
		"Image": "sha256:imageid",
		"Name":  "/demo",
		"Config": map[string]any{
			"Image": "alpine:3.20",
			"Healthcheck": map[string]any{
				"Test":        []any{"CMD-SHELL", "curl -f localhost || exit 1"},
				"Interval":    float64(30 * int64(time.Second)),
				"Timeout":     float64(5 * int64(time.Second)),
				"StartPeriod": float64(10 * int64(time.Second)),
				"Retries":     float64(3),
			},
		},
		"State": map[string]any{
			"Status":    "running",
			"Running":   true,
			"OOMKilled": true,
			"Error":     "last error",
			"Pid":       float64(4242),
			"Health": map[string]any{
				"Status": "unhealthy",
				"Log": []any{
					map[string]any{
						"Start":    "2026-01-01T00:00:00Z",
						"End":      "2026-01-01T00:00:01Z",
						"ExitCode": float64(1),
						"Output":   "connection refused",
					},
				},
			},
		},
		"HostConfig": map[string]any{
			"Memory":            float64(256 * 1024 * 1024),
			"MemoryReservation": float64(128 * 1024 * 1024),
			"MemorySwap":        float64(512 * 1024 * 1024),
			"CpuShares":         float64(512),
			"GroupAdd":          []any{"audio", "1000"},
			"LogConfig": map[string]any{
				"Type":   "json-file",
				"Config": map[string]any{"max-size": "10m"},
			},
		},
		"NetworkSettings": map[string]any{
			"Networks": map[string]any{
				"demo-net": map[string]any{
					"IPAddress": "172.20.0.2",
					"Aliases":   []any{"web", "api.local"},
				},
			},
		},
	})
	checks := map[string]any{
		"oomKilled":                     true,
		"error":                         "last error",
		"pid":                           4242,
		"imageId":                       "sha256:imageid",
		"health":                        "unhealthy",
		"memoryReservationBytes":        int64(128 * 1024 * 1024),
		"memorySwapBytes":               int64(512 * 1024 * 1024),
		"cpuShares":                     int64(512),
		"healthcheckIntervalSeconds":    int64(30),
		"healthcheckTimeoutSeconds":     int64(5),
		"healthcheckStartPeriodSeconds": int64(10),
		"healthcheckRetries":            3,
	}
	for key, want := range checks {
		if got := c[key]; got != want {
			t.Fatalf("%s = %#v, want %#v", key, got, want)
		}
	}
	if !reflect.DeepEqual(c["groupAdd"], []string{"audio", "1000"}) {
		t.Fatalf("groupAdd = %#v", c["groupAdd"])
	}
	if c["logDriver"] != "json-file" {
		t.Fatalf("logDriver = %#v", c["logDriver"])
	}
	if !reflect.DeepEqual(c["logOptions"], map[string]string{"max-size": "10m"}) {
		t.Fatalf("logOptions = %#v", c["logOptions"])
	}
	if !reflect.DeepEqual(c["healthcheckTest"], []string{"CMD-SHELL", "curl -f localhost || exit 1"}) {
		t.Fatalf("healthcheckTest = %#v", c["healthcheckTest"])
	}
	logs, ok := c["healthLog"].([]map[string]any)
	if !ok || len(logs) != 1 || logs[0]["exitCode"] != 1 || !strings.Contains(asString(logs[0]["output"]), "refused") {
		t.Fatalf("healthLog = %#v", c["healthLog"])
	}
	if !reflect.DeepEqual(c["networkAliases"], map[string][]string{"demo-net": {"web", "api.local"}}) {
		t.Fatalf("networkAliases = %#v", c["networkAliases"])
	}
}

func TestBuildContainerUpdateAdvancedLimits(t *testing.T) {
	memory := int64(256 * 1024 * 1024)
	reservation := int64(128 * 1024 * 1024)
	swap := int64(512 * 1024 * 1024)
	shares := int64(512)
	body, err := buildContainerUpdateBody(containerUpdateRequest{
		MemoryBytes:            &memory,
		MemoryReservationBytes: &reservation,
		MemorySwapBytes:        &swap,
		CpuShares:              &shares,
	})
	if err != nil {
		t.Fatalf("buildContainerUpdateBody() error = %v", err)
	}
	if body["Memory"] != memory || body["MemoryReservation"] != reservation ||
		body["MemorySwap"] != swap || body["CpuShares"] != shares {
		t.Fatalf("body = %#v", body)
	}
	tooHighReservation := int64(512 * 1024 * 1024)
	if _, err := buildContainerUpdateBody(containerUpdateRequest{
		MemoryBytes:            &memory,
		MemoryReservationBytes: &tooHighReservation,
	}); err == nil {
		t.Fatal("expected reservation > memory error")
	}
	tooLowSwap := int64(64 * 1024 * 1024)
	if _, err := buildContainerUpdateBody(containerUpdateRequest{
		MemoryBytes:     &memory,
		MemorySwapBytes: &tooLowSwap,
	}); err == nil {
		t.Fatal("expected swap < memory error")
	}
	badShares := int64(1)
	if _, err := buildContainerUpdateBody(containerUpdateRequest{CpuShares: &badShares}); err == nil {
		t.Fatal("expected invalid cpu shares error")
	}
}

func TestComposeDownArgs(t *testing.T) {
	args, err := composeDownArgs(true, "ALL")
	if err != nil || !reflect.DeepEqual(args, []string{"down", "--remove-orphans", "--volumes", "--rmi", "all"}) {
		t.Fatalf("composeDownArgs() = %#v, %v", args, err)
	}
	args, err = composeDownArgs(false, "")
	if err != nil || !reflect.DeepEqual(args, []string{"down", "--remove-orphans"}) {
		t.Fatalf("composeDownArgs(no images) = %#v, %v", args, err)
	}
	if _, err := composeDownArgs(false, "bogus"); err == nil {
		t.Fatal("expected invalid removeImages error")
	}
}

func TestNetworkEndpointAliases(t *testing.T) {
	req, err := normalizeNetworkEndpointRequest(networkEndpointRequest{
		Container: "web",
		Aliases:   []string{" api ", "web", "api"},
	})
	if err != nil || !reflect.DeepEqual(req.Aliases, []string{"api", "web"}) {
		t.Fatalf("normalizeNetworkEndpointRequest() aliases = %#v, %v", req.Aliases, err)
	}
	if _, err := normalizeNetworkEndpointRequest(networkEndpointRequest{Container: "web", Aliases: []string{"bad alias"}}); err == nil {
		t.Fatal("expected invalid alias error")
	}
}
