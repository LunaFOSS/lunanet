package main

import (
	"context"
	"errors"
	"net"
	"slices"
	"strings"
	"sync/atomic"
	"time"
)

type bandwidthAction struct {
	UploadRate      int64  `json:"uploadRate,omitempty"`
	DownloadRate    int64  `json:"downloadRate,omitempty"`
	TrafficPriority string `json:"trafficPriority,omitempty"`
	BandwidthRoute  string `json:"bandwidthRoute,omitempty"`
}

func (a bandwidthAction) enabled() bool {
	return a.UploadRate != 0 || a.DownloadRate != 0 || a.TrafficPriority != ""
}

func validTrafficRoute(id string) bool {
	return id == "" || id == "direct" || validID.MatchString(id) ||
		pooled(id) && strings.TrimSpace(strings.SplitN(id, ":", 2)[1]) != ""
}

func (c connection) matchesTrafficRoute(id string) bool {
	return id == "" || id == c.ID || id == "direct" && isDirect(c.ID) || c.inPool(id)
}

func (r *rule) validateBandwidth() error {
	const maxRate = 1_000_000_000_000
	switch r.TrafficPriority {
	case "", "low", "normal", "high":
	default:
		return errors.New("Choose a valid traffic priority")
	}
	if r.UploadRate < 0 || r.DownloadRate < 0 || r.UploadRate > maxRate || r.DownloadRate > maxRate ||
		!validTrafficRoute(r.BandwidthRoute) || !r.bandwidthAction.enabled() && r.BandwidthRoute != "" {
		return errors.New("Choose valid bandwidth limits and a connection")
	}
	if r.bandwidthAction.enabled() && r.Route == "block" {
		return errors.New("Blocked connections cannot use bandwidth controls")
	}
	return nil
}

// The identity survives a settings refresh. Mutable counters live in the
// forwarding ledger, never in a profile shared with policy previews.
type bandwidthRule struct {
	bandwidthAction
	profile, id, name string
}

type rateCap struct {
	profile, rule string
	rate          int64
}

type rateReport struct {
	Waiting         bool `json:"waitingForBandwidth,omitempty"`
	DependsOnServer bool `json:"dependsOnServer,omitempty"`
	bandwidthAction
	UploadRule   string `json:"uploadRule,omitempty"`
	DownloadRule string `json:"downloadRule,omitempty"`
	PriorityRule string `json:"priorityRule,omitempty"`
	UploadWait   int64  `json:"uploadWaitMs,omitempty"`
	DownloadWait int64  `json:"downloadWaitMs,omitempty"`
}

type flowRates struct {
	report   rateReport
	up, down []rateCap
	changed  chan struct{}
}

// Resolve after route selection so a fallback or a different pool member
// spends only the limits that cover the connection actually used.
func (d *decision) ratesFor(c connection) *flowRates {
	if len(d.bandwidth) == 0 || c.ID == "" || c.ID == "block" || c.ID == localAnswer {
		return nil
	}
	var f *flowRates
	for _, r := range d.bandwidth {
		if !c.matchesTrafficRoute(r.BandwidthRoute) {
			continue
		}
		if f == nil {
			f = &flowRates{}
		}
		s := &f.report
		if r.UploadRate > 0 {
			f.up = append(f.up, rateCap{r.profile, r.id, r.UploadRate})
			if s.UploadRate == 0 || s.UploadRate > r.UploadRate {
				s.UploadRate, s.UploadRule = r.UploadRate, r.name
			}
		}
		if r.DownloadRate > 0 {
			f.down = append(f.down, rateCap{r.profile, r.id, r.DownloadRate})
			if s.DownloadRate == 0 || s.DownloadRate > r.DownloadRate {
				s.DownloadRate, s.DownloadRule = r.DownloadRate, r.name
			}
		}
		if r.TrafficPriority != "" && s.TrafficPriority == "" {
			s.TrafficPriority, s.PriorityRule = r.TrafficPriority, r.name
		}
	}
	return f
}

// The relay installs this callback before starting either copy loop.
// A paced write can span many idle intervals while making progress.
func (t *tracked) SetTransferProgress(progress func()) { t.limiter.progress = progress }

type flowLimiter struct {
	progress                 func()
	current                  atomic.Pointer[flowRates]
	uploadWait, downloadWait rateWait
}

// Calls are serialized by the ledger lock once the event is visible.
func (l *flowLimiter) apply(next *flowRates) {
	old := l.current.Load()
	if old == next || old != nil && next != nil && old.report == next.report &&
		slices.Equal(old.up, next.up) && slices.Equal(old.down, next.down) {
		return
	}
	if next != nil {
		next.changed = make(chan struct{})
	}
	l.current.Store(next)
	if old != nil {
		close(old.changed)
	}
}

func (l *flowLimiter) snapshot(details map[string]any) {
	var info rateReport
	if f := l.current.Load(); f != nil {
		info = f.report
	}
	info.Waiting = l.uploadWait.pending.Load() > 0 || l.downloadWait.pending.Load() > 0
	info.UploadWait = time.Duration(l.uploadWait.nanos.Load()).Milliseconds()
	info.DownloadWait = time.Duration(l.downloadWait.nanos.Load()).Milliseconds()
	if info != (rateReport{}) {
		details["bandwidth"] = info
	}
}

// A stream can make a partial write. A datagram, DNS message or bytes
// already read from the socket must earn the full allowance before delivery.
func (e *event) pace(ctx context.Context, upload bool, n int, whole bool) (int, error) {
	if e == nil || n == 0 {
		return n, nil
	}
	for paid := 0; paid < n; {
		f := e.limiter.current.Load()
		if f == nil {
			return n, nil
		}
		caps, queue, waited := f.down, &e.book.downloads, &e.limiter.downloadWait
		if upload {
			caps, queue, waited = f.up, &e.book.uploads, &e.limiter.uploadWait
		}
		if len(caps) == 0 {
			return n, nil
		}
		size := rateQuantum(caps, n-paid)
		err := queue.acquire(ctx, f.changed, caps, e.p.App, f.report.TrafficPriority, size, waited)
		if err != nil {
			if err == net.ErrClosed && e.limiter.current.Load() != f {
				continue
			}
			return 0, err
		}
		paid += size
		if paid < n && e.limiter.progress != nil {
			e.limiter.progress()
		}
		if !whole {
			return paid, nil
		}
	}
	return n, nil
}

// A replay can identify a pool without knowing which server would win.
// Report common limits only when every eligible member has the same policy.
func (r *router) previewRates(d decision, route string, magic bool) rateReport {
	if len(d.bandwidth) == 0 || magic {
		return rateReport{}
	}
	if !pooled(route) {
		if f := d.ratesFor(r.metadata(route)); f != nil {
			return f.report
		}
		return rateReport{}
	}
	var report rateReport
	found := false
	for _, c := range r.candidates(route) {
		if d.denied(c.ID, "").name != "" {
			continue
		}
		var candidate rateReport
		if f := d.ratesFor(c); f != nil {
			candidate = f.report
		}
		if found && report != candidate {
			return rateReport{DependsOnServer: true}
		}
		report, found = candidate, true
	}
	return report
}
