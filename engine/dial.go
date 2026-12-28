package main

import (
	"context"
	"net"
	"net/netip"
	"syscall"
	"time"

	"lunanet/flow"
)

type socketOrigin struct {
	reason string
	event  *event
}

type socketOpener func(context.Context, uint64, string, string, netip.AddrPort) (net.Conn, error)

func (r *router) opener(origin socketOrigin) socketOpener {
	return func(ctx context.Context, epoch uint64, id, proto string, dst netip.AddrPort) (net.Conn, error) {
		return r.openSocket(ctx, epoch, id, proto, dst, nil, origin)
	}
}

func (r *router) openSocket(ctx context.Context, epoch uint64, id, proto string, dst netip.AddrPort, device *savedDevice, origin socketOrigin) (net.Conn, error) {
	r.mu.RLock()
	session, version := r.sessionLocked()
	l := r.links[id]
	allow := !r.conf.Profile.NoDirect
	handle, ssid := r.conf.Env.Handle, r.conf.Env.SSID
	needsWifi := device != nil && device.requiresWifi()
	networkAllowed := !needsWifi || device.networkIssue(r.conf.Env) == ""
	_, reserved := r.conf.Profile.devices.virtual[dst.Addr()]
	r.mu.RUnlock()
	if reserved || !networkAllowed || version != epoch || session.Err() != nil || ctx.Err() != nil || !dst.IsValid() || dst.Port() == 0 ||
		dst.Addr().Is4In6() || dst.Addr().IsUnspecified() || dst.Addr().IsMulticast() || dst.Addr().Zone() != "" ||
		(proto != "tcp" && proto != "udp") {
		return nil, errOffline
	}
	wait, cancel := context.WithCancel(ctx)
	defer cancel()
	defer context.AfterFunc(session, cancel)()
	if l != nil {
		return l.dialFor(wait, proto, dst, origin)
	}
	if allow && (id == "direct" || id == "lan" && local(dst.Addr())) {
		dialer := net.Dialer{}
		if needsWifi {
			// Don't let a handoff between policy and connect send SMB
			// or another private service to a different network.
			if r.host == nil || handle == "" {
				return nil, errOffline
			}
			if device.AnyWifi || device.TrustedNetwork != "" {
				ssid = ""
			}
			dialer.Control = func(_, _ string, raw syscall.RawConn) error {
				var bound bool
				err := raw.Control(func(fd uintptr) {
					q := map[string]any{
						"op": "bindWifi", "fd": fd, "handle": handle, "ip": dst.Addr().String(),
						"wifi": ssid, "anyWifi": device.AnyWifi,
					}
					if device.TrustedNetwork != "" {
						q["trustedNetwork"], q["fingerprint"] = device.TrustedNetwork, device.fingerprint
					}
					if r.host(q, &bound) != nil {
						bound = false
					}
				})
				if err != nil || !bound {
					return errOffline
				}
				return nil
			}
		}
		return dialer.DialContext(wait, proto, dst.String())
	}
	return nil, errOffline
}

func (r *router) owner(p packet, src netip.AddrPort) owner {
	var o owner
	if r.host != nil {
		query := map[string]any{
			"op": "owner", "proto": p.Protocol, "src": src.Addr().String(),
			"sport": src.Port(), "dst": p.IP.String(), "port": p.Port,
		}
		if err := r.host(query, &o); err != nil {
			return owner{}
		}
	}
	return o
}

type attemptBudgets struct {
	first, other time.Duration
	backupIndex  int
}

func (b attemptBudgets) timeout(index int) time.Duration {
	if index == 0 || index == b.backupIndex {
		return b.first
	}
	return b.other
}

// Reserve time for the first server on each route without increasing the
// overall budget. A turn can reorder servers, so budgets belong to slots.
func allocateTimeouts(routes []attempt) attemptBudgets {
	const total = 18 * time.Second
	if len(routes) <= 9 {
		share := min(8*time.Second, total/time.Duration(max(1, len(routes))))
		return attemptBudgets{first: share, other: share}
	}
	b := attemptBudgets{first: 2 * time.Second}
	reserved := 1
	// Unconfirmed UDP peers can appear after the other route.
	for i, a := range routes {
		if a.alternate != routes[0].alternate {
			b.backupIndex = i
			reserved++
			break
		}
	}
	b.other = (total - b.first*time.Duration(reserved)) / time.Duration(len(routes)-reserved)
	return b
}

