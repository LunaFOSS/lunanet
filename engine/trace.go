package main

import (
	"net/netip"
	"slices"
	"time"
)

func (r *router) trace(s settings, p packet, scenario failureScenario, links ...simulationLink) (map[string]any, error) {
	saved, err := s.preparePolicy()
	if err != nil {
		return nil, err
	}
	known, err := r.loadClaims(s)
	if err != nil {
		return nil, err
	}
	r.mu.RLock()
	defer r.mu.RUnlock()
	sim, modeled := r.traceRouterLocked(s, known, scenario, links)
	p.Domain = hostname(p.Domain)
	if p.Query && (p.TestAliases != "" || p.TestAddresses != "") {
		chain, err := p.testAnswer()
		if err != nil {
			return nil, err
		}
		p.testDNS = &chain
	}
	if p.Network != s.Env.Network || p.SSID != s.Env.SSID {
		p.Trusted = nil
	} else if p.Trusted == nil {
		p.Trusted = s.Env.Trusted
	}
	scenario.apply(&p, &s.Profile, nil)
	// A simulated network cannot borrow the phone's current routes or DNS.
	if scenario.Network != "" || p.Network != s.Env.Network || p.SSID != s.Env.SSID {
		sim.conf.Env.LANRoutes = nil
		sim.conf.Env.Servers = []string{unknownResolver}
		modeled = true
	} else if s.sameSelection(r.conf) {
		sim.assignments = r.assignments
	}
	sim.conf.Env.Network, sim.conf.Env.SSID, sim.conf.Env.Trusted = p.Network, p.SSID, p.Trusted
	now := time.Now()
	sim.publishTunnels()
	readings := sim.tunnelSnapshot()
	for id, value := range p.TunnelStates {
		if _, known := readings[id]; known && !scenario.tunnelFailed(id, s.Profile.wirePaths) && p.Network != "offline" {
			readings[id] = value
		}
	}
	p.TunnelStates = readings
	// A stopped profile can still have saved usage. Advance its periods in
	// isolation and prefer live totals over a potentially older checkpoint.
	meter := &r.meter
	if saved != nil && (r.conf.Profile.ID != s.Profile.ID || !meter.active.Load()) {
		meter = &sim.meter
		meter.configure(&s, saved, now)
	}
	meter.sample(&p, &s.Profile, now)
	return sim.tracePacket(p, now, scenario, modeled), nil
}

// A trace can reuse a running VPN only when it would use the same complete
// path. Keep live clients in the local trace router for the duration of r.mu.
func (r *router) traceRouterLocked(s settings, known map[string]*tailClaims, scenario failureScenario, links []simulationLink) (*router, bool) {
	if known == nil {
		known = r.claims
	}
	for id := range r.links {
		r.tailStatus(id)
	}

	if !scenario.active() {
		links = nil
	}
	sim := simulationRouter(&s.Profile, links, scenario)
	sim.conf, sim.claims, sim.host = s, known, r.host
	modeled := false
	for _, id := range s.Profile.Enabled {
		if scenario.pathFailed(id, s.Profile.wirePaths) {
			continue
		}
		if r.links[id] != nil && slices.Equal(s.Profile.wirePaths[id], r.conf.Profile.wirePaths[id]) {
			sim.links[id] = r.links[id]
			for prev := r.links[id].parent; prev != nil; prev = prev.parent {
				if sim.transit == nil {
					sim.transit = make(map[string]*link)
				}
				sim.transit[prev.cfg.sourceID()] = prev
			}
		} else if l := sim.links[id]; l != nil {
			if l.cfg.Kind == "tail" {
				// No live device map. Don't invent a private path.
				delete(sim.links, id)
			} else {
				modeled = true
			}
		}
	}
	return sim, modeled
}

