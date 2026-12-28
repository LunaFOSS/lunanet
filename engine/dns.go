package main

import (
	"context"
	"encoding/binary"
	"errors"
	"io"
	"net"
	"net/netip"
	"strings"
	"time"

	"golang.org/x/net/dns/dnsmessage"
	"lunanet/tailnet"
)

func peerName(domain, name string) bool {
	name = hostname(name)
	return domain != "" && (domain == name || !strings.Contains(domain, ".") && strings.HasPrefix(name, domain+"."))
}

func responseFor(q dnsmessage.Message, code dnsmessage.RCode) dnsmessage.Message {
	return dnsmessage.Message{Header: dnsmessage.Header{ID: q.ID, Response: true, RecursionDesired: q.RecursionDesired, RecursionAvailable: true, RCode: code}, Questions: q.Questions}
}

func peerAddresses(domain string, peers []tailnet.Peer) []netip.Addr {
	var addresses []netip.Addr
	for _, peer := range peers {
		if !peerName(domain, peer.Name) {
			continue
		}
		for _, text := range peer.IPs {
			if ip, err := netip.ParseAddr(text); err == nil {
				addresses = append(addresses, ip)
			}
		}
		break
	}
	return addresses
}

func answer(q dnsmessage.Message, peers []tailnet.Peer, code dnsmessage.RCode) []byte {
	if code == dnsmessage.RCodeSuccess {
		name := hostname(q.Questions[0].Name.String())
		return addressAnswer(q, peerAddresses(name, peers))
	}
	out := responseFor(q, code)
	b, _ := out.Pack()
	return b
}

func validDNSHost(name string) bool { return validDNSName(name, false) }

// Service labels such as _https._tcp are allowed for record lookups and
// passive host labels, never for a resolver or an HTTPS destination.
func validDNSName(name string, allowUnderscore bool) bool {
	if len(name) > 253 {
		return false
	}
	for label := range strings.SplitSeq(name, ".") {
		if len(label) == 0 || len(label) > 63 || label[0] == '-' || label[len(label)-1] == '-' {
			return false
		}
		for _, c := range label {
			if !(c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z' || c >= '0' && c <= '9' || c == '-' || allowUnderscore && c == '_') {
				return false
			}
		}
	}
	return true
}

func readFrame(c io.Reader, stream bool) ([]byte, error) {
	if !stream {
		buf := make([]byte, 65535)
		n, err := c.Read(buf)
		return buf[:n], err
	}
	var hdr [2]byte
	if _, err := io.ReadFull(c, hdr[:]); err != nil {
		return nil, err
	}
	buf := make([]byte, binary.BigEndian.Uint16(hdr[:]))
	_, err := io.ReadFull(c, buf)
	return buf, err
}

func writeFrame(c io.Writer, stream bool, b []byte) error {
	if stream {
		b = append(binary.BigEndian.AppendUint16(nil, uint16(len(b))), b...)
	}
	n, err := c.Write(b)
	if err == nil && n != len(b) {
		return io.ErrShortWrite
	}
	return err
}

const (
	dnsLookupTimeout  = 8 * time.Second
	dnsAttemptTimeout = 3 * time.Second
)

type dnsSession struct {
	r     *router
	ctx   context.Context
	epoch uint64
	open  socketOpener
}

type pendingDNSConn struct {
	net.Conn
	wait time.Duration
}

func (c pendingDNSConn) IdleTimeout() time.Duration { return c.wait }

