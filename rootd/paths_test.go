package main

import (
	"os"
	"path/filepath"
	"strings"
	"testing"
)

func writeContainerMetadata(t *testing.T, dataDir, id, config, host string) (string, string) {
	t.Helper()
	dir := filepath.Join(dataDir, "containers", id)
	if err := os.MkdirAll(dir, 0o700); err != nil {
		t.Fatal(err)
	}
	configPath := filepath.Join(dir, "config.v2.json")
	hostPath := filepath.Join(dir, "hostconfig.json")
	if err := os.WriteFile(configPath, []byte(config), 0o600); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(hostPath, []byte(host), 0o600); err != nil {
		t.Fatal(err)
	}
	return configPath, hostPath
}

func TestRewriteContainerPathsAfterRestore(t *testing.T) {
	dataDir := t.TempDir()
	oldRuntime := "/data/user/0/com.github.yeicor.dockerdroid/files/old-engine"
	newRuntime := "/data/user/10/com.github.yeicor.dockerdroid/files/docker-engine"
	oldWorkspace := "/storage/emulated/0/Android/data/com.github.yeicor.dockerdroid/files/workspaces"
	newWorkspace := "/storage/emulated/10/Android/data/com.github.yeicor.dockerdroid/files/workspaces"
	configPath, hostPath := writeContainerMetadata(
		t, dataDir, "abcdef",
		`{"ID":"abcdef","MountPoints":{"/workspace":{"Source":"`+oldWorkspace+`/project","Destination":"/workspace"},`+
			`"/other":{"Source":"`+oldWorkspace+`-extra/project","Destination":"/other"}},`+
			`"HostsPath":"`+oldRuntime+`/data/containers/abcdef/hosts.json",`+
			`"Config":{"Labels":{"workspace":"`+oldWorkspace+`/project"}}}`,
		`{"Binds":["`+oldRuntime+`/bin/docker:/usr/local/bin/docker:ro",`+
			`"`+oldRuntime+`/docker.sock:/var/run/docker.sock",`+
			`"`+oldWorkspace+`/project:/workspace"],`+
			`"Mounts":[{"Type":"bind","Source":"`+oldWorkspace+`/project","Target":"/workspace"}],`+
			`"Runtime":"runc"}`,
	)
	rewriteContainerPaths(dataDir, []pathRemap{
		{from: oldRuntime, to: newRuntime},
		{from: oldWorkspace, to: newWorkspace},
	})
	for _, path := range []string{configPath, hostPath} {
		raw, err := os.ReadFile(path)
		if err != nil {
			t.Fatal(err)
		}
		text := string(raw)
		if strings.Contains(text, oldRuntime) || strings.Contains(text, oldWorkspace+"/") {
			t.Fatalf("%s still contains old paths: %s", path, text)
		}
		if strings.Contains(text, newWorkspace+"-extra/project") {
			t.Fatalf("unrelated prefix was rewritten in %s: %s", path, text)
		}
	}
	hostRaw, err := os.ReadFile(hostPath)
	if err != nil {
		t.Fatal(err)
	}
	for _, want := range []string{
		newRuntime + "/bin/docker:/usr/local/bin/docker:ro",
		newRuntime + "/docker.sock:/var/run/docker.sock",
		newWorkspace + "/project:/workspace",
		`"Source":"` + newWorkspace + `/project"`,
	} {
		if !strings.Contains(string(hostRaw), want) {
			t.Fatalf("hostconfig missing %q: %s", want, hostRaw)
		}
	}
	configRaw, err := os.ReadFile(configPath)
	if err != nil {
		t.Fatal(err)
	}
	for _, want := range []string{
		`"Source":"` + newWorkspace + `/project"`,
		`"HostsPath":"` + newRuntime + `/data/containers/abcdef/hosts.json"`,
		`"workspace":"` + newWorkspace + `/project"`,
	} {
		if !strings.Contains(string(configRaw), want) {
			t.Fatalf("config.v2.json missing %q: %s", want, configRaw)
		}
	}
}

func TestRewriteLegacyContainerPathsAndNoopRemaps(t *testing.T) {
	dataDir := t.TempDir()
	configPath, _ := writeContainerMetadata(
		t, dataDir, "legacy",
		`{"HostsPath":"`+legacyRuntimeDir+`/data/containers/legacy/hosts.json"}`,
		`{"Binds":["`+legacyRuntimeDir+`/docker.sock:/var/run/docker.sock"]}`,
	)
	rewriteLegacyContainerPaths(dataDir, "/data/user/0/pkg/files/docker-engine")
	raw, err := os.ReadFile(configPath)
	if err != nil {
		t.Fatal(err)
	}
	if !strings.Contains(string(raw), "/data/user/0/pkg/files/docker-engine/data/containers/legacy/hosts.json") {
		t.Fatalf("legacy path not rewritten: %s", raw)
	}
	// Same source/destination and root paths are no-ops and must not corrupt data.
	before := string(raw)
	rewriteContainerPaths(dataDir, []pathRemap{
		{from: "/data/user/0/pkg/files/docker-engine", to: "/data/user/0/pkg/files/docker-engine"},
		{from: "", to: "/new"},
		{from: "/", to: "/new"},
	})
	after, err := os.ReadFile(configPath)
	if err != nil {
		t.Fatal(err)
	}
	if string(after) != before {
		t.Fatalf("noop remaps changed metadata: %s", after)
	}
}
