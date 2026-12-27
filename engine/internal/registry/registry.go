// Package registry implements a small OCI Distribution / Docker Registry v2
// pull client: bearer-token authentication, manifest list platform selection,
// and digest-verified blob download.
package registry

import (
	"context"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"os"
	"path/filepath"
	"regexp"
	"strings"
	"sync"
	"time"

	"dockerdroid/engine/internal/model"
	"dockerdroid/engine/internal/ref"
)

const (
	MediaTypeOCIIndex       = "application/vnd.oci.image.index.v1+json"
	MediaTypeDockerList     = "application/vnd.docker.distribution.manifest.list.v2+json"
	MediaTypeOCIManifest    = "application/vnd.oci.image.manifest.v1+json"
	MediaTypeDockerManifest = "application/vnd.docker.distribution.manifest.v2+json"
	MediaTypeDockerV1       = "application/vnd.docker.distribution.manifest.v1+json"
	MediaTypeDockerV1Signed = "application/vnd.docker.distribution.manifest.v1+prettyjws"
)

var ManifestAccept = strings.Join([]string{
	MediaTypeOCIIndex,
	MediaTypeDockerList,
	MediaTypeOCIManifest,
	MediaTypeDockerManifest,
}, ", ")

type Descriptor struct {
	MediaType   string            `json:"mediaType"`
	Digest      string            `json:"digest"`
	Size        int64             `json:"size"`
	URLs        []string          `json:"urls,omitempty"`
	Annotations map[string]string `json:"annotations,omitempty"`
	Platform    *model.Platform   `json:"platform,omitempty"`
}

type ManifestDoc struct {
	SchemaVersion int               `json:"schemaVersion"`
	MediaType     string            `json:"mediaType,omitempty"`
	Config        Descriptor        `json:"config"`
	Layers        []Descriptor      `json:"layers"`
	Manifests     []Descriptor      `json:"manifests"`
	Annotations   map[string]string `json:"annotations,omitempty"`
}

type Client struct {
	HTTP      *http.Client
	Creds     func(registry, repository string) (username, password string, ok bool)
	UserAgent string

	mu     sync.Mutex
	tokens map[string]cachedToken
}

type cachedToken struct {
	token   string
	expires time.Time
}

func NewClient() *Client {
	return &Client{
		HTTP: &http.Client{
			Timeout: 0,
			Transport: &http.Transport{
				Proxy:                 http.ProxyFromEnvironment,
				ForceAttemptHTTP2:     true,
				MaxIdleConns:          16,
				IdleConnTimeout:       60 * time.Second,
				TLSHandshakeTimeout:   15 * time.Second,
				ResponseHeaderTimeout: 60 * time.Second,
			},
		},
		UserAgent: "DockerDroidAI/1.0 (Android; PRoot engine)",
		tokens:    map[string]cachedToken{},
	}
}

type Resolved struct {
	Reference         ref.Reference
	Platform          model.Platform
	ManifestMediaType string
	ManifestRaw       []byte
	ManifestDigest    string
	IndexDigest       string
	Config            Descriptor
	Layers            []Descriptor
}

func DescriptorFromPlatform(p model.Platform) model.Platform { return p.Normalized() }

