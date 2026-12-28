package main

import (
	"context"
	"crypto/rand"
	"encoding/hex"
	"errors"
	"maps"
	"reflect"
	"slices"
	"sync"
	"sync/atomic"
	"time"
)

const (
	maxPrompts   = 32
	maxWaiting   = 128
	maxTemporary = 256
)

type approvalRequest struct {
	accessTarget
	Planned  string `json:"planned"`
	ID       string `json:"id"`
	Profile  string `json:"profile"`
	Tunnel   string `json:"tunnel"`
	Provider string `json:"provider"`
	Expires  int64  `json:"expires"`
	Count    int    `json:"count"`
}

type temporaryGrant struct {
	ID       string      `json:"id"`
	Profile  string      `json:"profile"`
	Action   string      `json:"action"`
	Scope    accessScope `json:"scope"`
	Expires  int64       `json:"expires"`
	deadline time.Time
	exact    *accessTarget
	timer    *time.Timer
}

type approval struct {
	allow       bool
	source      string
	ticket      *dnsTicket
	temporaryID string
}

type pendingApproval struct {
	approvalRequest
	notify   sync.Once
	deadline time.Time
	timeout  bool
	done     chan struct{}
	result   approval
}

// A DNS permission can authorize one flow to an address actually
// returned by this lookup. A and AAAA for one prompt share one ticket.
type dnsTicket struct {
	uid   int
	app   string
	until time.Time
	used  atomic.Bool
}

func (ticket *dnsTicket) consume(t accessTarget, match association, now time.Time) bool {
	return ticket != nil && !t.DNS && t.OtherName == "" && t.Domain != "" && match.domain == t.Domain &&
		t.App == ticket.app && t.uid == ticket.uid && now.Before(ticket.until) && now.Before(match.expires) &&
		ticket.used.CompareAndSwap(false, true)
}

// Lock order is router, then queue. A waiter owns neither lock. Entries
// only retain the fields the user can authorize, never captured payloads.
type approvalQueue struct {
	mu        sync.Mutex
	pending   []*pendingApproval
	temporary []*temporaryGrant
	waiting   int
}

func token() string {
	var b [16]byte
	rand.Read(b[:])
	return hex.EncodeToString(b[:])
}

func (q *approvalQueue) complete(p *pendingApproval, result approval) {
	if i := slices.Index(q.pending, p); i >= 0 {
		q.pending = slices.Delete(q.pending, i, i+1)
		q.waiting -= p.Count
		p.result = result
		close(p.done)
	}
}

func (q *approvalQueue) cancel(keepTemporary bool) {
	q.mu.Lock()
	defer q.mu.Unlock()
	for len(q.pending) > 0 {
		q.complete(q.pending[0], approval{source: "cancelled"})
	}
	if !keepTemporary {
		for _, g := range q.temporary {
			g.timer.Stop()
		}
		q.temporary = nil
	}
}

func (old settings) keepTemporary(next settings) bool {
	a, b := &old.Profile, &next.Profile
	c, d := &a.Interactive, &b.Interactive
	return a.wirePaths.equal(b.wirePaths) && a.ID != "" && a.ID == b.ID && old.Env.Handle == next.Env.Handle && old.Env.Network == next.Env.Network &&
		old.Env.SSID == next.Env.SSID && maps.Equal(old.Env.Trusted, next.Env.Trusted) &&
		maps.Equal(a.shared.trusted, b.shared.trusted) && c.Mode == d.Mode && slices.Equal(c.Apps, d.Apps) &&
		c.AppGroup == d.AppGroup && slices.Equal(c.Watches, d.Watches) &&
		reflect.DeepEqual(a.Protections, b.Protections) &&
		reflect.DeepEqual(a.Devices, b.Devices) && slices.Equal(a.RetiredVirtual, b.RetiredVirtual) &&
		slices.EqualFunc(a.AppGroups, b.AppGroups, func(x, y appGroup) bool {
			return x.ID == y.ID && x.Apps == y.Apps
		}) &&
		slices.EqualFunc(a.ServiceGroups, b.ServiceGroups, func(x, y serviceGroup) bool {
			return x.ID == y.ID && slices.Equal(x.Services, y.Services)
		}) &&
		slices.EqualFunc(a.NetworkGroups, b.NetworkGroups, func(x, y networkGroup) bool {
			return x.ID == y.ID && slices.Equal(x.SSIDs, y.SSIDs) && slices.Equal(x.TrustedNetworks, y.TrustedNetworks)
		}) &&
		slices.EqualFunc(a.Schedules, b.Schedules, func(x, y schedule) bool {
			return x.ID == y.ID && reflect.DeepEqual(x.Windows, y.Windows)
		}) &&
		slices.EqualFunc(a.DestinationGroups, b.DestinationGroups, func(x, y destinationGroup) bool {
			return x.ID == y.ID && x.Domains == y.Domains && x.IPs == y.IPs
		})
}

