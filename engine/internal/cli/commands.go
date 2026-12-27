package cli

import (
	"archive/tar"
	"bufio"
	"bytes"
	"encoding/json"
	"fmt"
	"io"
	"io/fs"
	"os"
	"path/filepath"
	"sort"
	"strconv"
	"strings"
	"time"

	"dockerdroid/engine/internal/apitypes"
	"dockerdroid/engine/internal/model"
)

const versionString = "27.0.0-dockerdroid"

// Run executes a docker-style command and returns its exit code.
func Run(args []string) int {
	if len(args) == 0 {
		printUsage()
		return 0
	}
	switch args[0] {
	case "--version", "-v", "version":
		if args[0] == "version" {
			return cmdVersion(args[1:])
		}
		fmt.Printf("Docker version %s, build native-arm64 (DockerDroid PRoot engine, no emulation)\n", versionString)
		return 0
	case "--help", "-h", "help":
		printUsage()
		return 0
	case "compose":
		return cmdCompose(args[1:])
	case "container":
		return cmdContainer(args[1:])
	case "image":
		return cmdImage(args[1:])
	case "volume":
		return cmdVolume(args[1:])
	case "network":
		return cmdNetwork(args[1:])
	case "system":
		return cmdSystem(args[1:])
	}
	c, err := NewClient()
	if err != nil {
		return fail(err)
	}
	if err := c.ensureEngine(); err != nil {
		return fail(err)
	}
	return dispatchCommand(c, args)
}

func (c *Client) ensureEngine() error {
	if err := c.Ping(); err != nil {
		return fmt.Errorf("%w\nDockerDroid engine is not reachable. Start the engine from the app (or dockerdroid-engine serve).", err)
	}
	return nil
}

func printUsage() {
	fmt.Print(`Usage:  docker [OPTIONS] COMMAND

DockerDroid: native linux/arm64 containers under PRoot (no emulation).

Common Commands:
  run         Create and run a new container from an image
  exec        Execute a command in a running container
  ps          List containers
  build       Build an image from a Dockerfile
  pull        Download an image from a registry
  images      List images
  rmi         Remove one or more images
  tag         Create a tag TARGET_IMAGE that refers to SOURCE_IMAGE
  start       Start one or more stopped containers
  stop        Stop one or more running containers
  restart     Restart one or more containers
  kill        Kill one or more running containers
  rm          Remove one or more containers
  logs        Fetch the logs of a container
  attach      Attach local standard input, output, and error streams to a running container
  inspect     Return low-level information on Docker objects
  create      Create a new container
  login       Authenticate to a registry
  logout      Log out from a registry
  volume      Manage volumes
  info        Display system-wide information
  version     Show the DockerDroid version information

Notes:
  * Only native linux/arm64 images are supported; other platforms are
    rejected with an error (no QEMU/emulation).
  * Containers share the Android host network. -p mappings are recorded
    for compatibility but ports are not remapped.
  * Inside a container, /usr/local/bin/docker and /var/run/docker.sock are
    automatically connected to this engine.
`)
}

func dispatchCommand(c *Client, args []string) int {
	cmd, rest := args[0], args[1:]
	switch cmd {
	case "run":
		return cmdRun(c, rest)
	case "create":
		return cmdCreate(c, rest)
	case "start":
		return cmdStart(c, rest)
	case "stop":
		return cmdStop(c, rest)
	case "restart":
		return cmdRestart(c, rest)
	case "kill":
		return cmdKill(c, rest)
	case "rm":
		return cmdRm(c, rest)
	case "exec":
		return cmdExec(c, rest)
	case "logs":
		return cmdLogs(c, rest)
	case "pull":
		return cmdPull(c, rest)
	case "push":
		fmt.Fprintln(os.Stderr, "Error: pushing images is not supported by the DockerDroid PRoot engine")
		return 1
	case "tag":
		return cmdTag(c, rest)
	case "rmi":
		return cmdRmi(c, rest)
	case "images":
		return cmdImages(c, rest)
	case "ps":
		return cmdPs(c, rest)
	case "inspect":
		return cmdInspect(c, rest)
	case "version":
		return cmdVersion(rest)
	case "info":
		return cmdInfo(c, rest)
	case "build":
		return cmdBuild(c, rest)
	case "login":
		return cmdLogin(c, rest)
	case "logout":
		return cmdLogout(c, rest)
	case "attach":
		return cmdAttach(c, rest)
	case "wait":
		return cmdWait(c, rest)
	case "stats", "top", "port", "pause", "unpause", "rename", "update":
		fmt.Fprintf(os.Stderr, "Error: docker %s is not supported by the DockerDroid PRoot engine\n", cmd)
		return 1
	default:
		fmt.Fprintf(os.Stderr, "docker: '%s' is not a docker command.\nSee 'docker --help'\n", cmd)
		return 1
	}
}

func cmdContainer(args []string) int {
	if len(args) == 0 {
		fmt.Fprintln(os.Stderr, "Usage: docker container COMMAND")
		return 1
	}
	sub := args[0]
	rest := args[1:]
	// Map container subcommands to top-level handlers.
	prefix := func(fn func(*Client, []string) int) int {
		c, err := NewClient()
		if err != nil {
			return fail(err)
		}
		if err := c.ensureEngine(); err != nil {
			return fail(err)
		}
		return fn(c, rest)
	}
	switch sub {
	case "ls", "list", "ps":
		return prefix(cmdPs)
	case "run":
		return prefix(cmdRun)
	case "create":
		return prefix(cmdCreate)
	case "start":
		return prefix(cmdStart)
	case "stop":
		return prefix(cmdStop)
	case "restart":
		return prefix(cmdRestart)
	case "kill":
		return prefix(cmdKill)
	case "rm", "remove":
		return prefix(cmdRm)
	case "exec":
		return prefix(cmdExec)
	case "logs":
		return prefix(cmdLogs)
	case "inspect":
		return prefix(func(c *Client, a []string) int { return cmdInspectType(c, a, "container") })
	case "attach":
		return prefix(cmdAttach)
	case "wait":
		return prefix(cmdWait)
	default:
		fmt.Fprintf(os.Stderr, "docker container: unsupported command %q\n", sub)
		return 1
	}
}

