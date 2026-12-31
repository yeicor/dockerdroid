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

func TestNormalizeAdvancedContainerOptions(t *testing.T) {
	if got, err := normalizeDomainname(" example.local "); err != nil || got != "example.local" {
		t.Fatalf("normalizeDomainname() = %q, %v", got, err)
	}
	if _, err := normalizeDomainname("bad domain"); err == nil {
		t.Fatal("expected invalid domainname error")
	}
	if got, err := normalizeMacAddress(" 02:42:ac:11:00:02 "); err != nil || got != "02:42:ac:11:00:02" {
		t.Fatalf("normalizeMacAddress() = %q, %v", got, err)
	}
	for _, bad := range []string{"02:42:ac:11:00", "zz:42:ac:11:00:02", "02-42-ac-11-00-02"} {
		if _, err := normalizeMacAddress(bad); err == nil {
			t.Fatalf("normalizeMacAddress(%q) expected error", bad)
		}
	}
	for _, tc := range []struct {
		mode, want string
	}{
		{"", ""},
		{" PRIVATE ", "private"},
		{"host", "host"},
	} {
		got, err := normalizeCgroupnsMode(tc.mode)
		if err != nil || got != tc.want {
			t.Fatalf("normalizeCgroupnsMode(%q) = %q, %v", tc.mode, got, err)
		}
	}
	if _, err := normalizeCgroupnsMode("shared"); err == nil {
		t.Fatal("expected invalid cgroupns mode error")
	}
	vols, err := normalizeVolumesFrom([]string{" data ", "data:ro", "cache:rw", "data:RO"})
	if err != nil || !reflect.DeepEqual(vols, []string{"data", "data:ro", "cache:rw"}) {
		t.Fatalf("normalizeVolumesFrom() = %#v, %v", vols, err)
	}
	for _, bad := range []string{"bad name", "data:rx", "a:b:c", ":ro"} {
		if _, err := normalizeVolumesFrom([]string{bad}); err == nil {
			t.Fatalf("normalizeVolumesFrom(%q) expected error", bad)
		}
	}
	exposed, list, err := normalizeExposeSpecs([]string{"80", "53/udp", "8000-8001/tcp", "80/tcp"})
	if err != nil {
		t.Fatalf("normalizeExposeSpecs() error = %v", err)
	}
	wantList := []string{"53/udp", "80/tcp", "8000/tcp", "8001/tcp"}
	if !reflect.DeepEqual(list, wantList) || len(exposed) != len(wantList) {
		t.Fatalf("normalizeExposeSpecs() = %#v, %#v", exposed, list)
	}
	for _, bad := range [][]string{{"0"}, {"65536"}, {"80/icmp"}, {"8001-8000"}, {"bad"}} {
		if _, _, err := normalizeExposeSpecs(bad); err == nil {
			t.Fatalf("normalizeExposeSpecs(%#v) expected error", bad)
		}
	}
}

func TestNormalizeAdvancedCpuAndBlkioOptions(t *testing.T) {
	if got, err := normalizeCpuset("CPU set", " 0-1,4 "); err != nil || got != "0-1,4" {
		t.Fatalf("normalizeCpuset() = %q, %v", got, err)
	}
	if got, err := normalizeCpuset("CPU set", " "); err != nil || got != "" {
		t.Fatalf("normalizeCpuset(empty) = %q, %v", got, err)
	}
	for _, bad := range []string{"1-", "3-1", "-1", "0,a", "0 1"} {
		if _, err := normalizeCpuset("CPU set", bad); err == nil {
			t.Fatalf("normalizeCpuset(%q) expected error", bad)
		}
	}
	for _, value := range []int64{0, 1000, 100000, maxCpuPeriod} {
		if err := validateCpuPeriod(value); err != nil {
			t.Fatalf("validateCpuPeriod(%d) = %v", value, err)
		}
	}
	for _, value := range []int64{-1, 1, maxCpuPeriod + 1} {
		if err := validateCpuPeriod(value); err == nil {
			t.Fatalf("validateCpuPeriod(%d) expected error", value)
		}
	}
	for _, value := range []int64{-1, 0, 1000, 1000000} {
		if err := validateCpuQuota(value); err != nil {
			t.Fatalf("validateCpuQuota(%d) = %v", value, err)
		}
	}
	for _, value := range []int64{-2, 1, 999} {
		if err := validateCpuQuota(value); err == nil {
			t.Fatalf("validateCpuQuota(%d) expected error", value)
		}
	}
	for _, value := range []int64{0, 10, 500, 1000} {
		if err := validateBlkioWeight(value); err != nil {
			t.Fatalf("validateBlkioWeight(%d) = %v", value, err)
		}
	}
	for _, value := range []int64{-1, 9, 1001} {
		if err := validateBlkioWeight(value); err == nil {
			t.Fatalf("validateBlkioWeight(%d) expected error", value)
		}
	}
	for _, value := range []int64{-1, 0, 100} {
		if err := validateMemorySwappiness(value); err != nil {
			t.Fatalf("validateMemorySwappiness(%d) = %v", value, err)
		}
	}
	for _, value := range []int64{-2, 101} {
		if err := validateMemorySwappiness(value); err == nil {
			t.Fatalf("validateMemorySwappiness(%d) expected error", value)
		}
	}
}