// Only appending approvals can preserve an open or waiting request.
// Compare the complete settings (including fields added in the future)
// outside the router lock. Skip compiled lists after comparing their inputs.
func (old settings) onlyAddsApprovals(next settings) bool {
	a, b := old.Profile.Interactive, next.Profile.Interactive
	if len(b.Grants) <= len(a.Grants) || !old.keepTemporary(next) ||
		a.Timeout != b.Timeout || a.Expiry != b.Expiry ||
		!slices.Equal(a.Grants, b.Grants[:len(a.Grants)]) {
		return false
	}
	for _, g := range b.Grants[len(a.Grants):] {
		if g.Action != "allow" {
			return false
		}
	}
	if !slices.EqualFunc(old.Profile.Lists, next.Profile.Lists, func(x, y filterList) bool {
		return x.Name == y.Name && x.Text == y.Text && x.Enabled == y.Enabled && x.Allow == y.Allow
	}) {
		return false
	}
	old.Profile.Interactive = b
	old.Profile.Lists = next.Profile.Lists
	return reflect.DeepEqual(old, next)
}

func (r *router) appendApprovals(next settings, preview previewOptions) bool {
	r.mu.RLock()
	old, epoch := r.conf, r.epoch
	r.mu.RUnlock()
	if !old.onlyAddsApprovals(next) {
		return false
	}
	r.mu.Lock()
	defer r.mu.Unlock()
	if epoch != r.epoch || r.interrupted() {
		return false
	}
	r.stats.setPreview(preview)
	pr := &r.conf.Profile
	pr.Interactive = next.Profile.Interactive
	q := &r.approvals
	q.mu.Lock()
	defer q.mu.Unlock()
	for i := len(q.pending) - 1; i >= 0; i-- {
		p := q.pending[i]
		if time.Now().Before(p.deadline) && pr.accessPolicy(p.accessTarget) == "allow" {
			q.complete(p, approval{allow: true, source: "saved"})
		}
	}
	return true
}

func (q *approvalQueue) requests() map[string]any {
	q.mu.Lock()
	defer q.mu.Unlock()
	now := time.Now()
	items := make([]approvalRequest, 0, len(q.pending))
	for _, p := range q.pending {
		if now.Before(p.deadline) {
			items = append(items, p.approvalRequest)
		}
	}
	grants := make([]*temporaryGrant, 0, len(q.temporary))
	for _, g := range q.temporary {
		if now.Before(g.deadline) {
			grants = append(grants, g)
		}
	}
	return map[string]any{"requests": items, "temporary": grants}
}

func (q *approvalQueue) active(pr *profile, t accessTarget, now time.Time, current string) string {
	var primary, other bool
	for _, g := range q.temporary {
		if !now.Before(g.deadline) || g.Scope.Schedule != "" && !pr.shared.schedules[g.Scope.Schedule].contains(t.minute) {
			continue
		}
		first, second := g.ID == current, g.ID == current
		if g.exact != nil {
			first = g.exact.sameRequest(t)
			second = first
		} else if !first {
			first = g.Scope.matches(pr, t, g.Action == "block")
			second = t.OtherName != "" && g.Scope.matches(pr, t.other(), g.Action == "block")
		}
		if g.Action == "block" && (first || second) {
			return "block"
		}
		primary, other = primary || first, other || second
	}
	if !primary && !other {
		return ""
	}
	// Separate permissions (temporary or saved) can cover each name.
	if (primary || pr.savedAccess(t) == "allow") &&
		(t.OtherName == "" || other || pr.savedAccess(t.other()) == "allow") {
		return "allow"
	}
	return ""
}

