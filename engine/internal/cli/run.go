package cli

import (
	"bufio"
	"io"
	"fmt"
	"os"
	"path/filepath"
	"sort"
	"strconv"
	"strings"
	"time"

	"dockerdroid/engine/internal/apitypes"
)

type createOptions struct {
	detach        bool
	interactive   bool
	tty           bool
	rm            bool
	publishAll    bool
	name          string
	entrypoint    string
	entrypointSet bool
	workdir       string
	user          string
	hostname      string
	restart       string
	stopSignal    string
	platform      string
	pull          string
	env           []string
	envFiles      []string
	volumes       []string
	ports         []string
	labels        []string
	agent         string
	command       []string
	image         string
}

func parseBoolValue(v string) (bool, error) {
	switch strings.ToLower(v) {
	case "", "1", "true", "yes":
		return true, nil
	case "0", "false", "no":
		return false, nil
	default:
		return false, fmt.Errorf("invalid boolean value %q", v)
	}
}

func parseRunFlags(args []string, forRun bool) (*createOptions, error) {
	o := &createOptions{}
	i := 0
	needValue := func(flag string, equalVal string, hasEqual bool) (string, error) {
		if hasEqual {
			return equalVal, nil
		}
		if i+1 >= len(args) {
			return "", fmt.Errorf("flag %s requires a value", flag)
		}
		i++
		return args[i], nil
	}
	appendEnvFile := func(path string) error {
		o.envFiles = append(o.envFiles, path)
		return nil
	}
	for i < len(args) {
		arg := args[i]
		if arg == "--" {
			i++
			break
		}
		if !strings.HasPrefix(arg, "-") || arg == "-" {
			break
		}
		if strings.HasPrefix(arg, "--") {
			name := arg[2:]
			val := ""
			hasEq := false
			if eq := strings.IndexByte(name, '='); eq >= 0 {
				val = name[eq+1:]
				name = name[:eq]
				hasEq = true
			}
			consumed := false
			switch name {
			case "detach":
				if hasEq {
					b, err := parseBoolValue(val)
					if err != nil {
						return nil, err
					}
					o.detach = b
				} else {
					o.detach = true
				}
			case "interactive":
				if hasEq {
					b, err := parseBoolValue(val)
					if err != nil {
						return nil, err
					}
					o.interactive = b
				} else {
					o.interactive = true
				}
			case "tty":
				if hasEq {
					b, err := parseBoolValue(val)
					if err != nil {
						return nil, err
					}
					o.tty = b
				} else {
					o.tty = true
				}
			case "rm":
				o.rm = true
			case "publish-all":
				o.publishAll = true
			case "init", "privileged", "read-only", "oom-kill-disable", "no-healthcheck":
				// Accepted for compatibility; no-op under PRoot.
			case "sig-proxy":
				// Signal proxying is always implemented by the CLI.
			case "name":
				v, err := needValue("--"+name, val, hasEq)
				if err != nil {
					return nil, err
				}
				o.name = v
				consumed = true
			case "entrypoint":
				v, err := needValue("--"+name, val, hasEq)
				if err != nil {
					return nil, err
				}
				o.entrypoint = v
				o.entrypointSet = true
				consumed = true
			case "workdir":
				v, err := needValue("--"+name, val, hasEq)
				if err != nil {
					return nil, err
				}
				o.workdir = v
				consumed = true
			case "user":
				v, err := needValue("--"+name, val, hasEq)
				if err != nil {
					return nil, err
				}
				o.user = v
				consumed = true
			case "hostname":
				v, err := needValue("--"+name, val, hasEq)
				if err != nil {
					return nil, err
				}
				o.hostname = v
				consumed = true
			case "restart":
				v, err := needValue("--"+name, val, hasEq)
				if err != nil {
					return nil, err
				}
				o.restart = v
				consumed = true
			case "stop-signal":
				v, err := needValue("--"+name, val, hasEq)
				if err != nil {
					return nil, err
				}
				o.stopSignal = v
				consumed = true
			case "platform":
				v, err := needValue("--"+name, val, hasEq)
				if err != nil {
					return nil, err
				}
				o.platform = v
				consumed = true
			case "pull":
				v, err := needValue("--"+name, val, hasEq)
				if err != nil {
					return nil, err
				}
				o.pull = v
				consumed = true
			case "env":
				v, err := needValue("--"+name, val, hasEq)
				if err != nil {
					return nil, err
				}
				o.env = append(o.env, v)
				consumed = true
			case "env-file":
				v, err := needValue("--"+name, val, hasEq)
				if err != nil {
					return nil, err
				}
				_ = appendEnvFile(v)
				consumed = true
			case "volume":
				v, err := needValue("--"+name, val, hasEq)
				if err != nil {
					return nil, err
				}
				o.volumes = append(o.volumes, v)
				consumed = true
			case "mount":
				v, err := needValue("--"+name, val, hasEq)
				if err != nil {
					return nil, err
				}
				spec, err := mountToVolumeSpec(v)
				if err != nil {
					return nil, err
				}
				o.volumes = append(o.volumes, spec)
				consumed = true
			case "publish":
				v, err := needValue("--"+name, val, hasEq)
				if err != nil {
					return nil, err
				}
				o.ports = append(o.ports, v)
				consumed = true
			case "label":
				v, err := needValue("--"+name, val, hasEq)
				if err != nil {
					return nil, err
				}
				o.labels = append(o.labels, v)
				consumed = true
			case "agent":
				v, err := needValue("--"+name, val, hasEq)
				if err != nil {
					return nil, err
				}
				o.agent = v
				consumed = true
			case "network", "net", "add-host", "cap-add", "cap-drop", "security-opt",
				"log-driver", "log-opt", "memory", "cpus", "device", "tmpfs", "ulimit",
				"health-cmd", "health-interval", "health-retries", "health-timeout",
				"health-start-period", "stop-timeout", "ipc", "pid", "uts", "cgroupns",
				"runtime", "gpus", "memory-swap", "shm-size", "dns", "dns-search", "dns-opt":
				if _, err := needValue("--"+name, val, hasEq); err != nil {
					return nil, err
				}
				consumed = true
			case "help":
				return nil, fmt.Errorf("usage: docker run [OPTIONS] IMAGE [COMMAND] [ARG...]")
			default:
				return nil, fmt.Errorf("unknown flag: --%s", name)
			}
			_ = consumed
			i++
			continue
		}
		// Short flags, possibly combined like -it or -dit.
		shorts := arg[1:]
		j := 0
		for j < len(shorts) {
			ch := shorts[j]
			switch ch {
			case 'd':
				if !forRun {
					return nil, fmt.Errorf("flag -d is only valid for run")
				}
				o.detach = true
				j++
			case 'i':
				o.interactive = true
				j++
			case 't':
				o.tty = true
				j++
			case 'P':
				o.publishAll = true
				j++
			case 'e', 'v', 'p', 'w', 'u', 'h', 'l', 'm', 'c':
				var val string
				rest := shorts[j+1:]
				if rest != "" {
					if strings.HasPrefix(rest, "=") {
						rest = rest[1:]
					}
					val = rest
				} else {
					if i+1 >= len(args) {
						return nil, fmt.Errorf("flag -%c requires a value", ch)
					}
					i++
					val = args[i]
				}
				switch ch {
				case 'e':
					o.env = append(o.env, val)
				case 'v':
					o.volumes = append(o.volumes, val)
				case 'p':
					o.ports = append(o.ports, val)
				case 'w':
					o.workdir = val
				case 'u':
					o.user = val
				case 'h':
					o.hostname = val
				case 'l':
					o.labels = append(o.labels, val)
				case 'm', 'c':
					// Accepted and ignored (no cgroup limits under PRoot).
				}
				j = len(shorts)
			default:
				return nil, fmt.Errorf("unknown shorthand flag: -%c", ch)
			}
		}
		i++
	}
	remaining := args[i:]
	if len(remaining) == 0 {
		return nil, fmt.Errorf("requires an image argument")
	}
	o.image = remaining[0]
	if len(remaining) > 1 {
		o.command = append([]string(nil), remaining[1:]...)
	}
	return o, nil
}

