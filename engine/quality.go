package main

import (
	"context"
	"errors"
	"math"
	"net"
	"net/netip"
	"sync"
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

func countWireFailure(w wirePath, addr string, err error) bool {
	if errors.Is(err, context.Canceled) || errors.Is(err, net.ErrClosed) || errors.Is(err, syscall.ECONNREFUSED) {
		return false
	}
	// gonet wraps a refusal as a plain error. The remote service answered,
	// so choosing a different tunnel won't necessarily help.
	var op *net.OpError
	if errors.As(err, &op) && op.Err.Error() == (&tcpip.ErrConnectionRefused{}).String() {
		return false
	}
	target, parseErr := netip.ParseAddrPort(addr)
	return parseErr == nil && wireAllows(w, target.Addr())
}

const qualityInterval = 10 * time.Second

type qualityWindow struct {
	mu            sync.Mutex
	start, latest time.Time
	buckets       [30]qualityBucket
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
	if w == nil || n <= 0 {
		return
	}
	w.mu.Lock()
	b := w.bucket(time.Now())
	traffic := &b.down
	if upload {
		traffic = &b.up
	}
	traffic.add(int64(w.latest.Sub(w.start)/time.Second), n)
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
