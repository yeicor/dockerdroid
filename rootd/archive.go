package main

import (
	"context"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"path"
	"strings"
	"time"
)

const (
	maxContainerArchiveUploadBytes int64 = 4 << 30
	containerArchiveTimeout              = 15 * time.Minute
)

func normalizeContainerArchivePath(raw string) (string, error) {
	if strings.TrimSpace(raw) == "" {
		return "", fmt.Errorf("container path is required")
	}
	if strings.ContainsRune(raw, 0) {
		return "", fmt.Errorf("container path contains invalid characters")
	}
	if !strings.HasPrefix(raw, "/") {
		return "", fmt.Errorf("container path must be absolute (start with /)")
	}
	cleaned := path.Clean(raw)
	if cleaned == "." {
		cleaned = "/"
	}
	return cleaned, nil
}

func containerArchiveFileName(ref, archivePath string) string {
	base := path.Base(archivePath)
	if base == "/" || base == "." || base == "" {
		base = "root"
	}
	return archiveFileName("container", ref+"-"+base)
}

func (b *bridge) registerArchiveRoutes(mux *http.ServeMux) {
	mux.HandleFunc("GET /v1/containers/{ref}/archive", b.handleContainerArchiveGet)
	mux.HandleFunc("PUT /v1/containers/{ref}/archive", b.handleContainerArchivePut)
}

func (b *bridge) handleContainerArchiveGet(w http.ResponseWriter, r *http.Request) {
	ref := r.PathValue("ref")
	archivePath, err := normalizeContainerArchivePath(r.URL.Query().Get("path"))
	if err != nil {
		writeErr(w, http.StatusBadRequest, err.Error())
		return
	}
	q := url.Values{}
	q.Set("path", archivePath)
	ctx, cancel := context.WithTimeout(r.Context(), containerArchiveTimeout)
	defer cancel()
	resp, err := b.d.doRaw(ctx, "GET", "/containers/"+url.PathEscape(ref)+"/archive?"+q.Encode(), nil, nil)
	if err != nil {
		writeDockerErr(w, err)
		return
	}
	defer resp.Body.Close()
	if resp.StatusCode < 200 || resp.StatusCode >= 300 {
		data, _ := io.ReadAll(io.LimitReader(resp.Body, 16*1024))
		writeDockerErr(w, &dockerStatusError{Status: resp.StatusCode, Message: dockerErrorMessage(data, resp.StatusCode)})
		return
	}
	w.Header().Set("Content-Type", "application/x-tar")
	w.Header().Set("Content-Disposition", fmt.Sprintf(`attachment; filename="%s"`, containerArchiveFileName(ref, archivePath)))
	if stat := resp.Header.Get("X-Docker-Container-Path-Stat"); stat != "" {
		w.Header().Set("X-Docker-Container-Path-Stat", stat)
	}
	w.WriteHeader(http.StatusOK)
	_, _ = io.Copy(w, resp.Body)
}

func (b *bridge) handleContainerArchivePut(w http.ResponseWriter, r *http.Request) {
	ref := r.PathValue("ref")
	archivePath, err := normalizeContainerArchivePath(r.URL.Query().Get("path"))
	if err != nil {
		writeErr(w, http.StatusBadRequest, err.Error())
		return
	}
	if r.ContentLength > maxContainerArchiveUploadBytes {
		writeErr(w, http.StatusRequestEntityTooLarge, "archive is too large (maximum 4 GiB)")
		return
	}
	body := http.MaxBytesReader(w, r.Body, maxContainerArchiveUploadBytes)
	defer body.Close()
	q := url.Values{}
	q.Set("path", archivePath)
	ctx, cancel := context.WithTimeout(r.Context(), containerArchiveTimeout)
	defer cancel()
	resp, err := b.d.doRaw(
		ctx,
		"PUT",
		"/containers/"+url.PathEscape(ref)+"/archive?"+q.Encode(),
		io.Reader(body),
		map[string]string{"Content-Type": "application/x-tar"},
	)
	if err != nil {
		writeDockerErr(w, err)
		return
	}
	defer resp.Body.Close()
	data, _ := io.ReadAll(io.LimitReader(resp.Body, 16*1024))
	if resp.StatusCode < 200 || resp.StatusCode >= 300 {
		writeDockerErr(w, &dockerStatusError{Status: resp.StatusCode, Message: dockerErrorMessage(data, resp.StatusCode)})
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{"ok": true, "path": archivePath})
}
