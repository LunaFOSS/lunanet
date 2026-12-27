package main

import (
	"container/list"
	"errors"
	"net/netip"
	"slices"
	"sort"
	"strings"
	"sync"
	"time"
)

type selectionPreferences struct {
	Strategy string `json:"strategy,omitempty"`
	Stick    string `json:"stick,omitempty"`
	Minutes  int    `json:"minutes,omitempty"`
}

func (s selectionPreferences) validate() error {
	switch s.Strategy {
	case "", "balanced", "latency", "speed", "reliability":
	default:
		return errors.New("invalid server selection strategy")
	}
	switch s.Stick {
	case "", "app", "destination", "appDestination":
	default:
		return errors.New("invalid server assignment scope")
	}
	if s.Minutes < 0 || s.Minutes > 1440 {
		return errors.New("invalid server assignment duration")
	}
	return nil
}

func (s selectionPreferences) defaults() selectionPreferences {
	if s.Strategy == "" {
		s.Strategy = "balanced"
	}
	if s.Minutes == 0 {
		s.Minutes = 30
	}
	return s
}

// Only the explanation is part of Activity. Neither the assignment index
// nor its per-app and destination keys leave the live router.
type serverChoice struct {
	selectionPreferences
	Pool       string         `json:"pool"`
	Reason     string         `json:"reason"`
	Quality    *tunnelQuality `json:"quality,omitempty"`
	UnknownApp bool           `json:"unknownApp,omitempty"`
	previous   uint64
}

func (e *event) noteServerChoice(choice *serverChoice) {
	if choice == nil {
		delete(e.details, "serverChoice")
	} else {
		e.details["serverChoice"] = choice
	}
}

type assignmentKey struct{ pool, app, destination string }

func (p packet) attributedApp() string {
	if p.Query && (p.App == "android" || p.App == "com.android.resolv") {
		return ""
	}
	return p.App
}

func (p packet) assignmentKey(pool, stick string) assignmentKey {
	key := assignmentKey{pool: pool}
	if stick == "app" || stick == "appDestination" {
		key.app = p.attributedApp()
		if key.app == "" {
			return assignmentKey{}
		}
	}
	if stick == "destination" || stick == "appDestination" {
		key.destination = hostname(p.Domain)
		if p.otherName != "" {
			key.destination = hostname(p.otherName)
		}
		if key.destination == "" {
			if p.Query || !p.IP.IsValid() {
				return assignmentKey{}
			}
			key.destination = p.IP.Unmap().String()
		}
	}
	return key
}

type assignment struct {
	key        assignmentKey
	server     string
	until      time.Time
	generation uint64
}

const assignmentLimit = 4096

// All entries in this router have the same lifetime. Keep them in insertion
// order so neither expiry nor limiting memory requires a map scan per flow.
type serverAssignments struct {
	mu         sync.Mutex
	index      map[assignmentKey]*list.Element
	queue      list.List
	generation uint64
}

func (a *serverAssignments) remove(e *list.Element) {
	delete(a.index, a.queue.Remove(e).(assignment).key)
}

func (a *serverAssignments) expire(now time.Time) {
	if a == nil {
		return
	}
	a.mu.Lock()
	defer a.mu.Unlock()
	for e := a.queue.Front(); e != nil && !now.Before(e.Value.(assignment).until); e = a.queue.Front() {
		a.remove(e)
	}
}

func (a *serverAssignments) lookup(key assignmentKey, now time.Time) assignment {
	if a == nil || key.pool == "" {
		return assignment{}
	}
	a.mu.Lock()
	defer a.mu.Unlock()
	if e := a.index[key]; e != nil && now.Before(e.Value.(assignment).until) {
		return e.Value.(assignment)
	}
	return assignment{}
}

// Commit after the final policy check. A slower concurrent attempt must
// never displace a newer choice, and reuse must not extend its lifetime.
func (a *serverAssignments) record(p packet, id string, choice *serverChoice, now time.Time) {
	if a == nil || choice == nil || choice.Stick == "" || choice.UnknownApp {
		return
	}
	key := p.assignmentKey(choice.Pool, choice.Stick)
	if key.pool == "" {
		return
	}
	a.mu.Lock()
	defer a.mu.Unlock()
	if e := a.index[key]; e != nil {
		old := e.Value.(assignment)
		if now.Before(old.until) && (old.server == id || old.generation != choice.previous) {
			return
		}
		a.remove(e)
	}
	if a.index == nil {
		a.index = make(map[assignmentKey]*list.Element)
	}
	if len(a.index) >= assignmentLimit {
		a.remove(a.queue.Front())
	}
	a.generation++
	a.index[key] = a.queue.PushBack(assignment{key, id, now.Add(time.Duration(choice.Minutes) * time.Minute), a.generation})
}

func (s settings) sameSelection(other settings) bool {
	return s.Profile.ID == other.Profile.ID && s.Profile.ServerSelection == other.Profile.ServerSelection &&
		s.Env.Handle == other.Env.Handle && s.Env.Network == other.Env.Network && s.Env.SSID == other.Env.SSID
}

