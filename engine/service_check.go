package main

import (
	"context"
	"errors"
	"net"
	"net/netip"
	"slices"
	"sync"
	"syscall"
	"time"

	"golang.org/x/net/dns/dnsmessage"
)

// One visit pins a concrete connection, a resolver and one endpoint per
// family. The UI asks for each round separately. No background timer dials.
type serviceRun struct {
	*servicePlan
	cancel    context.CancelFunc
	mu        sync.Mutex
	remaining int
}

// A TCP test and a website check use the same endpoint selection and
// repeat the same permission checks before opening a socket.
type servicePlan struct {
	downloadRoute
	req       serviceRequest
	endpoints []serviceEndpoint
}

type serviceEndpoint struct {
	family int
	ip     netip.Addr
	chain  dnsChain
	dnsUs  int64
	issue  string
}

type serviceSample struct {
	Family             int
	IP, Issue, Failure string
	DNSUs, ElapsedUs   int64
}

func (r *router) startServiceTest(req serviceRequest) error {
	if !validID.MatchString(req.Token) || req.Count < 1 || req.Count > 60 || req.Port < 1 || req.Port > 65535 ||
		(req.Family != 0 && req.Family != 4 && req.Family != 6) {
		return errors.New("Choose one TCP port, IP version and up to 60 attempts.")
	}
	plan, err := r.prepareService(req)
	if err != nil {
		return err
	}
	// Expire abandoned visits even if the Android owner disappears mid-call.
	ctx, cancel := context.WithTimeout(plan.ctx, 8*time.Minute)
	plan.ctx = ctx
	run := &serviceRun{servicePlan: plan, cancel: cancel, remaining: req.Count}
	if _, busy := r.serviceRuns.LoadOrStore(req.Token, run); busy {
		cancel()
		return errOffline
	}
	context.AfterFunc(ctx, func() { r.serviceRuns.CompareAndDelete(req.Token, run) })
	return nil
}

func (r *router) prepareService(req serviceRequest) (*servicePlan, error) {
	menu := r.serviceOptions(req)
	index := slices.IndexFunc(menu.Routes, func(route serviceRoute) bool { return route.ID == req.ID })
	if menu.Epoch != req.Epoch || index < 0 || menu.DeviceID != req.DeviceID {
		return nil, errLookupChanged
	}
	route := menu.Routes[index]
	if route.Issue != "" {
		return nil, errors.New(route.Issue)
	}
	plan := &servicePlan{req: req}
	if route.IP != "" {
		ip, err := netip.ParseAddr(route.IP)
		if err != nil || req.Server != "" || req.Family != 0 && (req.Family == 4) != ip.Is4() {
			return nil, errLookupChanged
		}
		family := 6
		if ip.Is4() {
			family = 4
		}
		plan.endpoints = []serviceEndpoint{{family: family, ip: ip}}
	} else {
		if !slices.Contains(route.Servers, req.Server) {
			return nil, errLookupChanged
		}
		for _, family := range []int{4, 6} {
			if req.Family == 0 || req.Family == family {
				plan.endpoints = append(plan.endpoints, serviceEndpoint{family: family})
			}
		}
	}
	r.mu.RLock()
	defer r.mu.RUnlock()
	if !r.serviceCurrent(req.Epoch) {
		return nil, errLookupChanged
	}
	plan.downloadRoute = downloadRoute{id: req.ID, dnsSession: dnsSession{r, r.session, req.Epoch, r.opener(socketOrigin{reason: "check"})}}
	return plan, nil
}

func (r *router) serviceCurrent(epoch uint64) bool {
	return r.session != nil && r.epoch == epoch && r.session.Err() == nil && !r.interrupted()
}

func (r *router) stopServiceTest(token string) {
	if value, ok := r.serviceRuns.LoadAndDelete(token); ok {
		value.(*serviceRun).cancel()
	}
}

func (r *router) serviceRound(token string) (any, error) {
	value, ok := r.serviceRuns.Load(token)
	if !ok {
		return nil, errLookupChanged
	}
	run := value.(*serviceRun)
	if !run.mu.TryLock() {
		return nil, errOffline
	}
	defer run.mu.Unlock()
	if run.remaining == 0 || run.ctx.Err() != nil {
		return nil, errLookupChanged
	}
	rows := make([]serviceSample, len(run.endpoints))
	var pending sync.WaitGroup
	for i := range run.endpoints {
		pending.Go(func() { rows[i] = run.measure(&run.endpoints[i]) })
	}
	pending.Wait()
	if run.ctx.Err() != nil {
		return nil, errLookupChanged
	}
	run.remaining--
	done := run.remaining == 0 || !slices.ContainsFunc(rows, func(row serviceSample) bool { return row.Issue == "" })
	if done {
		r.serviceRuns.CompareAndDelete(token, run)
		run.cancel()
	}
	return map[string]any{"results": rows, "done": done}, nil
}

