package main

import (
	"context"
	"net/netip"
	"slices"
	"time"

	"lunanet/flow"
)

// Show the first eligible candidate for a group or a backup, without
// pinning the future dial to a server whose availability can change.
func (r *router) promptRoute(ev *event, requested string) connection {
	selected := requested
	if ev.p.Query {
		if _, _, _, targets := r.protectedDNS(ev.p, &ev.d, ev.d.automatic); len(targets) != 0 {
			selected = targets[0].c.ID
		}
	} else if routes := r.attempts(ev.p, ev.d); len(routes) != 0 {
		selected = routes[0].id
	}
	if isDirect(selected) {
		return connection{ID: selected}
	}
	return r.metadata(selected)
}

// Called with the router read lock. Wait only after dropping it. Recheck
// route, session, time-dependent conditions and the source of any DNS hint
// before forwarding a request that spent time in the prompt queue.
func (r *router) approveLocked(ctx context.Context, ev *event, route string, match association, client *flow.Client) bool {
	p := ev.p
	pr := &r.conf.Profile
	if pr.Interactive.modeFor(p.App) == "" {
		return true
	}
	session, epoch := r.sessionLocked()
	t := targetFor(p, ev.src, ev.d, route, r.host)
	if t.Operator != "" {
		ev.details["operator"], ev.details["asn"] = t.Operator, t.ASN
		p.operator, p.asn = t.Operator, t.ASN
		ev.p = p
	}
	answer, pending := r.approvals.begin(pr, t, func() connection { return r.promptRoute(ev, route) }, match)
	if pending != nil {
		start := time.Now()
		refreshOwner := pr.usesPhase && p.source.IsValid()
		device := pr.usesDevice
		r.mu.RUnlock()
		if client != nil && client.WaitForApproval != nil {
			client.WaitForApproval(time.Until(pending.deadline))
		}
		if r.host != nil {
			pending.notify.Do(func() {
				_ = r.host(map[string]string{"op": "firewall"}, nil)
			})
		}
		answer = r.approvals.await(ctx, pending)
		if device && answer.allow {
			p.deviceState = r.readDevice()
		}
		if refreshOwner && answer.allow && session.Err() == nil && ctx.Err() == nil {
			current := r.owner(p, netip.AddrPortFrom(p.source, ev.src))
			if current.App != p.App {
				answer = approval{source: "changed"}
			} else {
				p.Background = current.Background
			}
		}
		r.mu.RLock()
		ev.details["approvalMs"] = time.Since(start).Milliseconds()
		if ctx.Err() != nil || session.Err() != nil || epoch != r.epoch {
			answer = approval{source: "cancelled"}
		} else if answer.allow && !r.samePolicy(ev, p, route, match) {
			answer = approval{source: "changed"}
		}
	}
	ev.ticket = answer.ticket
	ev.temporaryID = answer.temporaryID
	ev.approvalEpoch = epoch
	ev.onceAllowed = answer.allow && (answer.source == "once" || answer.source == "timeout" || answer.source == "dns")
	if answer.allow && pending != nil && !r.stillApproved(ev, p, ev.d) {
		answer = approval{source: "changed"}
	}
	ev.details["interactive"] = answer.source
	if answer.allow {
		return true
	}
	ev.routed(connection{ID: "block"}, false)
	ev.reason = "Interactive firewall"
	switch answer.source {
	case "strict":
		ev.reason = "Outside allowlist"
	case "timeout":
		ev.reason = "Approval timed out"
	case "busy":
		ev.reason = "Approval queue full"
	case "cancelled":
		ev.reason = "Approval cancelled"
	case "changed":
		ev.reason = "Policy changed"
	}
	return false
}

func (r *router) samePolicy(ev *event, p packet, route string, match association) bool {
	p.TunnelStates = r.tunnelSnapshot()
	if !p.Query && (p.websiteSource == "" || p.websiteSource == "outer" || p.websiteSource == "quic") &&
		r.cache.lookup(p).domain != match.domain {
		return false
	}
	now := time.Now()
	if !p.Query && !p.inspected && r.conf.Profile.needsWebsite(&p, now) {
		return false
	}
	d, tail, _ := r.routeDecision(p, now, recheckFlow)
	d = d.currentPath(ev.d)
	if d.Route == "block" || !d.sameDevice(ev.d) || d.Route != ev.d.Route || d.Fallback != ev.d.Fallback || d.directSkipped != ev.d.directSkipped {
		return false
	}
	// A state change during approval or dialing can add a limit without
	// changing the route. Never start with the stale allowance.
	if !slices.EqualFunc(d.bandwidth, ev.d.bandwidth, func(a, b *bandwidthRule) bool { return *a == *b }) {
		return false
	}
	if p.Query {
		before, wasMagic := r.dnsRoute(ev.d, ev.d.automatic)
		after, magic := r.dnsRoute(d, tail)
		return before == route && after == route && magic == wasMagic && d.Bypass == ev.d.Bypass && d.Resolver == ev.d.Resolver &&
			d.dnsNoFallback == ev.d.dnsNoFallback && slices.Equal(d.answers, ev.d.answers)
	}
	return true
}

// An open connection never waits for an answer. A one-shot decision is
// attached only to its flow and expires with the original router session.
func (r *router) stillApproved(ev *event, p packet, d decision) bool {
	pr := &r.conf.Profile
	if pr.Interactive.modeFor(p.App) == "" {
		return true
	}
	route := d.Route
	if p.Query {
		route, _ = r.dnsRoute(d, d.automatic)
	}
	t := targetFor(p, ev.src, d, route, r.host)
	if len(pr.Schedules) != 0 {
		// A pending approval can cross a schedule boundary.
		t.minute = localWeekMinute(time.Now(), p.Offset)
	}
	access := pr.accessPolicy(t)
	if access == "block" || access == "strict" {
		return false
	}
	q := &r.approvals
	q.mu.Lock()
	temp := q.active(pr, t, time.Now(), ev.temporaryID)
	q.mu.Unlock()
	return temp != "block" && (temp == "allow" || access == "allow" || ev.onceAllowed && ev.approvalEpoch == r.epoch)
}
