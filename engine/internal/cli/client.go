// Package cli implements the Docker-compatible command-line shim that talks
// to the DockerDroid engine over its loopback TCP API or Unix socket.
package cli

import (
	"bytes"
	"context"
	"encoding/json"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/url"
	"os"
	"path/filepath"
	"strings"
	"time"

	"github.com/gorilla/websocket"

	"dockerdroid/engine/internal/apitypes"
)

type Client struct {
	BaseURL   string // http://host:port
	WSBaseURL string // ws://host:port
	Token     string
	UnixPath  string
	HTTP      *http.Client
	Dialer    *websocket.Dialer
}

type handshakeFile struct {
	ListenAddr string `json:"listenAddr"`
	Token      string `json:"token"`
	UnixSocket string `json:"unixSocket"`
	DataDir    string `json:"dataDir"`
}

func NewClient() (*Client, error) {
	host := strings.TrimSpace(os.Getenv("DOCKER_HOST"))
	if host == "" {
		if fi, err := os.Stat("/var/run/docker.sock"); err == nil && fi.Mode()&os.ModeSocket != 0 {
			host = "unix:///var/run/docker.sock"
		} else if data := os.Getenv("DOCKERDROID_DATA"); data != "" {
			host = "unix://" + filepath.Join(data, "docker.sock")
		} else {
			host = "unix:///var/run/docker.sock"
		}
	}
	c := &Client{}
	token := os.Getenv("DOCKERDROID_TOKEN")
	switch {
	case strings.HasPrefix(host, "unix://"):
		path := strings.TrimPrefix(host, "unix://")
		c.UnixPath = path
		c.BaseURL = "http://docker"
		c.WSBaseURL = "ws://docker"
		dialer := &net.Dialer{Timeout: 10 * time.Second}
		tr := &http.Transport{
			DialContext: func(ctx context.Context, network, addr string) (net.Conn, error) {
				return dialer.DialContext(ctx, "unix", path)
			},
		}
		c.HTTP = &http.Client{Transport: tr}
		c.Dialer = &websocket.Dialer{
			NetDialContext: func(ctx context.Context, network, addr string) (net.Conn, error) {
				return dialer.DialContext(ctx, "unix", path)
			},
			HandshakeTimeout: 15 * time.Second,
		}
	case strings.HasPrefix(host, "tcp://"), strings.HasPrefix(host, "http://"), strings.HasPrefix(host, "https://"):
		raw := host
		if strings.HasPrefix(raw, "tcp://") {
			raw = "http://" + strings.TrimPrefix(raw, "tcp://")
		}
		u, err := url.Parse(raw)
		if err != nil || u.Host == "" {
			return nil, fmt.Errorf("invalid DOCKER_HOST %q", host)
		}
		if u.Scheme == "https" {
			c.BaseURL = "https://" + u.Host
			c.WSBaseURL = "wss://" + u.Host
		} else {
			c.BaseURL = "http://" + u.Host
			c.WSBaseURL = "ws://" + u.Host
		}
		// Prefer a configured token, otherwise read the handshake file from
		// DOCKERDROID_DATA or the default Android app data dir.
		if token == "" {
			token = readHandshakeToken(os.Getenv("DOCKERDROID_DATA"))
		}
		c.HTTP = &http.Client{Transport: &http.Transport{
			Proxy:               http.ProxyFromEnvironment,
			MaxIdleConns:        16,
			IdleConnTimeout:     60 * time.Second,
			TLSHandshakeTimeout: 15 * time.Second,
		}}
		c.Dialer = &websocket.Dialer{HandshakeTimeout: 15 * time.Second}
	default:
		return nil, fmt.Errorf("unsupported DOCKER_HOST %q (use unix:// or tcp://)", host)
	}
	c.Token = token
	return c, nil
}

func readHandshakeToken(dataDir string) string {
	candidates := []string{}
	if dataDir != "" {
		candidates = append(candidates, filepath.Join(dataDir, "engine.json"))
	}
	if exe, err := os.Executable(); err == nil {
		dir := filepath.Dir(exe)
		candidates = append(candidates,
			filepath.Join(dir, "engine.json"),
			filepath.Join(dir, "..", "engine.json"),
		)
	}
	if home, err := os.UserHomeDir(); err == nil && home != "" {
		candidates = append(candidates, filepath.Join(home, ".dockerdroid", "engine.json"))
	}
	for _, p := range candidates {
		data, err := os.ReadFile(p)
		if err != nil {
			continue
		}
		var h handshakeFile
		if json.Unmarshal(data, &h) == nil && h.Token != "" {
			return h.Token
		}
	}
	return ""
}