// The router lock ties a DNS socket to the policy in effect when it was opened.
func (r *router) dnsSocket(p packet, src uint16, journal *packetJournal) net.Conn {
	ctx, epoch := r.sessionLocked()
	s := dnsSession{r: r, ctx: ctx, epoch: epoch}
	a, b := net.Pipe()
	go func() {
		defer b.Close()
		stop := context.AfterFunc(ctx, func() { b.Close() })
		defer stop()
		stream := p.Protocol == "tcp"
		for {
			query, e := readFrame(b, stream)
			if e != nil || len(query) < 12 {
				return
			}
			// A DNS socket can outlive several device transitions. Sample
			// the question without changing the socket's routing identity.
			p.deviceState = r.readDevice()
			resp := s.resolveCaptured(p, src, query, journal)
			if len(resp) == 0 || ctx.Err() != nil || writeFrame(b, stream, resp) != nil {
				return
			}
		}
	}()
	if cfg := &r.conf.Profile.Interactive; p.Protocol == "udp" && cfg.modeFor(p.App) == "ask" {
		return pendingDNSConn{a, time.Duration(cfg.Timeout+10) * time.Second}
	}
	return a
}

func (s dnsSession) exchange(ctx context.Context, id string, endpoint resolverEndpoint, query []byte, allowed func() bool, ev *event) ([]byte, error) {
	if err := ctx.Err(); err != nil {
		return nil, err
	}
	if !endpoint.addr.IsValid() || len(query) < 12 || len(query) > 65535 {
		return nil, errOffline
	}
	sent := false
	blocked := func(f budgetFact) error {
		ev.book.mu.Lock()
		ev.noteLimit(f)
		if sent {
			ev.details["budgetQuerySent"] = true
		}
		ev.book.mu.Unlock()
		return errBudget
	}
	a := ev.reserveBytes(len(query), true)
	if a.bytes == 0 {
		return nil, blocked(a.limit)
	}
	// Don't dial another resolver when even the query exceeds the allowance.
	defer func() {
		if !sent {
			ev.charge(a, 0, true)
		}
	}()
	conn, err := s.open(ctx, s.epoch, id, endpoint.protocol(), endpoint.addr)
	if err != nil {
		return nil, err
	}
	defer conn.Close()
	stop := context.AfterFunc(ctx, func() { conn.Close() })
	defer stop()
	if err := ctx.Err(); err != nil {
		return nil, err
	}
	deadline, _ := ctx.Deadline()
	if err := conn.SetDeadline(deadline); err != nil {
		return nil, err
	}
	onSent := func() error {
		sent = true
		if f := ev.charge(a, len(query), true); f.blocked {
			return blocked(f)
		}
		return nil
	}
	data, err := endpoint.exchange(ctx, conn, query, nil, allowed, onSent)
	if len(data) > 0 {
		a = ev.reserveBytes(len(data), true)
		if a.bytes == 0 {
			return nil, blocked(a.limit)
		}
		ev.charge(a, len(data), false)
	}
	return data, err
}

func magicAnswer(q dnsmessage.Message, status *tailnet.Status) []byte {
	if status == nil || status.State != "Running" || status.Suffix == "" {
		return nil
	}
	domain := hostname(q.Questions[0].Name.String())
	if ip := reverseAddress(domain); ip.IsValid() {
		return reverseAnswer(q, status, ip)
	}
	for _, peer := range status.Peers {
		if peerName(domain, peer.Name) {
			return answer(q, []tailnet.Peer{peer}, dnsmessage.RCodeSuccess)
		}
	}
	return answer(q, nil, dnsmessage.RCodeNameError)
}

func validReply(q dnsmessage.Message, b []byte) bool {
	var p dnsmessage.Parser
	h, err := p.Start(b)
	if err != nil || !h.Response || h.ID != q.ID || h.OpCode != q.OpCode {
		return false
	}
	expected := q.Questions[0]
	got, err := p.Question()
	// Some resolvers return an error with just the matching DNS header.
	if err == dnsmessage.ErrSectionDone && h.RCode != dnsmessage.RCodeSuccess {
		return true
	}
	if err != nil || !strings.EqualFold(got.Name.String(), expected.Name.String()) || got.Class != expected.Class || got.Type != expected.Type {
		return false
	}
	_, err = p.Question()
	return err == dnsmessage.ErrSectionDone
}