func cmdImage(args []string) int {
	if len(args) == 0 {
		fmt.Fprintln(os.Stderr, "Usage: docker image COMMAND")
		return 1
	}
	sub := args[0]
	rest := args[1:]
	prefix := func(fn func(*Client, []string) int) int {
		c, err := NewClient()
		if err != nil {
			return fail(err)
		}
		if err := c.ensureEngine(); err != nil {
			return fail(err)
		}
		return fn(c, rest)
	}
	switch sub {
	case "ls", "list":
		return prefix(cmdImages)
	case "pull":
		return prefix(cmdPull)
	case "rm", "remove":
		return prefix(cmdRmi)
	case "tag":
		return prefix(cmdTag)
	case "inspect":
		return prefix(func(c *Client, a []string) int { return cmdInspectType(c, a, "image") })
	case "build":
		return prefix(cmdBuild)
	default:
		fmt.Fprintf(os.Stderr, "docker image: unsupported command %q\n", sub)
		return 1
	}
}

func cmdPull(c *Client, args []string) int {
	platform := ""
	quiet := false
	var refs []string
	for i := 0; i < len(args); i++ {
		a := args[i]
		switch {
		case a == "-q" || a == "--quiet":
			quiet = true
		case a == "--platform":
			if i+1 >= len(args) {
				return fail(fmt.Errorf("flag --platform requires a value"))
			}
			i++
			platform = args[i]
		case strings.HasPrefix(a, "--platform="):
			platform = strings.TrimPrefix(a, "--platform=")
		case strings.HasPrefix(a, "--platform"):
			return fail(fmt.Errorf("unknown flag %s", a))
		case a == "--disable-content-trust" || strings.HasPrefix(a, "--platform") || a == "-a" || a == "--all-tags":
			// no-op / unsupported silently
		case strings.HasPrefix(a, "-") && a != "-":
			return fail(fmt.Errorf("unknown flag %s", a))
		default:
			refs = append(refs, a)
		}
	}
	if len(refs) == 0 {
		return fail(fmt.Errorf("docker pull requires exactly 1 argument"))
	}
	for _, refStr := range refs {
		resp, err := pullImage(c, refStr, platform)
		if err != nil {
			return fail(err)
		}
		if quiet {
			fmt.Println(resp.Image.ID)
			continue
		}
		status := resp.Status
		if status == "" {
			status = "Pulled"
		}
		platformStr := resp.Image.Platform.String()
		fmt.Printf("%s: %s %s (%s, native %s, no emulation)\n", refStr, status, shortID(resp.Image.ID), platformStr, platformStr)
	}
	return 0
}

func cmdTag(c *Client, args []string) int {
	if len(args) != 2 {
		return fail(fmt.Errorf("docker tag requires SOURCE_IMAGE and TARGET_IMAGE"))
	}
	var resp apitypes.ImageResponse
	if err := c.doJSON("POST", "/v1/images/tag", apitypes.TagRequest{Source: args[0], Target: args[1]}, &resp); err != nil {
		return fail(err)
	}
	return 0
}

func cmdRmi(c *Client, args []string) int {
	force := false
	var refs []string
	for _, a := range args {
		switch {
		case a == "-f" || a == "--force":
			force = true
		case a == "--no-prune":
			// no intermediate images exist; no-op
		case strings.HasPrefix(a, "-") && a != "-":
			return fail(fmt.Errorf("unknown flag %s", a))
		default:
			refs = append(refs, a)
		}
	}
	if len(refs) == 0 {
		return fail(fmt.Errorf("docker rmi requires at least 1 argument"))
	}
	var resp apitypes.RemoveImagesResponse
	if err := c.doJSON("POST", "/v1/images/remove", apitypes.RemoveImagesRequest{Refs: refs, Force: force}, &resp); err != nil {
		return fail(err)
	}
	for _, r := range resp.Removed {
		fmt.Printf("Deleted: %s\n", r)
	}
	return 0
}

func cmdImages(c *Client, args []string) int {
	quiet := false
	format := ""
	showAll := false
	for i := 0; i < len(args); i++ {
		a := args[i]
		switch {
		case a == "-q" || a == "--quiet":
			quiet = true
		case a == "-a" || a == "--all":
			showAll = true
		case a == "--format":
			if i+1 >= len(args) {
				return fail(fmt.Errorf("flag --format requires a value"))
			}
			i++
			format = args[i]
		case strings.HasPrefix(a, "--format="):
			format = strings.TrimPrefix(a, "--format=")
		case a == "--digests":
			// accepted
		case strings.HasPrefix(a, "-") && a != "-":
			return fail(fmt.Errorf("unknown flag %s", a))
		}
	}
	_ = showAll
	var resp apitypes.ImagesResponse
	if err := c.doJSON("GET", "/v1/images", nil, &resp); err != nil {
		return fail(err)
	}
	if format != "" {
		for _, img := range resp.Images {
			row := imageRow(img)
			out, err := formatOneTemplate(format, row)
			if err != nil {
				return fail(err)
			}
			fmt.Println(out)
		}
		return 0
	}
	if quiet {
		for _, img := range resp.Images {
			fmt.Println(shortID(img.ID))
		}
		return 0
	}
	w := newTable(os.Stdout)
	w.row("REPOSITORY", "TAG", "IMAGE ID", "CREATED", "SIZE")
	for _, img := range resp.Images {
		repo, tag := imageRepoTag(img)
		w.row(repo, tag, shortID(img.ID), humanAge(parseTimeString(img.Created)), humanSize(img.Size))
	}
	w.flush()
	return 0
}

