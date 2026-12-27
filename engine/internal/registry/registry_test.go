package registry

import (
	"context"
	"crypto/sha256"
	"encoding/hex"
	"fmt"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"testing"

	"dockerdroid/engine/internal/model"
	"dockerdroid/engine/internal/ref"
)

func digest(b []byte) string {
	s := sha256.Sum256(b)
	return "sha256:" + hex.EncodeToString(s[:])
}

func TestResolveAndDownloadWithBearerAuth(t *testing.T) {
	configBlob := []byte(`{"architecture":"arm64","os":"linux","config":{"Cmd":["/bin/sh"]},"rootfs":{"type":"layers","diff_ids":["sha256:aaa"]}}`)
	layerBlob := []byte("fake-layer-bytes")
	armManifest := []byte(fmt.Sprintf(`{"schemaVersion":2,"mediaType":"%s","config":{"mediaType":"application/vnd.oci.image.config.v1+json","digest":"%s","size":%d},"layers":[{"mediaType":"application/vnd.oci.image.layer.v1.tar+gzip","digest":"%s","size":%d}]}`,
		MediaTypeOCIManifest, digest(configBlob), len(configBlob), digest(layerBlob), len(layerBlob)))
	amdManifest := []byte(fmt.Sprintf(`{"schemaVersion":2,"mediaType":"%s","config":{"mediaType":"application/vnd.oci.image.config.v1+json","digest":"%s","size":%d},"layers":[]}`,
		MediaTypeOCIManifest, digest([]byte(`{"architecture":"amd64","os":"linux","config":{},"rootfs":{"type":"layers","diff_ids":[]}}`)), len(configBlob)))
	index := []byte(fmt.Sprintf(`{"schemaVersion":2,"mediaType":"%s","manifests":[
		{"mediaType":"%s","digest":"%s","size":%d,"platform":{"architecture":"amd64","os":"linux"}},
		{"mediaType":"%s","digest":"%s","size":%d,"platform":{"architecture":"arm64","os":"linux","variant":"v8"}}
	]}`, MediaTypeOCIIndex, MediaTypeOCIManifest, digest(amdManifest), len(amdManifest), MediaTypeOCIManifest, digest(armManifest), len(armManifest)))

	var hits int
	srv := httptest.NewUnstartedServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path == "/token" {
			w.Header().Set("Content-Type", "application/json")
			fmt.Fprint(w, `{"token":"test-token","expires_in":300}`)
			return
		}
		if r.Header.Get("Authorization") != "Bearer test-token" {
			w.Header().Set("WWW-Authenticate", `Bearer realm="http://`+r.Host+`/token",service="test",scope="repository:library/alpine:pull"`)
			http.Error(w, "unauthorized", http.StatusUnauthorized)
			return
		}
		hits++
		switch r.URL.Path {
		case "/v2/library/alpine/manifests/latest":
			if strings.Contains(r.Header.Get("Accept"), "application/vnd.oci.image.index.v1+json") && r.URL.Query().Get("raw") == "" {
				// Initial call gets index; selected manifest calls use digest paths below.
				w.Header().Set("Content-Type", MediaTypeOCIIndex)
				w.Write(index)
			}
		case "/v2/library/alpine/manifests/" + digest(armManifest):
			w.Header().Set("Content-Type", MediaTypeOCIManifest)
			w.Write(armManifest)
		case "/v2/library/alpine/blobs/" + digest(configBlob):
			w.Write(configBlob)
		case "/v2/library/alpine/blobs/" + digest(layerBlob):
			w.Write(layerBlob)
		default:
			http.NotFound(w, r)
		}
	}))
	srv.Start()
	defer srv.Close()

	// Point registry endpoint at test server by using a registry reference
	// with localhost:port and rewriting the URL scheme to http in transport.
	host := strings.TrimPrefix(srv.URL, "http://")
	r, err := ref.Parse(host + "/library/alpine:latest")
	if err != nil {
		t.Fatal(err)
	}
	c := NewClient()
	c.HTTP = srv.Client()
	c.HTTP.Transport = rewriteSchemeTransport{base: srv.Client().Transport}
	resolved, err := c.Resolve(context.Background(), r, model.Platform{}, nil)
	if err != nil {
		t.Fatal(err)
	}
	if resolved.Platform.Architecture != "arm64" {
		t.Fatalf("selected platform %+v", resolved.Platform)
	}
	if hits == 0 {
		t.Fatal("expected authenticated requests")
	}
	cfg, err := c.GetBlobBytes(context.Background(), r, resolved.Config.Digest)
	if err != nil || string(cfg) != string(configBlob) {
		t.Fatalf("config blob: %v %q", err, cfg)
	}
	dst := filepath.Join(t.TempDir(), "layer")
	if _, err := c.DownloadBlob(context.Background(), r, resolved.Layers[0], dst, nil); err != nil {
		t.Fatal(err)
	}
	got, _ := os.ReadFile(dst)
	if string(got) != string(layerBlob) {
		t.Fatalf("layer = %q", got)
	}
	// Requesting an unavailable platform must fail cleanly.
	_, err = c.Resolve(context.Background(), r, model.Platform{OS: "linux", Architecture: "s390x"}, nil)
	if err == nil || !strings.Contains(err.Error(), "native linux/arm64") {
		t.Fatalf("expected platform error, got %v", err)
	}
}

type rewriteSchemeTransport struct {
	base http.RoundTripper
}

func (t rewriteSchemeTransport) RoundTrip(req *http.Request) (*http.Response, error) {
	clone := req.Clone(req.Context())
	clone.URL.Scheme = "http"
	if t.base == nil {
		t.base = http.DefaultTransport
	}
	return t.base.RoundTrip(clone)
}

func TestParseDockerConfigAuth(t *testing.T) {
	cfg := []byte(`{"auths":{"https://index.docker.io/v1/":{"auth":"dXNlcjpwYXNz"}}}`)
	m := ParseDockerConfigAuth(cfg)
	if m["docker.io"] != [2]string{"user", "pass"} {
		t.Fatalf("unexpected auth map: %#v", m)
	}
}