func (run *servicePlan) permitsLookup() bool {
	choice := run.r.lookupChoice(run.id, run.req.Host, run.epoch)
	return run.ctx.Err() == nil && slices.Contains(choice.Servers, run.req.Server)
}

func (run *servicePlan) resolve(e *serviceEndpoint) string {
	if !run.permitsLookup() {
		return "DNS route changed."
	}
	kind := dnsmessage.TypeA
	if e.family == 6 {
		kind = dnsmessage.TypeAAAA
	}
	q, wire, err := newLookupQuery(hostname(run.req.Host), kind)
	if err != nil {
		return "Invalid host."
	}
	var msg dnsmessage.Message
	if run.req.Server == peerDirectory {
		run.r.mu.RLock()
		reply := magicAnswer(q, run.r.tailStatus(run.id))
		run.r.mu.RUnlock()
		err = msg.Unpack(reply)
	} else {
		ctx, stop := context.WithTimeout(run.ctx, 5*time.Second)
		defer stop()
		msg, _, err = run.queryResolver(ctx, run.req.Server, q, wire, run.permitsLookup)
	}
	if !run.permitsLookup() {
		return "DNS route changed."
	}
	if err != nil {
		return "No valid DNS reply."
	}
	if msg.RCode != dnsmessage.RCodeSuccess {
		return "DNS · " + dnsCode(msg.RCode)
	}
	e.chain = answerChain(&msg, q.Questions[0])
	if e.chain.invalid {
		return "Invalid DNS answer."
	}
	for _, ip := range e.chain.addresses {
		if ip.Is4() == (e.family == 4) {
			e.ip = ip
			return ""
		}
	}
	return "No address for this IP version."
}

func (run *servicePlan) path(e *serviceEndpoint) (*savedDevice, string) {
	r, req := run.r, run.req
	if req.Server != "" && !run.permitsLookup() {
		return nil, "The DNS route changed."
	}
	r.mu.RLock()
	defer r.mu.RUnlock()
	if !r.serviceCurrent(run.epoch) || run.ctx.Err() != nil {
		return nil, "Connection changed."
	}
	var device *savedDevice
	var name string
	if req.DeviceID != "" {
		device = r.conf.Profile.devices.real[deviceEndpoint{e.ip, run.id}]
		if device == nil || device.ID != req.DeviceID {
			return nil, "Saved device changed."
		}
		name = hostname(device.Hostname)
	} else if req.Server != "" {
		name = hostname(req.Host)
		if req.Server == peerDirectory {
			status := r.tailStatus(run.id)
			if status == nil || !slices.Contains(peerAddresses(name, status.Peers), e.ip) {
				return nil, "Tailscale device changed."
			}
		} else if issue := r.serviceAnswerIssue(req, e.chain); issue != "" {
			return nil, issue
		}
	}
	return device, r.serviceIssue(run.id, e.ip, name, device)
}

func (run *serviceRun) measure(e *serviceEndpoint) serviceSample {
	if !e.ip.IsValid() && e.issue == "" {
		start := time.Now()
		e.issue = run.resolve(e)
		e.dnsUs = max(1, time.Since(start).Microseconds())
	}
	row := serviceSample{Family: e.family, DNSUs: e.dnsUs, Issue: e.issue}
	if e.ip.IsValid() {
		row.IP = e.ip.String()
	}
	if row.Issue != "" {
		return row
	}
	device, issue := run.path(e)
	if issue != "" {
		e.issue, row.Issue = issue, issue
		return row
	}
	dst := netip.AddrPortFrom(e.ip, uint16(run.req.Port))
	ctx, cancel := context.WithTimeout(run.ctx, 5*time.Second)
	defer cancel()
	start := time.Now()
	conn, err := run.r.openSocket(ctx, run.epoch, run.id, "tcp", dst, device, socketOrigin{reason: "check"})
	row.ElapsedUs = max(1, time.Since(start).Microseconds())
	if conn != nil {
		conn.Close()
	}
	if err != nil {
		var netErr net.Error
		switch {
		case connectionRefused(err):
			row.Failure = "Connection refused"
		case ctx.Err() != nil || errors.As(err, &netErr) && netErr.Timeout():
			row.Failure = "Timed out"
		case errors.Is(err, syscall.ENETUNREACH), errors.Is(err, syscall.EHOSTUNREACH):
			row.Failure = "Unreachable"
		case errors.Is(err, errOffline):
			e.issue, row.Issue = "Route unavailable.", "Route unavailable."
			row.ElapsedUs = 0
		default:
			row.Failure = "Connection failed"
		}
	}
	return row
}