func TestBuildContainerUpdateSchedulerAndCpusetLimits(t *testing.T) {
	period := int64(100000)
	quota := int64(50000)
	cpuset := " 0-1 "
	mems := "0"
	weight := int64(500)
	swappiness := int64(60)
	body, err := buildContainerUpdateBody(containerUpdateRequest{
		CpuPeriod:        &period,
		CpuQuota:         &quota,
		CpusetCpus:       &cpuset,
		CpusetMems:       &mems,
		BlkioWeight:      &weight,
		MemorySwappiness: &swappiness,
	})
	if err != nil {
		t.Fatalf("buildContainerUpdateBody() error = %v", err)
	}
	if body["CpuPeriod"] != int64(100000) || body["CpuQuota"] != int64(50000) ||
		body["CpusetCpus"] != "0-1" || body["CpusetMems"] != "0" ||
		body["BlkioWeight"] != int64(500) || body["MemorySwappiness"] != int64(60) {
		t.Fatalf("body = %#v", body)
	}
	badQuota := int64(5)
	if _, err := buildContainerUpdateBody(containerUpdateRequest{CpuQuota: &badQuota}); err == nil {
		t.Fatal("expected invalid cpu quota error")
	}
	badWeight := int64(1)
	if _, err := buildContainerUpdateBody(containerUpdateRequest{BlkioWeight: &badWeight}); err == nil {
		t.Fatal("expected invalid blkio weight error")
	}
	badSwappiness := int64(101)
	if _, err := buildContainerUpdateBody(containerUpdateRequest{MemorySwappiness: &badSwappiness}); err == nil {
		t.Fatal("expected invalid memory swappiness error")
	}
	badCpuset := "2-1"
	if _, err := buildContainerUpdateBody(containerUpdateRequest{CpusetCpus: &badCpuset}); err == nil {
		t.Fatal("expected invalid cpuset error")
	}
}

func TestContainerInspectAdditionalRuntimeFields(t *testing.T) {
	swappiness := float64(60)
	c := containerFromInspect(map[string]any{
		"Id": "abc",
		"Config": map[string]any{
			"Image":        "alpine:3.20",
			"Domainname":   "example.local",
			"Tty":          true,
			"OpenStdin":    true,
			"ExposedPorts": map[string]any{"80/tcp": map[string]any{}, "53/udp": map[string]any{}},
		},
		"HostConfig": map[string]any{
			"CpuPeriod":        float64(100000),
			"CpuQuota":         float64(50000),
			"CpusetCpus":       "0-1",
			"CpusetMems":       "0",
			"BlkioWeight":      float64(500),
			"MemorySwappiness": swappiness,
			"CgroupnsMode":     "private",
			"VolumesFrom":      []any{"data:ro"},
		},
		"NetworkSettings": map[string]any{
			"Networks": map[string]any{
				"bridge": map[string]any{"MacAddress": "02:42:ac:11:00:02"},
			},
		},
	})
	checks := map[string]any{
		"domainname":       "example.local",
		"tty":              true,
		"openStdin":        true,
		"macAddress":       "02:42:ac:11:00:02",
		"cgroupnsMode":     "private",
		"cpuPeriod":        int64(100000),
		"cpuQuota":         int64(50000),
		"cpusetCpus":       "0-1",
		"cpusetMems":       "0",
		"blkioWeight":      int64(500),
		"memorySwappiness": 60,
	}
	for key, want := range checks {
		if got := c[key]; got != want {
			t.Fatalf("%s = %#v, want %#v", key, got, want)
		}
	}
	if !reflect.DeepEqual(c["exposedPorts"], []string{"53/udp", "80/tcp"}) {
		t.Fatalf("exposedPorts = %#v", c["exposedPorts"])
	}
	if !reflect.DeepEqual(c["volumesFrom"], []string{"data:ro"}) {
		t.Fatalf("volumesFrom = %#v", c["volumesFrom"])
	}
}

