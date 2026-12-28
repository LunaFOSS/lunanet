package main

import (
	"errors"
	"maps"
	"net/netip"
	"sort"
	"time"
)

type selectionPreferences struct {
	Rotation       string         `json:"rotation,omitempty"`
	Weights        map[string]int `json:"weights,omitempty"`
	IncludeWaiting bool           `json:"includeWaiting,omitempty"`
	Strategy       string         `json:"strategy,omitempty"`
	Stick          string         `json:"stick,omitempty"`
	Minutes        int            `json:"minutes,omitempty"`
}

func (s selectionPreferences) validate() error {
	switch s.Strategy {
	case "", "balanced", "latency", "speed", "reliability":
		if s.IncludeWaiting {
			return errors.New("invalid server selection mode")
		}
	case "roundRobin", "weighted", "leastBusy", "lowestTraffic", "random":
	default:
		return errors.New("invalid server selection strategy")
	}
	if s.Rotation != "" && (s.Stick != "app" || s.Rotation != "interval" && s.Rotation != "session") {
		return errors.New("invalid VPN rotation")
	}
	if s.Strategy != "weighted" && s.Weights != nil {
		return errors.New("unexpected VPN weights")
	}
	for id, weight := range s.Weights {
		if !validID.MatchString(id) || weight < 1 || weight > 100 {
			return errors.New("invalid VPN weight")
		}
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

func (s selectionPreferences) stateful() bool {
	return s.Stick != "" || s.usesTurns()
}

func (s selectionPreferences) usesTurns() bool {
	return s.Strategy == "roundRobin" || s.Strategy == "weighted" || s.Strategy == "leastBusy" || s.Strategy == "lowestTraffic"
}

func (s selectionPreferences) equal(t selectionPreferences) bool {
	return s.Strategy == t.Strategy && s.Stick == t.Stick && s.Minutes == t.Minutes && s.Rotation == t.Rotation &&
		s.IncludeWaiting == t.IncludeWaiting && maps.Equal(s.Weights, t.Weights)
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
	Pool          string         `json:"pool"`
	Reason        string         `json:"reason"`
	Quality       *tunnelQuality `json:"quality,omitempty"`
	UnknownApp    bool           `json:"unknownApp,omitempty"`
	Override      bool           `json:"override,omitempty"`
	RuleOverride  bool           `json:"ruleOverride,omitempty"`
	Weight        int            `json:"weight,omitempty"`
	TotalWeight   int            `json:"totalWeight,omitempty"`
	Candidates    int            `json:"candidates,omitempty"`
	Load          int64          `json:"load,omitempty"`
	previous      uint64
	id            string
	ruleID        string
	first, usable bool
	tier          int
}

func (e *event) noteServerChoice(choice *serverChoice) {
	if choice == nil {
		delete(e.details, "serverChoice")
	} else {
		e.details["serverChoice"] = choice
	}
}

type assignmentKey struct{ pool, app, destination, rule string }

func (c *serverChoice) assignmentKey(p packet) assignmentKey {
	key := p.assignmentKey(c.Pool, c.Stick)
	if key.pool != "" {
		key.rule = c.ruleID
	}
	return key
}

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

func (s settings) sameSelection(other settings) bool {
	return s.Profile.wirePaths.equal(other.Profile.wirePaths) && s.Profile.ID == other.Profile.ID && s.Profile.ServerSelection.equal(other.Profile.ServerSelection) &&
		maps.EqualFunc(s.Profile.PoolSelections, other.Profile.PoolSelections, selectionPreferences.equal) &&
		maps.EqualFunc(s.Profile.ruleSelections, other.Profile.ruleSelections, selectionPreferences.equal) &&
		s.Env.Handle == other.Env.Handle && s.Env.Network == other.Env.Network && s.Env.SSID == other.Env.SSID
}

// Compare availability first, then failures, running state and handshakes.
// A lower tier has fewer reasons to defer a server.
const (
	unconfirmedPeer = 1 << iota
	waitingServer
	repeatedFailures
	unavailablePeer
)

type poolMember struct {
	id                       string
	ready, running, onDemand bool
	cost                     int64
	choice                   *serverChoice
	resolvers                []resolver
}

func (r *router) member(id string, ip netip.Addr, checkHandshake bool) (poolMember, bool) {
	l := r.links[id]
	l.mu.RLock()
	defer l.mu.RUnlock()
	m := poolMember{id: id, running: l.wire != nil, onDemand: l.onDemand() && !time.Now().Before(l.life.retryAt)}
	if !m.running && !l.covers(ip) {
		return m, false
	}
	if m.running {
		if ip.IsValid() && !l.wire.Allows(ip) {
			return m, false
		}
		m.ready = checkHandshake && l.wireReady(l.wire, ip)
	}
	return m, true
}

func (pr *profile) selectionFor(pool, ruleID string) (selectionPreferences, bool) {
	if prefs, ok := pr.ruleSelections[ruleID]; ok {
		return prefs.defaults(), false
	}
	prefs, override := pr.PoolSelections[pool]
	if !override {
		prefs = pr.ServerSelection
	}
	return prefs.defaults(), override
}

// Policy, AllowedIPs and resolver restrictions have already narrowed this pool.
// Give retries a health-aware order, then let the scheduler choose within a
// tier only when a request actually reaches it (including a backup).
func (r *router) rankPool(pool, ruleID string, p packet, members []poolMember, now time.Time) {
	prefs, override := r.conf.Profile.selectionFor(pool, ruleID)
	weights := prefs.Weights
	prefs.Weights = nil // Don't retain the server list in each Activity record.
	udp := p.Protocol == "udp" && !p.Query
	for i := range members {
		m := &members[i]
		l := r.links[m.id]
		q := l.quality.snapshot(now)
		c := &serverChoice{selectionPreferences: prefs, Pool: pool, Quality: q, Override: override,
			ruleID: ruleID, RuleOverride: ruleID != "",
			id: m.id, Reason: "retry", UnknownApp: prefs.Stick != "" && prefs.Stick != "destination" && p.attributedApp() == ""}
		m.choice = c
		c.usable = (m.running || m.onDemand) && (!udp || m.ready || m.onDemand)
		if !c.usable {
			c.tier |= unavailablePeer
		}
		if q.degraded() {
			c.tier |= repeatedFailures
		}
		if !m.running && !prefs.IncludeWaiting {
			c.tier |= waitingServer
		}
		if !m.ready && !(prefs.IncludeWaiting && m.onDemand) {
			c.tier |= unconfirmedPeer
		}
		switch prefs.Strategy {
		case "weighted":
			c.Weight = max(1, weights[m.id])
		case "leastBusy", "lowestTraffic":
			busy, bps := l.loadAt(now)
			c.Load = bps
			if prefs.Strategy == "leastBusy" {
				c.Load = int64(busy)
			}
			m.cost = c.Load
		case "roundRobin", "random":
		default:
			m.cost = qualityCost(q, prefs.Strategy)
		}
	}
	sort.SliceStable(members, func(i, j int) bool {
		a, b := members[i], members[j]
		if a.choice.tier != b.choice.tier {
			return a.choice.tier < b.choice.tier
		}
		return a.cost < b.cost
	})
	if len(members) > 0 {
		members[0].choice.first = true
	}
}

// Keep a server's resolvers together and in configured order. A DNS backup
// is an independent route, even when both routes contain the same VPN.
func (r *router) rankResolvers(p packet, primary, backup, ruleID string, targets []resolver) []resolver {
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
			first := len(members) == 0 || members[len(members)-1].id != t.c.ID
			m, ok := r.member(t.c.ID, t.endpoint.addr.Addr(), first)
			if !ok {
				continue
			}
			if first {
				members = append(members, m)
			}
			last := &members[len(members)-1]
			last.resolvers = append(last.resolvers, t)
		}
		if i == 1 {
			ruleID = "" // DNS backup belongs to the profile.
		}
		r.rankPool(pool, ruleID, p, members, time.Now())
		for _, m := range members {
			for _, t := range m.resolvers {
				t.choice = m.choice
				out = append(out, t)
			}
		}
	}
	return out
}
