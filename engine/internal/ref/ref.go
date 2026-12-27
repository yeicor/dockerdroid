// Package ref parses and normalizes Docker/OCI image references.
package ref

import (
	"fmt"
	"regexp"
	"strings"
)

const (
	DockerHubRegistry = "docker.io"
	DockerHubEndpoint = "registry-1.docker.io"
)

type Reference struct {
	Registry   string // canonical registry hostname, docker.io for Docker Hub
	Repository string // library/alpine, anomalyco/opencode, ...
	Tag        string // empty when Digest is set
	Digest     string // sha256:...
	Original   string
}

var (
	repoPartRe = regexp.MustCompile(`^[a-z0-9]+(?:[._-][a-z0-9]+)*$`)
	digestRe   = regexp.MustCompile(`^[a-z0-9]+(?:[.+_-][a-z0-9]+)*:[0-9a-fA-F]{32,}$`)
	tagRe      = regexp.MustCompile(`^[\w][\w.-]{0,127}$`)
	hostLabel  = regexp.MustCompile(`^[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?$`)
	portRe     = regexp.MustCompile(`^[0-9]{1,5}$`)
)

// validRegistryHost validates a registry hostname with optional port. It
// rejects path traversal components such as ".." that would otherwise look
// like a registry because they contain a dot.
func validRegistryHost(host string) bool {
	if host == "" || len(host) > 253 {
		return false
	}
	if strings.HasPrefix(host, "[") {
		end := strings.LastIndex(host, "]")
		if end < 0 {
			return false
		}
		addr := host[1:end]
		if addr == "" || strings.ContainsAny(addr, " /\\@") {
			return false
		}
		rest := host[end+1:]
		if rest == "" {
			return true
		}
		if !strings.HasPrefix(rest, ":") {
			return false
		}
		return portRe.MatchString(rest[1:])
	}
	h := host
	if i := strings.LastIndex(h, ":"); i >= 0 {
		port := h[i+1:]
		if !portRe.MatchString(port) {
			return false
		}
		h = h[:i]
	}
	if h == "localhost" {
		return true
	}
	for _, label := range strings.Split(h, ".") {
		if !hostLabel.MatchString(label) {
			return false
		}
	}
	// A hostname must contain at least one dot or be localhost to be treated
	// as a registry host; single-label names are not valid registries here.
	return strings.Contains(h, ".")
}

func Parse(input string) (Reference, error) {
	orig := strings.TrimSpace(input)
	if orig == "" {
		return Reference{}, fmt.Errorf("empty image reference")
	}
	s := orig
	for _, prefix := range []string{"docker://", "docker-image://"} {
		s = strings.TrimPrefix(s, prefix)
	}
	if s == "" {
		return Reference{}, fmt.Errorf("empty image reference")
	}
	r := Reference{Original: orig}

	if at := strings.LastIndex(s, "@"); at >= 0 {
		r.Digest = s[at+1:]
		s = s[:at]
		if !digestRe.MatchString(r.Digest) {
			return Reference{}, fmt.Errorf("invalid digest in reference %q", orig)
		}
		r.Digest = strings.ToLower(r.Digest)
	}

	// Split registry from path. The first component is a registry when it
	// contains a dot or a colon, or is "localhost".
	first := s
	rest := ""
	if slash := strings.Index(s, "/"); slash >= 0 {
		first = s[:slash]
		rest = s[slash+1:]
	}
	if rest != "" && (strings.ContainsAny(first, ".:") || first == "localhost") {
		if !validRegistryHost(strings.ToLower(first)) {
			return Reference{}, fmt.Errorf("invalid registry host %q in reference %q", first, orig)
		}
		r.Registry = strings.ToLower(first)
		s = rest
	} else {
		r.Registry = DockerHubRegistry
	}

	// Tag is after the last colon, but only if it appears after the last slash.
	if r.Digest == "" {
		lastSlash := strings.LastIndex(s, "/")
		lastColon := strings.LastIndex(s, ":")
		if lastColon > lastSlash {
			r.Tag = s[lastColon+1:]
			s = s[:lastColon]
			if !tagRe.MatchString(r.Tag) {
				return Reference{}, fmt.Errorf("invalid tag in reference %q", orig)
			}
		} else {
			r.Tag = "latest"
		}
	}

	if s == "" {
		return Reference{}, fmt.Errorf("missing repository in reference %q", orig)
	}
	// Docker Hub aliases.
	if r.Registry == "index.docker.io" || r.Registry == "registry-1.docker.io" || r.Registry == "registry.hub.docker.com" {
		r.Registry = DockerHubRegistry
	}
	if r.Registry == DockerHubRegistry && !strings.Contains(s, "/") {
		s = "library/" + s
	}
	if err := validateRepository(s); err != nil {
		return Reference{}, fmt.Errorf("invalid repository %q: %w", s, err)
	}
	r.Repository = s
	if r.Tag == "" && r.Digest == "" {
		r.Tag = "latest"
	}
	return r, nil
}

