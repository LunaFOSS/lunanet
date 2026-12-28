package main

import (
	"strings"
	"time"
)

func isDirect(id string) bool { return id == "direct" || id == "lan" }

func pooled(id string) bool {
	return strings.HasPrefix(id, "group:") || strings.HasPrefix(id, "provider:")
}

func (r *router) metadata(id string) connection {
	for _, c := range r.conf.Connections {
		if c.ID == id {
			return c
		}
	}
	return connection{ID: id, Name: id}
}

func (c connection) inPool(route string) bool {
	kind, name, _ := strings.Cut(route, ":")
	return c.Kind == "wg" && name != "" && (kind == "group" && c.Group == name || kind == "provider" && c.Provider == name)
}

func (r *router) candidates(route string) []connection {
	if isDirect(route) {
		if r.conf.Profile.NoDirect {
			return nil
		}
		return []connection{{ID: route, Name: route}}
	}
	if r.links[route] != nil {
		return []connection{{ID: route, Name: route}}
	}
	if !pooled(route) {
		return nil
	}
	var members []connection
	for _, c := range r.conf.Connections {
		if c.inPool(route) && r.links[c.ID] != nil {
			members = append(members, c)
		}
	}
	return members
}

const matchingTail = "tail:auto"

// A named backup resolves within that tailnet, even when another network
// claims the same address. An automatic backup needs a unique, live match.
func (r *router) routeDecision(p packet, now time.Time, mode decisionMode) (d decision, tail, detail string) {
	pr := &r.conf.Profile
	if !p.Query && p.usage != nil && p.usage.restricted {
		defer func() { r.checkBudget(p, &d) }()
	}
	if !p.Query && pr.devices.paths[p.IP] != nil {
		d = pr.deviceDecision(p, now, mode, r.host, r.liveTail, r.deviceIssue)
		return d, d.automatic, ""
	}
	explain := mode == simulate
	tail, detail = r.tailRoute(p, explain)
	d = r.conf.Profile.decideFor(p, now, tail, mode, r.host)
	if d.device != nil && !p.Query && d.Route != "block" {
		if issue := r.deviceIssue(d.device); issue != "" {
			d.Route, d.Reason, d.Fallback = "block", issue, ""
		}
	}
	if !p.Query && len(d.limits) != 0 && (pooled(d.Route) || pooled(d.Fallback) || d.Fallback == matchingTail) {
		// Check automatic backups once their actual tailnet is known.
		defer r.protectRoutes(&d)
	}
	d.automatic = tail
	if d.Reason == "Tailnet" && tail == "block" {
		d.tailBlock = detail
	}
	if d.Fallback == "" || !isDirect(d.Route) {
		return d, tail, detail
	}
	d.autoTail = d.Fallback == matchingTail
	if d.autoTail {
		d.Fallback = ""
	}
	if p.Query || !p.IP.IsValid() {
		return d, tail, detail
	}
	private := local(p.IP) || isTailIP(p.IP)
	if d.autoTail {
		backup, match := tail, detail
		if !r.conf.Profile.TailRoutes {
			backup, match = r.matchTail(p, explain)
		}
		switch backup {
		case "":
			d.backupIssue = "unknown"
		case "block":
			d.backupIssue = match
		default:
			d.Fallback, d.backupMatch = backup, match
		}
	} else if private && (r.claims[d.Fallback] != nil || r.metadata(d.Fallback).Kind == "tail") {
		claims, link := r.claims[d.Fallback], r.links[d.Fallback]
		var active *scope
		if claims != nil && link != nil {
			active = claims.observe(link.status().Tail)
		}
		if active == nil {
			d.backupIssue = "disconnected"
		} else if ok, match := active.match(p, explain); ok {
			d.backupMatch = match
		} else {
			d.backupIssue = "noRoute"
		}
	} else {
		return d, tail, detail
	}
	d.tailBackup = true
	// A known empty table is different from an unavailable snapshot. Only
	// skip direct for a private destination with a confirmed Tailscale path.
	// A default internet route (including split /1s) is not a LAN route.
	if private && d.backupIssue == "" {
		routes := r.conf.Env.LANRoutes
		d.lanUnknown = routes == nil
		for _, prefix := range routes {
			if prefix.Bits() > 1 && prefix.Bits() > d.lanMatch.Bits() && prefix.Contains(p.IP) {
				d.lanMatch = prefix.Masked()
			}
		}
		d.directSkipped = !d.lanUnknown && !d.lanMatch.IsValid()
	}
	return d, tail, detail
}