// A DNS test and each follow-up share the policy and network snapshot.
// Withdrawing a subnet for one address must not remove a tailnet's peers
// from later tests, including MagicDNS on that same account.
func (sim *router) tracePacket(p packet, now time.Time, scenario failureScenario, modeled bool) map[string]any {
	var omitted map[string]*link
	for _, id := range scenario.Private {
		history := sim.claims[id]
		target := p
		if v := sim.conf.Profile.devices.pathFor(p.IP, id); v != nil {
			target.IP = v.IP
		}
		if p.Query {
			target.Query, target.IP = false, reverseAddress(p.Domain)
		}
		if history != nil && sim.links[id] != nil && history.claimed(target) {
			if omitted == nil {
				omitted = make(map[string]*link)
			}
			omitted[id] = sim.links[id]
			delete(sim.links, id)
		}
	}
	d, tail, detail := sim.routeDecision(p, now, simulate)
	var outcome simulatedOutcome
	result := map[string]any{"modeled": modeled}
	sim.noteDevice(result, d.device, p)
	if d.plan != nil {
		result["devicePathReason"] = d.plan.reason
	}
	access := d
	var targets []resolver
	var dnsID string
	var magic, missing bool
	if p.Query {
		id, m := sim.dnsRoute(d, tail)
		missing = slices.Contains(sim.conf.Env.Servers, unknownResolver) && unresolvedDNS(d, &sim.conf.Profile, id, m)
		dnsID, magic, _, targets = sim.protectedDNS(p, &d, tail)
		access = d
		access.Route = dnsID
	}
	interactive := sim.conf.Profile.previewAccess(p, &access, sim.host)
	if interactive == "block" {
		d = access
		dnsID, magic = "block", false
	}
	if p.Query {
		outcome = scenario.dnsOutcome(sim, p, dnsID, magic, targets, !modeled || magic)
		if missing {
			outcome.Issue = "The network’s DNS server list is unknown."
		}
		result["dnsRoute"], result["magicDNS"] = dnsID, magic
	} else {
		if d.device != nil {
			result["devicePaths"] = sim.traceDevicePaths(p, d, interactive)
		}
		outcome = scenario.connectionOutcome(sim, p, d, !modeled)
	}
	if d.stateIssue == "Data budget unavailable" || d.stateIssue == "App traffic unavailable" && p.App != "" {
		outcome = simulatedOutcome{Issue: d.stateIssue + ". Enter test values in Test conditions."}
	} else if issue := sim.missingBudget(p, access, magic, targets); issue != "" {
		outcome = simulatedOutcome{Issue: issue + ". Check Test conditions."}
	}
	upstream := outcome.Route
	if p.Query {
		pr := &sim.conf.Profile
		if outcome.Issue == "" && upstream != "" && upstream != "block" && upstream != localAnswer && !magic {
			if p.testDNS != nil {
				pr.checkAnswer(p, &d, p.testDNS.aliases, p.testDNS.evidence(now))
				if d.refusedAnswer() {
					outcome.DNSRoute, outcome.Route = upstream, "block"
				} else {
					result["dnsNote"] = "The sample answer would be returned to the app."
				}
			} else if pr.inspectsAnswers(d) {
				result["dnsNote"] = "Enter sample aliases or IPs to check the answer. No DNS lookup is sent."
			}
		} else if p.testDNS != nil {
			result["dnsNote"] = "The sample answer only applies to a forwarded lookup."
		}
		if len(d.dnsChecks) > 0 {
			result["dnsChecks"] = d.dnsChecks
		}
	}
	outcome.check(scenario.Expected, interactive)
	if report := sim.previewRates(d, upstream, magic); report != (rateReport{}) {
		result["bandwidth"] = report
	}
	if outcome.choice != nil {
		result["serverChoice"] = outcome.choice
	}
	result["outcome"], result["decision"], result["available"], result["interactive"] = outcome, d, outcome.Candidates, interactive
	if d.deniedRoute != "" {
		result["deniedRoute"] = d.deniedRoute
	}
	if d.defaultBackup && d.Route != "block" {
		result["defaultBackup"] = true
	}
	if len(p.Trusted) != 0 {
		result["trusted"] = p.Trusted
	}
	p.noteState(result)
	if p.ScreenOn != nil {
		result["screenOn"] = *p.ScreenOn
	}
	d.log.write(result, false)
	if d.tailBackup {
		if d.backupIssue != "" {
			result["tailBackup"], result["tailBackupReason"] = "block", d.backupIssue
		} else {
			result["tailBackup"], result["backupMatch"] = d.Fallback, d.backupMatch
			result["directSkipped"] = d.directSkipped
			if d.lanMatch.IsValid() {
				result["lanMatch"] = d.lanMatch.String()
			}
			if d.lanUnknown {
				result["lanUnknown"] = true
			}
		}
	}
	if !p.Query && p.IP.IsValid() && p.Port != 53 {
		check, trigger := sim.conf.Profile.websiteCheck(&p, now)
		result["websiteCheck"] = check
		if trigger != nil {
			result["websiteRule"] = trigger.Name
		}
	}
	if tail != "" {
		result["tailRoute"] = tail
		if tail == "block" {
			result["tailBlock"] = detail
		} else {
			result["tailMatch"] = detail
		}
	}
	for id, l := range omitted {
		sim.links[id] = l
	}
	if p.Query {
		if d.dnsNoFallback {
			result["dnsNoFallback"] = true
		}
		var addresses []netip.Addr
		if dnsID == localAnswer {
			addresses = d.answers
		} else if magic && outcome.Route == dnsID {
			if status := sim.tailStatus(dnsID); status != nil && status.State == "Running" && status.Suffix != "" {
				addresses = peerAddresses(p.Domain, status.Peers)
			}
		} else if p.testDNS != nil && !magic && outcome.Route != "block" && outcome.Route != "" && outcome.Issue == "" {
			addresses = p.testDNS.addresses
		}
		if len(addresses) > 0 {
			result["answers"] = addresses
			result["connections"] = sim.traceAnswers(p, addresses, now, scenario, modeled)
		}
	}
	return result
}

func (sim *router) traceAnswers(q packet, addresses []netip.Addr, now time.Time, scenario failureScenario, modeled bool) []map[string]any {
	proto, port := q.FollowProtocol, q.FollowPort
	if proto == "" {
		proto = "tcp"
	}
	if port == 0 {
		port = 443
	}
	if (proto != "tcp" && proto != "udp") || port < 1 || port > 65535 || port == 53 {
		return nil
	}
	rows := make([]map[string]any, 0, len(addresses))
	for _, ip := range addresses {
		p := packet{owner: q.owner, network: q.network, TunnelStates: q.TunnelStates,
			usage: q.usage, TrafficValue: q.TrafficValue, TrafficConnections: q.TrafficConnections, BudgetSpent: q.BudgetSpent,
			IP: ip.Unmap(), Domain: q.Domain, Protocol: proto, Port: port}
		rows = append(rows, map[string]any{"ip": ip.String(), "result": sim.tracePacket(p, now, scenario, modeled)})
	}
	return rows
}
