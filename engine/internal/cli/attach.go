package cli

import (
	"encoding/base64"
	"fmt"
	"io"
	"os"
	"os/signal"
	"strings"
	"syscall"

	"golang.org/x/term"

	"dockerdroid/engine/internal/apitypes"
)

type attachOptions struct {
	Interactive bool
	Tty         bool
	Stdin       *os.File
	Stdout      io.Writer
	Stderr      io.Writer
	ContainerID string // if set, forwarded signals target this container
}

// attachStream connects to a WebSocket attach endpoint, proxies input/output
// and returns the process exit code.
func (c *Client) attachStream(path string, opts attachOptions) (int, error) {
	if opts.Stdin == nil {
		opts.Stdin = os.Stdin
	}
	if opts.Stdout == nil {
		opts.Stdout = os.Stdout
	}
	if opts.Stderr == nil {
		opts.Stderr = os.Stderr
	}
	conn, err := c.dialAttach(path)
	if err != nil {
		return 1, err
	}
	defer conn.Close()

	stdinFD := int(opts.Stdin.Fd())
	raw := false
	if opts.Tty && opts.Interactive && term.IsTerminal(stdinFD) {
		if oldState, err := term.MakeRaw(stdinFD); err == nil {
			raw = true
			defer term.Restore(stdinFD, oldState)
		}
	}
	sendResize := func() {
		if !opts.Tty {
			return
		}
		if cols, rows, err := term.GetSize(stdinFD); err == nil && cols > 0 && rows > 0 {
			_ = conn.Send(apitypes.WSMessage{Type: "resize", Cols: cols, Rows: rows})
		}
	}
	if opts.Tty {
		sendResize()
	}

	winch := make(chan os.Signal, 4)
	signal.Notify(winch, syscall.SIGWINCH)
	defer signal.Stop(winch)
	sigCh := make(chan os.Signal, 4)
	signal.Notify(sigCh, syscall.SIGINT, syscall.SIGTERM)
	defer signal.Stop(sigCh)
	done := make(chan struct{})
	defer close(done)
	go func() {
		for {
			select {
			case <-done:
				return
			case <-winch:
				sendResize()
			case sig := <-sigCh:
				if opts.ContainerID == "" {
					continue
				}
				sigName := "TERM"
				if sig == syscall.SIGINT {
					sigName = "INT"
				}
				_ = c.doJSON("POST", "/v1/containers/"+escapePath(opts.ContainerID)+"/kill?signal="+sigName, nil, nil)
			}
		}
	}()

	if opts.Interactive {
		go func() {
			buf := make([]byte, 4096)
			for {
				n, err := opts.Stdin.Read(buf)
				if n > 0 {
					_ = conn.Send(apitypes.WSMessage{
						Type: "input",
						Data: base64.StdEncoding.EncodeToString(buf[:n]),
					})
				}
				if err != nil {
					return
				}
			}
		}()
	}

	_ = raw
	for {
		msg, err := conn.ReadMessage()
		if err != nil {
			if strings.Contains(err.Error(), "websocket: close") {
				return 1, fmt.Errorf("attach connection closed before container reported an exit code")
			}
			return 1, fmt.Errorf("attach connection failed: %w", err)
		}
		switch msg.Type {
		case "data":
			data, derr := base64.StdEncoding.DecodeString(msg.Data)
			if derr != nil || len(data) == 0 {
				continue
			}
			w := opts.Stdout
			if msg.Stream == "stderr" && !opts.Tty {
				w = opts.Stderr
			}
			if _, werr := w.Write(data); werr != nil {
				return 1, werr
			}
		case "exit":
			return msg.Code, nil
		case "error":
			return 1, fmt.Errorf("%s", msg.Message)
		}
	}
}
