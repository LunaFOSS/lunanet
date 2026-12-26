package main

import (
	"bytes"
	"context"
	"errors"
	"math"
)

// The limit is fixed when the event starts. A settings change never discards
// the prefix already being collected for an open connection.
type previewOptions struct {
	LimitKiB int
}

func (o previewOptions) validate() error {
	// KiB is stored in an atomic Int32, then converted to bytes per flow.
	if o.LimitKiB >= -1 && o.LimitKiB <= min(math.MaxInt32, math.MaxInt>>10) {
		return nil
	}
	return errors.New("Unsupported capture size")
}

// Zero is the omitted JSON value and always keeps the small default.
func captureLimit(kib int) int {
	if kib == -1 {
		return math.MaxInt
	}
	if kib == 0 {
		return 4 << 10
	}
	return kib << 10
}

func (b *ledger) setPreview(o previewOptions) {
	b.limitKiB.Store(int32(o.LimitKiB))
}

type flowPreview struct {
	limit          int
	sent, received []byte
}

// Never hold a reference to a relay buffer, and don't preallocate the full
// allowance on a short request. Only the actual number of forwarded bytes
// may enter the captured prefix.
func (p *flowPreview) append(dst, data []byte) []byte {
	return appendBounded(dst, data, p.limit)
}

func appendBounded(dst, data []byte, limit int) []byte {
	n := min(limit-len(dst), len(data))
	if n == 0 {
		return dst
	}
	if need := len(dst) + n; need > cap(dst) {
		next := make([]byte, len(dst), min(limit, max(need, 2*cap(dst))))
		copy(next, dst)
		dst = next
	}
	return append(dst, data[:n]...)
}

// encoding/json encodes byte slices as base64. Finished records own immutable
// slices, so no extra copy is needed there.
func (p *flowPreview) attach(row map[string]any) {
	if len(p.sent) != 0 {
		row["sentPreview"] = p.sent
	}
	if len(p.received) != 0 {
		row["receivedPreview"] = p.received
	}
}

func (b *ledger) capture(id string) map[string]any {
	b.mu.Lock()
	defer b.mu.Unlock()
	out := make(map[string]any)
	// A live viewer requests just this connection. Take a snapshot
	// before returning control to the relay.
	copyBytes := func(e *event) {
		e.streamSnapshot(out)
		p := flowPreview{sent: bytes.Clone(e.sent), received: bytes.Clone(e.received)}
		p.attach(out)
		if e.trace != nil {
			e.trace.copyPCAP(out)
		}
	}
	for t := range b.active {
		if t.id == id {
			copyBytes(t.event)
			return out
		}
	}
	for e := range b.lookups {
		if e.id == id {
			copyBytes(e)
			return out
		}
	}
	return out
}

const (
	// These thresholds schedule delivery. They never evict an event or
	// truncate a payload because other connections used the network.
	pageBytes   = 1 << 20
	backlog     = 8 * pageBytes
	rowEstimate = 1024
)

// Overlapping rules can add more label data than the rest of a short event.
func eventEstimate(row map[string]any) int {
	size := rowEstimate
	info, _ := row["details"].(map[string]any)
	names, _ := info["matches"].([]string)
	for _, name := range names {
		size += len(name) + 3
	}
	return size
}

func (b *ledger) enqueue(row map[string]any, payloadBytes int) {
	b.finished = append(b.finished, row)
	previous := b.queued
	b.queued += eventEstimate(row) + payloadBytes
	if previous < pageBytes && b.queued >= pageBytes {
		// Under heavy traffic, wake Android's poller before its next tick.
		// No user data is sent in this callback.
		go func() { _ = platform(map[string]string{"op": "activity"}, nil) }()
	}
	if b.queued >= backlog && b.drained == nil {
		b.drained = make(chan struct{})
	}
}

// A stalled consumer exerts backpressure only on new work. Existing sessions
// can always complete. Never wait holding the router lock or a ledger lock,
// and allow Stop and network transitions to interrupt the wait.
func (b *ledger) room(ctx context.Context) bool {
	for {
		b.mu.Lock()
		drained := b.drained
		b.mu.Unlock()
		if drained == nil {
			return true
		}
		select {
		case <-ctx.Done():
			return false
		case <-drained:
		}
	}
}

// Only the JNI control loop calls this method. Each poll freezes a finite
// snapshot with completed records first. All active rows are a single group
// on the final page, so Android can reconcile the whole active set at once.
func (r *router) beginEvents(snapshot []map[string]any) map[string]any {
	if len(r.pendingEvents) > 0 {
		// A stop or a new poll interrupted an earlier drain. Completed records
		// still need delivery, but only the latest active snapshot is valid.
		old := r.pendingEvents
		for len(old) > 0 && old[len(old)-1]["status"] == "active" {
			old = old[:len(old)-1]
		}
		snapshot = append(old, snapshot...)
	}
	r.pendingEvents = snapshot
	return r.eventPage()
}

func (r *router) eventPage() map[string]any {
	rows := r.pendingEvents
	n, size := 0, 0
	for n < len(rows) && rows[n]["status"] != "active" {
		sent, _ := rows[n]["sentPreview"].([]byte)
		received, _ := rows[n]["receivedPreview"].([]byte)
		pcap, _ := rows[n]["pcap"].([]byte)
		next := size + eventEstimate(rows[n]) + len(sent) + len(received) + len(pcap)
		if n > 0 && next > pageBytes {
			break
		}
		size = next
		n++
	}
	if n < len(rows) && rows[n]["status"] == "active" && (n == 0 || size+(len(rows)-n)*rowEstimate <= pageBytes) {
		n = len(rows)
	}
	// Drop references to previously delivered payloads as Android drains.
	page := make([]map[string]any, n)
	copy(page, rows[:n])
	clear(rows[:n])
	if n == len(rows) {
		r.pendingEvents = nil
	} else {
		r.pendingEvents = rows[n:]
	}
	return map[string]any{"events": page, "moreEvents": len(r.pendingEvents) != 0}
}
