package main

import (
	"container/list"
	"sync"
	"time"
)

type assignment struct {
	key        assignmentKey
	server     string
	until      time.Time
	generation uint64
	rotate     bool
}

const assignmentLimit = 4096

// Timers vary by pool. The list bounds the index in insertion order.
// Rotation keeps the last server after expiry so the next request can
// avoid it without running a timer or starting an unused tunnel.
type serverAssignments struct {
	mu         sync.Mutex
	index      map[assignmentKey]*list.Element
	queue      list.List
	generation uint64
	expiry     time.Time
	turns      map[turnKey]*poolTurns
	pending    map[assignmentKey]*pendingChoice
	streams    map[assignmentKey]int
}

func (a *serverAssignments) remove(e *list.Element) {
	delete(a.index, a.queue.Remove(e).(*assignment).key)
}

func (a *serverAssignments) expire(now time.Time) {
	if a == nil {
		return
	}
	a.mu.Lock()
	defer a.mu.Unlock()
	if a.expiry.IsZero() || now.Before(a.expiry) {
		return
	}
	a.expiry = time.Time{}
	for e := a.queue.Front(); e != nil; {
		next := e.Next()
		current := e.Value.(*assignment)
		if !current.rotate {
			if !now.Before(current.until) {
				a.remove(e)
			} else if a.expiry.IsZero() || current.until.Before(a.expiry) {
				a.expiry = current.until
			}
		}
		e = next
	}
}

func (a *serverAssignments) current(key assignmentKey, now time.Time) assignment {
	if a != nil && key.pool != "" {
		if e := a.index[key]; e != nil {
			prev := e.Value.(*assignment)
			if prev.rotate || now.Before(prev.until) {
				return *prev
			}
		}
	}
	return assignment{}
}

// A VPN that left a group shouldn't pin its apps to a missing server.
// Keep assignments across temporary address and resolver restrictions.
func (a *serverAssignments) retainMembers(active map[string]*link) {
	a.mu.Lock()
	defer a.mu.Unlock()
	member := func(pool, id string) bool {
		l := active[id]
		return l != nil && !l.transit && l.cfg.inPool(pool)
	}
	for key, e := range a.index {
		if !member(key.pool, e.Value.(*assignment).server) {
			a.remove(e)
		}
	}
	for key, turn := range a.turns {
		for id := range turn.credit {
			if !member(key.pool, id) {
				delete(turn.credit, id)
			}
		}
		if !member(key.pool, turn.last) {
			turn.last = ""
		}
		if turn.last == "" && len(turn.credit) == 0 {
			delete(a.turns, key)
		}
	}
}

// Only successful connections, answered UDP flows and successful DNS
// lookups establish assignments. A late concurrent completion must not
// replace a newer choice. A returned callback belongs to one open stream.
func (a *serverAssignments) record(p packet, id string, choice *serverChoice, now time.Time) func() {
	if a == nil || choice == nil || choice.Stick == "" || choice.UnknownApp {
		return nil
	}
	key := choice.assignmentKey(p)
	if key.pool == "" {
		return nil
	}
	a.mu.Lock()
	defer a.mu.Unlock()
	duration := time.Duration(choice.Minutes) * time.Minute
	current := a.commit(key, id, choice, now, duration)
	if choice.Rotation != "session" {
		return nil
	}
	// A server change must not forget a stream on another member, including
	// one that could only use a particular address family.
	current.until = now.Add(duration)
	if p.Query {
		return nil
	}
	if a.streams == nil {
		a.streams = make(map[assignmentKey]int)
	}
	a.streams[key]++
	return func() {
		a.mu.Lock()
		defer a.mu.Unlock()
		a.streams[key]--
		if a.streams[key] == 0 {
			delete(a.streams, key)
			if e := a.index[key]; e != nil {
				e.Value.(*assignment).until = time.Now().Add(duration)
			}
		}
	}
}

func (a *serverAssignments) commit(key assignmentKey, id string, choice *serverChoice, now time.Time, duration time.Duration) *assignment {
	if e := a.index[key]; e != nil {
		old := e.Value.(*assignment)
		if (old.rotate || now.Before(old.until)) && (old.server == id || old.generation != choice.previous) {
			return old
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
	current := &assignment{key: key, server: id, until: now.Add(duration), generation: a.generation, rotate: choice.Rotation != ""}
	a.index[key] = a.queue.PushBack(current)
	if !current.rotate && (a.expiry.IsZero() || current.until.Before(a.expiry)) {
		a.expiry = current.until
	}
	return current
}
