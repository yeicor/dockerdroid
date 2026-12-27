package cli

import (
	"bytes"
	"encoding/json"
	"fmt"
	"strings"
	"text/template"
	"time"
	"unicode"

	"dockerdroid/engine/internal/model"
)

func shortID(id string) string {
	id = strings.TrimPrefix(id, "sha256:")
	if len(id) > 12 {
		return id[:12]
	}
	return id
}

func humanSize(n int64) string {
	if n < 1000 {
		return fmt.Sprintf("%dB", n)
	}
	units := []string{"kB", "MB", "GB", "TB"}
	val := float64(n)
	for _, u := range units {
		val /= 1024
		if val < 1024 || u == "TB" {
			if val >= 100 {
				return fmt.Sprintf("%.0f%s", val, u)
			}
			return fmt.Sprintf("%.1f%s", val, u)
		}
	}
	return fmt.Sprintf("%dB", n)
}

func humanAge(t time.Time) string {
	if t.IsZero() {
		return "N/A"
	}
	d := time.Since(t)
	if d < 0 {
		d = 0
	}
	switch {
	case d < time.Minute:
		return fmt.Sprintf("%d seconds ago", int(d.Seconds()))
	case d < time.Hour:
		return fmt.Sprintf("%d minutes ago", int(d.Minutes()))
	case d < 24*time.Hour:
		return fmt.Sprintf("%d hours ago", int(d.Hours()))
	default:
		return fmt.Sprintf("%d days ago", int(d.Hours()/24))
	}
}

func parseTimeString(s string) time.Time {
	for _, layout := range []string{time.RFC3339Nano, time.RFC3339} {
		if t, err := time.Parse(layout, s); err == nil {
			return t
		}
	}
	return time.Time{}
}

func goTemplateFuncs() template.FuncMap {
	return template.FuncMap{
		"json": func(v any) string {
			b, err := json.Marshal(v)
			if err != nil {
				return "null"
			}
			return string(b)
		},
		"lower": strings.ToLower,
		"upper": strings.ToUpper,
		"title": func(s string) string {
			r := []rune(s)
			capitalize := true
			for i, c := range r {
				if unicode.IsSpace(c) || c == '_' || c == '-' {
					capitalize = true
					continue
				}
				if capitalize {
					r[i] = unicode.ToUpper(c)
					capitalize = false
				}
			}
			return string(r)
		},
		"join": strings.Join,
	}
}

func formatOneTemplate(tmpl string, data any) (string, error) {
	t, err := template.New("format").Funcs(goTemplateFuncs()).Parse(tmpl)
	if err != nil {
		return "", fmt.Errorf("invalid format template: %w", err)
	}
	var buf bytes.Buffer
	if err := t.Execute(&buf, data); err != nil {
		return "", fmt.Errorf("execute format template: %w", err)
	}
	return buf.String(), nil
}

func containerSummaryMap(c model.ContainerSummary) map[string]any {
	ports := formatPorts(c.Ports)
	labels := make([]string, 0, len(c.Labels))
	for k, v := range c.Labels {
		labels = append(labels, k+"="+v)
	}
	return map[string]any{
		"ID":         c.ID,
		"Names":      c.Name,
		"Name":       c.Name,
		"Image":      c.Image,
		"ImageID":    c.ImageID,
		"Command":    c.Command,
		"CreatedAt":  c.CreatedAt.Format(time.RFC3339),
		"RunningFor": humanAge(c.CreatedAt),
		"Created":    humanAge(c.CreatedAt),
		"Status":     c.Status,
		"State":      c.State,
		"ExitCode":   c.ExitCode,
		"Ports":      ports,
		"Labels":     strings.Join(labels, ","),
		"Platform":   c.Platform.String(),
		"Tty":        c.Tty,
		"Agent":      c.Agent,
		"AutoRemove": c.AutoRemove,
	}
}

func formatPorts(ports []model.PortMapping) string {
	var out []string
	for _, p := range ports {
		host := ""
		if p.HostIP != "" && p.HostIP != "0.0.0.0" {
			host = p.HostIP + ":"
		}
		proto := p.Protocol
		if proto == "" {
			proto = "tcp"
		}
		if p.HostPort > 0 && p.HostPort != p.ContainerPort {
			out = append(out, fmt.Sprintf("%s%d->%d/%s", host, p.HostPort, p.ContainerPort, proto))
		} else {
			out = append(out, fmt.Sprintf("%s%d/%s", host, p.ContainerPort, proto))
		}
	}
	return strings.Join(out, ", ")
}