func mountToVolumeSpec(spec string) (string, error) {
	parts := strings.Split(spec, ",")
	typ := ""
	src := ""
	dst := ""
	readOnly := false
	for _, p := range parts {
		p = strings.TrimSpace(p)
		if p == "" {
			continue
		}
		if p == "readonly" || p == "ro" {
			readOnly = true
			continue
		}
		k := p
		v := ""
		if eq := strings.IndexByte(p, '='); eq >= 0 {
			k = p[:eq]
			v = p[eq+1:]
		}
		switch k {
		case "type":
			typ = v
		case "source", "src":
			src = v
		case "target", "dst", "destination":
			dst = v
		case "readonly":
			b, _ := parseBoolValue(v)
			readOnly = b
		case "consistency", "bind-propagation", "volume-nocopy":
			// Accepted; PRoot bind mounts do not support propagation flags.
		default:
			// ignore unknown mount options
		}
	}
	if typ == "" {
		if src == "" || strings.HasPrefix(src, ".") || strings.HasPrefix(src, "/") {
			typ = "bind"
		} else {
			typ = "volume"
		}
	}
	if dst == "" {
		return "", fmt.Errorf("invalid --mount %q: target is required", spec)
	}
	switch typ {
	case "bind":
		if src == "" {
			return "", fmt.Errorf("invalid --mount %q: source is required for bind mounts", spec)
		}
	case "volume":
		if src == "" {
			src = fmt.Sprintf("anon-%d", time.Now().UnixNano())
		}
	case "tmpfs":
		return "", fmt.Errorf("--mount type=tmpfs is not supported (use a named volume or bind mount)")
	default:
		return "", fmt.Errorf("unsupported mount type %q", typ)
	}
	out := src + ":" + dst
	if readOnly {
		out += ":ro"
	}
	return out, nil
}

