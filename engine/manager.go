package main

import (
	"context"
	"errors"
	"net"
	"net/netip"
	"sync"
	"sync/atomic"
	"time"

	"lunanet/flow"
)

type settings struct {
	Connections  []connection
	Profile      profile
	RuleRevision uint64
	Env          network
	Dir          string
	Protection   string // Only the service's temporary block-all policy sets this.
}

// mu guards the current policy, links and session. Changes that can
// invalidate a route advance the epoch and cancel pending dials.
type router struct {
	lastMinute    atomic.Int64
	mu            sync.RWMutex
	lastDevice    atomic.Pointer[deviceState]
	lastTunnels   atomic.Pointer[tunnelReadings]
	conf          settings
	assignments   *serverAssignments
	links         map[string]*link
	startingWG    []*link
	stack         *flow.Stack
	host          func(any, any) error
	stats         ledger
	pendingEvents []map[string]any // only accessed under control
	cache         associations
	approvals     approvalQueue
	epoch         uint64
	session       context.Context
	expire        context.CancelFunc
	pendingDNS    sync.WaitGroup
	claims        map[string]*tailClaims
}

var runtimeRouter = &router{links: map[string]*link{}, host: platform}
var errOffline = errors.New("unavailable")

func (r *router) sessionLocked() (context.Context, uint64) {
	if r.session == nil {
		return context.Background(), r.epoch
	}
	return r.session, r.epoch
}

func (r *router) renewSessionLocked() {
	r.renewWithApprovalsLocked(false)
}

func (r *router) renewWithApprovalsLocked(keepTemporary bool) {
	r.approvals.cancel(keepTemporary)
	if r.expire != nil {
		r.expire()
	}
	r.session, r.expire = context.WithCancel(context.Background())
	if r.interrupted() {
		r.expire()
	}
	r.epoch++
}

// As with a policy change, cancel pending dials before reviewing open
// connections so a dial based on the old database can't escape the check.
func (r *router) countryChanged()  { r.databaseChanged(true) }
func (r *router) operatorChanged() { r.databaseChanged(false) }

func (r *router) databaseChanged(country bool) {
	r.mu.Lock()
	if country && !r.conf.Profile.usesCountry || !country && !r.conf.Profile.usesOperator {
		r.mu.Unlock()
		return
	}
	r.renewSessionLocked()
	r.stats.mu.Lock()
	for t := range r.stats.active {
		if country {
			t.country = ""
		} else {
			t.operator, t.asn = "", ""
		}
	}
	r.stats.mu.Unlock()
	r.mu.Unlock()
	r.stats.recheck(r, false)
}

func (r *router) watch(stack *flow.Stack) {
	<-stack.Done()
	r.mu.Lock()
	current := stack == r.stack && r.expire != nil
	if current {
		r.expire()
		r.approvals.cancel(false)
	}
	r.mu.Unlock()
	if current && r.host != nil {
		_ = r.host(map[string]string{"op": "activity"}, nil)
	}
}

