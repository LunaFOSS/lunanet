package main

import (
	"context"
	"errors"
	"net"
	"net/netip"
	"path/filepath"
	"sync"
	"sync/atomic"
	"time"

	"lunanet/tailnet"
	"lunanet/wg"
)

type wirePath interface {
	Allows(netip.Addr) bool
	RequestHandshake(netip.Addr)
	Dial(context.Context, string, string) (net.Conn, error)
	Endpoints() []string
	LastHandshake() time.Time
	PeerHandshake(netip.Addr) (time.Time, netip.Addr)
	Close()
}

type tailPath interface {
	Dial(context.Context, string, string) (net.Conn, error)
	NetworkChanged()
	Status() tailnet.Status
	Close()
}

type link struct {
	parent       *link
	transit      bool
	deviceRoutes []netip.Prefix
	deviceIPs    []netip.Addr
	done         chan struct{}
	cfg          connection
	sourceConfig string // exact server text, even when cfg is a named route
	conf         wg.Config
	ctx          context.Context
	cancel       context.CancelFunc
	mu           sync.RWMutex
	life         *wireLifecycle
	wire         wirePath
	node         tailPath
	failed       bool
	latency      atomic.Int64
	quality      qualityWindow
	confirmed    atomic.Bool
	mapped       atomic.Bool
	since        time.Time
}

type health struct {
	Hops               []hopHealth   `json:",omitempty"`
	Demand             *demandStatus `json:",omitempty"`
	Remembered         int           `json:",omitempty"`
	ID, State          string
	Handshake, Latency int64
	Quality            *tunnelQuality `json:",omitempty"`
	Load               *wireLoad      `json:",omitempty"`
	Endpoints          []string       `json:",omitempty"`
	Tail               *tailnet.Status
}

// Validate the entire selection before replacing any live link.
func prepareLinks(connections []connection, selected []string) (map[string]*link, error) {
	enabled := make(map[string]bool, len(selected))
	for _, id := range selected {
		enabled[id] = true
	}
	active := make(map[string]*link, len(enabled))
	for _, c := range connections {
		if !enabled[c.ID] {
			continue
		}
		if !validID.MatchString(c.ID) || active[c.ID] != nil {
			return nil, errors.New("Invalid identity")
		}
		l := &link{cfg: c, sourceConfig: c.Config}
		if c.Kind == "wg" {
			parsed, err := wg.Parse(c.Config)
			if err != nil {
				return nil, errors.New("Invalid WireGuard configuration")
			}
			l.conf = parsed
			for _, raw := range parsed.Addresses {
				if prefix, err := netip.ParsePrefix(raw); err == nil {
					l.deviceIPs = append(l.deviceIPs, prefix.Addr())
				}
			}
			for _, peer := range parsed.Peers {
				for _, raw := range peer.AllowedIPs {
					if prefix, err := netip.ParsePrefix(raw); err == nil {
						l.deviceRoutes = append(l.deviceRoutes, prefix)
					}
				}
			}
		} else if c.Kind != "tail" || c.Host == "" {
			return nil, errors.New("Invalid connection")
		}
		active[c.ID] = l
	}
	return active, nil
}

// Tailscale handles network changes in place. WireGuard re-resolves its
// endpoints and binds new sockets. Label and group edits affect neither.
func (l *link) reusable(next *link, networkChanged bool) bool {
	if networkChanged && l.cfg.Kind == "wg" {
		return false
	}
	for l != nil && next != nil {
		c := next.cfg
		if c.sourceID() != l.cfg.sourceID() || c.Kind != l.cfg.Kind || next.sourceConfig != l.sourceConfig || c.Host != l.cfg.Host ||
			c.Exit != l.cfg.Exit {
			return false
		}
		l, next = l.parent, next.parent
	}
	return l == nil && next == nil
}

func (l *link) status() health {
	l.mu.RLock()
	defer l.mu.RUnlock()
	h := health{ID: l.cfg.ID, State: "Starting", Latency: l.latency.Load()}
	if l.failed {
		h.State = "Retrying"
	}
	if l.wire != nil || l.life != nil {
		now := time.Now()
		h.Quality = l.quality.snapshot(now)
		load := l.loadLocked(now)
		h.Load = &load
	}
	if l.node != nil {
		t := l.node.Status()
		h.Tail = &t
		h.State = t.State
		if t.State == "Running" && !l.mapped.Load() {
			l.mapped.Store(true)
		}
	} else if l.wire != nil {
		h.Endpoints = l.wire.Endpoints()
		last := l.wire.LastHandshake()
		if !last.IsZero() {
			h.Handshake = last.UnixMilli()
		}
		if recentHandshake(last) {
			h.State = "Handshake"
		} else if last.IsZero() && time.Since(l.since) < 20*time.Second {
			h.State = "Waiting"
		} else {
			h.State = "Unconfirmed"
		}
	}
	if l.life != nil {
		l.life.status(&h, l.wire != nil)
	}
	return h
}