func loadEnvFile(path string) ([]string, error) {
	f, err := os.Open(path)
	if err != nil {
		return nil, fmt.Errorf("open env-file %s: %w", path, err)
	}
	defer f.Close()
	var out []string
	sc := bufio.NewScanner(f)
	sc.Buffer(make([]byte, 0, 64*1024), 1024*1024)
	for sc.Scan() {
		line := strings.TrimSpace(sc.Text())
		if line == "" || strings.HasPrefix(line, "#") {
			continue
		}
		if eq := strings.IndexByte(line, '='); eq > 0 {
			out = append(out, line)
		} else if val, ok := os.LookupEnv(line); ok {
			out = append(out, line+"="+val)
		}
	}
	if err := sc.Err(); err != nil {
		return nil, err
	}
	return out, nil
}

func normalizeBindSpec(spec string) (string, error) {
	parts := strings.Split(spec, ":")
	if len(parts) < 2 || len(parts) > 3 {
		return "", fmt.Errorf("invalid volume specification %q", spec)
	}
	src := parts[0]
	// Named volumes have no slash and are not relative paths.
	isNamedVolume := src != "" && !strings.HasPrefix(src, "/") && !strings.HasPrefix(src, ".") && !strings.Contains(src, "/")
	if !isNamedVolume && !strings.HasPrefix(src, "/") {
		abs, err := filepath.Abs(src)
		if err != nil {
			return "", err
		}
		parts[0] = filepath.ToSlash(abs)
	}
	return strings.Join(parts, ":"), nil
}