// Resolve fetches the manifest list (if any), chooses the best platform
// descriptor and returns the concrete image manifest.
func (c *Client) Resolve(ctx context.Context, r ref.Reference, requested model.Platform, fallback []model.Platform) (*Resolved, error) {
	native := model.Platform{OS: "linux", Architecture: "arm64"}
	if requested.Architecture != "" || requested.OS != "" {
		want := requested.Normalized()
		if !want.Matches(native) {
			return nil, fmt.Errorf("unsupported platform %s: this engine only runs native linux/arm64 images (no emulation)", want.String())
		}
		requested = native
	}
	if len(fallback) == 0 && requested.Architecture == "" {
		fallback = []model.Platform{native}
	}
	raw, mediaType, digest, err := c.GetManifest(ctx, r, r.Reference(), ManifestAccept)
	if err != nil {
		return nil, err
	}
	doc, err := parseManifest(raw)
	if err != nil {
		return nil, err
	}
	if doc.MediaType != "" && mediaType == "" {
		mediaType = doc.MediaType
	}
	if isIndex(doc, mediaType) {
		indexDigest := digest
		chosen, err := selectPlatform(doc.Manifests, requested, fallback)
		if err != nil {
			return nil, err
		}
		if chosen.Digest == "" {
			return nil, errors.New("manifest list entry has no digest")
		}
		raw2, mediaType2, digest2, err := c.GetManifest(ctx, r, chosen.Digest, ManifestAccept)
		if err != nil {
			return nil, fmt.Errorf("fetch %s manifest %s: %w", chosen.Platform, chosen.Digest, err)
		}
		if want := normalizeDigest(chosen.Digest); want != "" && normalizeDigest(digest2) != want {
			return nil, fmt.Errorf("manifest digest mismatch: got %s, want %s", digest2, chosen.Digest)
		}
		doc2, err := parseManifest(raw2)
		if err != nil {
			return nil, err
		}
		if isIndex(doc2, mediaType2) {
			return nil, errors.New("nested image indexes are not supported")
		}
		platform := chosen.Platform.Normalized()
		return &Resolved{
			Reference:         r,
			Platform:          platform,
			ManifestMediaType: firstNonEmpty(doc2.MediaType, mediaType2, MediaTypeOCIManifest),
			ManifestRaw:       raw2,
			ManifestDigest:    digest2,
			IndexDigest:       indexDigest,
			Config:            doc2.Config,
			Layers:            doc2.Layers,
		}, nil
	}
	if doc.SchemaVersion == 1 || doc.Config.Digest == "" {
		return nil, fmt.Errorf("unsupported legacy image manifest for %s (schema1 manifests are not supported)", r.Display())
	}
	return &Resolved{
		Reference:         r,
		ManifestMediaType: firstNonEmpty(doc.MediaType, mediaType, MediaTypeOCIManifest),
		ManifestRaw:       raw,
		ManifestDigest:    digest,
		Config:            doc.Config,
		Layers:            doc.Layers,
	}, nil
}

func firstNonEmpty(values ...string) string {
	for _, v := range values {
		if v != "" {
			return v
		}
	}
	return ""
}

func isIndex(doc *ManifestDoc, mediaType string) bool {
	mt := strings.ToLower(mediaType)
	if strings.Contains(mt, "manifest.list") || strings.Contains(mt, "image.index") {
		return true
	}
	if strings.Contains(strings.ToLower(doc.MediaType), "manifest.list") || strings.Contains(strings.ToLower(doc.MediaType), "image.index") {
		return true
	}
	return len(doc.Manifests) > 0 && doc.Config.Digest == ""
}

func parseManifest(raw []byte) (*ManifestDoc, error) {
	var doc ManifestDoc
	if err := json.Unmarshal(raw, &doc); err != nil {
		return nil, fmt.Errorf("decode manifest: %w", err)
	}
	return &doc, nil
}

