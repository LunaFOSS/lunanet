package main

import (
	"errors"
	"io"
	"maps"
	"net"
	"net/netip"
	"strconv"
	"sync"
	"sync/atomic"
	"time"

	"golang.org/x/sys/unix"
	"lunanet/tailnet"
)

type ledger struct {
	mu         sync.Mutex
	active     map[*tracked]bool
	lookups    map[*event]string
	finished   []map[string]any
	traces     []finishedTrace
	count      uint64
	limitKiB   atomic.Int32
	chunkQueue chan *chunkWrite
	queued     int
	drained    chan struct{}
}
type event struct {
	quality        *qualityWindow
	udpAssignments *serverAssignments
	flowPreview
	sentPart, receivedPart streamPart
	trace                  *packetTrace
	book                   *ledger
	id                     string
	p                      packet
	d                      decision
	src                    uint16
	details                map[string]any
	since                  time.Time
	tunnel                 connection
	up, down               int64
	reason                 string
	failure                string
	ticket                 *dnsTicket
	approvalEpoch          uint64
	temporaryID            string
	onceAllowed            bool
}
type tracked struct {
	net.Conn
	*event
	once          sync.Once
	ioMu          sync.RWMutex
	operator, asn string
	country       string // only the serialized control loop updates the cached match
}

// Report only recognized socket errors. A private address inside a VPN
// isn't a local network request by Luna Net on the underlying network.
func (env network) directFailure(route string, dst netip.Addr, err error) string {
	if route != "direct" && route != "lan" {
		return ""
	}
	var detail string
	var netErr net.Error
	switch {
	case errors.Is(err, unix.EACCES), errors.Is(err, unix.EPERM):
		detail = "Android denied access."
	case errors.As(err, &netErr) && netErr.Timeout():
		detail = "The connection timed out."
	case errors.Is(err, unix.ENETUNREACH), errors.Is(err, unix.EHOSTUNREACH):
		detail = "The destination was unreachable."
	case errors.Is(err, unix.ECONNREFUSED):
		return "The destination refused the connection."
	default:
		return ""
	}
	if env.LocalAccessDenied && local(dst) {
		detail += " Luna Net didn’t have the Nearby devices permission for local network access."
	}
	return detail
}

// Record a stable reason, never an upstream error string that could contain
// credentials, internal paths or details about an unrelated peer.
func (p packet) dialFailure(c connection, err error) string {
	if c.ID == "direct" || c.ID == "lan" {
		if why := p.directFailure(c.ID, p.destination(), err); why != "" {
			return why
		}
		return "The direct connection failed."
	}
	var netErr net.Error
	switch {
	case errors.Is(err, tailnet.ErrNoRoute):
		return "Tailscale has no route to this address."
	case errors.Is(err, tailnet.ErrRouteNotReady):
		return "The Tailscale route isn’t ready yet."
	case errors.Is(err, tailnet.ErrUnavailable), errors.Is(err, errOffline):
		if c.Kind == "tail" {
			return "The Tailscale network isn’t connected."
		}
		return "The connection isn’t available."
	case errors.As(err, &netErr) && netErr.Timeout():
		return "The connection timed out."
	case errors.Is(err, unix.ECONNREFUSED):
		return "The destination refused the connection."
	case errors.Is(err, unix.ENETUNREACH), errors.Is(err, unix.EHOSTUNREACH):
		return "The destination was unreachable."
	}
	if c.Kind == "tail" {
		return "Tailscale couldn’t reach this destination."
	}
	return "The connection failed."
}

func (b *ledger) start(p packet, src uint16, d decision) *event {
	b.mu.Lock()
	b.count++
	n := b.count
	limit := int(b.limitKiB.Load())
	if limit == 0 {
		limit = 4
	}
	b.mu.Unlock()
	now := time.Now()
	return &event{
		book: b, flowPreview: flowPreview{limit: captureLimit(limit)}, p: p, d: d, src: src, since: now,
		id:     strconv.FormatInt(now.UnixNano(), 36) + "-" + strconv.FormatUint(n, 36),
		reason: d.Reason, tunnel: connection{ID: d.Route},
		details: map[string]any{"limitKiB": limit},
	}
}

