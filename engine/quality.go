package main

import (
	"context"
	"errors"
	"math"
	"net"
	"net/netip"
	"sync"
	"sync/atomic"
	"syscall"
	"time"

	"gvisor.dev/gvisor/pkg/tcpip"
)

// Observations belong to a live WireGuard link. Replacing the link on a
// network change also discards its samples, independent of Activity storage.
type tunnelQuality struct {
	Attempts, Successes, Streak int64
	LatencyMs, JitterMs         int64
	DownBps, UpBps              int64 // bytes per busy second
	UpdatedAt                   int64
}

func (q *tunnelQuality) degraded() bool { return q != nil && q.Streak >= 2 }

func connectionRefused(err error) bool {
	// gonet wraps a refusal as a plain error. The remote service answered,
	// so choosing a different tunnel won't necessarily help.
	var op *net.OpError
	return errors.Is(err, syscall.ECONNREFUSED) || errors.As(err, &op) && op.Err.Error() == (&tcpip.ErrConnectionRefused{}).String()
}

func countWireFailure(w wirePath, addr string, err error) bool {
	if errors.Is(err, context.Canceled) || errors.Is(err, net.ErrClosed) || connectionRefused(err) {
		return false
	}
	target, parseErr := netip.ParseAddrPort(addr)
	return parseErr == nil && w.Allows(target.Addr())
}

const qualityInterval = 10 * time.Second

type qualityWindow struct {
	mu            sync.Mutex
	start, latest time.Time
	buckets       [30]qualityBucket
	opened        atomic.Int64
	down, up      int64
	recent        [5]struct{ second, bytes int64 }
}

type wireLoad struct {
	Busy     int
	Opened   int64
	Down, Up int64
	Bps      int64
}

func (l *link) loadAt(now time.Time) (busy int, bps int64) {
	l.mu.RLock()
	defer l.mu.RUnlock()
	load := l.loadLocked(now)
	return load.Busy, load.Bps
}

// Caller holds l.mu. Include idle seconds and every byte in the load,
// even when a transfer is too small to measure the link's capacity.
func (l *link) loadLocked(now time.Time) wireLoad {
	w := &l.quality
	w.mu.Lock()
	defer w.mu.Unlock()
	load := wireLoad{Opened: w.opened.Load(), Down: w.down, Up: w.up}
	if l.life != nil {
		load.Busy = l.life.users
	}
	if !w.start.IsZero() {
		second := int64(max(now.Sub(w.start), w.latest.Sub(w.start)) / time.Second)
		var bytes int64
		for _, b := range w.recent {
			if second-b.second < int64(len(w.recent)) {
				bytes += b.bytes
			}
		}
		load.Bps = bytes / int64(len(w.recent))
	}
	return load
}

type qualityBucket struct {
	tick                        int64
	attempts, successes, streak int64
	latency, squares            int64
	down, up                    busyTraffic
}

type busyTraffic struct {
	second, current int64
	bytes, seconds  int64
}

// Ignore idle time, small exchanges and isolated bursts. Count simultaneous
// transfers in the same direction together, once per second.
func (b *busyTraffic) add(second int64, n int) {
	if second != b.second {
		b.second, b.current = second, 0
	}
	const minimum = 32 << 10
	before := b.current
	b.current += int64(n)
	if before >= minimum {
		b.bytes += int64(n)
	} else if b.current >= minimum {
		b.bytes += b.current
		b.seconds++
	}
}

func (w *qualityWindow) bucket(now time.Time) *qualityBucket {
	if w.start.IsZero() {
		w.start = now
	}
	if now.After(w.latest) {
		w.latest = now
	}
	tick := int64(w.latest.Sub(w.start) / qualityInterval)
	b := &w.buckets[tick%int64(len(w.buckets))]
	if b.tick != tick {
		*b = qualityBucket{tick: tick}
	}
	return b
}

