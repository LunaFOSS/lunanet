package main

import (
	"encoding/json"
	"errors"
	"net/netip"
	"os"
	"slices"
	"sort"
	"sync"
	"time"

	"lunanet/wg"
)

// JNI serializes configuration and event delivery. A lookup or download
// holds a session reference instead, so a slow server can never delay Stop.
var control sync.Mutex

func call(data []byte, fd int) (any, error) {
	if fd >= 0 {
		defer func() {
			if fd >= 0 {
				_ = os.NewFile(uintptr(fd), "vpn").Close()
			}
		}()
	}
	var req struct {
		previewOptions
		replaySetup
		Preview        previewOptions
		Op, Text       string
		Action         string
		Seconds        int
		Scope          *accessScope
		ID, URL        string
		Record, Server string
		Version        string
		Epoch          uint64
		Check          connectivityRequest
		Settings       settings
		Packet         packet
		Rows           []replayRow
		Details        bool
		Block          []byte
		Start          int
		Last           bool
	}
	if json.Unmarshal(data, &req) != nil {
		return nil, errors.New("Invalid request")
	}
	r := runtimeRouter
	switch req.Op {
	case "requests":
		return r.approvals.requests(), nil
	case "revoke":
		if err := r.revoke(req.ID); err != nil {
			return nil, err
		}
		return map[string]bool{"ok": true}, nil
	case "respond":
		if err := r.respond(req.ID, req.Action, req.Seconds, req.Scope); err != nil {
			return nil, err
		}
		return map[string]bool{"ok": true}, nil
	case "interfaceStatus":
		r.mu.RLock()
		defer r.mu.RUnlock()
		return map[string]any{"interrupted": r.interrupted()}, nil
	case "lookupOptions":
		return r.lookupOptions(req.Text), nil
	case "domainCatalog":
		return map[string]string{"text": catalogText}, nil
	case "domainInfo":
		return domainInfo(req.Text, req.Settings.Profile.Lists)
	case "lookupDNS":
		return r.lookupDNS(req.ID, req.Text, req.Record, req.Server, req.Epoch)
	case "registration":
		menu := r.lookupOptions(req.Text)
		if menu.Registration == "" || menu.Epoch != req.Epoch {
			return nil, errors.New("Registration is unavailable for this target or the network changed.")
		}
		return r.registration(req.ID, req.Text, req.Epoch)
	case "fetch":
		return r.fetch(req.ID, req.URL)
	case "connectivityOptions":
		return r.connectivityOptions(req.ID)
	case "checkConnectivity":
		return r.checkConnectivity(req.Check)
	case "cancelConnectivity":
		cancelConnectivity(req.ID)
		return nil, nil
	case "downloadDatabase":
		file := fd
		fd = -1
		return r.downloadDatabase(req.ID, req.Text, req.Record, req.Version, req.Epoch, file)
	case "cancelDatabase":
		cancelDatabase(req.Record)
		return nil, nil
	case "parse":
		c, err := wg.Parse(req.Text)
		if err != nil {
			return nil, errors.New("Invalid or unsupported WireGuard file")
		}
		var allowed []string
		for _, peer := range c.Peers {
			allowed = append(allowed, peer.AllowedIPs...)
		}
		return map[string]any{
			"dns": c.DNS, "addresses": c.Addresses,
			"endpoint": c.Peers[0].Endpoint, "allowed": allowed,
		}, nil
	case "validate":
		return nil, req.Settings.Profile.compile()
	case "endPcap":
		stopPacketFile()
		return packetFileStatus(), nil
	case "pcapStatus":
		return packetFileStatus(), nil
	case "capture":
		return r.stats.capture(req.ID), nil
	case "beginCaptureRegex":
		return beginCaptureRegex(req.Text)
	case "captureRegex":
		return searchCaptureRegex(req.ID, req.Block, req.Start, req.Last)
	case "closeCaptureRegex":
		captureRegexes.Delete(req.ID)
		return nil, nil
	case "trace":
		return r.trace(req.Settings, req.Packet, req.Simulation, req.Links...)
	case "beginReplay":
		return beginReplay(req.replaySetup)
	case "replayBatch":
		return replayBatch(req.ID, req.Rows, req.Details)
	case "closeReplay":
		replays.Delete(req.ID)
		return nil, nil
	}

	control.Lock()
	defer control.Unlock()
	switch req.Op {
	case "remembered", "forgetDestination":
		var forget *oldDestination
		if req.Op == "forgetDestination" {
			forget = &oldDestination{req.Record, req.Text}
		}
		items, err := r.oldDestinations(req.ID, forget)
		return map[string]any{"items": items}, err
	case "configure":
		err := r.configureWithPreview(req.Settings, fd, req.Preview)
		if err == nil {
			fd = -1
		}
		return nil, err
	case "stop":
		// A completed TUN write can still be entering the packet journal.
		// Join its observer before closing the live capture queue.
		events := r.stop()
		stopPacketFile()
		return r.beginEvents(events), nil
	case "beginPcap":
		file := fd
		fd = -1
		return nil, r.beginPacketFile(file)
	case "events":
		return r.eventPage(), nil
	case "preview":
		if err := req.previewOptions.validate(); err != nil {
			return nil, err
		}
		r.stats.setPreview(req.previewOptions)
		return nil, nil
	case "refresh":
		r.stats.recheck(r, false)
		return nil, nil
	case "operatorChanged":
		r.operatorChanged()
		return nil, nil
	case "countryChanged":
		r.countryChanged()
		return nil, nil
	case "poll":
		return r.poll(), nil
	}
	return nil, errors.New("Unknown operation")
}