func dnsCode(code dnsmessage.RCode) string {
	codes := [...]string{
		"NOERROR", "FORMERR", "SERVFAIL", "NXDOMAIN", "NOTIMP", "REFUSED",
		"YXDOMAIN", "YXRRSET", "NXRRSET", "NOTAUTH", "NOTZONE", "DSOTYPENI",
		16: "BADVERS", "BADKEY", "BADTIME", "BADMODE", "BADNAME", "BADALG", "BADTRUNC", "BADCOOKIE",
	}
	if int(code) < len(codes) && codes[code] != "" {
		return codes[code]
	}
	return code.String()
}

func dnsType(kind dnsmessage.Type) string {
	switch kind {
	case 64:
		return "SVCB"
	case 65:
		return "HTTPS"
	default:
		return strings.TrimPrefix(kind.String(), "Type")
	}
}

func (s dnsSession) resolveCaptured(p packet, src uint16, query []byte, journal *packetJournal) []byte {
	r := s.r
	if !r.stats.room(s.ctx) {
		return nil
	}
	r.mu.RLock()
	if s.ctx.Err() != nil || s.epoch != r.epoch || len(query) < 12 {
		r.mu.RUnlock()
		return nil
	}
	r.pendingDNS.Add(1)
	defer r.pendingDNS.Done()
	p.Query = true
	p.Domain = ""
	p.network = r.conf.Env
	p.TunnelStates = r.tunnelSnapshot()
	pr := &r.conf.Profile
	var q dnsmessage.Message
	captureQuestion := func(ev *event) {
		journal.attach(ev, query)
		ev.sent = ev.append(nil, query)
		ev.up = int64(len(query))
	}
	if q.Unpack(query) != nil || q.Response || len(q.Questions) != 1 {
		// Keep malformed or ambiguous DNS messages visible locally. A policy
		// decision about a website or private name needs a single question.
		ev := r.startEvent(p, src, decision{Route: "block", Reason: "Invalid or unsupported DNS request"}, "", "")
		captureQuestion(ev)
		ev.endDNS("failed", "", dnsReply{result: "UNKNOWN"}, nil)
		r.mu.RUnlock()
		return nil
	}
	p.Domain = hostname(q.Questions[0].Name.String())
	at := time.Now()
	r.meter.sample(&p, pr, at)
	d, private, _ := r.routeDecision(p, at, newFlow)
	id, magic, source, targets := r.planDNS(p, &d, private)
	assignments := r.assignments
	// A map can change without replacing the router session. Reapply rules
	// only if this name's automatic match changed, preserving named choices.
	// Call under r.mu after checking the session.
	checkMaps := pr.TailRoutes && len(r.claims) > 0
	device := pr.usesDevice
	checkState := device || pr.usesSchedule || len(pr.stateTunnels) > 0
	sameRoute := func() bool {
		current, _ := r.tailRoute(p, false)
		if current == private {
			return true
		}
		next := pr.decideFor(p, at, current, recheckFlow, r.host)
		route, local := r.dnsRoute(next, current)
		return route == id && local == magic && next.Bypass == d.Bypass
	}
	if d.Route != "block" && d.DNS == "block" {
		d.Rule, d.Reason = d.DNSRule, "Default"
		if d.Rule != "" {
			d.Reason = "Rule"
		}
	}
	fallback := d.dnsBackup(pr)
	if magic || id == "block" || d.ProtectedBackup != "" && (len(targets) == 0 || !targets[len(targets)-1].backupRoute) {
		fallback = ""
	}
	ev := r.startEvent(p, src, d, id, fallback)
	ev.details["dnsSource"] = source
	if d.dnsNoFallback {
		ev.details["dnsNoFallback"] = true
	}
	if (source == "profile" || source == "rule") && (d.DNS == "" || d.DNS == "route") && id == d.Route {
		ev.details["dnsFollowsApp"] = true
	}
	ev.since = at
	captureQuestion(ev)
	kind := dnsType(q.Questions[0].Type)
	ev.details["dnsId"] = q.ID
	ev.routed(r.metadata(id), false)
	if d.DNSRule != "" {
		ev.reason += " · DNS rule " + d.DNSRule
	}
	var response []byte
	var winner resolver
	status := "failed"
	if id != "block" && !r.approveLocked(s.ctx, ev, id, association{}, nil) {
		id, magic = "block", false
	}
	switch {
	case id == "block":
		targets = nil
		ev.details["dnsTransport"] = "local"
		status = "blocked"
		response = answer(q, nil, dnsmessage.RCodeRefused)
	case id == localAnswer:
		ev.details["dnsTransport"] = localAnswer
		if d.device != nil && len(d.answers) == 0 {
			response = ptrAnswer(q, hostname(d.device.Hostname))
		} else {
			response = addressAnswer(q, d.answers)
		}
	case magic:
		ev.details["dnsTransport"] = "magic"
		ev.reason += " · MagicDNS"
	}
	r.mu.RUnlock()
	reply := dnsReply{result: "OTHER_ERROR"}
	changed, expired := false, false
	var exception dnsFinding
	if len(d.dnsChecks) > 0 {
		exception = d.dnsChecks[0]
	}
	if len(targets) > 0 {
		if s.open == nil {
			reason := "dns"
			if app := p.attributedApp(); app != "" {
				reason += ":" + app
			}
			s.open = r.opener(socketOrigin{reason, ev})
		}
		var allowed func() bool
		if checkMaps || checkState || ev.details["interactive"] != nil || exception.Expires > 0 {
			allowed = func() bool {
				state := p.deviceState
				if device {
					state = r.readDevice()
				}
				r.mu.RLock()
				defer r.mu.RUnlock()
				if s.ctx.Err() != nil || s.epoch != r.epoch {
					return false
				}
				changed = checkMaps && !sameRoute() || checkState && !r.stateAllows(ev, state, id, association{}) ||
					!r.stillApproved(ev, p, d)
				if now := time.Now().UnixMilli(); exception.Expires > 0 && now >= exception.Expires {
					// A broader all-app exception might still be active.
					exception = pr.except(p, dnsFinding{Kind: "query", Action: "block", List: d.List}, now)
					expired = exception.Action == "block"
				}
				return !changed && !expired
			}
		}
		ctx, cancel := context.WithTimeout(s.ctx, dnsLookupTimeout)
		defer cancel()
		defer ev.releaseServer()
		var previous resolverMiss
		for i, t := range targets {
			if ctx.Err() != nil || changed || expired || (i > 0 || t.backupRoute || exception.Expires > 0) && allowed != nil && !allowed() {
				break
			}
			if t.choice != nil && t.choice.first {
				ev.pendingServer = preferServer(assignments, p, targets[i:], true)
				t = targets[i]
			}
			ev.beginLookup(kind, i+1, t, previous)
			b, attempt, err := s.tryResolver(ctx, ev, t, query, allowed)
			reply = attempt
			if reply.interrupted || err == errBadDNSReply {
				break
			}
			if err == errBudget {
				response = answer(q, nil, dnsmessage.RCodeRefused)
				status = "blocked"
				break
			}
			if err != nil {
				if i+1 == len(targets) || t.choice != targets[i+1].choice {
					ev.releaseServer()
				}
				if i+1 < len(targets) && reply.elapsed != nil {
					previous = resolverMiss{Route: eventLabel(t.c.ID), Name: eventLabel(t.c.Name),
						Server: t.server, Result: reply.result, Backup: t.backupRoute, Elapsed: *reply.elapsed}
				}
				continue
			}
			// Reading the question must never cause another lookup. Relay
			// matching responses, including SERVFAIL, unchanged. Reject
			// mismatched replies locally without querying a second server.
			if validReply(q, b) {
				response, winner = b, t
			}
			break
		}
	}
	r.mu.RLock()
	defer r.mu.RUnlock()
	if s.ctx.Err() != nil || s.epoch != r.epoch {
		reply.interrupted = true
		reply.result = "OTHER_ERROR"
		ev.endDNS("failed", kind, reply, nil)
		return nil
	}
	if expired {
		reply.interrupted = true
		status = "blocked"
		response = answer(q, nil, dnsmessage.RCodeRefused)
	} else if changed || checkMaps && id != "block" && !sameRoute() {
		// Do not replay on a new path or seed the cache from the old one.
		reply.interrupted = true
		reply.failure = "The DNS route changed during this lookup."
		reply.result = "OTHER_ERROR"
		response = nil
	} else if magic {
		// A device may have changed addresses within the same account.
		response = magicAnswer(q, r.tailStatus(id))
	}
	if response != nil && status != "blocked" {
		status = "closed"
		var upstream *profile
		if !magic && id != localAnswer {
			upstream = pr
		}
		if reply.inspect(ev, response, q.Questions[0], &r.cache, upstream) {
			status = "blocked"
			response = answer(q, nil, dnsmessage.RCodeRefused)
		} else if reply.retryTCP {
			retry := responseFor(q, dnsmessage.RCodeSuccess)
			retry.Truncated = true
			response, _ = retry.Pack()
			reply.code = "NOERROR"
		} else if reply.code == "NOERROR" && reply.result != "TRUNCATED" && reply.result != "UNKNOWN" {
			r.assignments.record(p, winner.c.ID, winner.choice, time.Now())
		}
	} else if response == nil {
		reply.code = "SERVFAIL"
		response = answer(q, nil, dnsmessage.RCodeServerFailure)
	} else {
		reply.code, reply.result = "REFUSED", "REFUSED"
	}
	if exception.Kind != "" && exception != d.dnsChecks[0] {
		if len(reply.checks) == 0 {
			reply.checks = []dnsFinding{exception}
		} else {
			reply.checks[0] = exception
		}
	}
	reply.profileID = pr.ID
	ev.endDNS(status, kind, reply, response)
	return response
}