func TestNormalizeContainerProcessAndDnsOptions(t *testing.T) {
	ulimits, err := normalizeUlimits([]ulimitRequest{
		{Name: " NPROC ", Soft: 512, Hard: 512},
		{Name: "NOFILE", Soft: 1024, Hard: 2048},
		{Name: "memlock", Soft: -1, Hard: -1},
	})
	if err != nil {
		t.Fatalf("normalizeUlimits() error = %v", err)
	}
	want := []map[string]any{
		{"Name": "memlock", "Soft": int64(-1), "Hard": int64(-1)},
		{"Name": "nofile", "Soft": int64(1024), "Hard": int64(2048)},
		{"Name": "nproc", "Soft": int64(512), "Hard": int64(512)},
	}
	if !reflect.DeepEqual(ulimits, want) {
		t.Fatalf("normalizeUlimits() = %#v, want %#v", ulimits, want)
	}
	for _, bad := range [][]ulimitRequest{
		{{Name: "Bad-Name", Soft: 1, Hard: 1}},
		{{Name: "nofile", Soft: -2, Hard: -2}},
		{{Name: "nofile", Soft: 500, Hard: 100}},
		{{Name: "nofile", Soft: -1, Hard: 100}},
		{{Name: "nofile", Soft: 1, Hard: 1}, {Name: "NOFILE", Soft: 1, Hard: 1}},
	} {
		if _, err := normalizeUlimits(bad); err == nil {
			t.Fatalf("normalizeUlimits(%#v) expected error", bad)
		}
	}
	parent, err := normalizeCgroupParent(" /docker.slice ")
	if err != nil || parent != "/docker.slice" {
		t.Fatalf("normalizeCgroupParent() = %q, %v", parent, err)
	}
	for _, bad := range []string{"../escape", "bad parent", "host/.."} {
		if _, err := normalizeCgroupParent(bad); err == nil {
			t.Fatalf("normalizeCgroupParent(%q) expected error", bad)
		}
	}
	for _, value := range []int64{-1000, 0, 1000} {
		if err := validateOomScoreAdj(value); err != nil {
			t.Fatalf("validateOomScoreAdj(%d) = %v", value, err)
		}
	}
	for _, value := range []int64{-1001, 1001} {
		if err := validateOomScoreAdj(value); err == nil {
			t.Fatalf("validateOomScoreAdj(%d) expected error", value)
		}
	}
	search, err := normalizeDnsSearch([]string{" example.local ", "corp.internal", "example.local"})
	if err != nil || !reflect.DeepEqual(search, []string{"example.local", "corp.internal"}) {
		t.Fatalf("normalizeDnsSearch() = %#v, %v", search, err)
	}
	if _, err := normalizeDnsSearch([]string{"bad domain"}); err == nil {
		t.Fatal("expected invalid DNS search domain error")
	}
	options, err := normalizeDnsOptions([]string{" ndots:2 ", "edns0", "ndots:2"})
	if err != nil || !reflect.DeepEqual(options, []string{"ndots:2", "edns0"}) {
		t.Fatalf("normalizeDnsOptions() = %#v, %v", options, err)
	}
	if _, err := normalizeDnsOptions([]string{"bad option"}); err == nil {
		t.Fatal("expected invalid DNS option error")
	}
}

func TestContainerInspectProcessAndDnsFields(t *testing.T) {
	c := containerFromInspect(map[string]any{
		"Id":     "abc",
		"Config": map[string]any{"Image": "alpine:3.20"},
		"HostConfig": map[string]any{
			"DnsSearch":    []any{"example.local"},
			"DnsOptions":   []any{"ndots:2", "edns0"},
			"OomScoreAdj":  float64(-250),
			"CgroupParent": "docker.slice",
			"Ulimits": []any{
				map[string]any{"Name": "nproc", "Soft": float64(512), "Hard": float64(512)},
				map[string]any{"Name": "nofile", "Soft": float64(1024), "Hard": float64(2048)},
			},
		},
	})
	if !reflect.DeepEqual(c["dnsSearch"], []string{"example.local"}) {
		t.Fatalf("dnsSearch = %#v", c["dnsSearch"])
	}
	if !reflect.DeepEqual(c["dnsOptions"], []string{"ndots:2", "edns0"}) {
		t.Fatalf("dnsOptions = %#v", c["dnsOptions"])
	}
	if c["oomScoreAdj"] != -250 || c["cgroupParent"] != "docker.slice" {
		t.Fatalf("oomScoreAdj=%#v cgroupParent=%#v", c["oomScoreAdj"], c["cgroupParent"])
	}
	wantUlimits := []map[string]any{
		{"name": "nofile", "soft": int64(1024), "hard": int64(2048)},
		{"name": "nproc", "soft": int64(512), "hard": int64(512)},
	}
	if !reflect.DeepEqual(c["ulimits"], wantUlimits) {
		t.Fatalf("ulimits = %#v, want %#v", c["ulimits"], wantUlimits)
	}
}
