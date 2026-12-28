package main

import (
	"context"
	"io"
	"net"
	"net/netip"
	"slices"
	"sync"
	"time"

	"lunanet/wg"
)

func (pr *profile) idleFor(id string) time.Duration {
	if pr.Route == id {
		return 0
	}
	return time.Duration(pr.OnDemand[id]) * time.Minute
}

type demandChange struct {
	Time           int64
	Action, Reason string
	Minutes        int
}

type demandStatus struct {
	Users     int
	IdleUntil int64
	Reasons   []string
	History   []demandChange
}

// Protected by link.mu. One worker owns both startup and teardown so two
// instances can never use the same WireGuard identity during an idle race.
type wireLifecycle struct {
	idle                 time.Duration
	unusedSince, retryAt time.Time
	users                int
	reasons              map[string]int
	first                string
	history              []demandChange
	wake, ready          chan struct{}
	cancelStart          context.CancelFunc
}

func newWireLifecycle(idle time.Duration) *wireLifecycle {
	return &wireLifecycle{idle: idle, wake: make(chan struct{}, 1), ready: make(chan struct{}), reasons: make(map[string]int)}
}

func (d *wireLifecycle) signal() {
	select {
	case d.wake <- struct{}{}:
	default:
	}
}

// Caller holds l.mu.
func (l *link) onDemand() bool {
	return l.life != nil && l.life.idle > 0
}

func (l *link) updateWire(route connection, idle time.Duration) {
	l.mu.Lock()
	defer l.mu.Unlock()
	d := l.life
	l.cfg = route
	if d.idle == idle {
		return
	}
	if d.idle == 0 {
		d.unusedSince = time.Now()
	}
	d.idle = idle
	d.retryAt = time.Time{}
	l.failed = false
	d.cancelUnusedStart()
	d.signal()
}

func (d *wireLifecycle) cancelUnusedStart() {
	if d.idle > 0 && d.users == 0 && d.cancelStart != nil {
		d.cancelStart()
		d.cancelStart = nil
	}
}

func (d *wireLifecycle) note(action, reason string, minutes int) {
	d.history = append(d.history, demandChange{time.Now().UnixMilli(), action, reason, minutes})
	if len(d.history) > 12 {
		d.history = slices.Delete(d.history, 0, 1)
	}
}

func (d *wireLifecycle) status(h *health, running bool) {
	if d.idle == 0 {
		return
	}
	s := &demandStatus{Users: d.users}
	for reason := range d.reasons {
		s.Reasons = append(s.Reasons, reason)
	}
	slices.Sort(s.Reasons)
	s.Reasons = s.Reasons[:min(5, len(s.Reasons))]
	s.History = slices.Clone(d.history)
	slices.Reverse(s.History)
	if !running {
		if time.Now().Before(d.retryAt) {
			h.State = "StartFailed"
		} else if d.users == 0 {
			h.State = "Sleeping"
		}
	} else if d.users == 0 {
		s.IdleUntil = d.unusedSince.Add(d.idle).UnixMilli()
	}
	h.Demand = s
}

func startWire(ctx context.Context, cfg wg.Config) (wirePath, error) {
	w, err := wg.New(ctx, cfg)
	if err != nil {
		return nil, err
	}
	return w, nil
}

func (l *link) runWire(start func(context.Context, wg.Config) (wirePath, error)) {
	defer close(l.done)
	d := l.life
	for l.ctx.Err() == nil {
		l.mu.Lock()
		var deadline time.Time
		switch {
		case l.wire != nil && d.idle > 0 && d.users == 0:
			deadline = d.unusedSince.Add(d.idle)
			if !time.Now().Before(deadline) {
				old := l.wire
				l.wire = nil
				d.ready = make(chan struct{})
				d.note("sleep", "", int(d.idle/time.Minute))
				l.mu.Unlock()
				old.Close()
				continue
			}
		case l.wire == nil && (d.idle == 0 || d.users > 0):
			deadline = d.retryAt
			if !time.Now().Before(deadline) {
				reason := d.first
				ctx, cancel := context.WithTimeout(l.ctx, 30*time.Second)
				d.cancelStart = cancel
				l.mu.Unlock()
				w, err := start(ctx, l.conf)
				cancel()
				l.finishStart(w, err, reason)
				continue
			}
		}
		l.mu.Unlock()
		var timer *time.Timer
		var alarm <-chan time.Time
		if !deadline.IsZero() {
			timer = time.NewTimer(time.Until(deadline))
			alarm = timer.C
		}
		select {
		case <-d.wake:
		case <-alarm:
		case <-l.ctx.Done():
		}
		if timer != nil {
			timer.Stop()
		}
	}
}

