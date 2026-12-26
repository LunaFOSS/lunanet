package main

import (
	"encoding/json"
	"errors"
	"os"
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
		Preview           previewOptions
		Op, Text, Down    string
		Action            string
		Seconds           int
		Scope             *accessScope
		ID, URL           string
		Record, Server    string
		Version           string
		Epoch             uint64
		PublicIP          bool
		Settings          settings
		Packet            packet
		Current, Proposed *profile
		Tails             []string
		Rows              []replayRow
		Details           bool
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
		return r.fetch(req.ID, req.URL, req.PublicIP)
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
		return map[string]any{
			"dns": c.DNS, "addresses": c.Addresses,
			"endpoint": c.Peers[0].Endpoint, "allowed": c.Peers[0].AllowedIPs,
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
	case "trace":
		return r.trace(req.Settings, req.Packet, req.Down)
	case "beginReplay":
		return beginReplay(req.Current, req.Proposed, req.Tails)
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
	minute := time.Now().Unix() / 60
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

func (r *router) trace(s settings, p packet, down string) (map[string]any, error) {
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
	sim := &router{conf: s, links: map[string]*link{}, claims: known, host: r.host}
	for _, id := range s.Profile.Enabled {
		if id != down && r.links[id] != nil {
			sim.links[id] = r.links[id]
		}
	}
	p.Domain = hostname(p.Domain)
	// A simulated network cannot borrow the phone's current LAN routes.
	if p.Network != s.Env.Network || p.SSID != s.Env.SSID {
		sim.conf.Env.LANRoutes = nil
	}
	if p.Network == "offline" {
		sim.conf.Env.Network = "offline"
	}
	now := time.Now()
	sim.publishTunnels()
	readings := sim.tunnelSnapshot()
	for id, value := range p.TunnelStates {
		if _, known := readings[id]; known && id != down && p.Network != "offline" {
			readings[id] = value
		}
	}
	p.TunnelStates = readings
	d, tail, detail := sim.routeDecision(p, now, simulate)
	interactive := sim.conf.Profile.previewAccess(p, &d, sim.host)
	var ids []string
	for _, a := range sim.attempts(p, d) {
		ids = append(ids, a.id)
	}
	result := map[string]any{"decision": d, "available": ids, "interactive": interactive}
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
	if p.Query {
		result["dnsRoute"], result["magicDNS"] = sim.dnsRoute(d, tail)
	} else if p.IP.IsValid() && p.Port != 53 {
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
	return result, nil
}

func main() {}
