package main

import (
	"context"
	"math"
	"net"
	"slices"
	"sync"
	"sync/atomic"
	"time"
)

// Account in at most 20 ms of a limit at a time. Even a large datagram
// on a very slow link can queue without exceeding the bucket capacity.
func rateQuantum(caps []rateCap, n int) int {
	for _, c := range caps {
		n = int(min(int64(n), max(1, c.rate/50)))
	}
	return min(n, 16*1024)
}

type rateBucket struct {
	last         time.Time
	waiting      int
	tokens       float64
	clock, floor float64
	apps         map[string]float64
	blocker      *rateRequest
}

func (b *rateBucket) refill(now time.Time, rate int64) {
	if b.last == now {
		return
	}
	burst := max(1, float64(rate)/20)
	b.tokens = min(burst, b.tokens+now.Sub(b.last).Seconds()*float64(rate))
	b.last = now
	if b.waiting == 0 && b.tokens == burst {
		b.clock, b.apps = 0, nil
	}
}

type rateWait struct {
	nanos   atomic.Int64
	pending atomic.Int32
}

type rateRequest struct {
	caps       []rateCap
	app        string
	bytes      int
	cost, debt float64
	delay      time.Duration
	done       chan struct{}
}

// Each direction has one timer, only while a transfer is waiting. Never
// hold the queue lock across a socket call, policy evaluation or a sleep.
type rateQueue struct {
	mu      sync.Mutex
	buckets map[rateCap]*rateBucket
	pending []*rateRequest
	timer   *time.Timer
	sweep   time.Time
}

func (q *rateQueue) acquire(ctx context.Context, changed <-chan struct{}, caps []rateCap, app, priority string, n int, waited *rateWait) error {
	select {
	case <-changed:
		return net.ErrClosed
	case <-ctx.Done():
		return ctx.Err()
	default:
	}
	q.mu.Lock()
	now := time.Now()
	if q.buckets == nil {
		q.buckets = make(map[rateCap]*rateBucket)
	}
	if now.After(q.sweep) {
		for key, b := range q.buckets {
			if b.waiting == 0 && now.Sub(b.last) > 2*time.Second {
				delete(q.buckets, key)
			}
		}
		q.sweep = now.Add(time.Minute)
	}
	ready := true
	for _, key := range caps {
		b := q.buckets[key]
		if b == nil {
			b = &rateBucket{floor: math.Inf(1)}
			q.buckets[key] = b
		}
		b.refill(now, key.rate)
		ready = ready && b.waiting == 0 && b.tokens >= float64(n)
	}
	cost := float64(n)
	switch priority {
	case "high":
		cost /= 2
	case "low":
		cost *= 2
	}
	if ready {
		q.spend(caps, app, n, cost)
		q.mu.Unlock()
		return nil
	}
	w := &rateRequest{caps: caps, app: app, bytes: n, cost: cost, done: make(chan struct{})}
	for _, key := range caps {
		q.buckets[key].waiting++
	}
	waited.pending.Add(1)
	defer waited.pending.Add(-1)
	q.pending = append(q.pending, w)
	q.run(now)
	q.mu.Unlock()
	select {
	case <-w.done:
		waited.nanos.Add(int64(time.Since(now)))
		return nil
	case <-changed:
	case <-ctx.Done():
	}
	waited.nanos.Add(int64(time.Since(now)))
	q.mu.Lock()
	if i := slices.Index(q.pending, w); i >= 0 {
		q.remove(i)
		q.run(time.Now())
	}
	q.mu.Unlock()
	if ctx.Err() != nil {
		return ctx.Err()
	}
	return net.ErrClosed
}

// Virtual service is charged per app across all its sockets. Idle apps
// rejoin at the current clock, without accumulating a head start.
func (q *rateQueue) spend(caps []rateCap, app string, n int, cost float64) {
	for _, key := range caps {
		b := q.buckets[key]
		b.tokens -= float64(n)
		if b.apps == nil {
			b.apps = make(map[string]float64)
		}
		b.clock = max(b.clock, b.apps[app])
		b.apps[app] = b.clock + cost
	}
}

func (q *rateQueue) remove(i int) {
	for _, key := range q.pending[i].caps {
		q.buckets[key].waiting--
	}
	q.pending = slices.Delete(q.pending, i, i+1)
}

func (q *rateQueue) wake() {
	q.mu.Lock()
	defer q.mu.Unlock()
	q.run(time.Now())
}

func (q *rateQueue) run(now time.Time) {
	for len(q.pending) != 0 {
		// Compare service only against other contenders for the same
		// limit. A private cap must never cost an app its turn on a
		// shared cap, even when the other app sends tiny messages.
		for _, w := range q.pending {
			for _, key := range w.caps {
				b := q.buckets[key]
				b.refill(now, key.rate)
				b.floor = min(b.floor, max(b.clock, b.apps[w.app]))
			}
		}
		next := time.Duration(math.MaxInt64)
		for _, w := range q.pending {
			w.delay, w.debt = 0, 0
			var slowest *rateBucket
			for _, key := range w.caps {
				b := q.buckets[key]
				w.debt = max(w.debt, b.apps[w.app]-b.floor)
				ns := (float64(w.bytes) - b.tokens) * 1e9 / float64(key.rate)
				if ns > float64(w.delay) {
					w.delay, slowest = time.Duration(math.Ceil(ns)), b
				}
			}
			if slowest != nil {
				// Reserve a turn for a large request ahead of smaller ones,
				// only on the limit it actually needs to wait for.
				next = min(next, w.delay)
				if slowest.blocker == nil || slowest.blocker.debt > w.debt {
					slowest.blocker = w
				}
			}
		}
		pick := -1
		for i, w := range q.pending {
			if w.delay != 0 || pick >= 0 && q.pending[pick].debt <= w.debt {
				continue
			}
			blocked := false
			for _, key := range w.caps {
				if other := q.buckets[key].blocker; other != nil && other.debt <= w.debt {
					blocked = true
					break
				}
			}
			if !blocked {
				pick = i
			}
		}
		for _, w := range q.pending {
			for _, key := range w.caps {
				b := q.buckets[key]
				b.blocker, b.floor = nil, math.Inf(1)
			}
		}
		if pick < 0 {
			if q.timer == nil {
				q.timer = time.AfterFunc(next, q.wake)
			} else {
				q.timer.Reset(next)
			}
			return
		}
		w := q.pending[pick]
		q.remove(pick)
		q.spend(w.caps, w.app, w.bytes, w.cost)
		close(w.done)
	}
	if q.timer != nil {
		q.timer.Stop()
		q.timer = nil
	}
}
