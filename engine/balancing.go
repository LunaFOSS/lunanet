package main

import (
	"math/rand/v2"
	"slices"
	"time"
)

// Independent DNS turns keep a lookup followed by a connection from
// consistently sending all data to one server. When both can establish
// a shared assignment, they also share turns.
type turnKey struct {
	pool string
	rule string
	dns  bool
}

type poolTurns struct {
	last   string
	credit map[string]int
}

type pendingChoice struct {
	server string
	users  int
}

func (c *serverChoice) healthy() bool { return c.usable && !c.Quality.degraded() }

// The caller holds the assignment lock. Previews borrow the cursor.
// Only a live request that reaches this pool takes a turn.
func (a *serverAssignments) cursor(key turnKey, take bool) *poolTurns {
	if a != nil {
		if turns := a.turns[key]; turns != nil {
			return turns
		}
		if take {
			if a.turns == nil {
				a.turns = make(map[turnKey]*poolTurns)
			}
			turns := new(poolTurns)
			a.turns[key] = turns
			return turns
		}
	}
	return new(poolTurns)
}

// Smooth weighted round robin. Each eligible server earns its weight,
// and the winner pays the total for this particular turn.
func (t *poolTurns) weighted(options []*serverChoice, take bool) *serverChoice {
	if take && t.credit == nil {
		t.credit = make(map[string]int)
	}
	var best *serverChoice
	score, total := 0, 0
	for _, c := range options {
		value := t.credit[c.id] + c.Weight
		total += c.Weight
		if best == nil || value > score {
			best, score = c, value
		}
		if take {
			t.credit[c.id] = value
		}
	}
	if take {
		t.credit[best.id] -= total
	}
	best.TotalWeight = total
	return best
}

func (a *serverAssignments) balance(options, all []*serverChoice, dns, take bool) *serverChoice {
	best := options[0]
	if best.Strategy == "random" {
		return options[rand.IntN(len(options))]
	}
	if !best.usesTurns() {
		return best
	}
	turns := a.cursor(turnKey{pool: best.Pool, rule: best.ruleID, dns: dns}, take)
	if best.Strategy == "weighted" {
		return turns.weighted(options, take)
	}
	// Rotate among ties in configuration order. Look for the previous
	// winner in the full order, even if rotation excluded it this time.
	passed := false
	for _, c := range all {
		if passed && c.tier == best.tier && c.Load == best.Load && slices.Contains(options, c) {
			best = c
			break
		}
		if c.id == turns.last {
			passed = true
		}
	}
	if take {
		turns.last = best.id
	}
	return best
}

// Rotation can wake a waiting VPN, but never seeks out a failing
// alternative to a working server just to get a different address.
func bestTier(all []*serverChoice, avoid *serverChoice) []*serverChoice {
	if avoid != nil {
		if all[0] == avoid {
			all = all[1:]
		}
		if len(all) == 0 || avoid.healthy() && !all[0].healthy() {
			return nil
		}
	}
	n := 1
	for n < len(all) && all[n].tier == all[0].tier {
		n++
	}
	options := all[:n]
	if avoid != nil {
		if i := slices.Index(options, avoid); i >= 0 {
			options = slices.Concat(options[:i], options[i+1:])
		}
	}
	return options
}

func (c *serverChoice) explain(all []*serverChoice, old assignment, due bool) string {
	switch {
	case due:
		return c.Rotation
	case old.server != "" && old.server != c.id:
		return "unavailable"
	case len(all) == 1:
		return "only"
	case c.Candidates == 1 && c.tier < all[1].tier:
		if c.tier&waitingServer == 0 && all[1].tier&waitingServer != 0 && all[1].healthy() {
			return "running"
		}
		if c.tier&unconfirmedPeer == 0 && all[1].tier&unconfirmedPeer != 0 {
			return "handshake"
		}
		return "performance"
	case c.usesTurns() || c.Strategy == "random":
		return c.Strategy
	case c.Quality == nil && all[1].Quality == nil:
		return "unmeasured"
	default:
		return "performance"
	}
}

// Assignment lookup, choosing a new server and reserving it for overlapping
// requests are one operation. Never hold this lock across socket operations.
func (a *serverAssignments) choose(p packet, all []*serverChoice, now time.Time, take bool) (*serverChoice, func()) {
	first := all[0]
	if a != nil && first.stateful() {
		a.mu.Lock()
		defer a.mu.Unlock()
	} else {
		a = nil
	}
	var key assignmentKey
	if first.Stick != "" {
		key = first.assignmentKey(p)
	}
	old := a.current(key, now)
	due := old.rotate && a.streams[key] == 0 && !now.Before(old.until)
	var previous, picked *serverChoice
	var pending *pendingChoice
	if a != nil && key.pool != "" {
		pending = a.pending[key]
	}
	for _, c := range all {
		if c.id == old.server {
			previous = c
		}
		if pending != nil && c.id == pending.server && c.healthy() {
			picked = c
		}
	}
	// A family or resolver restriction on one request must not evict
	// the app's usual server for other destinations.
	if previous != nil || due {
		for _, c := range all {
			c.previous = old.generation
		}
	}
	if previous != nil && previous.healthy() && !due {
		previous.Reason = "stable"
		return previous, nil
	}
	if picked != nil {
		picked.Reason = "pending"
	} else {
		var avoid *serverChoice
		if due {
			avoid = previous
		}
		options := bestTier(all, avoid)
		if len(options) == 0 {
			previous.Reason = "noAlternative"
			return previous, nil
		}
		picked = a.balance(options, all, p.Query && key.pool == "", take)
		picked.Candidates = len(options)
		picked.Reason = picked.explain(all, old, due)
	}
	if !take || a == nil || key.pool == "" {
		return picked, nil
	}
	if pending == nil {
		if a.pending == nil {
			a.pending = make(map[assignmentKey]*pendingChoice)
		}
		pending = &pendingChoice{server: picked.id}
		a.pending[key] = pending
	}
	if pending.server != picked.id {
		return picked, nil
	}
	pending.users++
	return picked, func() {
		a.mu.Lock()
		defer a.mu.Unlock()
		pending.users--
		if pending.users == 0 {
			delete(a.pending, key)
		}
	}
}

func (a attempt) candidate() *serverChoice  { return a.choice }
func (t resolver) candidate() *serverChoice { return t.choice }

// Each choice can have several consecutive DNS servers. Move them as one
// unit and never move an entry across a backup or UDP readiness boundary.
func preferServer[T interface{ candidate() *serverChoice }](a *serverAssignments, p packet, entries []T, take bool) func() {
	first := entries[0].candidate()
	if first == nil || !first.first {
		return nil
	}
	first.first = false
	var local [8]*serverChoice
	choices := append(local[:0], first)
	for _, e := range entries[1:] {
		c := e.candidate()
		if c == nil || c.Pool != first.Pool || c.first {
			break
		}
		if c != choices[len(choices)-1] {
			choices = append(choices, c)
		}
	}
	pick, release := a.choose(p, choices, time.Now(), take)
	if pick != first {
		i := slices.IndexFunc(entries, func(e T) bool { return e.candidate() == pick })
		j := i + 1
		for j < len(entries) && entries[j].candidate() == pick {
			j++
		}
		if j == i+1 {
			selected := entries[i]
			copy(entries[1:i+1], entries[:i])
			entries[0] = selected
		} else {
			selected := slices.Clone(entries[i:j])
			copy(entries[j-i:j], entries[:i])
			copy(entries, selected)
		}
	}
	return release
}
