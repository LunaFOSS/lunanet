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
	Usage        *usageCheckpoint `json:"usage,omitempty"`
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
	meter         trafficMeter
	lastMinute    atomic.Int64
	mu            sync.RWMutex
	lastDevice    atomic.Pointer[deviceState]
	lastTunnels   atomic.Pointer[tunnelReadings]
	conf          settings
	assignments   *serverAssignments
	links         map[string]*link
	transit       map[string]*link
	wirePaths     map[string][]wireHop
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
	serviceRuns   sync.Map // request token → *serviceRun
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

// Live configuration and rule previews must reject the same invalid
// policy or counters. Detach the checkpoint before storing the settings.
func (s *settings) preparePolicy() (*usageAccount, error) {
	s.Profile.wirePaths = nil
	for _, c := range s.Connections {
		s.Profile.addWirePath(c.ID, c.Hops)
	}
	if err := s.Profile.compile(); err != nil {
		return nil, err
	}
	if s.Usage == nil {
		return nil, nil
	}
	seed, err := readAccount(s.Usage)
	s.Usage = nil
	return seed, err
}

func (r *router) configureWithPreview(s settings, fd int, preview previewOptions) error {
	if err := preview.validate(); err != nil {
		return err
	}
	seed, err := s.preparePolicy()
	if err != nil {
		return err
	}
	if fd < 0 && len(s.Profile.Interactive.Grants) > 0 && r.appendApprovals(s, preview) {
		return nil
	}
	active, err := s.prepareClients()
	if err != nil {
		return err
	}
	restored, err := r.loadClaims(s)
	if err != nil {
		return err
	}
	r.mu.Lock()
	replaced, err := r.replaceStackLocked(fd)
	if err != nil {
		r.mu.Unlock()
		return err
	}
	if r.claims == nil {
		r.claims = map[string]*tailClaims{}
	}
	r.renewWithApprovalsLocked(fd < 0 && r.conf.keepTemporary(s))
	networkChanged := s.Env.Handle != r.conf.Env.Handle
	r.stats.setPreview(preview)
	if !s.Profile.ServerSelection.stateful() && len(s.Profile.PoolSelections) == 0 && len(s.Profile.ruleSelections) == 0 {
		r.assignments = nil
	} else if fd >= 0 || r.assignments == nil || !s.sameSelection(r.conf) {
		r.assignments = new(serverAssignments)
	} else {
		r.assignments.retainMembers(active)
	}
	r.meter.configure(&s, seed, time.Now())
	r.conf = s
	r.cache.configure(s.Profile.IsolateDNS)
	r.wirePaths = r.wirePathLabels()
	retire := r.retainLinksLocked(active, networkChanged)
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
		if l.cfg.Kind == "wg" && !l.transit && r.links[id] == nil {
			r.startingWG = append(r.startingWG, l)
		}
	}
	r.publishTunnels()
	r.mu.Unlock()
	if replaced != nil {
		replaced.Close()
	}
	r.stats.recheck(r, networkChanged)
	closeLinks(retire)
	r.mu.Lock()
	r.startLinksLocked(active)
	r.mu.Unlock()
	return nil
}

// On success the stack takes ownership of fd. The caller closes any
// replaced interface outside the lock before starting new upstreams.
func (r *router) replaceStackLocked(fd int) (*flow.Stack, error) {
	if fd < 0 {
		return nil, nil
	}
	if r.stack != nil && !r.interrupted() {
		return nil, errors.New("Already running")
	}
	// Keep the old interface's packets out of the new journal even when
	// the two interfaces use identical addresses and ports.
	journal := newPacketJournal(&r.stats)
	dial := func(ctx context.Context, network string, src, dst netip.AddrPort, client *flow.Client) (net.Conn, error) {
		return r.dialCaptured(ctx, network, src, dst, journal, client)
	}
	stack, err := flow.Start(fd, 1280, dial, journal.observe)
	if err != nil {
		return nil, errors.New("Interface unavailable")
	}
	replaced := r.stack
	r.stack = stack
	go r.watch(stack)
	return replaced, nil
}

// Replace prepared links in active with their reusable clients. Moving a
// VPN between standalone and transit use must preserve dependent streams.
func (r *router) retainLinksLocked(active map[string]*link, networkChanged bool) []*link {
	bySource := active
	if len(r.wirePaths) != 0 {
		bySource = make(map[string]*link, len(active))
		for _, next := range active {
			bySource[next.cfg.sourceID()] = next
		}
	}
	links, transit := make(map[string]*link), make(map[string]*link)
	var retire []*link
	for _, clients := range []map[string]*link{r.links, r.transit} {
		for id, l := range clients {
			if l.cfg.Kind == "tail" {
				r.tailStatus(id)
			}
			next := bySource[l.cfg.sourceID()]
			if !l.reusable(next, networkChanged) {
				retire = append(retire, l)
				continue
			}
			id = next.cfg.ID
			l.transit = next.transit
			if next.transit {
				transit[id] = l
			} else {
				links[id] = l
			}
			if l.life != nil {
				l.updateWire(next.cfg, next.idle(&r.conf.Profile))
			} else if networkChanged {
				l.mu.RLock()
				n := l.node
				l.mu.RUnlock()
				if n != nil {
					go n.NetworkChanged()
				}
			}
			active[id] = l
		}
	}
	r.links, r.transit = links, transit
	return retire
}

func (r *router) startLinksLocked(active map[string]*link) {
	r.startingWG = nil
	var starting []*link
	for id, l := range active {
		if l.done != nil {
			continue
		}
		l.ctx, l.cancel = context.WithCancel(context.Background())
		l.since, l.done = time.Now(), make(chan struct{})
		if l.transit {
			r.transit[id] = l
		} else {
			r.links[id] = l
		}
		if l.cfg.Kind == "wg" {
			l.life = newWireLifecycle(l.idle(&r.conf.Profile))
			if l.parent != nil {
				l.parent = active[l.parent.cfg.ID]
			}
		}
		starting = append(starting, l)
	}
	// A child can reserve any ancestor as soon as its worker starts.
	for _, l := range starting {
		if l.cfg.Kind == "wg" {
			go l.runWire(l.startWire)
		} else {
			go l.runTail(r.conf.Dir, r.host, r.claims[l.cfg.ID])
		}
	}
}

func (r *router) stop() []map[string]any {
	r.mu.Lock()
	stack := r.stack
	r.stack = nil
	links := r.links
	for id, l := range r.transit {
		links[id] = l
	}
	r.links = map[string]*link{}
	r.transit = nil
	r.wirePaths = nil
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