func (o *createOptions) buildRequest() (*apitypes.CreateContainerRequest, error) {
	env := append([]string(nil), o.env...)
	for _, p := range o.envFiles {
		lines, err := loadEnvFile(p)
		if err != nil {
			return nil, err
		}
		env = append(env, lines...)
	}
	volumes := make([]string, 0, len(o.volumes))
	for _, v := range o.volumes {
		nv, err := normalizeBindSpec(v)
		if err != nil {
			return nil, err
		}
		volumes = append(volumes, nv)
	}
	labels := map[string]string{}
	for _, l := range o.labels {
		eq := strings.IndexByte(l, '=')
		if eq <= 0 {
			return nil, fmt.Errorf("invalid label %q (expected key=value)", l)
		}
		labels[l[:eq]] = l[eq+1:]
	}
	req := &apitypes.CreateContainerRequest{
		Image:           o.image,
		Name:            o.name,
		Env:             env,
		Workdir:         o.workdir,
		User:            o.user,
		Tty:             o.tty,
		OpenStdin:       o.interactive,
		AutoRemove:      o.rm,
		RestartPolicy:   o.restart,
		Hostname:        o.hostname,
		Binds:           volumes,
		Ports:           o.ports,
		Labels:          labels,
		PullIfMissing:   true,
		Platform:        o.platform,
		Agent:           o.agent,
		StopSignal:      o.stopSignal,
		PublishAllPorts: o.publishAll,
		ParentContainer: os.Getenv("DOCKERDROID_PARENT_CONTAINER"),
	}
	if len(o.command) > 0 {
		req.Cmd = o.command
		req.OverrideCmd = true
	}
	if o.entrypointSet {
		req.OverrideEntrypoint = true
		if o.entrypoint != "" {
			req.Entrypoint = []string{o.entrypoint}
		}
	}
	if o.pull == "never" {
		req.PullIfMissing = false
	}
	return req, nil
}

func cmdRun(c *Client, args []string) int {
	o, err := parseRunFlags(args, true)
	if err != nil {
		return fail(err)
	}
	req, err := o.buildRequest()
	if err != nil {
		return fail(err)
	}
	if o.pull == "always" {
		if _, err := pullImage(c, o.image, o.platform); err != nil {
			return fail(err)
		}
	}
	var created apitypes.ContainerResponse
	if err := c.doJSON("POST", "/v1/containers", req, &created); err != nil {
		return fail(err)
	}
	cid := created.Container.ID
	var started apitypes.ContainerResponse
	if err := c.doJSON("POST", "/v1/containers/"+escapePath(cid)+"/start", nil, &started); err != nil {
		return fail(err)
	}
	if o.detach {
		fmt.Println(cid)
		return 0
	}
	code, err := c.attachStream("/v1/containers/"+escapePath(cid)+"/attach", attachOptions{
		Interactive: o.interactive,
		Tty:         o.tty,
		ContainerID: cid,
	})
	if err != nil {
		return fail(err)
	}
	return code
}

func cmdCreate(c *Client, args []string) int {
	o, err := parseRunFlags(args, false)
	if err != nil {
		return fail(err)
	}
	if o.detach {
		return fail(fmt.Errorf("flag -d is only valid for run"))
	}
	req, err := o.buildRequest()
	if err != nil {
		return fail(err)
	}
	// docker create does not start, but should remove nothing; --rm is not
	// meaningful before start but accepted by Docker run only. Keep it false
	// for create to match Docker's "conflict" behavior conservatively.
	req.AutoRemove = false
	if o.pull == "always" {
		if _, err := pullImage(c, o.image, o.platform); err != nil {
			return fail(err)
		}
	}
	var created apitypes.ContainerResponse
	if err := c.doJSON("POST", "/v1/containers", req, &created); err != nil {
		return fail(err)
	}
	fmt.Println(created.Container.ID)
	return 0
}