func (r *router) dialCaptured(ctx context.Context, proto string, src, dst netip.AddrPort, journal *packetJournal, client *flow.Client) (net.Conn, error) {
	if !r.stats.room(ctx) {
		return nil, errOffline
	}
	p := packet{source: src.Addr(), IP: dst.Addr(), Port: int(dst.Port()), Protocol: proto}
	p.owner = r.owner(p, src)
	r.mu.RLock()
	session, epoch := r.sessionLocked()
	if session.Err() != nil || ctx.Err() != nil {
		r.mu.RUnlock()
		return nil, errOffline
	}
	p.network = r.conf.Env
	if dst.Port() == 53 {
		socket := r.dnsSocket(p, src.Port(), journal)
		r.mu.RUnlock()
		return socket, nil
	}
	// Resolve the owner while the Android TCP socket is still connecting.
	// Only accept locally if the name can change this app's decision.
	// The fast path must use the same clock for the scope check and
	// the decision, including at a schedule or expiration boundary.
	now := time.Now()
	var started time.Time
	var readFailure string
	pr := &r.conf.Profile
	p.TunnelStates = r.tunnelSnapshot()
	r.meter.sample(&p, pr, now)
	if client != nil && pr.needsWebsite(&p, now) {
		device := pr.usesDevice
		r.mu.RUnlock()
		started = now
		readFailure = p.readWebsite(session, client)
		if device {
			p.deviceState = r.readDevice()
		}
		now = time.Now()
		r.mu.RLock()
		if session.Err() != nil || r.epoch != epoch || ctx.Err() != nil {
			r.mu.RUnlock()
			return nil, errOffline
		}
		p.TunnelStates = r.tunnelSnapshot()
		r.meter.sample(&p, pr, now)
	}
	match := r.cache.lookup(p)
	if p.Domain == "" {
		p.Domain = match.domain
	} else if (p.websiteSource == "outer" || p.websiteSource == "quic") && match.domain != p.Domain {
		// A shared public name can conceal the hostname selected by the
		// browser. Keep a unique DNS match in scope, never a shared hint.
		p.otherName = match.domain
	}
	d, _, _ := r.routeDecision(p, now, newFlow)
	p.mapped = d.device
	ev := r.startEvent(p, src.Port(), d, d.Route, d.nextDeviceRoute())
	ev.since = now
	if !started.IsZero() {
		ev.since = started
		ev.details["websiteCheckMs"] = now.Sub(started).Milliseconds()
		ev.details["policyAt"] = now.UnixMilli()
		if readFailure != "" {
			ev.details["websiteIncomplete"] = true
		} else if len(client.Initial) == 0 {
			ev.details["appSilent"] = true
		}
	}
	journal.attach(ev, nil)
	ev.noteLookup(match)
	if readFailure != "" && d.Route != "block" {
		r.mu.RUnlock()
		ev.failure = readFailure
		ev.end("failed")
		return nil, errOffline
	}
	if d.Route == "block" || !r.approveLocked(ctx, ev, d.Route, match, client) {
		r.mu.RUnlock()
		ev.end("blocked")
		return nil, errOffline
	}
	routes := r.planAttempts(p, d, true)
	assignments := r.assignments
	plan := d.plan
	device := pr.usesDevice
	r.mu.RUnlock()
	budgets := allocateTimeouts(routes)
	var failure error
	var last attempt
	var change string
	for i, a := range routes {
		if session.Err() != nil || ctx.Err() != nil {
			break
		}
		timeout := budgets.timeout(i)
		if i > 0 || a.alternate {
			state := p.deviceState
			if device {
				state = r.readDevice()
			}
			r.mu.RLock()
			if epoch != r.epoch {
				r.mu.RUnlock()
				break
			}
			if i > 0 && plan != nil {
				d = plan.alternates[i-1]
				r.retryDevice(ev, d)
				if !r.approveLocked(ctx, ev, d.Route, match, client) {
					r.mu.RUnlock()
					ev.end("blocked")
					return nil, errOffline
				}
			}
			change = r.routeChange(p, d, a)
			if epoch == r.epoch && change == "" && (!r.stateAllows(ev, state, d.Route, match) || !r.stillApproved(ev, ev.p, d)) {
				change = "policy"
			}
			r.mu.RUnlock()
			if change != "" {
				break
			}
		}
		if (d.tailBackup && !a.alternate || plan != nil && a.id == "lan") && i+1 < len(routes) && proto == "tcp" {
			timeout = min(timeout, 2*time.Second)
		}
		if a.choice != nil && a.choice.first {
			ev.pendingServer = preferServer(assignments, p, routes[i:], true)
			a = routes[i]
		}
		if f := r.meter.open(p.App, a.id, false); f.blocked {
			ev.releaseServer()
			ev.noteLimit(f)
			ev.end("blocked")
			return nil, errOffline
		}
		ev.details["attempts"] = i + 1
		ev.noteServerChoice(a.choice)
		if plan != nil {
			ev.details["devicePathAttempted"] = true
		}
		last = a
		start := time.Now()
		wait, cancel := context.WithTimeout(ctx, timeout)
		// Translate only the upstream socket. The app and packet journal
		// keep the same virtual destination across all attempts.
		target := dst
		if d.device != nil {
			target = netip.AddrPortFrom(d.device.IP, dst.Port())
		}
		c, err := r.openSocket(wait, epoch, a.id, proto, target, d.device, socketOrigin{p.attributedApp(), ev})
		if err != nil && wait.Err() == context.DeadlineExceeded {
			err = context.DeadlineExceeded
		}
		cancel()
		ev.noteAttempt(a, start, err)
		if err != nil {
			ev.releaseServer()
			failure = err
			continue
		}
		state := p.deviceState
		if device {
			state = r.readDevice()
		}
		r.mu.RLock()
		change = r.routeChange(p, d, a)
		if epoch == r.epoch && change == "" && !r.stateAllows(ev, state, d.Route, match) {
			change = "policy"
		}
		if r.epoch != epoch || session.Err() != nil || ctx.Err() != nil || change != "" || !r.stillApproved(ev, ev.p, d) {
			r.mu.RUnlock()
			c.Close()
			break
		}
		if f := r.meter.open(p.App, a.id, true); f.blocked {
			r.mu.RUnlock()
			c.Close()
			ev.releaseServer()
			ev.noteLimit(f)
			ev.end("blocked")
			return nil, errOffline
		}
		ev.routed(r.metadata(a.id), a.alternate)
		r.noteEndpoint(ev, a.id)
		ev.noteTailnet(r.claims[a.id])
		if l := r.links[a.id]; l != nil && l.cfg.Kind == "wg" {
			if a.choice != nil && a.choice.Stick != "" && proto == "udp" {
				// Opening a UDP socket says nothing about the remote peer.
				ev.udpAssignments = r.assignments
			} else {
				ev.endSession = r.assignments.record(p, a.id, a.choice, time.Now())
				ev.releaseServer()
			}
		}
		conn := ev.track(c)
		r.mu.RUnlock()
		return conn, nil
	}
	r.mu.RLock()
	if session.Err() != nil || ctx.Err() != nil || r.epoch != epoch {
		// The old account may no longer exist. Only use the labels captured
		// when the rule was evaluated, never the replacement network's map.
		if d.tailBackup && last.alternate {
			name, _ := ev.details["fallbackName"].(string)
			ev.routed(connection{ID: last.id, Name: name, Kind: "tail"}, false)
		}
		ev.failure = "The connection was interrupted before it opened."
	} else if change == "policy" {
		ev.failure = "The rule conditions changed while the connection was opening."
	} else if change != "" && d.device != nil {
		ev.failure = "The saved device’s route changed while the connection was opening."
	} else if change != "" {
		ev.failure = "The Tailscale route changed while the connection was opening."
		if d.tailBackup {
			ev.details["tailBackupReason"] = change
		}
		if last.id == "" {
			ev.details["attempts"] = 0
		}
	} else if failure != nil {
		c := r.metadata(last.id)
		ev.routed(c, false)
		r.noteEndpoint(ev, last.id)
		ev.noteTailnet(r.claims[last.id])
		ev.failure = ev.p.dialFailure(c, failure)
		if last.alternate && isDirect(last.id) {
			ev.failure = "Direct backup · " + ev.failure
		}
	}
	r.mu.RUnlock()
	ev.releaseServer()
	ev.end("failed")
	return nil, errOffline
}