func selectPlatform(entries []Descriptor, requested model.Platform, fallback []model.Platform) (Descriptor, error) {
	candidates := make([]Descriptor, 0, len(entries))
	var available []string
	for _, d := range entries {
		if d.Platform == nil {
			continue
		}
		p := d.Platform.Normalized()
		if p.OS == "unknown" || p.Architecture == "unknown" || p.Architecture == "" {
			continue
		}
		if d.Annotations["vnd.docker.reference.type"] != "" {
			continue
		}
		candidates = append(candidates, d)
		available = append(available, p.String())
	}
	if len(candidates) == 0 {
		return Descriptor{}, fmt.Errorf("manifest list contains no runnable platforms")
	}
	if requested.Architecture != "" || requested.OS != "" {
		want := requested.Normalized()
		for _, d := range candidates {
			p := d.Platform.Normalized()
			if p.OS == want.OS && p.Architecture == want.Architecture && platformVariantMatches(p, want) {
				return d, nil
			}
		}
		return Descriptor{}, fmt.Errorf("no manifest for platform %s (available: %s)", want.String(), strings.Join(available, ", "))
	}
	if len(fallback) == 0 {
		fallback = []model.Platform{{OS: "linux", Architecture: "arm64"}}
	}
	for _, f := range fallback {
		want := f.Normalized()
		for _, d := range candidates {
			p := d.Platform.Normalized()
			if p.OS == want.OS && p.Architecture == want.Architecture && platformVariantMatches(p, want) {
				return d, nil
			}
		}
	}
	return Descriptor{}, fmt.Errorf("no compatible platform found (available: %s)", strings.Join(available, ", "))
}

func platformVariantMatches(have, want model.Platform) bool {
	if have.Architecture != "arm" {
		return true
	}
	if have.Variant == "" || want.Variant == "" {
		return true
	}
	hv := strings.TrimPrefix(have.Variant, "v")
	wv := strings.TrimPrefix(want.Variant, "v")
	return hv == wv || strings.HasPrefix(hv, wv) || strings.HasPrefix(wv, hv)
}

func normalizeDigest(d string) string {
	if strings.HasPrefix(d, "sha256:") {
		return strings.ToLower(d)
	}
	return ""
}

func sha256Digest(data []byte) string {
	sum := sha256.Sum256(data)
	return "sha256:" + hex.EncodeToString(sum[:])
}

var challengeParamRe = regexp.MustCompile(`([a-zA-Z0-9_]+)\s*=\s*"([^"]*)"`)

func parseBearerChallenge(header string) (realm, service, scope string) {
	if !strings.HasPrefix(strings.ToLower(header), "bearer ") {
		return "", "", ""
	}
	for _, m := range challengeParamRe.FindAllStringSubmatch(header, -1) {
		switch strings.ToLower(m[1]) {
		case "realm":
			realm = m[2]
		case "service":
			service = m[2]
		case "scope":
			scope = m[2]
		}
	}
	return
}

func (c *Client) authKey(r ref.Reference) string {
	return r.Endpoint() + "|" + r.Repository
}

func (c *Client) cachedToken(r ref.Reference) string {
	c.mu.Lock()
	defer c.mu.Unlock()
	t, ok := c.tokens[c.authKey(r)]
	if !ok || time.Now().After(t.expires) {
		return ""
	}
	return t.token
}

func (c *Client) storeToken(r ref.Reference, token string, expires time.Time) {
	c.mu.Lock()
	defer c.mu.Unlock()
	c.tokens[c.authKey(r)] = cachedToken{token: token, expires: expires}
}

func (c *Client) getToken(ctx context.Context, r ref.Reference, challenge string) (string, error) {
	realm, service, scope := parseBearerChallenge(challenge)
	if realm == "" {
		return "", fmt.Errorf("unsupported registry auth challenge %q", challenge)
	}
	u, err := url.Parse(realm)
	if err != nil {
		return "", err
	}
	q := u.Query()
	if service != "" {
		q.Set("service", service)
	}
	if scope == "" {
		scope = r.Scope()
	}
	q.Set("scope", scope)
	var username, password string
	var hasCreds bool
	if c.Creds != nil {
		username, password, hasCreds = c.Creds(r.Registry, r.Repository)
	}
	if hasCreds && username != "" {
		q.Set("account", username)
	}
	u.RawQuery = q.Encode()
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, u.String(), nil)
	if err != nil {
		return "", err
	}
	req.Header.Set("User-Agent", c.UserAgent)
	if hasCreds {
		req.SetBasicAuth(username, password)
	}
	resp, err := c.HTTP.Do(req)
	if err != nil {
		return "", fmt.Errorf("request registry token: %w", err)
	}
	defer resp.Body.Close()
	body, _ := io.ReadAll(io.LimitReader(resp.Body, 1<<20))
	if resp.StatusCode != http.StatusOK {
		return "", fmt.Errorf("registry token endpoint %s returned HTTP %d: %s", u.Host, resp.StatusCode, strings.TrimSpace(string(body)))
	}
	var tr struct {
		Token       string `json:"token"`
		AccessToken string `json:"access_token"`
		ExpiresIn   int    `json:"expires_in"`
	}
	if err := json.Unmarshal(body, &tr); err != nil {
		return "", fmt.Errorf("decode registry token: %w", err)
	}
	tok := tr.Token
	if tok == "" {
		tok = tr.AccessToken
	}
	if tok == "" {
		return "", errors.New("registry token response did not include a token")
	}
	expiresIn := tr.ExpiresIn
	if expiresIn <= 0 {
		expiresIn = 300
	}
	c.storeToken(r, tok, time.Now().Add(time.Duration(expiresIn-30)*time.Second))
	return tok, nil
}