type imageFormatRow struct {
	ID           string
	Repository   string
	Tag          string
	Digest       string
	CreatedSince string
	CreatedAt    string
	Size         string
}

func imageRepoTag(img model.Image) (string, string) {
	if len(img.RepoTags) == 0 {
		if len(img.RepoDigests) > 0 {
			d := img.RepoDigests[0]
			if i := strings.Index(d, "@"); i > 0 {
				return d[:i], "<none>"
			}
			return d, "<none>"
		}
		return "<none>", "<none>"
	}
	tag := img.RepoTags[0]
	if i := strings.LastIndex(tag, ":"); i > strings.LastIndex(tag, "/") {
		return tag[:i], tag[i+1:]
	}
	return tag, "latest"
}

func imageRow(img model.Image) map[string]any {
	repo, tag := imageRepoTag(img)
	created := parseTimeString(img.Created)
	size := humanSize(img.Size)
	return map[string]any{
		"ID":           img.ID,
		"Repository":   repo,
		"Tag":          tag,
		"Digest":       img.ManifestDigest,
		"CreatedSince": humanAge(created),
		"CreatedAt":    created.Format(time.RFC3339),
		"Size":         size,
		"Architecture": img.Platform.Architecture,
		"OS":           img.Platform.OS,
		"Platform":     img.Platform.String(),
	}
}

func cmdPs(c *Client, args []string) int {
	all := false
	quiet := false
	format := ""
	noTrunc := false
	for i := 0; i < len(args); i++ {
		a := args[i]
		switch {
		case a == "-a" || a == "--all":
			all = true
		case a == "-q" || a == "--quiet":
			quiet = true
		case a == "-aq" || a == "-qa":
			all, quiet = true, true
		case a == "--no-trunc":
			noTrunc = true
		case a == "--format":
			if i+1 >= len(args) {
				return fail(fmt.Errorf("flag --format requires a value"))
			}
			i++
			format = args[i]
		case strings.HasPrefix(a, "--format="):
			format = strings.TrimPrefix(a, "--format=")
		case a == "-l" || a == "--latest":
			// handled client-side by sorting; accept
		case a == "-n" || a == "--last":
			if i+1 >= len(args) {
				return fail(fmt.Errorf("flag %s requires a value", a))
			}
			i++
		case a == "-s" || a == "--size":
			return fail(fmt.Errorf("--size is not supported"))
		case strings.HasPrefix(a, "-") && a != "-":
			return fail(fmt.Errorf("unknown flag %s", a))
		}
	}
	path := "/v1/containers?all=0"
	if all {
		path = "/v1/containers?all=1"
	}
	var resp apitypes.ContainersResponse
	if err := c.doJSON("GET", path, nil, &resp); err != nil {
		return fail(err)
	}
	if quiet {
		for _, ct := range resp.Containers {
			if noTrunc {
				fmt.Println(ct.ID)
			} else {
				fmt.Println(shortID(ct.ID))
			}
		}
		return 0
	}
	if format != "" {
		for _, ct := range resp.Containers {
			out, err := formatOneTemplate(format, containerSummaryMap(ct))
			if err != nil {
				return fail(err)
			}
			fmt.Println(out)
		}
		return 0
	}
	w := newTable(os.Stdout)
	w.row("CONTAINER ID", "IMAGE", "COMMAND", "CREATED", "STATUS", "PORTS", "NAMES")
	for _, ct := range resp.Containers {
		id := shortID(ct.ID)
		cmd := ct.Command
		if len(cmd) > 20 {
			cmd = cmd[:20]
		}
		status := ct.Status
		if ct.Status == "Up" && ct.CreatedAt.IsZero() == false {
			status = "Up " + humanAge(ct.CreatedAt)
		}
		ports := formatPorts(ct.Ports)
		w.row(id, ct.Image, cmd, humanAge(ct.CreatedAt), status, ports, ct.Name)
	}
	w.flush()
	return 0
}

func cmdInspect(c *Client, args []string) int {
	return cmdInspectType(c, args, "")
}

func cmdInspectType(c *Client, args []string, forceType string) int {
	format := ""
	typ := forceType
	var refs []string
	for i := 0; i < len(args); i++ {
		a := args[i]
		switch {
		case a == "-f" || a == "--format":
			if i+1 >= len(args) {
				return fail(fmt.Errorf("flag %s requires a value", a))
			}
			i++
			format = args[i]
		case strings.HasPrefix(a, "--format="):
			format = strings.TrimPrefix(a, "--format=")
		case a == "--type":
			if i+1 >= len(args) {
				return fail(fmt.Errorf("flag --type requires a value"))
			}
			i++
			typ = args[i]
		case strings.HasPrefix(a, "--type="):
			typ = strings.TrimPrefix(a, "--type=")
		case a == "-s" || a == "--size":
			// accepted
		case strings.HasPrefix(a, "-") && a != "-":
			return fail(fmt.Errorf("unknown flag %s", a))
		default:
			refs = append(refs, a)
		}
	}
	if len(refs) == 0 {
		return fail(fmt.Errorf("docker inspect requires at least 1 argument"))
	}
	var results []any
	for _, refStr := range refs {
		var obj any
		found := false
		if typ == "" || typ == "container" {
			var cr apitypes.ContainerResponse
			if err := c.doJSON("GET", "/v1/containers/"+escapePath(refStr), nil, &cr); err == nil {
				obj = containerInspectMap(&cr.Container)
				found = true
			}
		}
		if !found && (typ == "" || typ == "image") {
			var ir apitypes.ImageResponse
			if err := c.doJSON("GET", "/v1/images/inspect?ref="+escapePath(refStr), nil, &ir); err == nil {
				obj = imageInspectMap(&ir.Image)
				found = true
			}
		}
		if !found {
			return fail(fmt.Errorf("Error: No such object: %s", refStr))
		}
		if format != "" {
			out, err := formatOneTemplate(format, obj)
			if err != nil {
				return fail(err)
			}
			fmt.Println(out)
		} else {
			results = append(results, obj)
		}
	}
	if format == "" {
		var buf bytes.Buffer
		writeJSONPretty(&buf, results)
		os.Stdout.Write(buf.Bytes())
	}
	return 0
}