type attempt struct {
	choice    *serverChoice
	id        string
	alternate bool
}

func (r *router) attempts(p packet, d decision) []attempt {
	return r.routeAttempts(p, d, true)
}

// Rechecking an established flow and replaying history require membership
// only. Neither should sample handshakes or choose today's preferred server.
func (r *router) routeAttempts(p packet, d decision, rank bool) []attempt {
	out := r.planAttempts(p, d, rank)
	if rank {
		for i := range out {
			preferServer(r.assignments, p, out[i:], false)
		}
	}
	return out
}

func (r *router) planAttempts(p packet, d decision, rank bool) []attempt {
	if d.Route == "block" || d.Route == "" {
		return nil
	}
	var out, unconfirmed []attempt
	if d.plan != nil {
		out = append(out, attempt{id: d.Route})
		for _, option := range d.plan.alternates {
			out = append(out, attempt{id: option.Route, alternate: true})
		}
		return out
	}
	if d.device != nil && !p.Query {
		p.IP = d.device.IP
	}
	seen := map[string]bool{}
	hasBackup := d.Fallback != "" && d.Fallback != "block"
	checkHealth := rank && p.Protocol == "udp" && (hasBackup || pooled(d.Route))
	for i, route := range []string{d.Route, d.Fallback} {
		if (i == 0 && d.directSkipped) || (i == 1 && d.backupIssue != "") {
			continue
		}
		var members []poolMember
		for _, c := range r.candidates(route) {
			id := c.ID
			if seen[id] || id == "lan" && !local(p.IP) || d.denied(id, "").name != "" {
				continue
			}
			if p.usage != nil && p.usage.restricted {
				if !pooled(route) {
					c = r.metadata(id)
				}
				if r.conf.Profile.blockedBy(p, c).blocked {
					continue
				}
			}
			if !pooled(route) && !r.links[id].covers(p.IP) {
				continue
			}
			if pooled(route) {
				m, ok := r.member(id, p.IP, rank)
				if !ok {
					continue
				}
				if rank {
					members = append(members, m)
					seen[id] = true
					continue
				}
			}
			a := attempt{id: id, alternate: i > 0}
			seen[id] = true
			// An outbound UDP socket alone cannot establish that its WireGuard peer is up.
			if l := r.links[id]; checkHealth && l != nil && l.cfg.Kind == "wg" {
				l.mu.RLock()
				// A sleeping primary waits for its peer before admitting a datagram.
				ready := l.onDemand() || l.wireReady(l.wire, p.IP)
				l.mu.RUnlock()
				if !ready {
					unconfirmed = append(unconfirmed, a)
					continue
				}
			}
			out = append(out, a)
		}
		if len(members) > 0 {
			r.rankPool(route, d.selectionRule, p, members, time.Now())
			for _, m := range members {
				a := attempt{id: m.id, alternate: i > 0, choice: m.choice}
				if checkHealth && !m.ready && !m.onDemand {
					unconfirmed = append(unconfirmed, a)
				} else {
					out = append(out, a)
				}
			}
		}
	}
	return append(out, unconfirmed...)
}

// A network map can change during an earlier attempt or a TCP handshake
// without a profile change. Never publish or retry through a stale route.
func (r *router) routeChange(p packet, d decision, a attempt) string {
	if d.device != nil {
		return r.deviceIssue(d.device)
	}
	want := d.automatic
	// A pinned rule can still follow the default's automatic private route on retry.
	recheckDefault := d.defaultBackup && a.alternate && r.conf.Profile.TailRoutes
	if d.tailBackup && a.alternate && !recheckDefault {
		if !d.autoTail {
			c, l := r.claims[a.id], r.links[a.id]
			if c == nil || l == nil {
				return "disconnected"
			}
			if ok, _ := c.observe(l.status().Tail).match(p, false); !ok {
				return "noRoute"
			}
			return ""
		}
		want = a.id
	} else if !recheckDefault && (d.pinned || !r.conf.Profile.TailRoutes) {
		return ""
	}
	if id, issue := r.matchTail(p, false); id != want {
		if issue == "" {
			return "unavailable"
		}
		return issue
	}
	return ""
}