// doAuthenticated performs an authenticated GET, handling Bearer challenges.
func (c *Client) doAuthenticated(ctx context.Context, r ref.Reference, rawURL, accept string) (*http.Response, error) {
	for attempt := 0; attempt < 2; attempt++ {
		req, err := http.NewRequestWithContext(ctx, http.MethodGet, rawURL, nil)
		if err != nil {
			return nil, err
		}
		req.Header.Set("User-Agent", c.UserAgent)
		if accept != "" {
			req.Header.Set("Accept", accept)
		}
		if tok := c.cachedToken(r); tok != "" {
			req.Header.Set("Authorization", "Bearer "+tok)
		}
		resp, err := c.HTTP.Do(req)
		if err != nil {
			return nil, err
		}
		if resp.StatusCode != http.StatusUnauthorized {
			return resp, nil
		}
		challenge := resp.Header.Get("WWW-Authenticate")
		body, _ := io.ReadAll(io.LimitReader(resp.Body, 4096))
		resp.Body.Close()
		if attempt == 1 {
			return nil, fmt.Errorf("registry authentication failed (HTTP 401): %s", strings.TrimSpace(string(body)))
		}
		if strings.HasPrefix(strings.ToLower(challenge), "bearer ") {
			tok, err := c.getToken(ctx, r, challenge)
			if err != nil {
				return nil, err
			}
			req2, _ := http.NewRequestWithContext(ctx, http.MethodGet, rawURL, nil)
			req2.Header.Set("User-Agent", c.UserAgent)
			if accept != "" {
				req2.Header.Set("Accept", accept)
			}
			req2.Header.Set("Authorization", "Bearer "+tok)
			resp2, err := c.HTTP.Do(req2)
			if err != nil {
				return nil, err
			}
			if resp2.StatusCode == http.StatusUnauthorized {
				body2, _ := io.ReadAll(io.LimitReader(resp2.Body, 4096))
				resp2.Body.Close()
				return nil, fmt.Errorf("registry authentication rejected (HTTP 401): %s", strings.TrimSpace(string(body2)))
			}
			return resp2, nil
		}
		// Basic auth challenge.
		if strings.HasPrefix(strings.ToLower(challenge), "basic") && c.Creds != nil {
			u, p, ok := c.Creds(r.Registry, r.Repository)
			if !ok {
				return nil, fmt.Errorf("registry %s requires authentication (docker login)", r.Registry)
			}
			req2, _ := http.NewRequestWithContext(ctx, http.MethodGet, rawURL, nil)
			req2.Header.Set("User-Agent", c.UserAgent)
			if accept != "" {
				req2.Header.Set("Accept", accept)
			}
			req2.SetBasicAuth(u, p)
			return c.HTTP.Do(req2)
		}
		return nil, fmt.Errorf("unsupported registry authentication challenge: %s", challenge)
	}
	return nil, errors.New("registry authentication failed")
}