func cmdVersion(args []string) int {
	format := ""
	for i := 0; i < len(args); i++ {
		a := args[i]
		if a == "-f" || a == "--format" {
			if i+1 >= len(args) {
				return fail(fmt.Errorf("flag %s requires a value", a))
			}
			i++
			format = args[i]
		} else if strings.HasPrefix(a, "--format=") {
			format = strings.TrimPrefix(a, "--format=")
		} else if a == "--help" {
			fmt.Println("Usage: docker version [--format FORMAT]")
			return 0
		} else {
			return fail(fmt.Errorf("unknown flag %s", a))
		}
	}
	data := map[string]any{
		"Client": map[string]any{
			"Version":    versionString,
			"APIVersion": "1.45",
			"GoVersion":  "native",
			"Os":         "linux",
			"Arch":       "arm64",
			"Engine":     "dockerdroid-cli",
		},
	}
	var vi apitypes.VersionInfo
	c, err := NewClient()
	if err == nil {
		if err := c.doJSON("GET", "/v1/version", nil, &vi); err == nil {
			data["Server"] = map[string]any{
				"Version":    vi.Version,
				"APIVersion": vi.APIVersion,
				"Engine":     vi.Engine,
				"Platform":   vi.Platform,
				"Os":         "linux",
				"Arch":       "arm64",
				"Emulation":  vi.Emulation,
			}
		}
	}
	if format != "" {
		out, err := formatOneTemplate(format, data)
		if err != nil {
			return fail(err)
		}
		fmt.Println(out)
		return 0
	}
	fmt.Printf("Client: DockerDroid CLI\n Version:           %s\n API version:       1.45\n OS/Arch:           linux/arm64\n Engine:            PRoot userspace (no emulation)\n\n", versionString)
	if sv, ok := data["Server"].(map[string]any); ok {
		fmt.Printf("Server: DockerDroid Engine\n Engine:            %v\n Version:           %v\n API version:       %v\n Platform:          %v\n Emulation:         %v\n", sv["Engine"], sv["Version"], sv["APIVersion"], sv["Platform"], sv["Emulation"])
	} else {
		fmt.Println("Server: not reachable (start the DockerDroid engine)")
	}
	return 0
}

func cmdInfo(c *Client, args []string) int {
	format := ""
	for i := 0; i < len(args); i++ {
		if args[i] == "-f" || args[i] == "--format" {
			if i+1 >= len(args) {
				return fail(fmt.Errorf("flag %s requires a value", args[i]))
			}
			i++
			format = args[i]
		} else if strings.HasPrefix(args[i], "--format=") {
			format = strings.TrimPrefix(args[i], "--format=")
		} else if strings.HasPrefix(args[i], "-") {
			return fail(fmt.Errorf("unknown flag %s", args[i]))
		}
	}
	var info apitypes.Info
	if err := c.doJSON("GET", "/v1/info", nil, &info); err != nil {
		return fail(err)
	}
	if format != "" {
		b, _ := json.Marshal(info)
		var m map[string]any
		_ = json.Unmarshal(b, &m)
		out, err := formatOneTemplate(format, m)
		if err != nil {
			return fail(err)
		}
		fmt.Println(out)
		return 0
	}
	fmt.Printf(`Client:
 Version:    %s
 Context:    dockerdroid
 Debug Mode: false

Server:
 Engine:             %s
 Version:            %s
 Storage Driver:     proot-overlay (userspace rootfs snapshots)
 Platform:           %s
 Emulation:          %v
 Docker Root Dir:    %s
 Containers:         %d running / %d stopped
 Images:             %d
 Volumes:            %d
 Host Networking:    %v
 Native Docker:      supported=%v
 Native Docker note: %s
 PID namespaces:     %s

Diagnostic checks:
`, versionString, info.Version, info.Version, info.Architecture, info.Emulation, info.DataDir, info.RunningContainers, info.StoppedContainers, info.Images, info.Volumes, info.HostNetworking, info.NativeDockerSupported, info.NativeDockerReason, info.PidNamespace)
	if info.PidNamespace == "" {
		fmt.Println("  PID namespaces:     unknown (kernel config not readable)")
	}
	for _, chk := range info.Checks {
		status := "OK"
		if !chk.OK {
			status = "WARN"
		}
		fmt.Printf("  [%s] %s: %s\n", status, chk.Name, chk.Detail)
		if chk.Fix != "" && !chk.OK {
			fmt.Printf("        Fix: %s\n", chk.Fix)
		}
	}
	return 0
}

