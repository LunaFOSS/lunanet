package main

import (
	"errors"
	"time"
)

func (pr *profile) blockedBy(p packet, c connection) budgetFact {
	if p.usage != nil {
		for i := range pr.Budgets {
			b := &pr.Budgets[i]
			if f := p.usage.budgets[b.ID]; f.blocked && b.matchesRoute(c) {
				return f
			}
		}
	}
	return budgetFact{}
}

func (d *decision) limitBudget(f budgetFact) {
	d.Route, d.Fallback, d.Reason = "block", "", "Data budget"
	d.plan = nil
	if d.log.usage == nil {
		d.log.usage = new(trafficEvidence)
	}
	d.log.usage.budget = f
}

// Restrict the actual route after resolving saved devices and automatic
// choices. Spending the entire primary allowance must not trigger a direct
// fallback. An unspent member of the same pool is still a legitimate choice.
func (r *router) checkBudget(p packet, d *decision) {
	if d.Route == "block" {
		return
	}
	pr := &r.conf.Profile
	if !pooled(d.Route) {
		if f := pr.blockedBy(p, r.metadata(d.Route)); f.blocked {
			d.limitBudget(f)
		}
		return
	}
	var denied budgetFact
	for _, c := range r.candidates(d.Route) {
		if d.denied(c.ID, "").name != "" || !r.links[c.ID].covers(p.IP) {
			continue
		}
		f := pr.blockedBy(p, c)
		if !f.blocked {
			return
		}
		denied = f
	}
	if denied.blocked {
		d.limitBudget(denied)
	}
}

func (r *router) limitResolvers(p packet, d *decision, targets []resolver) []resolver {
	out := targets[:0]
	var denied budgetFact
	primary, deniedPrimary := false, false
	for _, t := range targets {
		if f := r.conf.Profile.blockedBy(p, t.c); f.blocked {
			denied = f
			deniedPrimary = deniedPrimary || !t.backupRoute
			continue
		}
		if !t.backupRoute {
			primary = true
		}
		out = append(out, t)
	}
	if denied.blocked && !primary && (len(out) == 0 || deniedPrimary) {
		d.limitBudget(denied)
		return nil
	}
	return out
}

func (m *trafficMeter) matches(b *budgetBinding, app, id string) bool {
	s := b.spec
	if !s.Enabled || !s.matchesApp(app) || !matchesTrafficNetwork(s.Network, m.env) {
		return false
	}
	c := m.links[id]
	c.ID = id
	return s.matchesRoute(c)
}

func (m *trafficMeter) open(app, id string, record bool) budgetFact {
	if !m.active.Load() {
		return budgetFact{}
	}
	m.mu.Lock()
	defer m.mu.Unlock()
	now := time.Now()
	m.advance(now)
	for _, b := range m.budgets {
		if b.spec.Block && b.total.Used >= b.spec.Limit && m.matches(b, app, id) {
			f := b.fact()
			f.blocked = true
			return f
		}
	}
	if record {
		m.addSample(app, now, 0, 0, 1)
	}
	return budgetFact{}
}

type allowance struct {
	bytes  int
	first  *budgetTotal
	others []*budgetTotal
	limit  budgetFact
}

// Concurrent uploads reserve before writing. Never hold the counter lock
// across socket I/O. Downloads are charged before delivery to the app.
func (e *event) reserveBytes(n int, atomic bool) allowance {
	a := allowance{bytes: n}
	if e == nil || e.meter == nil || !e.meter.active.Load() {
		return a
	}
	m := e.meter
	m.mu.Lock()
	defer m.mu.Unlock()
	m.advance(time.Now())
	for _, b := range m.budgets {
		if !b.spec.Block || !m.matches(b, e.p.App, e.tunnel.ID) {
			continue
		}
		remaining := max(int64(0), b.spec.Limit-b.total.Used-b.total.reserved)
		if remaining < int64(a.bytes) {
			a.bytes = int(remaining)
			if atomic {
				a.bytes = 0
			}
			a.limit = b.fact()
			a.limit.blocked = true
		}
		if a.bytes == 0 {
			return a
		}
		if a.first == nil {
			a.first = b.total
		} else {
			a.others = append(a.others, b.total)
		}
	}
	if a.first != nil {
		a.first.reserved += int64(a.bytes)
	}
	for _, t := range a.others {
		t.reserved += int64(a.bytes)
	}
	return a
}

func (e *event) charge(a allowance, n int, upload bool) budgetFact {
	var f budgetFact
	if n == a.bytes {
		f = a.limit
	}
	if e == nil || e.meter == nil || a.first == nil && !e.meter.active.Load() {
		return f
	}
	m := e.meter
	m.mu.Lock()
	defer m.mu.Unlock()
	if a.first != nil {
		a.first.reserved -= int64(a.bytes)
	}
	for _, t := range a.others {
		t.reserved -= int64(a.bytes)
	}
	if n <= 0 {
		return f
	}
	now := time.Now()
	m.advance(now)
	for _, b := range m.budgets {
		if !m.matches(b, e.p.App, e.tunnel.ID) {
			continue
		}
		b.total.Used = addBytes(b.total.Used, int64(n))
		m.account.dirty = true
		if b.spec.Block && b.total.Used >= b.spec.Limit {
			f = b.fact()
			f.blocked = true
			m.changed = true
			m.account.nextSnapshot = time.Time{}
		}
	}
	if upload {
		m.addSample(e.p.App, now, int64(n), 0, 0)
	} else {
		m.addSample(e.p.App, now, 0, int64(n), 0)
	}
	return f
}

var errBudget = errors.New("data budget reached")

func (e *event) noteLimit(f budgetFact) {
	if e.reason != "Data budget" {
		e.details["routeBeforeBudget"] = eventLabel(e.reason)
		e.reason = "Data budget"
	}
	f.write(e.details)
}

// An idle connection can belong to a budget exhausted by another app.
// Close it too, even if no further read or write arrives.
func (r *router) closeOverBudget() {
	m := &r.meter
	m.mu.Lock()
	changed := m.changed
	m.changed = false
	m.mu.Unlock()
	if !changed {
		return
	}
	var closeList []*tracked
	r.stats.mu.Lock()
	for t := range r.stats.active {
		if f := m.open(t.p.App, t.tunnel.ID, false); f.blocked {
			t.noteLimit(f)
			closeList = append(closeList, t)
		}
	}
	r.stats.mu.Unlock()
	for _, t := range closeList {
		t.Close()
	}
}