func cmdStart(c *Client, args []string) int {
	attach := false
	interactive := false
	var containers []string
	for i := 0; i < len(args); i++ {
		a := args[i]
		if a == "-a" || a == "--attach" {
			attach = true
		} else if a == "-i" || a == "--interactive" {
			interactive = true
		} else if strings.HasPrefix(a, "-") && a != "-" && !strings.HasPrefix(a, "--") && len(a) > 1 {
			for _, ch := range a[1:] {
				switch ch {
				case 'a':
					attach = true
				case 'i':
					interactive = true
				default:
					return fail(fmt.Errorf("unknown shorthand flag: -%c", ch))
				}
			}
		} else if strings.HasPrefix(a, "--attach=") {
			b, _ := parseBoolValue(strings.TrimPrefix(a, "--attach="))
			attach = b
		} else if strings.HasPrefix(a, "--interactive=") {
			b, _ := parseBoolValue(strings.TrimPrefix(a, "--interactive="))
			interactive = b
		} else if strings.HasPrefix(a, "-") {
			return fail(fmt.Errorf("unknown flag %s", a))
		} else {
			containers = append(containers, a)
		}
	}
	if len(containers) == 0 {
		return fail(fmt.Errorf("docker start requires at least 1 argument"))
	}
	exit := 0
	for _, id := range containers {
		var resp apitypes.ContainerResponse
		if err := c.doJSON("POST", "/v1/containers/"+escapePath(id)+"/start", nil, &resp); err != nil {
			fmt.Fprintln(os.Stderr, err)
			exit = 1
			continue
		}
		if attach {
			code, err := c.attachStream("/v1/containers/"+escapePath(resp.Container.ID)+"/attach", attachOptions{
				Interactive: interactive,
				Tty:         resp.Container.Tty,
				ContainerID: resp.Container.ID,
			})
			if err != nil {
				fmt.Fprintln(os.Stderr, err)
				return 1
			}
			exit = code
		} else {
			fmt.Println(resp.Container.Name)
		}
	}
	return exit
}

func cmdStop(c *Client, args []string) int {
	timeout := 0
	var ids []string
	for i := 0; i < len(args); i++ {
		a := args[i]
		if a == "-t" || a == "--time" || a == "--timeout" {
			if i+1 >= len(args) {
				return fail(fmt.Errorf("flag %s requires a value", a))
			}
			i++
			n, err := strconv.Atoi(args[i])
			if err != nil {
				return fail(fmt.Errorf("invalid timeout %q", args[i]))
			}
			timeout = n
		} else if strings.HasPrefix(a, "--time=") {
			n, err := strconv.Atoi(strings.TrimPrefix(a, "--time="))
			if err != nil {
				return fail(err)
			}
			timeout = n
		} else if strings.HasPrefix(a, "-") && a != "-" {
			return fail(fmt.Errorf("unknown flag %s", a))
		} else {
			ids = append(ids, a)
		}
	}
	if len(ids) == 0 {
		return fail(fmt.Errorf("docker stop requires at least 1 argument"))
	}
	exit := 0
	for _, id := range ids {
		var resp apitypes.ContainerResponse
		req := apitypes.StopRequest{TimeoutSeconds: timeout}
		if err := c.doJSON("POST", "/v1/containers/"+escapePath(id)+"/stop", req, &resp); err != nil {
			fmt.Fprintln(os.Stderr, err)
			exit = 1
			continue
		}
		fmt.Println(resp.Container.Name)
	}
	return exit
}

func cmdRestart(c *Client, args []string) int {
	timeout := 0
	var ids []string
	for i := 0; i < len(args); i++ {
		a := args[i]
		if a == "-t" || a == "--time" {
			if i+1 >= len(args) {
				return fail(fmt.Errorf("flag %s requires a value", a))
			}
			i++
			n, err := strconv.Atoi(args[i])
			if err != nil {
				return fail(fmt.Errorf("invalid timeout %q", args[i]))
			}
			timeout = n
		} else if strings.HasPrefix(a, "-") && a != "-" {
			return fail(fmt.Errorf("unknown flag %s", a))
		} else {
			ids = append(ids, a)
		}
	}
	if len(ids) == 0 {
		return fail(fmt.Errorf("docker restart requires at least 1 argument"))
	}
	exit := 0
	for _, id := range ids {
		var resp apitypes.ContainerResponse
		if err := c.doJSON("POST", "/v1/containers/"+escapePath(id)+"/restart", apitypes.StopRequest{TimeoutSeconds: timeout}, &resp); err != nil {
			fmt.Fprintln(os.Stderr, err)
			exit = 1
			continue
		}
		fmt.Println(resp.Container.Name)
	}
	return exit
}