func (q *approvalQueue) begin(pr *profile, t accessTarget, plan func() connection, match association) (approval, *pendingApproval) {
	status := pr.accessPolicy(t)
	switch status {
	case "strict":
		return approval{source: "strict"}, nil
	case "block":
		return approval{source: "saved"}, nil
	}
	q.mu.Lock()
	defer q.mu.Unlock()
	now := time.Now()
	if temp := q.active(pr, t, now, ""); temp == "block" || temp == "allow" && status != "allow" {
		return approval{allow: temp == "allow", source: "temporary"}, nil
	}
	if status == "allow" {
		return approval{allow: true, source: "saved"}, nil
	}
	if match.ticket.consume(t, match, now) {
		return approval{allow: true, source: "dns"}, nil
	}
	if q.waiting >= maxWaiting {
		return approval{source: "busy"}, nil
	}
	for _, p := range q.pending {
		if p.accessTarget.sameRequest(t) && now.Before(p.deadline) {
			p.Count++
			q.waiting++
			return approval{}, p
		}
	}
	if len(q.pending) >= maxPrompts {
		return approval{source: "busy"}, nil
	}
	deadline := now.Add(time.Duration(pr.Interactive.Timeout) * time.Second)
	route := plan()
	p := &pendingApproval{
		approvalRequest: approvalRequest{accessTarget: t, ID: token(), Profile: pr.ID, Planned: route.ID, Tunnel: route.Name, Provider: route.Provider,
			Count: 1, Expires: deadline.UnixMilli()},
		deadline: deadline, timeout: pr.Interactive.Expiry == "allow", done: make(chan struct{}),
	}
	q.waiting++
	q.pending = append(q.pending, p)
	return approval{}, p
}

func (q *approvalQueue) await(ctx context.Context, p *pendingApproval) approval {
	select {
	case <-ctx.Done():
		q.mu.Lock()
		if slices.Contains(q.pending, p) {
			p.Count--
			q.waiting--
			if p.Count == 0 {
				q.complete(p, approval{source: "cancelled"})
			}
		}
		q.mu.Unlock()
		return approval{source: "cancelled"}
	case <-time.After(time.Until(p.deadline)):
		q.mu.Lock()
		q.complete(p, approval{allow: p.timeout, source: "timeout"})
		q.mu.Unlock()
	case <-p.done:
	}
	return p.result
}

var errExpired = errors.New("This request is no longer waiting.")
var errApproval = errors.New("Choose a permission that matches this request.")

func (r *router) respond(id, action string, seconds int, scope *accessScope) error {
	if !validAccessAction(action) || seconds < 0 || seconds > 86400 {
		return errApproval
	}
	r.mu.RLock()
	defer r.mu.RUnlock()
	q, pr := &r.approvals, &r.conf.Profile
	q.mu.Lock()
	defer q.mu.Unlock()
	for _, p := range q.pending {
		if p.ID != id {
			continue
		}
		now := time.Now()
		if !now.Before(p.deadline) {
			return errExpired
		}
		if scope != nil && (!scope.normalize(pr) || !scope.matches(pr, p.accessTarget, false)) {
			return errApproval
		}
		result := approval{allow: action == "allow", source: "once"}
		if seconds == 0 {
			// A scoped permanent answer must not create a broader one-shot
			// exception (e.g. approving only UDP port 53).
			if scope == nil && p.DNS && result.allow && (p.App != "?" || p.uid >= 0) {
				result.ticket = &dnsTicket{uid: p.uid, app: p.App, until: now.Add(15 * time.Second)}
			}
			q.complete(p, result)
			return nil
		}
		if len(q.temporary) >= maxTemporary {
			return errors.New("Remove a temporary permission before adding another.")
		}
		g := &temporaryGrant{ID: token(), Profile: pr.ID, Action: action, deadline: now.Add(time.Duration(seconds) * time.Second)}
		g.Expires = g.deadline.UnixMilli()
		if scope == nil {
			exact := p.accessTarget
			g.exact = &exact
			g.Scope = p.accessScope
		} else {
			g.Scope = *scope
		}
		g.timer = time.AfterFunc(time.Until(g.deadline), func() { r.revoke(g.ID) })
		q.temporary = append(q.temporary, g)
		result.source = "temporary"
		for i := len(q.pending) - 1; i >= 0; i-- {
			other := q.pending[i]
			if now.Before(other.deadline) && q.active(pr, other.accessTarget, now, "") == action {
				q.complete(other, result)
			} else if other == p {
				// The user saw both names and approved this request.
				// Future requests still need permission for both names.
				current := result
				current.temporaryID = g.ID
				q.complete(other, current)
			}
		}
		if !result.allow {
			go r.recheckApprovals()
		}
		return nil
	}
	return errExpired
}

func (r *router) recheckApprovals() {
	control.Lock()
	defer control.Unlock()
	r.stats.recheck(r, false)
}

func (r *router) revoke(id string) error {
	q := &r.approvals
	q.mu.Lock()
	for i, g := range q.temporary {
		if g.ID == id {
			q.temporary = slices.Delete(q.temporary, i, i+1)
			g.timer.Stop()
			q.mu.Unlock()
			if g.Action == "allow" {
				r.recheckApprovals()
			}
			return nil
		}
	}
	q.mu.Unlock()
	return errors.New("This permission has already expired.")
}