func (c *Client) newRequest(method, path string, body io.Reader, contentType string) (*http.Request, error) {
	req, err := http.NewRequest(method, c.BaseURL+path, body)
	if err != nil {
		return nil, err
	}
	if contentType != "" {
		req.Header.Set("Content-Type", contentType)
	}
	if c.Token != "" {
		req.Header.Set("Authorization", "Bearer "+c.Token)
	}
	return req, nil
}

func decodeAPIError(resp *http.Response) error {
	defer resp.Body.Close()
	data, _ := io.ReadAll(io.LimitReader(resp.Body, 1<<20))
	var er apitypes.ErrorResponse
	if json.Unmarshal(data, &er) == nil && er.Error != "" {
		return fmt.Errorf("%s", er.Error)
	}
	msg := strings.TrimSpace(string(data))
	if msg == "" {
		msg = resp.Status
	}
	return fmt.Errorf("server returned HTTP %d: %s", resp.StatusCode, msg)
}

func (c *Client) doJSON(method, path string, body any, out any) error {
	var rdr io.Reader
	contentType := ""
	if body != nil {
		data, err := json.Marshal(body)
		if err != nil {
			return err
		}
		rdr = bytes.NewReader(data)
		contentType = "application/json"
	}
	req, err := c.newRequest(method, path, rdr, contentType)
	if err != nil {
		return err
	}
	resp, err := c.HTTP.Do(req)
	if err != nil {
		return fmt.Errorf("cannot connect to DockerDroid engine at %s: %w", c.endpointDescription(), err)
	}
	if resp.StatusCode < 200 || resp.StatusCode >= 300 {
		return decodeAPIError(resp)
	}
	defer resp.Body.Close()
	if out == nil {
		_, _ = io.Copy(io.Discard, resp.Body)
		return nil
	}
	if err := json.NewDecoder(resp.Body).Decode(out); err != nil {
		if err == io.EOF {
			return nil
		}
		return fmt.Errorf("decode response: %w", err)
	}
	return nil
}

func (c *Client) endpointDescription() string {
	if c.UnixPath != "" {
		return "unix://" + c.UnixPath
	}
	return c.BaseURL
}

func (c *Client) doRaw(method, path, contentType string, body io.Reader) (*http.Response, error) {
	req, err := c.newRequest(method, path, body, contentType)
	if err != nil {
		return nil, err
	}
	resp, err := c.HTTP.Do(req)
	if err != nil {
		return nil, fmt.Errorf("cannot connect to DockerDroid engine at %s: %w", c.endpointDescription(), err)
	}
	if resp.StatusCode < 200 || resp.StatusCode >= 300 {
		return nil, decodeAPIError(resp)
	}
	return resp, nil
}

// WSConn is a WebSocket connection to an attach endpoint.
type WSConn struct {
	conn *websocket.Conn
}

func (w *WSConn) ReadMessage() (apitypes.WSMessage, error) {
	var msg apitypes.WSMessage
	err := w.conn.ReadJSON(&msg)
	return msg, err
}

func (w *WSConn) Send(msg apitypes.WSMessage) error {
	return w.conn.WriteJSON(msg)
}

func (w *WSConn) Close() error { return w.conn.Close() }

func escapePath(id string) string {
	return url.PathEscape(id)
}

func (c *Client) dialAttach(path string) (*WSConn, error) {
	wsURL := c.WSBaseURL + path
	if c.Token != "" {
		sep := "?"
		if strings.Contains(wsURL, "?") {
			sep = "&"
		}
		wsURL += sep + "token=" + url.QueryEscape(c.Token)
	}
	headers := http.Header{}
	if c.Token != "" {
		headers.Set("Authorization", "Bearer "+c.Token)
	}
	conn, resp, err := c.Dialer.Dial(wsURL, headers)
	if err != nil {
		if resp != nil {
			err = decodeAPIError(resp)
		}
		return nil, err
	}
	return &WSConn{conn: conn}, nil
}

func (c *Client) Ping() error {
	var out map[string]any
	return c.doJSON("GET", "/v1/health", nil, &out)
}

func fail(err error) int {
	if err != nil {
		fmt.Fprintln(os.Stderr, "Error:", err)
	}
	return 1
}