// GetManifest fetches and hashes a manifest document.
func (c *Client) GetManifest(ctx context.Context, r ref.Reference, reference, accept string) ([]byte, string, string, error) {
	u := "https://" + r.Endpoint() + "/v2/" + r.Repository + "/manifests/" + reference
	resp, err := c.doAuthenticated(ctx, r, u, accept)
	if err != nil {
		return nil, "", "", err
	}
	defer resp.Body.Close()
	body, err := io.ReadAll(io.LimitReader(resp.Body, 16<<20))
	if err != nil {
		return nil, "", "", err
	}
	if resp.StatusCode != http.StatusOK {
		return nil, "", "", registryHTTPError("manifest", r, resp.StatusCode, body)
	}
	digest := sha256Digest(body)
	if strings.HasPrefix(reference, "sha256:") && !strings.EqualFold(reference, digest) {
		return nil, "", "", fmt.Errorf("manifest digest mismatch: requested %s, got %s", reference, digest)
	}
	if hdrDigest := resp.Header.Get("Docker-Content-Digest"); hdrDigest != "" && strings.HasPrefix(hdrDigest, "sha256:") {
		if !strings.EqualFold(hdrDigest, digest) {
			return nil, "", "", fmt.Errorf("manifest digest mismatch: header %s, computed %s", hdrDigest, digest)
		}
	}
	mediaType := resp.Header.Get("Content-Type")
	if i := strings.Index(mediaType, ";"); i >= 0 {
		mediaType = mediaType[:i]
	}
	mediaType = strings.TrimSpace(mediaType)
	if db, err := parseManifest(body); err == nil && db.MediaType != "" {
		mediaType = db.MediaType
	}
	return body, mediaType, digest, nil
}

func registryHTTPError(what string, r ref.Reference, status int, body []byte) error {
	msg := strings.TrimSpace(string(body))
	var parsed struct {
		Errors []struct {
			Code    string `json:"code"`
			Message string `json:"message"`
		} `json:"errors"`
	}
	if json.Unmarshal(body, &parsed) == nil && len(parsed.Errors) > 0 {
		parts := make([]string, 0, len(parsed.Errors))
		for _, e := range parsed.Errors {
			parts = append(parts, strings.TrimSpace(e.Code+": "+e.Message))
		}
		msg = strings.Join(parts, "; ")
	}
	switch status {
	case http.StatusNotFound:
		return fmt.Errorf("%s for %s not found (HTTP 404): %s", what, r.Display(), msg)
	case http.StatusTooManyRequests:
		return fmt.Errorf("registry rate limit exceeded for %s (HTTP 429): %s", r.Display(), msg)
	default:
		return fmt.Errorf("registry %s returned HTTP %d for %s: %s", what, status, r.Display(), msg)
	}
}

// OpenBlob opens a blob stream. The caller must close the returned body.
func (c *Client) OpenBlob(ctx context.Context, r ref.Reference, digest string) (io.ReadCloser, int64, error) {
	u := "https://" + r.Endpoint() + "/v2/" + r.Repository + "/blobs/" + digest
	resp, err := c.doAuthenticated(ctx, r, u, "")
	if err != nil {
		return nil, 0, err
	}
	if resp.StatusCode != http.StatusOK {
		body, _ := io.ReadAll(io.LimitReader(resp.Body, 64<<10))
		resp.Body.Close()
		return nil, 0, registryHTTPError("blob "+digest, r, resp.StatusCode, body)
	}
	return resp.Body, resp.ContentLength, nil
}

// GetBlobBytes downloads a small blob (such as an image config) into memory.
func (c *Client) GetBlobBytes(ctx context.Context, r ref.Reference, digest string) ([]byte, error) {
	rc, _, err := c.OpenBlob(ctx, r, digest)
	if err != nil {
		return nil, err
	}
	defer rc.Close()
	data, err := io.ReadAll(io.LimitReader(rc, 32<<20))
	if err != nil {
		return nil, err
	}
	got := sha256Digest(data)
	if !strings.EqualFold(got, digest) {
		return nil, fmt.Errorf("blob digest mismatch: got %s, want %s", got, digest)
	}
	return data, nil
}