func validateRepository(repo string) error {
	if repo == "" || len(repo) > 255 || strings.HasPrefix(repo, "/") || strings.HasSuffix(repo, "/") {
		return fmt.Errorf("bad length or slash")
	}
	for _, part := range strings.Split(repo, "/") {
		if !repoPartRe.MatchString(part) {
			return fmt.Errorf("bad component %q", part)
		}
	}
	return nil
}

// Endpoint returns the HTTPS registry hostname used for API calls.
func (r Reference) Endpoint() string {
	if r.Registry == DockerHubRegistry {
		return DockerHubEndpoint
	}
	return r.Registry
}

// Reference returns the tag or digest used in registry URL paths.
func (r Reference) Reference() string {
	if r.Digest != "" {
		return r.Digest
	}
	if r.Tag != "" {
		return r.Tag
	}
	return "latest"
}

// Scope returns the token scope needed to pull this repository.
func (r Reference) Scope() string {
	return "repository:" + r.Repository + ":pull"
}

// Canonical returns a fully-qualified unique key for the reference.
func (r Reference) Canonical() string {
	base := r.Registry + "/" + r.Repository
	if r.Digest != "" {
		return base + "@" + r.Digest
	}
	tag := r.Tag
	if tag == "" {
		tag = "latest"
	}
	return base + ":" + tag
}

// Display returns the short, human-friendly form used in image lists.
func (r Reference) Display() string {
	repo := r.Repository
	if r.Registry == DockerHubRegistry {
		repo = strings.TrimPrefix(repo, "library/")
	} else {
		repo = r.Registry + "/" + repo
	}
	if r.Digest != "" {
		if r.Tag != "" {
			return repo + ":" + r.Tag + "@" + r.Digest
		}
		return repo + "@" + r.Digest
	}
	tag := r.Tag
	if tag == "" {
		tag = "latest"
	}
	return repo + ":" + tag
}

// RepoName returns the display repository without tag/digest.
func (r Reference) RepoName() string {
	if r.Registry == DockerHubRegistry {
		return strings.TrimPrefix(r.Repository, "library/")
	}
	return r.Registry + "/" + r.Repository
}

// ParseTag parses a value as a repository tag (never a digest).
func ParseTag(input string) (Reference, error) {
	r, err := Parse(input)
	if err != nil {
		return r, err
	}
	r.Digest = ""
	if r.Tag == "" {
		r.Tag = "latest"
	}
	return r, nil
}

// SameTag reports whether two reference strings point at the same normalized tag.
func SameTag(a, b string) bool {
	ra, errA := Parse(a)
	rb, errB := Parse(b)
	if errA != nil || errB != nil {
		return a == b
	}
	if ra.Digest != "" || rb.Digest != "" {
		return ra.Canonical() == rb.Canonical()
	}
	return ra.Registry == rb.Registry && ra.Repository == rb.Repository && ra.Tag == rb.Tag
}