func (l *link) runTail(dir string, host func(any, any) error, claims *tailClaims) {
	defer close(l.done)
	for l.ctx.Err() == nil {
		ctx, cancel := context.WithTimeout(l.ctx, 30*time.Second)
		read := func(key string) ([]byte, error) {
			var b []byte
			err := host(map[string]any{"op": "read", "id": l.cfg.ID, "key": key}, &b)
			return b, err
		}
		write := func(key string, b []byte) error {
			return host(map[string]any{"op": "write", "id": l.cfg.ID, "key": key, "data": b}, nil)
		}
		protect := func(status tailnet.Status) error { return claims.protect(status, write) }
		node, err := tailnet.New(ctx, l.cfg.Host, l.cfg.Exit, read, write, filepath.Join(dir, l.cfg.ID), protect)
		cancel()
		l.mu.Lock()
		l.failed = err != nil
		if l.ctx.Err() != nil {
			l.mu.Unlock()
			if node != nil {
				node.Close()
			}
			return
		}
		if err == nil {
			if node != nil {
				l.node = node
			}
			l.mu.Unlock()
			return
		}
		l.mu.Unlock()
		select {
		case <-l.ctx.Done():
			return
		case <-time.After(15 * time.Second):
		}
	}
}

func (l *link) close() {
	l.cancel()
	<-l.done
	l.mu.Lock()
	w, n := l.wire, l.node
	l.wire = nil
	l.node = nil
	l.mu.Unlock()
	if w != nil {
		w.Close()
	}
	if n != nil {
		n.Close()
	}
}

func closeLinks(links []*link) {
	// Stop pending starts together, then close each nested UDP bind before
	// destroying the network stack that owns it.
	var levels [][]*link
	for _, l := range links {
		l.cancel()
		depth := 0
		for parent := l.parent; parent != nil; parent = parent.parent {
			depth++
		}
		for len(levels) <= depth {
			levels = append(levels, nil)
		}
		levels[depth] = append(levels[depth], l)
	}
	for i := len(levels) - 1; i >= 0; i-- {
		var closing sync.WaitGroup
		for _, l := range levels[i] {
			closing.Go(l.close)
		}
		closing.Wait()
	}
}

func (l *link) dialFor(ctx context.Context, proto string, dst netip.AddrPort, origin socketOrigin) (net.Conn, error) {
	var lease *wireLease
	var w wirePath
	if l.life != nil {
		var demand bool
		w, lease, demand = l.reserve(ctx, dst.Addr(), origin)
		if w == nil {
			return nil, errOffline
		}
		if demand && proto == "udp" {
			if err := l.waitForPeer(ctx, w, dst.Addr()); err != nil {
				lease.Close()
				return nil, err
			}
		}
	} else {
		l.mu.RLock()
		w = l.wire
		n := l.node
		l.mu.RUnlock()
		if n != nil {
			start := time.Now()
			c, err := n.Dial(ctx, proto, dst.String())
			if err == nil && proto == "tcp" {
				l.latency.Store(max(1, time.Since(start).Milliseconds()))
			}
			return c, err
		}
		if w == nil {
			return nil, errOffline
		}
		lease = &wireLease{l: l}
	}
	c, err := l.dialWire(ctx, w, proto, dst.String(), origin)
	if err != nil {
		lease.Close()
		return nil, err
	}
	lease.Conn = c
	l.quality.opened.Add(1)
	return lease, nil
}

func (l *link) dialWire(ctx context.Context, w wirePath, proto, addr string, origin socketOrigin) (net.Conn, error) {
	if err := ctx.Err(); err != nil {
		return nil, err
	}
	start := time.Now()
	c, err := w.Dial(ctx, proto, addr)
	// A burst of manual probes must not train automatic server selection.
	if proto == "tcp" && origin.reason != "check" && ctx.Err() != context.Canceled && (err == nil || countWireFailure(w, addr, err)) {
		l.quality.record(time.Now(), start, err == nil)
	}
	return c, err
}
