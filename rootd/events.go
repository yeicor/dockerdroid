package main

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"sort"
	"strconv"
	"strings"
	"time"
)

const (
	defaultEventsWindow  = 2 * time.Hour
	maxEventsWindow      = 7 * 24 * time.Hour
	defaultEventsLimit   = 150
	maxEventsLimit       = 500
	maxEventsBodyBytes   = 4 * 1024 * 1024
	eventsRequestTimeout = 8 * time.Second
)

type dockerEvent struct {
	Type       string            `json:"type"`
	Action     string            `json:"action"`
	ActorID    string            `json:"actorId"`
	ActorName  string            `json:"actorName"`
	Image      string            `json:"image"`
	Scope      string            `json:"scope,omitempty"`
	Time       int64             `json:"time"`
	TimeNano   int64             `json:"timeNano"`
	Attributes map[string]string `json:"attributes,omitempty"`
}

type dockerEventWire struct {
	Type     string `json:"Type"`
	Action   string `json:"Action"`
	Status   string `json:"status"`
	Scope    string `json:"scope"`
	Time     int64  `json:"time"`
	TimeNano int64  `json:"timeNano"`
	Actor    struct {
		ID         string            `json:"ID"`
		Attributes map[string]string `json:"Attributes"`
	} `json:"Actor"`
}

func (b *bridge) registerEventRoutes(mux *http.ServeMux) {
	mux.HandleFunc("GET /v1/events", b.handleEvents)
}

func parseEventsQuery(q url.Values, now time.Time) (int64, int, error) {
	until := now.Unix()
	limit := defaultEventsLimit
	if raw := strings.TrimSpace(q.Get("limit")); raw != "" {
		n, err := strconv.Atoi(raw)
		if err != nil || n < 1 || n > maxEventsLimit {
			return 0, 0, fmt.Errorf("limit must be between 1 and %d", maxEventsLimit)
		}
		limit = n
	}
	since := until - int64(defaultEventsWindow/time.Second)
	if raw := strings.TrimSpace(q.Get("since")); raw != "" {
		n, err := strconv.ParseInt(raw, 10, 64)
		if err != nil || n < 0 {
			return 0, 0, fmt.Errorf("since must be a non-negative unix timestamp")
		}
		since = n
	}
	minSince := until - int64(maxEventsWindow/time.Second)
	if since < minSince {
		since = minSince
	}
	if since > until {
		since = until
	}
	return since, limit, nil
}

func mapDockerEvent(raw dockerEventWire) (dockerEvent, bool) {
	eventType := strings.TrimSpace(raw.Type)
	action := strings.TrimSpace(raw.Action)
	if action == "" {
		action = strings.TrimSpace(raw.Status)
	}
	if eventType == "" && action == "" {
		return dockerEvent{}, false
	}
	attrs := map[string]string{}
	for key, value := range raw.Actor.Attributes {
		if value != "" {
			attrs[key] = value
		}
	}
	actorName := attrs["name"]
	if actorName == "" {
		actorName = attrs["container"]
	}
	if actorName == "" {
		actorName = attrs["image"]
	}
	image := attrs["image"]
	if image == "" && eventType == "image" {
		image = attrs["name"]
	}
	// Keep only a small, useful set of attributes in the bridge response so
	// event payloads cannot carry arbitrary container labels to the client.
	kept := map[string]string{}
	for _, key := range []string{
		"name",
		"image",
		"exitCode",
		"signal",
		"type",
		"execID",
		"container",
		"com.docker.compose.project",
		"com.docker.compose.service",
	} {
		if value := attrs[key]; value != "" {
			kept[key] = value
		}
	}
	if len(kept) == 0 {
		kept = nil
	}
	timeNano := raw.TimeNano
	if timeNano <= 0 && raw.Time > 0 {
		timeNano = raw.Time * int64(time.Second)
	}
	return dockerEvent{
		Type:       eventType,
		Action:     action,
		ActorID:    raw.Actor.ID,
		ActorName:  actorName,
		Image:      image,
		Scope:      raw.Scope,
		Time:       raw.Time,
		TimeNano:   timeNano,
		Attributes: kept,
	}, true
}

// parseDockerEvents decodes Docker's newline-delimited /events stream, keeps at
// most the newest limit events, and returns them newest first.
func parseDockerEvents(r io.Reader, limit int) ([]dockerEvent, error) {
	if limit < 1 {
		limit = defaultEventsLimit
	}
	if limit > maxEventsLimit {
		limit = maxEventsLimit
	}
	dec := json.NewDecoder(r)
	events := make([]dockerEvent, 0, limit)
	for {
		var raw dockerEventWire
		if err := dec.Decode(&raw); err != nil {
			if errors.Is(err, io.EOF) {
				break
			}
			if len(events) > 0 {
				break
			}
			return nil, err
		}
		event, ok := mapDockerEvent(raw)
		if !ok {
			continue
		}
		events = append(events, event)
		if len(events) > limit {
			copy(events, events[len(events)-limit:])
			events = events[:limit]
		}
	}
	sort.SliceStable(events, func(i, j int) bool {
		if events[i].TimeNano != events[j].TimeNano {
			return events[i].TimeNano > events[j].TimeNano
		}
		if events[i].Time != events[j].Time {
			return events[i].Time > events[j].Time
		}
		return false
	})
	return events, nil
}

func (b *bridge) handleEvents(w http.ResponseWriter, r *http.Request) {
	now := time.Now()
	since, limit, err := parseEventsQuery(r.URL.Query(), now)
	if err != nil {
		writeErr(w, http.StatusBadRequest, err.Error())
		return
	}
	until := now.Unix()
	q := url.Values{}
	q.Set("since", strconv.FormatInt(since, 10))
	q.Set("until", strconv.FormatInt(until, 10))
	ctx, cancel := context.WithTimeout(r.Context(), eventsRequestTimeout)
	defer cancel()
	resp, err := b.d.doRaw(ctx, "GET", "/events?"+q.Encode(), nil, nil)
	if err != nil {
		writeDockerErr(w, err)
		return
	}
	defer resp.Body.Close()
	if resp.StatusCode < 200 || resp.StatusCode >= 300 {
		data, _ := io.ReadAll(io.LimitReader(resp.Body, 4096))
		writeDockerErr(w, &dockerStatusError{
			Status:  resp.StatusCode,
			Message: dockerErrorMessage(data, resp.StatusCode),
		})
		return
	}
	events, err := parseDockerEvents(io.LimitReader(resp.Body, maxEventsBodyBytes), limit)
	if err != nil {
		if len(events) == 0 {
			writeErr(w, http.StatusBadGateway, "read Docker events: "+err.Error())
			return
		}
	}
	if events == nil {
		events = []dockerEvent{}
	}
	writeJSON(w, http.StatusOK, map[string]any{
		"events": events,
		"since":  since,
		"until":  until,
	})
}