func cmdKill(c *Client, args []string) int {
	sig := ""
	var ids []string
	for i := 0; i < len(args); i++ {
		a := args[i]
		if a == "-s" || a == "--signal" {
			if i+1 >= len(args) {
				return fail(fmt.Errorf("flag %s requires a value", a))
			}
			i++
			sig = args[i]
		} else if strings.HasPrefix(a, "--signal=") {
			sig = strings.TrimPrefix(a, "--signal=")
		} else if strings.HasPrefix(a, "-s=") {
			sig = strings.TrimPrefix(a, "-s=")
		} else if strings.HasPrefix(a, "-") && a != "-" {
			return fail(fmt.Errorf("unknown flag %s", a))
		} else {
			ids = append(ids, a)
		}
	}
	if len(ids) == 0 {
		return fail(fmt.Errorf("docker kill requires at least 1 argument"))
	}
	exit := 0
	for _, id := range ids {
		path := "/v1/containers/" + escapePath(id) + "/kill"
		if sig != "" {
			path += "?signal=" + sig
		}
		if err := c.doJSON("POST", path, nil, nil); err != nil {
			fmt.Fprintln(os.Stderr, err)
			exit = 1
			continue
		}
		fmt.Println(id)
	}
	return exit
}

func cmdRm(c *Client, args []string) int {
	force := false
	volumes := false
	var ids []string
	for _, a := range args {
		if a == "-f" || a == "--force" {
			force = true
		} else if a == "-v" || a == "--volumes" {
			volumes = true
		} else if strings.HasPrefix(a, "-") && a != "-" {
			combined := strings.TrimPrefix(a, "-")
			ok := true
			for _, ch := range combined {
				switch ch {
				case 'f':
					force = true
				case 'v':
					volumes = true
				default:
					ok = false
				}
			}
			if !ok {
				return fail(fmt.Errorf("unknown flag %s", a))
			}
		} else {
			ids = append(ids, a)
		}
	}
	if len(ids) == 0 {
		return fail(fmt.Errorf("docker rm requires at least 1 argument"))
	}
	exit := 0
	for _, id := range ids {
		q := fmt.Sprintf("?force=%t&volumes=%t", force, volumes)
		if err := c.doJSON("DELETE", "/v1/containers/"+escapePath(id)+q, nil, nil); err != nil {
			fmt.Fprintln(os.Stderr, err)
			exit = 1
			continue
		}
		fmt.Println(id)
	}
	return exit
}

func cmdExec(c *Client, args []string) int {
	interactive := false
	tty := false
	detach := false
	var env []string
	var envFiles []string
	user := ""
	workdir := ""
	i := 0
	for i < len(args) {
		a := args[i]
		if a == "--" {
			i++
			break
		}
		if !strings.HasPrefix(a, "-") || a == "-" {
			break
		}
		if strings.HasPrefix(a, "--") {
			name := strings.TrimPrefix(a, "--")
			val := ""
			hasEq := false
			if eq := strings.IndexByte(name, '='); eq >= 0 {
				val = name[eq+1:]
				name = name[:eq]
				hasEq = true
			}
			getVal := func() (string, error) {
				if hasEq {
					return val, nil
				}
				if i+1 >= len(args) {
					return "", fmt.Errorf("flag --%s requires a value", name)
				}
				i++
				return args[i], nil
			}
			switch name {
			case "interactive":
				interactive = true
			case "tty":
				tty = true
			case "detach":
				detach = true
			case "privileged":
				// accepted no-op
			case "env":
				v, err := getVal()
				if err != nil {
					return fail(err)
				}
				env = append(env, v)
			case "env-file":
				v, err := getVal()
				if err != nil {
					return fail(err)
				}
				envFiles = append(envFiles, v)
			case "user":
				v, err := getVal()
				if err != nil {
					return fail(err)
				}
				user = v
			case "workdir":
				v, err := getVal()
				if err != nil {
					return fail(err)
				}
				workdir = v
			case "help":
				return fail(fmt.Errorf("usage: docker exec [OPTIONS] CONTAINER COMMAND [ARG...]"))
			default:
				return fail(fmt.Errorf("unknown flag: --%s", name))
			}
			i++
			continue
		}
		rest := a[1:]
		for j := 0; j < len(rest); j++ {
			switch rest[j] {
			case 'i':
				interactive = true
			case 't':
				tty = true
			case 'd':
				detach = true
			case 'e', 'u', 'w':
				ch := rest[j]
				var val string
				if j+1 < len(rest) {
					val = rest[j+1:]
					val = strings.TrimPrefix(val, "=")
				} else {
					if i+1 >= len(args) {
						return fail(fmt.Errorf("flag -%c requires a value", ch))
					}
					i++
					val = args[i]
				}
				switch ch {
				case 'e':
					env = append(env, val)
				case 'u':
					user = val
				case 'w':
					workdir = val
				}
				j = len(rest)
			default:
				return fail(fmt.Errorf("unknown shorthand flag: -%c", rest[j]))
			}
		}
		i++
	}
	remaining := args[i:]
	if len(remaining) < 2 {
		return fail(fmt.Errorf("docker exec requires CONTAINER and COMMAND"))
	}
	containerID := remaining[0]
	cmd := remaining[1:]
	for _, f := range envFiles {
		lines, err := loadEnvFile(f)
		if err != nil {
			return fail(err)
		}
		env = append(env, lines...)
	}
	req := apitypes.ExecRequest{
		Cmd:       cmd,
		Env:       env,
		Workdir:   workdir,
		User:      user,
		Tty:       tty,
		OpenStdin: interactive,
		Detach:    detach,
	}
	var sr apitypes.SessionResponse
	if err := c.doJSON("POST", "/v1/containers/"+escapePath(containerID)+"/exec", req, &sr); err != nil {
		return fail(err)
	}
	if detach {
		return 0
	}
	sid := sr.Session.ID
	code, err := c.attachStream("/v1/sessions/"+escapePath(sid)+"/attach", attachOptions{
		Interactive: interactive,
		Tty:         tty,
	})
	if err != nil {
		return fail(err)
	}
	_ = c.doJSON("DELETE", "/v1/sessions/"+escapePath(sid), nil, nil)
	return code
}