func cmdLogin(c *Client, args []string) int {
	username := ""
	password := ""
	passwordStdin := false
	var server string
	for i := 0; i < len(args); i++ {
		a := args[i]
		switch {
		case a == "-u" || a == "--username":
			if i+1 >= len(args) {
				return fail(fmt.Errorf("flag %s requires a value", a))
			}
			i++
			username = args[i]
		case strings.HasPrefix(a, "--username="):
			username = strings.TrimPrefix(a, "--username=")
		case strings.HasPrefix(a, "-u="):
			username = strings.TrimPrefix(a, "-u=")
		case a == "-p" || a == "--password":
			if i+1 >= len(args) {
				return fail(fmt.Errorf("flag %s requires a value", a))
			}
			i++
			password = args[i]
		case strings.HasPrefix(a, "--password="):
			password = strings.TrimPrefix(a, "--password=")
		case a == "--password-stdin":
			passwordStdin = true
		case strings.HasPrefix(a, "-") && a != "-":
			return fail(fmt.Errorf("unknown flag %s", a))
		default:
			server = a
		}
	}
	if server == "" {
		server = "https://index.docker.io/v1/"
	}
	if username == "" {
		fmt.Print("Username: ")
		r := bufio.NewReader(os.Stdin)
		line, _ := r.ReadString('\n')
		username = strings.TrimSpace(line)
	}
	if password == "" && passwordStdin {
		data, err := io.ReadAll(os.Stdin)
		if err != nil {
			return fail(err)
		}
		password = strings.TrimRight(string(data), "\r\n")
	}
	if password == "" {
		fmt.Print("Password: ")
		r := bufio.NewReader(os.Stdin)
		line, _ := r.ReadString('\n')
		password = strings.TrimRight(line, "\r\n")
	}
	if username == "" {
		return fail(fmt.Errorf("username is required"))
	}
	if err := c.doJSON("POST", "/v1/auth", apitypes.AuthRequest{Registry: server, Username: username, Password: password}, nil); err != nil {
		return fail(err)
	}
	fmt.Println("Login Succeeded")
	return 0
}

func cmdLogout(c *Client, args []string) int {
	server := "https://index.docker.io/v1/"
	for _, a := range args {
		if strings.HasPrefix(a, "-") {
			return fail(fmt.Errorf("unknown flag %s", a))
		}
		server = a
	}
	if err := c.doJSON("POST", "/v1/auth", apitypes.AuthRequest{Registry: server}, nil); err != nil {
		return fail(err)
	}
	fmt.Println("Removing login credentials for", server)
	return 0
}

func cmdAttach(c *Client, args []string) int {
	interactive := true
	for i := 0; i < len(args); i++ {
		a := args[i]
		switch a {
		case "--no-stdin":
			interactive = false
		case "--sig-proxy", "--sig-proxy=true":
		case "--detach-keys":
			i++
		default:
			if strings.HasPrefix(a, "--detach-keys=") || strings.HasPrefix(a, "--sig-proxy=") {
				continue
			}
			if strings.HasPrefix(a, "-") {
				return fail(fmt.Errorf("unknown flag %s", a))
			}
			args = append(args[:i], args[i:]...)
			goto gotID
		}
	}
gotID:
	var id string
	for _, a := range args {
		if !strings.HasPrefix(a, "-") {
			id = a
			break
		}
	}
	if id == "" {
		return fail(fmt.Errorf("docker attach requires a container"))
	}
	code, err := c.attachStream("/v1/containers/"+escapePath(id)+"/attach", attachOptions{
		Interactive: interactive,
		ContainerID: id,
	})
	if err != nil {
		return fail(err)
	}
	return code
}

func cmdWait(c *Client, args []string) int {
	var ids []string
	for _, a := range args {
		if strings.HasPrefix(a, "-") {
			return fail(fmt.Errorf("unknown flag %s", a))
		}
		ids = append(ids, a)
	}
	if len(ids) == 0 {
		return fail(fmt.Errorf("docker wait requires at least 1 argument"))
	}
	exit := 0
	for _, id := range ids {
		for {
			var cr apitypes.ContainerResponse
			if err := c.doJSON("GET", "/v1/containers/"+escapePath(id), nil, &cr); err != nil {
				fmt.Fprintln(os.Stderr, err)
				exit = 1
				break
			}
			if cr.Container.State != "running" && cr.Container.State != "created" {
				if cr.Container.AutoRemove {
					fmt.Println(0)
				} else {
					fmt.Println(cr.Container.ExitCode)
				}
				break
			}
			time.Sleep(250 * time.Millisecond)
		}
	}
	return exit
}