type poolMember struct {
	id                               string
	ready, running, stable, onDemand bool
	cost                             int64
	choice                           *serverChoice
	resolvers                        []resolver
}

func (r *router) member(id string, ip netip.Addr, checkHandshake bool) (poolMember, bool) {
	l := r.links[id]
	l.mu.RLock()
	defer l.mu.RUnlock()
	m := poolMember{id: id, running: l.wire != nil, onDemand: l.onDemand()}
	if !m.running && !l.covers(ip) {
		return m, false
	}
	if m.running {
		if ip.IsValid() {
			if !wireAllows(l.wire, ip) {
				return m, false
			}
			m.ready = checkHandshake && l.wire.HasRecentHandshake(ip)
		} else if checkHandshake {
			age := time.Since(l.wire.LastHandshake())
			m.ready = age >= 0 && age < 3*time.Minute
		}
	}
	return m, true
}

// Never add candidates here. Policy, the selected pool, AllowedIPs and
// resolver restrictions decide eligibility before preferences are applied.
func (r *router) rankPool(pool string, p packet, members []poolMember, now time.Time) {
	if len(members) == 0 {
		return
	}
	prefs := r.conf.Profile.ServerSelection.defaults()
	var previous assignment
	unknown := false
	if prefs.Stick != "" {
		key := p.assignmentKey(pool, prefs.Stick)
		unknown = prefs.Stick != "destination" && p.attributedApp() == ""
		previous = r.assignments.lookup(key, now)
	}
	// A one-off address or resolver restriction shouldn't displace a
	// healthy assignment for the app's other connections.
	replace := previous.generation
	if previous.server != "" && !slices.ContainsFunc(members, func(m poolMember) bool { return m.id == previous.server }) &&
		r.links[previous.server] != nil && r.metadata(previous.server).inPool(pool) {
		replace = 0
	}
	// A sleeping server remains eligible for its assignment. On demand UDP
	// waits for the peer during the attempt, before releasing the datagram.
	udp := p.Protocol == "udp" && !p.Query
	for i := range members {
		m := &members[i]
		q := r.links[m.id].quality.snapshot(now)
		m.choice = &serverChoice{selectionPreferences: prefs, Pool: pool, Quality: q, UnknownApp: unknown, previous: replace}
		m.stable = previous.server == m.id && !q.degraded() && (m.onDemand || m.running && (!udp || m.ready))
		m.cost = qualityCost(q, prefs.Strategy)
	}
	sort.SliceStable(members, func(i, j int) bool {
		a, b := &members[i], &members[j]
		if a.stable != b.stable {
			return a.stable
		}
		if available, other := a.running || a.onDemand, b.running || b.onDemand; available != other {
			return available
		}
		if udp && a.ready != b.ready {
			return a.ready
		}
		if a.choice.Quality.degraded() != b.choice.Quality.degraded() {
			return !a.choice.Quality.degraded()
		}
		if a.running != b.running {
			return a.running
		}
		if a.ready != b.ready {
			return a.ready
		}
		return a.cost < b.cost
	})
	for i, m := range members {
		switch {
		case i > 0:
			m.choice.Reason = "retry"
		case m.stable:
			m.choice.Reason = "stable"
		case previous.server != "" && previous.server != m.id:
			m.choice.Reason = "unavailable"
		case len(members) == 1:
			m.choice.Reason = "only"
		case m.ready && !members[1].ready:
			m.choice.Reason = "handshake"
		case m.running && !members[1].running && members[1].onDemand && m.choice.Quality.degraded() == members[1].choice.Quality.degraded():
			m.choice.Reason = "running"
		case m.choice.Quality == nil && members[1].choice.Quality == nil:
			m.choice.Reason = "unmeasured"
		default:
			m.choice.Reason = "performance"
		}
	}
}

// Keep a server's resolvers together and in configured order. A DNS backup
// is an independent route, even when both routes contain the same VPN.
func (r *router) rankResolvers(p packet, primary, backup string, targets []resolver) []resolver {
	if !pooled(primary) && !pooled(backup) {
		return targets
	}
	var out []resolver
	for i, pool := range []string{primary, backup} {
		var members []poolMember
		for _, t := range targets {
			if t.backupRoute != (i == 1) {
				continue
			}
			if !pooled(pool) {
				out = append(out, t)
				continue
			}
			raw, _, _ := strings.Cut(t.server, "#")
			ip, _ := netip.ParseAddr(raw)
			first := len(members) == 0 || members[len(members)-1].id != t.c.ID
			m, ok := r.member(t.c.ID, ip, first)
			if !ok {
				continue
			}
			if first {
				members = append(members, m)
			}
			last := &members[len(members)-1]
			last.resolvers = append(last.resolvers, t)
		}
		r.rankPool(pool, p, members, time.Now())
		for _, m := range members {
			for _, t := range m.resolvers {
				t.choice = m.choice
				t.fallback = t.backupRoute || len(out) > 0
				out = append(out, t)
			}
		}
	}
	return out
}