func (l *link) finishStart(w wirePath, err error, reason string) {
	l.mu.Lock()
	d := l.life
	// A new caller may have arrived while a canceled startup wound down.
	// Leave its ready channel open for the next attempt.
	if l.ctx.Err() != nil || d.cancelStart == nil {
		l.mu.Unlock()
		if w != nil {
			w.Close()
		}
		return
	}
	d.cancelStart = nil
	close(d.ready)
	l.failed = err != nil
	if err != nil {
		d.ready = make(chan struct{})
		retry := 15 * time.Second
		if d.idle > 0 {
			retry = 3 * time.Second
			d.note("failure", reason, 0)
		}
		d.retryAt = time.Now().Add(retry)
	} else {
		l.wire = w
		l.since = time.Now()
		d.retryAt = time.Time{}
		d.unusedSince = l.since
		if d.idle == 0 || reason == "" {
			d.note("always", "", 0)
		} else {
			d.note("start", reason, 0)
		}
	}
	l.mu.Unlock()
}

type wireLease struct {
	net.Conn
	once   sync.Once
	l      *link
	reason string
}

// Meter a socket at the tunnel boundary so DNS, downloads and checks
// contribute to the same load as forwarded app connections.
func (c *wireLease) Read(p []byte) (int, error) {
	n, err := c.Conn.Read(p)
	c.l.quality.transfer(n, false)
	return n, err
}

func (c *wireLease) Write(p []byte) (int, error) {
	n, err := c.Conn.Write(p)
	c.l.quality.transfer(n, true)
	return n, err
}

func (c *wireLease) CloseWrite() error {
	if half, ok := c.Conn.(interface{ CloseWrite() error }); ok {
		return half.CloseWrite()
	}
	return io.ErrClosedPipe
}

func (c *wireLease) Close() (err error) {
	c.once.Do(func() {
		if c.Conn != nil {
			err = c.Conn.Close()
		}
		if c.l.life != nil {
			c.l.release(c.reason)
		}
	})
	return err
}

func (l *link) release(reason string) {
	l.mu.Lock()
	defer l.mu.Unlock()
	d := l.life
	d.users--
	d.reasons[reason]--
	if d.reasons[reason] == 0 {
		delete(d.reasons, reason)
	}
	if d.users == 0 {
		d.unusedSince = time.Now()
		d.first = ""
		d.cancelUnusedStart()
		if d.idle > 0 {
			d.signal()
		}
	}
}

// Count pending opens as well as connected sockets, including while always
// connected. Switching to on demand must preserve existing streams.
func (l *link) reserve(ctx context.Context, ip netip.Addr, origin socketOrigin) (wirePath, *wireLease, bool) {
	l.mu.Lock()
	d := l.life
	reason := origin.reason
	if reason == "" {
		reason = "traffic"
	}
	w := l.wire
	demand := d.idle > 0
	// A chain reserves its parent before resolving the next endpoint.
	// It can wait for an always-on client that is still starting.
	if l.ctx.Err() != nil || ctx.Err() != nil || w == nil && (time.Now().Before(d.retryAt) || ip.IsValid() && (!demand || !l.configuredFor(ip))) {
		l.mu.Unlock()
		return nil, nil, false
	}
	var wakeName string
	if d.users == 0 && w == nil {
		wakeName = l.cfg.Name
		if wakeName == "" {
			wakeName = l.cfg.ID
		}
		d.first = reason
		d.signal()
	}
	d.users++
	d.reasons[reason]++
	ready := d.ready
	l.mu.Unlock()
	if w == nil {
		if wakeName != "" && origin.event != nil {
			origin.event.noteWake(wakeName)
		}
		select {
		case <-ctx.Done():
		case <-l.ctx.Done():
		case <-ready:
			l.mu.RLock()
			w = l.wire
			l.mu.RUnlock()
		}
		if w == nil {
			l.release(reason)
			return nil, nil, false
		}
	}
	return w, &wireLease{l: l, reason: reason}, demand
}

// Named routes and resolvers can be checked before starting the client.
// A simulated link without a configuration has no address evidence.
func (l *link) covers(ip netip.Addr) bool {
	return l == nil || l.life == nil || !ip.IsValid() || l.configuredFor(ip)
}

func (l *link) configuredFor(ip netip.Addr) bool {
	return slices.ContainsFunc(l.deviceIPs, func(a netip.Addr) bool { return a.Is4() == ip.Is4() }) &&
		slices.ContainsFunc(l.deviceRoutes, func(p netip.Prefix) bool { return p.Contains(ip) })
}

// Opening an unconnected UDP path does not prove that the peer can receive
// it. Wait inside the original attempt budget, before sending any app data.
func (l *link) waitForPeer(ctx context.Context, w wirePath, ip netip.Addr) error {
	if !w.Allows(ip) {
		return errOffline
	}
	if l.wireReady(w, ip) {
		return nil
	}
	w.RequestHandshake(ip)
	timer := time.NewTicker(50 * time.Millisecond)
	defer timer.Stop()
	for {
		select {
		case <-ctx.Done():
			return ctx.Err()
		case <-timer.C:
			if l.wireReady(w, ip) {
				return nil
			}
		}
	}
}
