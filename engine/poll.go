package main

import (
	"sort"
	"time"
)

func (r *router) poll() map[string]any {
	r.closeOverBudget()
	r.mu.RLock()
	device := r.conf.Profile.usesDevice
	now := time.Now()
	r.assignments.expire(now)
	minute := now.Unix() / 60
	recheck := r.conf.Profile.usesSchedule && r.lastMinute.Swap(minute) != minute
	hs, claimsChanged, tunnelsChanged := r.pollLinks()
	r.mu.RUnlock()
	if device {
		fresh := r.readDevice()
		if old := r.lastDevice.Swap(&fresh); old == nil || !old.same(fresh) {
			recheck = true
		}
	} else {
		r.lastDevice.Store(nil)
	}
	if claimsChanged {
		r.cache.clear()
	}
	if claimsChanged || recheck || tunnelsChanged {
		r.stats.recheck(r, false)
	}
	sort.Slice(hs, func(i, j int) bool { return hs[i].ID < hs[j].ID })
	result := r.eventSnapshot(r.stats.poll(), now, false)
	result["links"] = hs
	r.mu.RLock()
	result["interrupted"] = r.interrupted()
	r.mu.RUnlock()
	return result
}

// The control loop serializes poll and stop. Each snapshot carries any
// pending usage checkpoints on its first page, including the last on stop.
func (r *router) eventSnapshot(events []map[string]any, now time.Time, stop bool) map[string]any {
	result := r.beginEvents(events)
	if usage := r.meter.drain(now, stop); usage != nil {
		result["usage"] = usage
	}
	return result
}

// Transit clients are visible to health checks and rule conditions only.
// Route selection must keep using r.links.
func (r *router) monitoredLink(id string) *link {
	if client := r.links[id]; client != nil {
		return client
	}
	if client := r.transit[id]; client != nil {
		return client
	}
	// A named route and its source exit share a single running client.
	for route, hops := range r.conf.Profile.wirePaths {
		if hops[len(hops)-1] == id {
			return r.links[route]
		}
	}
	return nil
}

// Caller holds r.mu. Sample a shared entry once so every exit sees the
// same handshake. Report standalone links with their individual hops.
func (r *router) pollLinks() (hs []health, claimsChanged, tunnelsChanged bool) {
	samples := make(map[*link]health, len(r.transit))
	sample := func(l *link) health {
		if h, ok := samples[l]; ok {
			return h
		}
		h := l.status()
		if len(r.wirePaths) > 0 {
			samples[l] = h
		}
		return h
	}
	record := func(l *link, confirmed bool) {
		needed := r.conf.Profile.stateTunnels
		if l.confirmed.Swap(confirmed) != confirmed && (needed[l.cfg.ID] || needed[l.cfg.sourceID()]) {
			tunnelsChanged = true
		}
	}
	for id, l := range r.links {
		h := sample(l)
		if path := r.wirePaths[id]; len(path) > 0 {
			confirmed := true
			for _, hop := range path {
				client := r.monitoredLink(hop.ID)
				state := sample(client)
				h.Hops = append(h.Hops, hopHealth{hop.ID, hop.Name, state.State, state.Handshake})
				confirmed = confirmed && state.State == "Handshake"
				if client.transit {
					record(client, confirmed)
				}
			}
			if !confirmed && h.State == "Handshake" {
				h.State = "Unconfirmed"
			}
		}
		record(l, h.State == "Handshake" || h.State == "Running")
		if history := r.claims[id]; history != nil {
			active := history.observe(h.Tail)
			if history.changed(active) {
				claimsChanged = true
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
	return hs, claimsChanged, tunnelsChanged
}