func (r *router) configureWithPreview(s settings, fd int, preview previewOptions) error {
	if err := preview.validate(); err != nil {
		return err
	}
	if err := s.Profile.compile(); err != nil {
		return err
	}
	if fd < 0 && len(s.Profile.Interactive.Grants) > 0 && r.appendApprovals(s, preview) {
		return nil
	}
	active, err := prepareLinks(s.Connections, s.Profile.Enabled)
	if err != nil {
		return err
	}
	var restored map[string]*tailClaims
	if s.Dir != "" {
		restored, err = r.loadClaims(s)
		if err != nil {
			return err
		}
	}
	var replaced *flow.Stack
	r.mu.Lock()
	if fd >= 0 {
		if r.stack != nil && !r.interrupted() {
			r.mu.Unlock()
			return errors.New("Already running")
		}
		// An interface owns its packet index. A replacement may reuse the
		// same addresses and ports while the old interface winds down.
		journal := newPacketJournal(&r.stats)
		dial := func(ctx context.Context, network string, src, dst netip.AddrPort, client *flow.Client) (net.Conn, error) {
			return r.dialCaptured(ctx, network, src, dst, journal, client)
		}
		stack, err := flow.Start(fd, 1280, dial, journal.observe)
		if err != nil {
			r.mu.Unlock()
			return errors.New("Interface unavailable")
		}
		replaced, r.stack = r.stack, stack
		go r.watch(stack)
	}
	if r.links == nil {
		r.links = map[string]*link{}
	}
	if r.claims == nil {
		r.claims = map[string]*tailClaims{}
	}
	r.renewWithApprovalsLocked(fd < 0 && r.conf.keepTemporary(s))
	changed := s.Env.Handle != r.conf.Env.Handle
	r.stats.setPreview(preview)
	if s.Profile.ServerSelection.Stick == "" {
		r.assignments = nil
	} else if fd >= 0 || r.assignments == nil || !s.sameSelection(r.conf) {
		r.assignments = new(serverAssignments)
	}
	r.conf = s
	r.cache.clear()
	var retire []*link
	for id, l := range r.links {
		if l.cfg.Kind == "tail" {
			r.tailStatus(id)
		}
		if !l.reusable(active[id], changed) {
			delete(r.links, id)
			retire = append(retire, l)
		} else if l.life != nil {
			l.updateWire(active[id].cfg.Name, s.Profile.idleFor(id))
		} else if changed {
			l.mu.RLock()
			n := l.node
			l.mu.RUnlock()
			if n != nil {
				go n.NetworkChanged()
			}
		}
	}
	// Install the account boundaries before the new policy can handle packets,
	// including while retired clients wind down and replacements start.
	if restored != nil {
		r.claims = restored
	}
	for id, l := range active {
		if l.cfg.Kind == "tail" && r.claims[id] == nil {
			r.claims[id] = new(tailClaims)
		}
		// Reserve newly selected WireGuard ranges before rechecking sockets.
		// Replacements cannot dial until the outgoing links have closed.
		if l.cfg.Kind == "wg" && r.links[id] == nil {
			r.startingWG = append(r.startingWG, l)
		}
	}
	r.publishTunnels()
	r.mu.Unlock()
	if replaced != nil {
		replaced.Close()
	}
	r.stats.recheck(r, changed)
	closeLinks(retire)
	r.mu.Lock()
	r.startingWG = nil
	for id, l := range active {
		if r.links[id] != nil {
			continue
		}
		l.ctx, l.cancel = context.WithCancel(context.Background())
		l.since, l.done = time.Now(), make(chan struct{})
		r.links[id] = l
		if l.cfg.Kind == "wg" {
			l.life = newWireLifecycle(s.Profile.idleFor(id))
			go l.runWire(startWire)
		} else {
			go l.runTail(s.Dir, r.host, r.claims[id])
		}
	}
	r.mu.Unlock()
	return nil
}

func (r *router) stop() []map[string]any {
	r.mu.Lock()
	stack := r.stack
	r.stack = nil
	links := r.links
	r.links = map[string]*link{}
	r.conf = settings{}
	r.assignments = nil
	r.lastDevice.Store(nil)
	r.lastTunnels.Store(nil)
	r.claims = nil
	if r.expire != nil {
		r.expire()
	}
	r.epoch++
	r.approvals.cancel(false)
	r.cache.clear()
	r.mu.Unlock()
	retire := make([]*link, 0, len(links))
	for _, l := range links {
		l.cancel()
		retire = append(retire, l)
	}
	// Release Android's VPN descriptor before waiting on upstream connection cleanup.
	if stack != nil {
		stack.Close()
	}
	r.stats.recheck(r, true)
	closeLinks(retire)
	r.pendingDNS.Wait()
	return r.stats.poll()
}

func (r *router) interrupted() bool {
	if r.stack == nil {
		return false
	}
	select {
	case <-r.stack.Done():
		return true
	default:
		return false
	}
}