// DownloadBlob streams a blob to dst (atomically via a temp file), verifying
// its digest. progress is called with cumulative bytes read.
func (c *Client) DownloadBlob(ctx context.Context, r ref.Reference, desc Descriptor, dst string, progress func(cur, total int64)) (int64, error) {
	rc, total, err := c.OpenBlob(ctx, r, desc.Digest)
	if err != nil {
		return 0, err
	}
	defer rc.Close()
	if total <= 0 {
		total = desc.Size
	}
	if err := os.MkdirAll(filepath.Dir(dst), 0755); err != nil {
		return 0, err
	}
	tmp, err := os.CreateTemp(filepath.Dir(dst), ".blob-*")
	if err != nil {
		return 0, err
	}
	tmpName := tmp.Name()
	success := false
	defer func() {
		if !success {
			tmp.Close()
			os.Remove(tmpName)
		}
	}()
	h := sha256.New()
	var written int64
	buf := make([]byte, 128*1024)
	lastReport := time.Now()
	for {
		n, rerr := rc.Read(buf)
		if n > 0 {
			if _, werr := tmp.Write(buf[:n]); werr != nil {
				return 0, werr
			}
			h.Write(buf[:n])
			written += int64(n)
			if progress != nil && (time.Since(lastReport) > 100*time.Millisecond || written == total) {
				progress(written, total)
				lastReport = time.Now()
			}
		}
		if rerr == io.EOF {
			break
		}
		if rerr != nil {
			return 0, rerr
		}
	}
	if progress != nil {
		progress(written, total)
	}
	if err := tmp.Sync(); err != nil {
		return 0, err
	}
	if err := tmp.Close(); err != nil {
		return 0, err
	}
	got := "sha256:" + hex.EncodeToString(h.Sum(nil))
	if !strings.EqualFold(got, desc.Digest) {
		return 0, fmt.Errorf("blob digest mismatch: got %s, want %s", got, desc.Digest)
	}
	if err := os.Rename(tmpName, dst); err != nil {
		return 0, err
	}
	success = true
	_ = os.Chmod(dst, 0644)
	return written, nil
}

// ParseDockerConfigAuth extracts credential entries from a Docker config.json.
func ParseDockerConfigAuth(data []byte) map[string][2]string {
	out := map[string][2]string{}
	var cfg struct {
		Auths map[string]struct {
			Auth     string `json:"auth"`
			Username string `json:"username"`
			Password string `json:"password"`
		} `json:"auths"`
	}
	if json.Unmarshal(data, &cfg) != nil {
		return out
	}
	for key, entry := range cfg.Auths {
		user, pass := entry.Username, entry.Password
		if entry.Auth != "" {
			if raw, err := decodeBase64(entry.Auth); err == nil {
				if i := strings.IndexByte(raw, ':'); i >= 0 {
					user, pass = raw[:i], raw[i+1:]
				}
			}
		}
		if user == "" && pass == "" {
			continue
		}
		out[normalizeRegistryKey(key)] = [2]string{user, pass}
	}
	return out
}

func normalizeRegistryKey(key string) string {
	k := strings.TrimSpace(strings.ToLower(key))
	for _, p := range []string{"https://", "http://"} {
		k = strings.TrimPrefix(k, p)
	}
	if i := strings.Index(k, "/"); i >= 0 {
		k = k[:i]
	}
	switch k {
	case "index.docker.io", "registry-1.docker.io", "docker.io", "registry.hub.docker.com":
		return "docker.io"
	}
	return k
}

func decodeBase64(s string) (string, error) {
	data, err := decodeStdBase64([]byte(strings.TrimSpace(s)))
	if err != nil {
		return "", err
	}
	return string(data), nil
}
