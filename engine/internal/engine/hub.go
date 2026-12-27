package engine

import (
	"fmt"
	"sync"
)

// Frame is a piece of process output tagged with its source stream.
type Frame struct {
	Stream string
	Data   []byte
}

// OutputHub buffers recent output and fans it out to attached clients.
// History is bounded so reconnecting terminals get recent context without
// unbounded memory growth.
type OutputHub struct {
	mu       sync.Mutex
	history  []Frame
	histSize int
	maxBytes int
	subs     map[*Subscription]struct{}
	closed   bool
	exitCode int
	done     chan struct{}
}

type Subscription struct {
	C      chan Frame
	closed bool
}

func NewOutputHub() *OutputHub {
	return &OutputHub{
		maxBytes: 512 * 1024,
		subs:     map[*Subscription]struct{}{},
		done:     make(chan struct{}),
	}
}

func (h *OutputHub) Write(stream string, data []byte) {
	if len(data) == 0 {
		return
	}
	cp := append([]byte(nil), data...)
	frame := Frame{Stream: stream, Data: cp}
	h.mu.Lock()
	if h.closed {
		h.mu.Unlock()
		return
	}
	h.history = append(h.history, frame)
	h.histSize += len(cp)
	for h.histSize > h.maxBytes && len(h.history) > 0 {
		h.histSize -= len(h.history[0].Data)
		h.history[0].Data = nil
		h.history = h.history[1:]
	}
	for sub := range h.subs {
		select {
		case sub.C <- frame:
		default:
			// A slow client is disconnected; it can reconnect and replay
			// from bounded history.
			delete(h.subs, sub)
			if !sub.closed {
				sub.closed = true
				close(sub.C)
			}
		}
	}
	h.mu.Unlock()
}

func (h *OutputHub) Close(exitCode int) {
	h.mu.Lock()
	if h.closed {
		h.mu.Unlock()
		return
	}
	h.closed = true
	h.exitCode = exitCode
	for sub := range h.subs {
		if !sub.closed {
			sub.closed = true
			close(sub.C)
		}
	}
	h.subs = map[*Subscription]struct{}{}
	close(h.done)
	h.mu.Unlock()
}

// Subscribe returns a snapshot of history plus a channel of subsequent frames.
// The channel is closed when the process exits or the subscriber is dropped.
// If the process has already exited, history is still returned along with a
// non-nil error indicating the exit; ExitCode() holds the actual code.
func (h *OutputHub) Subscribe() ([]Frame, *Subscription, error) {
	h.mu.Lock()
	defer h.mu.Unlock()
	if h.closed {
		hist := make([]Frame, len(h.history))
		copy(hist, h.history)
		return hist, nil, fmt.Errorf("process exited with code %d", h.exitCode)
	}
	hist := make([]Frame, len(h.history))
	copy(hist, h.history)
	sub := &Subscription{C: make(chan Frame, 1024)}
	h.subs[sub] = struct{}{}
	return hist, sub, nil
}

func (h *OutputHub) Unsubscribe(sub *Subscription) {
	if sub == nil {
		return
	}
	h.mu.Lock()
	if _, ok := h.subs[sub]; ok {
		delete(h.subs, sub)
		if !sub.closed {
			sub.closed = true
			close(sub.C)
		}
	}
	h.mu.Unlock()
}

func (h *OutputHub) Done() <-chan struct{} { return h.done }

func (h *OutputHub) ExitCode() int {
	h.mu.Lock()
	defer h.mu.Unlock()
	return h.exitCode
}

func (h *OutputHub) IsClosed() bool {
	h.mu.Lock()
	defer h.mu.Unlock()
	return h.closed
}