func request(data []byte, fd int) []byte {
	resp, err := call(data, fd)
	if err != nil {
		resp = map[string]string{"error": err.Error()}
	}
	b, _ := json.Marshal(resp)
	return b
}

func (r *router) poll() map[string]any {
	r.mu.RLock()
	changed := false
	device := r.conf.Profile.usesDevice
	now := time.Now()
	r.assignments.expire(now)
	minute := now.Unix() / 60
	recheck := r.conf.Profile.usesSchedule && r.lastMinute.Swap(minute) != minute
	tunnelsChanged := false
	var hs []health
	for id, l := range r.links {
		h := l.status()
		confirmed := h.State == "Handshake" || h.State == "Running"
		if l.confirmed.Swap(confirmed) != confirmed && r.conf.Profile.stateTunnels[id] {
			tunnelsChanged = true
		}
		if history := r.claims[id]; history != nil {
			active := history.observe(h.Tail)
			if history.changed(active) {
				changed = true
			}
			if active != nil {
				history.mu.Lock()
				h.Remembered = history.previous.size() - active.size()
				history.mu.Unlock()
			}
		}
		hs = append(hs, h)
	}
	if tunnelsChanged {
		r.publishTunnels()
	}
	r.mu.RUnlock()
	if device {
		fresh := r.readDevice()
		if old := r.lastDevice.Swap(&fresh); old == nil || !old.same(fresh) {
			recheck = true
		}
	} else {
		r.lastDevice.Store(nil)
	}
	if changed {
		r.cache.clear()
	}
	if changed || recheck || tunnelsChanged {
		r.stats.recheck(r, false)
	}
	r.mu.RLock()
	defer r.mu.RUnlock()
	sort.Slice(hs, func(i, j int) bool { return hs[i].ID < hs[j].ID })
	result := r.beginEvents(r.stats.poll())
	result["links"] = hs
	result["interrupted"] = r.interrupted()
	return result
}

func (r *router) trace(s settings, p packet, scenario failureScenario, links ...simulationLink) (map[string]any, error) {
	if err := s.Profile.compile(); err != nil {
		return nil, err
	}
	var known map[string]*tailClaims
	if s.Dir != "" {
		var err error
		known, err = r.loadClaims(s)
		if err != nil {
			return nil, err
		}
	}
	r.mu.RLock()
	defer r.mu.RUnlock()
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
		if scenario.failed(id) {
			continue
		}
		if r.links[id] != nil {
			sim.links[id] = r.links[id]
		} else if l := sim.links[id]; l != nil {
			if l.cfg.Kind == "tail" {
				// No live device map. Don't invent a private path.
				delete(sim.links, id)
			} else {
				modeled = true
			}
		}
	}
	p.Domain = hostname(p.Domain)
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
		if _, known := readings[id]; known && !scenario.failed(id) && p.Network != "offline" {
			readings[id] = value
		}
	}
	p.TunnelStates = readings
	return sim.tracePacket(p, now, scenario, modeled), nil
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
	outcome.check(scenario.Expected, interactive)
	if outcome.choice != nil {
		result["serverChoice"] = outcome.choice
	}
	result["outcome"], result["decision"], result["available"], result["interactive"] = outcome, d, outcome.Candidates, interactive
	if d.deniedRoute != "" {
		result["deniedRoute"] = d.deniedRoute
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
			IP: ip, Domain: q.Domain, Protocol: proto, Port: port}
		rows = append(rows, map[string]any{"ip": ip.String(), "result": sim.tracePacket(p, now, scenario, modeled)})
	}
	return rows
}

func main() {}
