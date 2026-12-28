package main

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"strings"
	"time"
)

const dockerAPIPrefix = "/v1.51"

type dockerClient struct {
	socket string
	http   *http.Client
}

type dockerStatusError struct {
	Status  int
	Message string
}

func (e *dockerStatusError) Error() string {
	if e.Message == "" {
		return fmt.Sprintf("Docker Engine API returned HTTP %d", e.Status)
	}
	return e.Message
}

func newDockerClient(socket string) *dockerClient {
	tr := &http.Transport{
		DialContext: func(ctx context.Context, network, addr string) (net.Conn, error) {
			var dialer net.Dialer
			return dialer.DialContext(ctx, "unix", socket)
		},
		DisableCompression: true,
		MaxIdleConns:       32,
		IdleConnTimeout:    30 * time.Second,
	}
	return &dockerClient{socket: socket, http: &http.Client{Transport: tr}}
}

func (d *dockerClient) newRequest(ctx context.Context, method, path string, body any) (*http.Request, error) {
	if !strings.HasPrefix(path, "/") {
		path = "/" + path
	}
	if strings.HasPrefix(path, "/v1.") {
		path = dockerAPIPrefix + strings.TrimPrefix(path, "/v1.51")
	} else {
		path = dockerAPIPrefix + path
	}
	var reader io.Reader
	if body != nil {
		if r, ok := body.(io.Reader); ok {
			reader = r
		} else {
			data, err := json.Marshal(body)
			if err != nil {
				return nil, err
			}
			reader = bytes.NewReader(data)
		}
	}
	req, err := http.NewRequestWithContext(ctx, method, "http://docker"+path, reader)
	if err != nil {
		return nil, err
	}
	if body != nil {
		req.Header.Set("Content-Type", "application/json")
	}
	return req, nil
}

func (d *dockerClient) doRaw(ctx context.Context, method, path string, body any, headers map[string]string) (*http.Response, error) {
	req, err := d.newRequest(ctx, method, path, body)
	if err != nil {
		return nil, err
	}
	for k, v := range headers {
		req.Header.Set(k, v)
	}
	return d.http.Do(req)
}

func dockerErrorMessage(data []byte, status int) string {
	var obj map[string]any
	if json.Unmarshal(data, &obj) == nil {
		for _, key := range []string{"message", "error", "Error"} {
			if s, ok := obj[key].(string); ok && s != "" {
				return s
			}
		}
	}
	text := strings.TrimSpace(string(data))
	if text != "" {
		if len(text) > 500 {
			text = text[:500]
		}
		return text
	}
	return fmt.Sprintf("Docker Engine API returned HTTP %d", status)
}

func (d *dockerClient) doJSON(timeout time.Duration, method, path string, body any, out any) (int, []byte, error) {
	ctx := context.Background()
	var cancel func()
	if timeout > 0 {
		ctx, cancel = context.WithTimeout(ctx, timeout)
		defer cancel()
	}
	resp, err := d.doRaw(ctx, method, path, body, nil)
	if err != nil {
		return 0, nil, err
	}
	defer resp.Body.Close()
	data, err := io.ReadAll(resp.Body)
	if err != nil {
		return resp.StatusCode, data, err
	}
	if resp.StatusCode < 200 || resp.StatusCode >= 300 {
		return resp.StatusCode, data, &dockerStatusError{Status: resp.StatusCode, Message: dockerErrorMessage(data, resp.StatusCode)}
	}
	if out != nil && len(bytes.TrimSpace(data)) > 0 {
		if err := json.Unmarshal(data, out); err != nil {
			return resp.StatusCode, data, fmt.Errorf("decode Docker API response: %w", err)
		}
	}
	return resp.StatusCode, data, nil
}

func (d *dockerClient) ping() error {
	ctx, cancel := context.WithTimeout(context.Background(), 3*time.Second)
	defer cancel()
	resp, err := d.doRaw(ctx, "GET", "/_ping", nil, nil)
	if err != nil {
		return err
	}
	defer resp.Body.Close()
	_, _ = io.Copy(io.Discard, resp.Body)
	if resp.StatusCode != http.StatusOK {
		return fmt.Errorf("ping returned HTTP %d", resp.StatusCode)
	}
	return nil
}

func (d *dockerClient) listContainers(all bool) ([]map[string]any, error) {
	path := "/containers/json"
	if all {
		path += "?all=1"
	}
	var out []map[string]any
	_, _, err := d.doJSON(15*time.Second, "GET", path, nil, &out)
	return out, err
}

func isDockerNotFound(err error) bool {
	var de *dockerStatusError
	return errors.As(err, &de) && de.Status == http.StatusNotFound
}
