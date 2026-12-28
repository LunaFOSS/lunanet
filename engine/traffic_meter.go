package main

import (
	"maps"
	"math"
	"sync"
	"sync/atomic"
	"time"
)

type budgetTotal struct {
	reserved int64
	Start    int64  `json:"start"`
	End      int64  `json:"end"`
	Since    int64  `json:"since"`
	Used     int64  `json:"used"`
	Reset    string `json:"reset,omitempty"`
}

type usageBucket struct{ tick, up, down, opens int64 }
type seriesKey struct {
	usageWindow
	App string
}
type usageAccount struct {
	budgets      map[string]*budgetTotal
	series       map[seriesKey][]usageBucket
	count        int
	overflow     map[usageWindow]int64
	nextSnapshot time.Time
	dirty        bool
}

type budgetBinding struct {
	spec  *dataBudget
	total *budgetTotal
}

func (b *budgetBinding) fact() budgetFact {
	return budgetFact{name: b.spec.Name, used: b.total.Used, limit: b.spec.Limit, spent: b.spec.Enabled && b.total.Used >= b.spec.Limit}
}

type trafficMeter struct {
	mu                   sync.Mutex
	active               atomic.Bool
	accounts             map[string]*usageAccount
	id                   string
	account              *usageAccount
	budgets              []*budgetBinding
	watches              map[usageWindow]map[string]bool
	links                map[string]connection
	env                  network
	nextReset, nextPrune int64
	changed              bool
}

// Midnight uses the same local offset as schedule rules. Clamp the billing
// day independently in each month so a February reset never drifts into March.
func (b *dataBudget) period(at time.Time, offset int) (int64, int64) {
	zone := time.FixedZone("", offset*60)
	t := at.In(zone)
	y, m, d := t.Date()
	start := time.Date(y, m, d, 0, 0, 0, 0, zone)
	switch b.Period {
	case "week":
		delta := (int(start.Weekday()) - b.Day + 7) % 7
		start = start.AddDate(0, 0, -delta)
		return start.UnixMilli(), start.AddDate(0, 0, 7).UnixMilli()
	case "month":
		date := func(month time.Month) time.Time {
			last := time.Date(y, month+1, 0, 0, 0, 0, 0, zone).Day()
			return time.Date(y, month, min(b.Day, last), 0, 0, 0, 0, zone)
		}
		if t.Before(date(m)) {
			m--
		}
		return date(m).UnixMilli(), date(m + 1).UnixMilli()
	default:
		return start.UnixMilli(), start.AddDate(0, 0, 1).UnixMilli()
	}
}

func (m *trafficMeter) configure(s *settings, seed *usageAccount, now time.Time) {
	m.mu.Lock()
	defer m.mu.Unlock()
	pr := &s.Profile
	m.id, m.env, m.watches = pr.ID, s.Env, pr.watches
	m.links, m.budgets, m.account = nil, nil, nil
	m.nextPrune, m.nextReset = 0, math.MaxInt64
	m.active.Store(len(pr.Budgets) > 0 || len(pr.watches) > 0)
	if !m.active.Load() {
		if m.accounts[m.id] != nil {
			m.accounts[m.id] = &usageAccount{dirty: true}
		}
		return
	}
	if m.accounts == nil {
		m.accounts = make(map[string]*usageAccount)
	}
	a := m.accounts[pr.ID]
	if a == nil || a.budgets == nil {
		a = seed
		if a == nil {
			a = newUsageAccount()
		}
		m.accounts[pr.ID] = a
	}
	m.account = a
	m.links = make(map[string]connection, len(s.Connections))
	for _, c := range s.Connections {
		m.links[c.ID] = connection{ID: c.ID, Kind: c.Kind, Group: c.Group, Provider: c.Provider}
	}
	maps.DeleteFunc(a.budgets, func(id string, _ *budgetTotal) bool { return pr.budgetIndex[id] == nil })
	for i := range pr.Budgets {
		b := &pr.Budgets[i]
		start, end := b.period(now, m.env.Offset)
		total := a.budgets[b.ID]
		if total == nil || total.Reset != b.Reset || now.UnixMilli() >= total.End || total.Start < start-12*time.Hour.Milliseconds() || total.Start > start+12*time.Hour.Milliseconds() {
			total = &budgetTotal{Since: now.UnixMilli(), Reset: b.Reset}
			a.budgets[b.ID] = total
		}
		total.Start, total.End = start, end
		m.nextReset = min(m.nextReset, end)
		m.budgets = append(m.budgets, &budgetBinding{spec: b, total: total})
	}
	a.dirty = true
	a.nextSnapshot = time.Time{}
	m.prune(now)
}

func (m *trafficMeter) advance(now time.Time) {
	if m.account == nil {
		return
	}
	ms := now.UnixMilli()
	if ms >= m.nextReset {
		m.nextReset = math.MaxInt64
		for i, b := range m.budgets {
			if ms >= b.total.End {
				start, end := b.spec.period(now, m.env.Offset)
				t := &budgetTotal{Start: start, End: end, Since: start, Reset: b.spec.Reset}
				m.account.budgets[b.spec.ID] = t
				m.budgets[i] = &budgetBinding{spec: b.spec, total: t}
				m.account.dirty = true
			}
			m.nextReset = min(m.nextReset, m.budgets[i].total.End)
		}
	}
	if now.Unix() >= m.nextPrune {
		m.prune(now)
	}
}