func cmdBuild(c *Client, args []string) int {
	tags := []string{}
	buildArgs := []string{}
	platform := ""
	dockerfile := ""
	noCache := false
	quiet := false
	var contextPath string
	for i := 0; i < len(args); i++ {
		a := args[i]
		switch {
		case a == "-t" || a == "--tag":
			if i+1 >= len(args) {
				return fail(fmt.Errorf("flag %s requires a value", a))
			}
			i++
			tags = append(tags, args[i])
		case strings.HasPrefix(a, "--tag="):
			tags = append(tags, strings.TrimPrefix(a, "--tag="))
		case strings.HasPrefix(a, "-t="):
			tags = append(tags, strings.TrimPrefix(a, "-t="))
		case a == "-f" || a == "--file":
			if i+1 >= len(args) {
				return fail(fmt.Errorf("flag %s requires a value", a))
			}
			i++
			dockerfile = args[i]
		case strings.HasPrefix(a, "--file="):
			dockerfile = strings.TrimPrefix(a, "--file=")
		case a == "--platform":
			if i+1 >= len(args) {
				return fail(fmt.Errorf("flag --platform requires a value"))
			}
			i++
			platform = args[i]
		case strings.HasPrefix(a, "--platform="):
			platform = strings.TrimPrefix(a, "--platform=")
		case a == "--build-arg":
			if i+1 >= len(args) {
				return fail(fmt.Errorf("flag --build-arg requires a value"))
			}
			i++
			if !strings.Contains(args[i], "=") {
				if v, ok := os.LookupEnv(args[i]); ok {
					buildArgs = append(buildArgs, args[i]+"="+v)
				}
			} else {
				buildArgs = append(buildArgs, args[i])
			}
		case strings.HasPrefix(a, "--build-arg="):
			buildArgs = append(buildArgs, strings.TrimPrefix(a, "--build-arg="))
		case a == "--no-cache" || a == "--pull":
			noCache = true
		case a == "-q" || a == "--quiet":
			quiet = true
		case a == "--progress":
			i++
		case strings.HasPrefix(a, "--progress=") || a == "--network" || strings.HasPrefix(a, "--network=") ||
			a == "--label" || strings.HasPrefix(a, "--label=") || a == "--target" || strings.HasPrefix(a, "--target=") ||
			a == "--secret" || strings.HasPrefix(a, "--secret=") || a == "--ssh" || strings.HasPrefix(a, "--ssh="):
			if a == "--network" || a == "--label" || a == "--target" || a == "--secret" || a == "--ssh" {
				i++
			}
		case strings.HasPrefix(a, "-") && a != "-":
			return fail(fmt.Errorf("unknown flag %s", a))
		default:
			if contextPath != "" {
				return fail(fmt.Errorf("docker build accepts exactly one build context"))
			}
			contextPath = a
		}
	}
	_ = noCache
	if contextPath == "" {
		contextPath = "."
	}
	if strings.HasPrefix(contextPath, "http://") || strings.HasPrefix(contextPath, "https://") {
		return fail(fmt.Errorf("remote build contexts are not supported; use a local directory"))
	}
	info, err := os.Stat(contextPath)
	if err != nil {
		return fail(err)
	}
	if !info.IsDir() {
		return fail(fmt.Errorf("build context %s must be a directory", contextPath))
	}
	absCtx, err := filepath.Abs(contextPath)
	if err != nil {
		return fail(err)
	}
	// Resolve -f relative to context (matching docker CLI semantics).
	if dockerfile != "" && !filepath.IsAbs(dockerfile) {
		if _, err := os.Stat(filepath.Join(absCtx, dockerfile)); err == nil {
			// keep relative to context
		} else if _, err2 := os.Stat(dockerfile); err2 == nil {
			rel, rerr := filepath.Rel(absCtx, dockerfile)
			if rerr == nil && !strings.HasPrefix(rel, "..") {
				dockerfile = filepath.ToSlash(rel)
			} else {
				return fail(fmt.Errorf("Dockerfile %s must be within the build context", dockerfile))
			}
		} else {
			return fail(fmt.Errorf("unable to prepare context: Dockerfile %s not found in context", dockerfile))
		}
	} else if dockerfile != "" {
		rel, rerr := filepath.Rel(absCtx, dockerfile)
		if rerr != nil || strings.HasPrefix(rel, "..") {
			return fail(fmt.Errorf("Dockerfile %s must be within the build context", dockerfile))
		}
		dockerfile = filepath.ToSlash(rel)
	}

	q := ""
	if len(tags) > 0 {
		for _, t := range tags {
			q += "tag=" + urlQueryEscape(t) + "&"
		}
	}
	if dockerfile != "" {
		q += "dockerfile=" + urlQueryEscape(dockerfile) + "&"
	}
	if platform != "" {
		q += "platform=" + urlQueryEscape(platform) + "&"
	}
	for _, ba := range buildArgs {
		q += "buildarg=" + urlQueryEscape(ba) + "&"
	}
	q = strings.TrimSuffix(q, "&")
	path := "/v1/build"
	if q != "" {
		path += "?" + q
	}
	tarPath, cleanup, err := tarBuildContext(absCtx)
	if err != nil {
		return fail(err)
	}
	defer cleanup()
	f, err := os.Open(tarPath)
	if err != nil {
		return fail(err)
	}
	defer f.Close()
	resp, err := c.doRaw("POST", path, "application/x-tar", f)
	if err != nil {
		return fail(err)
	}
	defer resp.Body.Close()
	dec := json.NewDecoder(resp.Body)
	lastImage := ""
	buildErr := false
	for {
		var ev apitypes.BuildEvent
		if err := dec.Decode(&ev); err != nil {
			if err == io.EOF {
				break
			}
			return fail(fmt.Errorf("read build output: %w", err))
		}
		switch ev.Stream {
		case "step":
			fmt.Println(ev.Message)
		case "log":
			if !quiet {
				fmt.Print(ev.Message)
				if !strings.HasSuffix(ev.Message, "\n") {
					fmt.Println()
				}
			}
		case "error":
			fmt.Fprintln(os.Stderr, "ERROR:", ev.Error)
			buildErr = true
		case "done":
			if ev.Image != nil {
				lastImage = ev.Image.ID
				if len(ev.Tags) > 0 {
					fmt.Printf("Successfully tagged %s\n", strings.Join(ev.Tags, ", "))
				}
				if quiet {
					fmt.Println(shortID(ev.Image.ID))
				} else {
					fmt.Printf("Built %s (%s, native linux/arm64)\n", shortID(ev.Image.ID), ev.Image.Platform.String())
				}
			}
		default:
			if ev.Message != "" {
				fmt.Println(ev.Message)
			}
		}
	}
	if buildErr {
		return 1
	}
	if lastImage == "" {
		return 1
	}
	return 0
}