func cmdLogs(c *Client, args []string) int {
	follow := false
	tail := ""
	var id string
	for i := 0; i < len(args); i++ {
		a := args[i]
		switch {
		case a == "-f" || a == "--follow":
			follow = true
		case a == "-t" || a == "--timestamps":
			// Accepted; timestamps are not recorded in combined logs.
		case a == "--tail":
			if i+1 >= len(args) {
				return fail(fmt.Errorf("flag --tail requires a value"))
			}
			i++
			tail = args[i]
		case strings.HasPrefix(a, "--tail="):
			tail = strings.TrimPrefix(a, "--tail=")
		case a == "--since" || a == "--until":
			if i+1 >= len(args) {
				return fail(fmt.Errorf("flag %s requires a value", a))
			}
			i++
		case strings.HasPrefix(a, "--since=") || strings.HasPrefix(a, "--until="):
			// ignored
		case strings.HasPrefix(a, "-") && a != "-":
			return fail(fmt.Errorf("unknown flag %s", a))
		default:
			if id != "" {
				return fail(fmt.Errorf("docker logs accepts exactly one container"))
			}
			id = a
		}
	}
	if id == "" {
		return fail(fmt.Errorf("docker logs requires a container"))
	}
	q := "?"
	if follow {
		q += "follow=1&"
	}
	if tail != "" {
		q += "tail=" + tail + "&"
	}
	resp, err := c.doRaw("GET", "/v1/containers/"+escapePath(id)+"/logs"+q, "", nil)
	if err != nil {
		return fail(err)
	}
	defer resp.Body.Close()
	if _, err := io.Copy(os.Stdout, resp.Body); err != nil {
		return fail(err)
	}
	return 0
}

func pullImage(c *Client, imageRef, platform string) (apitypes.PullResponse, error) {
	req := apitypes.PullRequest{Ref: imageRef, Platform: platform}
	var resp apitypes.PullResponse
	if err := c.doJSON("POST", "/v1/images/pull", req, &resp); err != nil {
		return resp, err
	}
	return resp, nil
}

func sortedKeys(m map[string]string) []string {
	keys := make([]string, 0, len(m))
	for k := range m {
		keys = append(keys, k)
	}
	sort.Strings(keys)
	return keys
}