func (w *qualityWindow) record(now, started time.Time, success bool) {
	w.mu.Lock()
	defer w.mu.Unlock()
	b := w.bucket(now)
	b.attempts++
	if !success {
		b.streak++
		return
	}
	ms := max(1, now.Sub(started).Milliseconds())
	b.streak = 0
	b.successes++
	b.latency += ms
	b.squares += ms * ms
}

func (w *qualityWindow) transfer(n int, upload bool) {
	if n <= 0 {
		return
	}
	w.mu.Lock()
	b := w.bucket(time.Now())
	second := int64(w.latest.Sub(w.start) / time.Second)
	slot := &w.recent[second%int64(len(w.recent))]
	if slot.second != second {
		slot.second, slot.bytes = second, 0
	}
	slot.bytes += int64(n)
	if upload {
		w.up += int64(n)
		b.up.add(second, n)
	} else {
		w.down += int64(n)
		b.down.add(second, n)
	}
	w.mu.Unlock()
}

func (w *qualityWindow) snapshot(now time.Time) *tunnelQuality {
	w.mu.Lock()
	defer w.mu.Unlock()
	const count = int64(len(w.buckets))
	if w.start.IsZero() || now.Sub(w.latest) >= time.Duration(count)*qualityInterval {
		return nil
	}
	q := tunnelQuality{UpdatedAt: w.latest.UnixMilli()}
	var latency, squares, upSeconds, downSeconds, upBytes, downBytes int64
	last := int64(max(now.Sub(w.start), w.latest.Sub(w.start)) / qualityInterval)
	for tick := max(0, last-count+1); tick <= last; tick++ {
		b := &w.buckets[tick%count]
		if b.tick != tick {
			continue
		}
		q.Attempts += b.attempts
		q.Successes += b.successes
		if b.successes > 0 {
			q.Streak = 0
		}
		q.Streak += b.streak
		latency += b.latency
		squares += b.squares
		upSeconds += b.up.seconds
		upBytes += b.up.bytes
		downSeconds += b.down.seconds
		downBytes += b.down.bytes
	}
	if q.Successes != 0 {
		mean := float64(latency) / float64(q.Successes)
		q.LatencyMs = int64(math.Round(mean))
		q.JitterMs = int64(math.Round(math.Sqrt(max(0, float64(squares)/float64(q.Successes)-mean*mean))))
	}
	if upSeconds >= 2 {
		q.UpBps = upBytes / upSeconds
	}
	if downSeconds >= 2 {
		q.DownBps = downBytes / downSeconds
	}
	if q.Attempts == 0 && q.UpBps == 0 && q.DownBps == 0 {
		return nil
	}
	return &q
}

// Map different units to costs from 0 to 1000, with diminishing returns.
// Unknown performance is preferable to repeated failures, but an unmeasured
// server shouldn't displace a healthy one merely because it hasn't been tried.
func qualityCost(q *tunnelQuality, strategy string) int64 {
	if q == nil {
		q = &tunnelQuality{}
	}
	latency, variation, loss, speed := int64(750), int64(300), int64(200), int64(500)
	if q.Attempts > 0 {
		loss = 1000 * (q.Attempts - q.Successes) / q.Attempts
	}
	if q.Successes > 0 {
		latency = 1000 * q.LatencyMs / (q.LatencyMs + 120)
	}
	if q.Successes >= 2 {
		variation = 1000 * q.JitterMs / (q.JitterMs + 75)
	}
	if bps := max(q.DownBps, q.UpBps); bps > 0 {
		const reference = 1 << 20
		speed = 1000 * reference / (bps + reference)
	}
	var cost int64
	switch strategy {
	case "latency":
		cost = 6*latency + variation + 3*loss
	case "speed":
		cost = latency + variation + 2*loss + 6*speed
	case "reliability":
		cost = latency + 2*variation + 7*loss
	default:
		cost = 3*latency + variation + 4*loss + 2*speed
	}
	if q.degraded() {
		cost += 10000
	}
	return cost
}