func (e *event) routed(c connection, fallback bool) {
	e.tunnel = connection{ID: c.ID, Name: c.Name, Provider: c.Provider}
	kind := c.Kind
	if c.ID == "direct" || c.ID == "lan" {
		kind = c.ID
	}
	if kind != "" {
		e.details["kind"] = kind
	}
	if fallback {
		e.details["backupUsed"] = true
		if !e.d.directSkipped {
			e.reason += " · Failover"
		}
	}
}
func (e *event) track(c net.Conn) *tracked {
	e.details["openMs"] = time.Since(e.since).Milliseconds()
	t := &tracked{Conn: c, event: e, country: e.d.log.country, operator: e.d.log.operator, asn: e.d.log.asn}
	if t.operator == "" {
		t.operator, t.asn = e.p.operator, e.p.asn
	}
	b := e.book
	b.mu.Lock()
	defer b.mu.Unlock()
	if b.active == nil {
		b.active = map[*tracked]bool{}
	}
	b.active[t] = true
	return t
}
func (e *event) record(status string) map[string]any {
	p := e.p
	visibility := "unknown"
	if p.Domain != "" {
		visibility = "inferred"
		if p.Query {
			visibility = "query"
		}
	}
	rule := e.d.Rule
	if p.Query && rule == "" {
		rule = e.d.DNSRule
	}
	row := map[string]any{"id": e.id, "time": e.since.UnixMilli(), "duration": time.Since(e.since).Milliseconds(),
		"app": p.App, "network": p.Network, "ssid": p.SSID, "background": p.Background, "ip": p.IP.String(), "domain": p.Domain,
		"visibility": visibility, "sourcePort": e.src, "destPort": p.Port, "protocol": p.Protocol, "route": e.tunnel.ID,
		"tunnel": e.tunnel.Name, "provider": e.tunnel.Provider, "rule": rule, "list": e.d.List, "reason": e.reason,
		"status": status, "dns": p.Query, "up": e.up, "down": e.down}
	if p.ScreenOn != nil {
		row["screenOn"] = *p.ScreenOn
	}
	if status == "failed" && e.failure != "" {
		row["failure"] = e.failure
	}
	// JNI serializes each snapshot after dropping the ledger lock. Timing
	// fields can still arrive while a previous active row is being serialized.
	if status == "active" {
		row["details"] = maps.Clone(e.details)
	} else {
		row["details"] = e.details
	}
	e.streamSnapshot(row["details"].(map[string]any))
	if len(e.sent)+len(e.received) != 0 {
		row["hasPayload"] = true
		if status != "active" {
			e.attach(row)
		}
	}
	e.enrichLog(row)
	if status == "active" && e.trace != nil {
		e.trace.snapshot(row, false)
	}
	return row
}
func (e *event) finish(status string) map[string]any {
	row := e.record(status)
	size := len(e.sent) + len(e.received)
	if e.trace != nil {
		// A DNS answer or TCP reset can reach the interface after the
		// upstream operation completes. Freeze the trace on the next poll.
		size += e.trace.retire()
		e.book.traces = append(e.book.traces, finishedTrace{e.trace, row})
	}
	e.book.enqueue(row, size)
	return row
}
func (e *event) end(status string) {
	e.book.mu.Lock()
	defer e.book.mu.Unlock()
	e.finish(status)
}
func (t *tracked) Read(p []byte) (int, error) {
	t.ioMu.RLock()
	defer t.ioMu.RUnlock()
	n, err := t.Conn.Read(p)
	t.quality.transfer(n, false)
	t.book.mu.Lock()
	if t.book.active[t] {
		if n > 0 && t.down == 0 {
			t.details["firstReceivedMs"] = time.Since(t.since).Milliseconds()
			if t.udpAssignments != nil {
				choice, _ := t.details["serverChoice"].(*serverChoice)
				t.udpAssignments.record(t.p, t.tunnel.ID, choice, time.Now())
				t.udpAssignments = nil
			}
		}
		t.captureStream(p[:n], false)
		t.down += int64(n)
		t.checkUDP(err)
	}
	t.book.mu.Unlock()
	return n, err
}
func (t *tracked) Write(p []byte) (int, error) {
	t.ioMu.RLock()
	defer t.ioMu.RUnlock()
	n, err := t.Conn.Write(p)
	t.quality.transfer(n, true)
	t.book.mu.Lock()
	if t.book.active[t] {
		if n > 0 && t.up == 0 {
			t.details["firstSentMs"] = time.Since(t.since).Milliseconds()
		}
		t.captureStream(p[:n], true)
		t.up += int64(n)
		t.checkUDP(err)
	}
	t.book.mu.Unlock()
	return n, err
}