// A bandwidth wait uses the overall deadline, never a resolver's timeout.
// Mark local interruptions separately so they cannot trigger a backup.
func (s dnsSession) tryResolver(ctx context.Context, ev *event, target resolver, query []byte, allowed func() bool) ([]byte, dnsReply, error) {
	if _, err := ev.pace(ctx, true, len(query), true); err != nil {
		return nil, bandwidthTimeout(), err
	}
	start := time.Now()
	attempt, cancel := context.WithTimeout(ctx, dnsAttemptTimeout)
	data, err := s.exchange(attempt, target.c.ID, target.endpoint, query, allowed, ev)
	if err != nil && err != errBudget && attempt.Err() == context.DeadlineExceeded {
		err = context.DeadlineExceeded
	}
	cancel()
	elapsed := time.Since(start).Milliseconds()
	reply := dnsReply{result: "OTHER_ERROR"}
	if err != errBudget || ev.details["budgetQuerySent"] == true {
		reply.elapsed = &elapsed
	}
	if err == errBudget || err == errBadDNSReply {
		return nil, reply, err
	}
	if err != nil {
		var netErr net.Error
		if errors.As(err, &netErr) && netErr.Timeout() {
			reply.result = "TIMEOUT"
		}
		// The app usually sees a synthetic IP. Check the actual resolver.
		ip := target.endpoint.addr.Addr()
		if detail := ev.p.directFailure(target.c.ID, ip, err); detail != "" {
			reply.failure = "Direct DNS " + ip.String() + " · " + detail
		}
		return nil, reply, err
	}
	if _, err := ev.pace(ctx, false, len(data), true); err != nil {
		reply = bandwidthTimeout()
		reply.elapsed = &elapsed
		return nil, reply, err
	}
	reply.server, _, _ = strings.Cut(target.server, "#")
	return data, reply, nil
}