func (w usageWindow) ticks(now time.Time, offset int) (first, last int64) {
	seconds := now.Unix()
	if w.Window == "today" {
		day := (seconds + int64(offset)*60) / 86400
		return day, day
	}
	last = seconds / int64(windowDuration(w.Window)/time.Second)
	if w.Window == "day" {
		return last - 95, last
	}
	return last - 59, last
}

func (m *trafficMeter) prune(now time.Time) {
	m.nextPrune = now.Unix() + 30
	a := m.account
	for w, tick := range a.overflow {
		_, active := m.watches[w]
		if !active {
			delete(a.overflow, w)
			a.dirty = true
			continue
		}
		first, last := w.ticks(now, m.env.Offset)
		if tick < first || tick > last {
			delete(a.overflow, w)
			a.dirty = true
		}
	}
	for k, series := range a.series {
		apps, ok := m.watches[k.usageWindow]
		first, last := k.ticks(now, m.env.Offset)
		live := series
		if !ok || apps != nil && !apps[k.App] {
			live = nil
		} else {
			for len(live) > 0 && live[0].tick < first {
				live = live[1:]
			}
			for len(live) > 0 && live[len(live)-1].tick > last {
				live = live[:len(live)-1]
			}
		}
		if len(live) != len(series) {
			a.count -= len(series) - len(live)
			a.dirty = true
			if len(live) == 0 {
				delete(a.series, k)
			} else {
				a.series[k] = live
			}
		}
	}
}

func addBytes(a, b int64) int64 {
	if b > math.MaxInt64-a {
		return math.MaxInt64
	}
	return a + b
}

func (m *trafficMeter) addSample(app string, now time.Time, up, down, opens int64) {
	if app == "" || len(m.watches) == 0 {
		return
	}
	a := m.account
	for w, apps := range m.watches {
		if apps != nil && !apps[app] || !matchesTrafficNetwork(w.Network, m.env) {
			continue
		}
		key := seriesKey{w, app}
		_, tick := w.ticks(now, m.env.Offset)
		s := a.series[key]
		if len(s) == 0 || s[len(s)-1].tick != tick {
			// Never silently turn a missing measurement into a zero.
			if a.count >= 65536 {
				if a.overflow == nil {
					a.overflow = make(map[usageWindow]int64)
				}
				a.overflow[w] = tick
				a.dirty = true
				continue
			}
			s = append(s, usageBucket{tick: tick})
			a.count++
			a.series[key] = s
		}
		b := &s[len(s)-1]
		b.up, b.down, b.opens = addBytes(b.up, up), addBytes(b.down, down), addBytes(b.opens, opens)
		a.dirty = true
	}
}

func (m *trafficMeter) sample(p *packet, pr *profile, now time.Time) {
	p.usage = nil
	if len(pr.watches) == 0 && len(pr.Budgets) == 0 {
		return
	}
	m.mu.Lock()
	defer m.mu.Unlock()
	u := &trafficSample{profile: pr.ID}
	p.usage = u
	live := m.account != nil && m.id == pr.ID
	if live {
		m.advance(now)
	}
	if len(pr.Budgets) > 0 {
		u.budgets = make(map[string]budgetFact)
		for i := range pr.Budgets {
			b := &pr.Budgets[i]
			var total *budgetTotal
			if live {
				total = m.account.budgets[b.ID]
			}
			if total == nil && b.Enabled && p.BudgetSpent == nil {
				continue
			}
			f := budgetFact{name: b.Name, limit: b.Limit}
			if total != nil && b.Reset == total.Reset {
				f.used = total.Used
			}
			f.spent = b.Enabled && f.used >= b.Limit
			if p.BudgetSpent != nil && b.Enabled {
				f.spent = *p.BudgetSpent
				if f.spent {
					f.used = f.limit
				} else {
					f.used = 0
				}
			}
			f.blocked = f.spent && b.Block && b.matchesApp(p.App) && matchesTrafficNetwork(b.Network, p.network)
			u.restricted = u.restricted || f.blocked
			u.budgets[b.ID] = f
		}
	}
	if !live || p.App == "" || len(pr.watches) == 0 {
		return
	}
	u.values = make(map[usageWindow]usageBucket)
	for w := range pr.watches {
		if _, ok := m.watches[w]; !ok {
			continue
		}
		first, last := w.ticks(now, p.Offset)
		if tick, missing := m.account.overflow[w]; missing && tick >= first && tick <= last {
			continue
		}
		var v usageBucket
		for _, b := range m.account.series[seriesKey{w, p.App}] {
			if b.tick >= first && b.tick <= last {
				v.up, v.down, v.opens = addBytes(v.up, b.up), addBytes(v.down, b.down), addBytes(v.opens, b.opens)
			}
		}
		u.values[w] = v
	}
}