// UDP can open successfully and fail on the first send or receive.
// Called under the ledger lock. A quiet UDP flow can expire normally.
func (t *tracked) checkUDP(err error) {
	if err == nil || t.p.Protocol != "udp" || t.down != 0 || t.failure != "" {
		return
	}
	var netErr net.Error
	if errors.As(err, &netErr) && netErr.Timeout() {
		return
	}
	t.failure = t.p.directFailure(t.tunnel.ID, t.p.IP, err)
}
func (t *tracked) CloseWrite() error {
	if c, ok := t.Conn.(interface{ CloseWrite() error }); ok {
		return c.CloseWrite()
	}
	return io.ErrClosedPipe
}
func (t *tracked) Close() error {
	var err error
	t.once.Do(func() {
		// Unblock the relay first, then include the final in-flight reads
		// and writes in the record before handing its buffers to Android.
		err = t.Conn.Close()
		t.ioMu.Lock()
		defer t.ioMu.Unlock()
		t.book.mu.Lock()
		delete(t.book.active, t)
		if t.failure != "" {
			t.finish("failed")
		} else {
			t.finish("closed")
		}
		t.book.mu.Unlock()
	})
	return err
}
func (b *ledger) poll() []map[string]any {
	b.mu.Lock()
	defer b.mu.Unlock()
	for _, finished := range b.traces {
		finished.trace.snapshot(finished.row, true)
	}
	b.traces = nil
	out := b.finished
	b.finished = nil
	for t := range b.active {
		out = append(out, t.record("active"))
	}
	for e, kind := range b.lookups {
		row := e.record("active")
		row["dnsType"], row["dnsResult"] = kind, "PENDING"
		out = append(out, row)
	}
	b.queued = 0
	if b.drained != nil {
		close(b.drained)
		b.drained = nil
	}
	return out
}

func (b *ledger) recheck(r *router, all bool) {
	b.mu.Lock()
	rows := make([]*tracked, 0, len(b.active))
	for t := range b.active {
		rows = append(rows, t)
	}
	b.mu.Unlock()

	r.mu.RLock()
	phase := r.conf.Profile.usesPhase
	device := r.conf.Profile.usesDevice
	r.mu.RUnlock()
	var state deviceState
	if !all && device && len(rows) != 0 {
		state = r.readDevice()
	}
	for _, t := range rows {
		if all {
			t.Close()
			continue
		}
		p := t.p
		if phase && p.source.IsValid() {
			owner := r.owner(p, netip.AddrPortFrom(p.source, t.src))
			if owner.App != "" && owner.App != p.App {
				t.Close()
				continue
			}
			if owner.App != "" && owner.Background != nil {
				p.Background = owner.Background
			}
		}
		r.mu.RLock()
		p.network = r.conf.Env
		if device {
			p.deviceState = state
		}
		p.TunnelStates = r.tunnelSnapshot()
		p.country = t.country
		p.operator, p.asn = t.operator, t.asn
		// A change to conditions or priority can make the opening message
		// necessary even if the website rules themselves haven't changed.
		now := time.Now()
		if !p.inspected && r.conf.Profile.needsWebsite(&p, now) {
			r.mu.RUnlock()
			t.Close()
			continue
		}
		d, _, _ := r.routeDecision(p, now, recheckFlow)
		d = d.currentPath(t.d)
		t.country = d.log.country
		t.operator, t.asn = d.log.operator, d.log.asn
		// A monitored app may need the same lookup even if no regular
		// rule used it. Keep the result until the database changes.
		if t.operator == "" && d.Route != "block" && r.conf.Profile.Interactive.modeFor(p.App) != "" {
			p.operator, p.asn, _ = p.networkOwner(r.host)
			t.operator, t.asn = p.operator, p.asn
		}
		allowed := false
		if d.Route != "block" && d.Route == t.d.Route && d.sameDevice(t.d) && r.stillApproved(t.event, p, d) && (d.Fallback == t.d.Fallback ||
			d.tailBackup && t.d.tailBackup && t.tunnel.ID == d.Route) {
			for _, candidate := range r.routeAttempts(p, d, false) {
				if candidate.id == t.tunnel.ID {
					allowed = true
					break
				}
			}
		}
		r.mu.RUnlock()
		if !allowed {
			t.Close()
		}
	}
}