func containerInspectMap(c *model.Container) map[string]any {
	started := ""
	if c.StartedAt != nil {
		started = c.StartedAt.Format(time.RFC3339Nano)
	}
	finished := ""
	if c.FinishedAt != nil {
		finished = c.FinishedAt.Format(time.RFC3339Nano)
	}
	binds := make([]string, 0, len(c.Binds))
	mounts := make([]map[string]any, 0, len(c.Binds))
	for _, b := range c.Binds {
		spec := b.HostPath + ":" + b.GuestPath
		if b.ReadOnly {
			spec += ":ro"
		}
		binds = append(binds, spec)
		mounts = append(mounts, map[string]any{
			"Type":        b.Type,
			"Source":      b.HostPath,
			"Destination": b.GuestPath,
			"Mode":        "",
			"RW":          !b.ReadOnly,
			"Propagation": "rprivate",
		})
	}
	env := c.Env
	if env == nil {
		env = []string{}
	}
	cmd := []string(c.Cmd)
	if cmd == nil {
		cmd = []string{}
	}
	entry := []string(c.Entrypoint)
	if entry == nil {
		entry = []string{}
	}
	ports := map[string]any{}
	for _, p := range c.Ports {
		proto := p.Protocol
		if proto == "" {
			proto = "tcp"
		}
		key := fmt.Sprintf("%d/%s", p.ContainerPort, proto)
		ports[key] = []map[string]string{{"HostIp": p.HostIP, "HostPort": fmt.Sprintf("%d", p.HostPort)}}
	}
	return map[string]any{
		"Id":              c.ID,
		"ID":              c.ID,
		"Created":         c.CreatedAt.Format(time.RFC3339Nano),
		"Path":            firstOrEmpty(append([]string(c.Entrypoint), c.Cmd...)),
		"Args":            cmd,
		"State": map[string]any{
			"Status":     c.State,
			"Running":    c.State == "running",
			"Paused":     false,
			"Restarting": false,
			"OOMKilled":  false,
			"Dead":       c.State == "dead",
			"Pid":        c.Pid,
			"ExitCode":   c.ExitCode,
			"Error":      c.ErrorMsg,
			"StartedAt":  started,
			"FinishedAt": finished,
		},
		"Image":        c.ImageID,
		"Name":         "/" + c.Name,
		"RestartCount": 0,
		"Driver":       "proot",
		"Platform":     "linux",
		"Config": map[string]any{
			"Hostname":     c.Hostname,
			"User":         c.User,
			"AttachStdin":  c.OpenStdin,
			"AttachStdout": true,
			"AttachStderr": true,
			"Tty":          c.Tty,
			"OpenStdin":    c.OpenStdin,
			"StdinOnce":    false,
			"Env":          env,
			"Cmd":          cmd,
			"Image":        c.ImageRef,
			"Volumes":      nil,
			"WorkingDir":   c.Workdir,
			"Entrypoint":   entry,
			"Labels":       c.Labels,
			"StopSignal":   c.StopSignal,
		},
		"HostConfig": map[string]any{
			"Binds":           binds,
			"NetworkMode":     "host",
			"AutoRemove":      c.AutoRemove,
			"RestartPolicy":   map[string]any{"Name": c.RestartPolicy, "MaximumRetryCount": 0},
			"PublishAllPorts": c.PublishAllPorts,
			"PortBindings":    ports,
		},
		"Mounts": mounts,
		"NetworkSettings": map[string]any{
			"Ports": ports,
			"Networks": map[string]any{
				"host": map[string]any{
					"NetworkID":   "host",
					"Driver":      "host",
					"IPAddress":   "",
					"Gateway":     "",
					"Subnet":      "",
					"IPPrefixLen": 0,
				},
			},
			"IPAddress": "",
			"Gateway":   "",
		},
		"DockerDroid": map[string]any{
			"engine":        "proot",
			"platform":      c.Platform.String(),
			"hostNetworking": true,
			"emulation":     false,
			"agent":         c.Agent,
			"requestedBinds": c.RequestedBinds,
			"resolvedBinds": c.Binds,
		},
	}
}

func firstOrEmpty(s []string) string {
	if len(s) == 0 {
		return ""
	}
	return s[0]
}

func imageInspectMap(img *model.Image) map[string]any {
	labels := img.Config.Config.Labels
	if labels == nil {
		labels = map[string]string{}
	}
	env := img.Config.Config.Env
	if env == nil {
		env = []string{}
	}
	cmd := []string(img.Config.Config.Cmd)
	if cmd == nil {
		cmd = []string{}
	}
	entry := []string(img.Config.Config.Entrypoint)
	if entry == nil {
		entry = []string{}
	}
	tags := img.RepoTags
	if tags == nil {
		tags = []string{}
	}
	digests := img.RepoDigests
	if digests == nil {
		digests = []string{}
	}
	diffIDs := img.Config.RootFS.DiffIDs
	if diffIDs == nil {
		diffIDs = []string{}
	}
	layers := make([]map[string]any, 0, len(img.Layers))
	for _, l := range img.Layers {
		layers = append(layers, map[string]any{
			"digest":    l.Digest,
			"mediaType": l.MediaType,
			"size":      l.Size,
			"diffID":    l.DiffID,
		})
	}
	return map[string]any{
		"Id":          img.ID,
		"ID":          img.ID,
		"RepoTags":    tags,
		"RepoDigests": digests,
		"Parent":      "",
		"Comment":     "",
		"Created":     img.Created,
		"DockerVersion": "",
		"Author":      "",
		"Architecture": img.Platform.Architecture,
		"Os":          img.Platform.OS,
		"Size":        img.Size,
		"VirtualSize": img.Size,
		"GraphDriver": map[string]any{"Name": "proot", "Data": map[string]any{}},
		"RootFS": map[string]any{
			"Type":   img.Config.RootFS.Type,
			"Layers": diffIDs,
		},
		"Config": map[string]any{
			"User":         img.Config.Config.User,
			"ExposedPorts": img.Config.Config.ExposedPorts,
			"Env":          env,
			"Entrypoint":   entry,
			"Cmd":          cmd,
			"Volumes":      img.Config.Config.Volumes,
			"WorkingDir":   img.Config.Config.WorkingDir,
			"Labels":       labels,
			"StopSignal":   img.Config.Config.StopSignal,
		},
		"ManifestDigest": img.ManifestDigest,
		"Layers":         layers,
		"DockerDroid": map[string]any{
			"engine":    "proot",
			"platform":  img.Platform.String(),
			"emulation": false,
			"source":    img.Source,
			"size":      img.Size,
		},
	}
}

func writeJSONPretty(w *bytes.Buffer, v any) {
	enc := json.NewEncoder(w)
	enc.SetIndent("", "    ")
	enc.SetEscapeHTML(false)
	_ = enc.Encode(v)
}
