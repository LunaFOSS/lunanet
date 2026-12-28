package main

import (
	"encoding/json"
	"errors"
	"time"
)

// Active budget totals are independent of event retention and packet capture.
// The Android service checkpoints only changed profiles in the encrypted vault.
type usageCheckpoint struct {
	Budgets map[string]budgetTotal `json:"budgets"`
	Windows string                 `json:"windows,omitempty"`
}

type storedSeries struct {
	seriesKey
	Samples [][4]int64
}
type missingWindow struct {
	usageWindow
	Last int64
}

type storedWindows struct {
	Series   []storedSeries
	Overflow []missingWindow
}

func newUsageAccount() *usageAccount {
	return &usageAccount{budgets: make(map[string]*budgetTotal), series: make(map[seriesKey][]usageBucket)}
}

func readAccount(seed *usageCheckpoint) (*usageAccount, error) {
	a := newUsageAccount()
	for id, b := range seed.Budgets {
		if b.Used < 0 || b.End <= b.Start {
			return nil, errors.New("Invalid saved budget counter")
		}
		a.budgets[id] = &b
	}
	if seed.Windows != "" {
		var saved storedWindows
		if json.Unmarshal([]byte(seed.Windows), &saved) != nil {
			return nil, errors.New("Invalid saved traffic counters")
		}
		for _, s := range saved.Series {
			if windowDuration(s.Window) == 0 {
				return nil, errors.New("Invalid saved traffic window")
			}
			b := make([]usageBucket, len(s.Samples))
			for i, v := range s.Samples {
				b[i] = usageBucket{v[0], v[1], v[2], v[3]}
			}
			a.series[s.seriesKey] = b
			a.count += len(b)
		}
		if len(saved.Overflow) > 0 {
			a.overflow = make(map[usageWindow]int64)
			for _, miss := range saved.Overflow {
				a.overflow[miss.usageWindow] = miss.Last
			}
		}
	}
	return a, nil
}

func (a *usageAccount) snapshot() (usageCheckpoint, *storedWindows) {
	out := usageCheckpoint{Budgets: make(map[string]budgetTotal, len(a.budgets))}
	for id, b := range a.budgets {
		out.Budgets[id] = *b
	}
	if a.count > 0 || len(a.overflow) > 0 {
		w := storedWindows{Series: make([]storedSeries, 0, len(a.series))}
		for key, tick := range a.overflow {
			w.Overflow = append(w.Overflow, missingWindow{key, tick})
		}
		for k, s := range a.series {
			row := storedSeries{seriesKey: k, Samples: make([][4]int64, len(s))}
			for i, b := range s {
				row.Samples[i] = [4]int64{b.tick, b.up, b.down, b.opens}
			}
			w.Series = append(w.Series, row)
		}
		return out, &w
	}
	return out, nil
}

// Preserve the last changes on a switch or stop. Large per-app windows can
// span thousands of buckets. Copy them at most once per checkpoint interval
// during normal polling and encode them outside the forwarding lock.
func (m *trafficMeter) drain(now time.Time, stop bool) map[string]usageCheckpoint {
	m.mu.Lock()
	m.advance(now)
	var out map[string]usageCheckpoint
	var windows map[string]*storedWindows
	for id, a := range m.accounts {
		if a.dirty && (stop || a != m.account || !now.Before(a.nextSnapshot)) {
			if out == nil {
				out = make(map[string]usageCheckpoint)
			}
			page, w := a.snapshot()
			if w != nil {
				if windows == nil {
					windows = make(map[string]*storedWindows)
				}
				windows[id] = w
				a.nextSnapshot = now.Add(5 * time.Second)
			}
			out[id] = page
			a.dirty = false
		}
		if a != m.account {
			delete(m.accounts, id)
		}
	}
	if stop {
		m.active.Store(false)
		m.accounts, m.account, m.links, m.watches, m.budgets = nil, nil, nil, nil, nil
	}
	m.mu.Unlock()
	for id, w := range windows {
		page := out[id]
		raw, _ := json.Marshal(w)
		page.Windows = string(raw)
		out[id] = page
	}
	return out
}