func urlQueryEscape(s string) string {
	var b strings.Builder
	for i := 0; i < len(s); i++ {
		c := s[i]
		if (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || c == '-' || c == '_' || c == '.' || c == '~' {
			b.WriteByte(c)
		} else {
			fmt.Fprintf(&b, "%%%02X", c)
		}
	}
	return b.String()
}

func tarBuildContext(contextDir string) (string, func(), error) {
	tmp, err := os.CreateTemp("", "dockerdroid-build-*.tar")
	if err != nil {
		return "", nil, err
	}
	name := tmp.Name()
	cleanup := func() {
		tmp.Close()
		os.Remove(name)
	}
	tw := tar.NewWriter(tmp)
	err = filepath.WalkDir(contextDir, func(path string, d fs.DirEntry, walkErr error) error {
		if walkErr != nil {
			return walkErr
		}
		rel, err := filepath.Rel(contextDir, path)
		if err != nil {
			return err
		}
		if rel == "." {
			return nil
		}
		if rel == ".git" || strings.HasPrefix(rel, ".git"+string(filepath.Separator)) {
			if d.IsDir() {
				return filepath.SkipDir
			}
			return nil
		}
		info, err := os.Lstat(path)
		if err != nil {
			return err
		}
		link := ""
		if info.Mode()&os.ModeSymlink != 0 {
			link, err = os.Readlink(path)
			if err != nil {
				return err
			}
		}
		hdr, err := tar.FileInfoHeader(info, link)
		if err != nil {
			return err
		}
		hdr.Name = filepath.ToSlash(rel)
		if info.IsDir() {
			hdr.Name += "/"
		}
		if err := tw.WriteHeader(hdr); err != nil {
			return err
		}
		if !info.Mode().IsRegular() {
			return nil
		}
		f, err := os.Open(path)
		if err != nil {
			return err
		}
		_, copyErr := io.Copy(tw, f)
		f.Close()
		return copyErr
	})
	if err != nil {
		tw.Close()
		cleanup()
		return "", nil, err
	}
	if err := tw.Close(); err != nil {
		cleanup()
		return "", nil, err
	}
	if err := tmp.Sync(); err != nil {
		cleanup()
		return "", nil, err
	}
	tmp.Close()
	return name, func() { os.Remove(name) }, nil
}

func cmdVolume(args []string) int {
	if len(args) == 0 {
		fmt.Fprintln(os.Stderr, "Usage: docker volume COMMAND")
		return 1
	}
	c, err := NewClient()
	if err != nil {
		return fail(err)
	}
	if err := c.ensureEngine(); err != nil {
		return fail(err)
	}
	sub, rest := args[0], args[1:]
	switch sub {
	case "ls", "list":
		quiet := false
		format := ""
		for i := 0; i < len(rest); i++ {
			switch {
			case rest[i] == "-q" || rest[i] == "--quiet":
				quiet = true
			case rest[i] == "--format":
				i++
				if i < len(rest) {
					format = rest[i]
				}
			case strings.HasPrefix(rest[i], "--format="):
				format = strings.TrimPrefix(rest[i], "--format=")
			case strings.HasPrefix(rest[i], "-"):
				return fail(fmt.Errorf("unknown flag %s", rest[i]))
			}
		}
		var resp apitypes.VolumesResponse
		if err := c.doJSON("GET", "/v1/volumes", nil, &resp); err != nil {
			return fail(err)
		}
		if quiet {
			for _, v := range resp.Volumes {
				fmt.Println(v.Name)
			}
			return 0
		}
		if format != "" {
			for _, v := range resp.Volumes {
				row := map[string]any{
					"Name":       v.Name,
					"Driver":     "local",
					"Mountpoint": v.Mountpoint,
					"Labels":     v.Labels,
					"Scope":      "local",
				}
				out, err := formatOneTemplate(format, row)
				if err != nil {
					return fail(err)
				}
				fmt.Println(out)
			}
			return 0
		}
		w := newTable(os.Stdout)
		w.row("DRIVER", "VOLUME NAME")
		for _, v := range resp.Volumes {
			w.row("local", v.Name)
		}
		w.flush()
		return 0
	case "create":
		name := ""
		labels := map[string]string{}
		for i := 0; i < len(rest); i++ {
			a := rest[i]
			switch {
			case a == "--label" || a == "-l":
				i++
				if i < len(rest) {
					if eq := strings.IndexByte(rest[i], '='); eq > 0 {
						labels[rest[i][:eq]] = rest[i][eq+1:]
					}
				}
			case strings.HasPrefix(a, "--label="):
				l := strings.TrimPrefix(a, "--label=")
				if eq := strings.IndexByte(l, '='); eq > 0 {
					labels[l[:eq]] = l[eq+1:]
				}
			case a == "-d" || a == "--driver":
				i++
			case strings.HasPrefix(a, "-"):
				if a == "--driver=local" || strings.HasPrefix(a, "--driver=") {
					continue
				}
				return fail(fmt.Errorf("unknown flag %s", a))
			default:
				name = a
			}
		}
		var resp apitypes.VolumeResponse
		if err := c.doJSON("POST", "/v1/volumes", apitypes.VolumeRequest{Name: name, Labels: labels}, &resp); err != nil {
			return fail(err)
		}
		fmt.Println(resp.Volume.Name)
		return 0
	case "rm", "remove":
		force := false
		var names []string
		for _, a := range rest {
			if a == "-f" || a == "--force" {
				force = true
			} else if strings.HasPrefix(a, "-") {
				return fail(fmt.Errorf("unknown flag %s", a))
			} else {
				names = append(names, a)
			}
		}
		_ = force
		if len(names) == 0 {
			return fail(fmt.Errorf("docker volume rm requires at least 1 argument"))
		}
		exit := 0
		for _, n := range names {
			if err := c.doJSON("DELETE", "/v1/volumes/"+escapePath(n), nil, nil); err != nil {
				fmt.Fprintln(os.Stderr, err)
				exit = 1
				continue
			}
			fmt.Println(n)
		}
		return exit
	case "inspect":
		format := ""
		var names []string
		for i := 0; i < len(rest); i++ {
			a := rest[i]
			if a == "-f" || a == "--format" {
				i++
				if i < len(rest) {
					format = rest[i]
				}
			} else if strings.HasPrefix(a, "--format=") {
				format = strings.TrimPrefix(a, "--format=")
			} else if !strings.HasPrefix(a, "-") {
				names = append(names, a)
			}
		}
		var resp apitypes.VolumesResponse
		if err := c.doJSON("GET", "/v1/volumes", nil, &resp); err != nil {
			return fail(err)
		}
		byName := map[string]model.Volume{}
		for _, v := range resp.Volumes {
			byName[v.Name] = v
		}
		var out []any
		for _, n := range names {
			v, ok := byName[n]
			if !ok {
				return fail(fmt.Errorf("Error: No such volume: %s", n))
			}
			obj := map[string]any{
				"CreatedAt":  v.CreatedAt.Format(time.RFC3339),
				"Driver":     "local",
				"Labels":     v.Labels,
				"Mountpoint": v.Mountpoint,
				"Name":       v.Name,
				"Options":    map[string]any{},
				"Scope":      "local",
			}
			if format != "" {
				s, err := formatOneTemplate(format, obj)
				if err != nil {
					return fail(err)
				}
				fmt.Println(s)
			} else {
				out = append(out, obj)
			}
		}
		if format == "" && len(out) > 0 {
			var buf bytes.Buffer
			writeJSONPretty(&buf, out)
			os.Stdout.Write(buf.Bytes())
		} else if len(names) == 0 {
			return fail(fmt.Errorf("docker volume inspect requires at least 1 argument"))
		}
		return 0
	default:
		fmt.Fprintf(os.Stderr, "docker volume: unsupported command %q\n", sub)
		return 1
	}
}

func cmdNetwork(args []string) int {
	if len(args) == 0 {
		fmt.Fprintln(os.Stderr, "Usage: docker network COMMAND")
		return 1
	}
	sub, rest := args[0], args[1:]
	switch sub {
	case "ls", "list":
		quiet := false
		for _, a := range rest {
			if a == "-q" || a == "--quiet" {
				quiet = true
			}
		}
		if quiet {
			fmt.Println("host")
		} else {
			w := newTable(os.Stdout)
			w.row("NETWORK ID", "NAME", "DRIVER", "SCOPE")
			w.row("host", "host", "host", "local")
			w.row("none", "none", "null", "local")
			w.flush()
		}
		fmt.Fprintln(os.Stderr, "Note: DockerDroid containers always use host networking; custom networks are not supported.")
		return 0
	case "inspect":
		name := "host"
		for _, a := range rest {
			if !strings.HasPrefix(a, "-") {
				name = a
			}
		}
		if name != "host" && name != "none" {
			return fail(fmt.Errorf("Error: No such network: %s (DockerDroid only provides host/none)", name))
		}
		obj := []map[string]any{{
			"Name": name, "Id": name, "Driver": "host", "Scope": "local",
			"IPAM": map[string]any{"Config": []any{}}, "Containers": map[string]any{},
		}}
		if name == "none" {
			obj[0]["Driver"] = "null"
		}
		var buf bytes.Buffer
		writeJSONPretty(&buf, obj)
		os.Stdout.Write(buf.Bytes())
		return 0
	case "create", "connect", "disconnect", "rm", "remove":
		return fail(fmt.Errorf("custom Docker networks are not supported; containers share the host network"))
	default:
		return fail(fmt.Errorf("docker network: unsupported command %q", sub))
	}
}

func cmdSystem(args []string) int {
	if len(args) == 0 {
		fmt.Fprintln(os.Stderr, "Usage: docker system COMMAND")
		return 1
	}
	if args[0] == "df" {
		c, err := NewClient()
		if err != nil {
			return fail(err)
		}
		if err := c.ensureEngine(); err != nil {
			return fail(err)
		}
		var info apitypes.Info
		if err := c.doJSON("GET", "/v1/info", nil, &info); err != nil {
			return fail(err)
		}
		fmt.Printf("TYPE            TOTAL     ACTIVE    SIZE      RECLAIMABLE\n")
		fmt.Printf("Images          %-9d %-9d %-9s -\n", info.Images, info.Images, humanSize(0))
		fmt.Printf("Containers      %-9d %-9d %-9s -\n", info.RunningContainers+info.StoppedContainers, info.RunningContainers, humanSize(0))
		fmt.Printf("Local Volumes   %-9d %-9d %-9s -\n", info.Volumes, 0, humanSize(0))
		fmt.Printf("Build Cache     0         0         %-9s -\n", humanSize(0))
		return 0
	}
	return fail(fmt.Errorf("docker system %s is not supported", args[0]))
}

type table struct {
	w      io.Writer
	rows   [][]string
	header []string
}

func newTable(w io.Writer) *table { return &table{w: w} }

func (t *table) row(cells ...string) {
	if t.header == nil {
		t.header = cells
	}
	t.rows = append(t.rows, cells)
}

func (t *table) flush() {
	if len(t.rows) == 0 {
		fmt.Fprintln(t.w, strings.Join(t.header, "   "))
		return
	}
	widths := make([]int, len(t.header))
	for i, h := range t.header {
		widths[i] = len(h)
	}
	for _, r := range t.rows {
		for i, c := range r {
			if i < len(widths) && len(c) > widths[i] {
				widths[i] = len(c)
			}
		}
	}
	printRow := func(r []string) {
		var b strings.Builder
		for i, c := range r {
			b.WriteString(c)
			if i < len(r)-1 {
				pad := 3
				if i < len(widths) {
					pad = widths[i] - len(c) + 3
				}
				b.WriteString(strings.Repeat(" ", pad))
			}
		}
		fmt.Fprintln(t.w, strings.TrimRight(b.String(), " "))
	}
	printRow(t.header)
	for _, r := range t.rows {
		printRow(r)
	}
}

func parseIntDefault(s string, def int) int {
	n, err := strconv.Atoi(s)
	if err != nil {
		return def
	}
	return n
}

var _ = sort.Strings
