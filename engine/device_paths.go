package main

import (
	"net/netip"
	"time"
)

// Each approved path has its own evaluated policy. Preserve the route and
// address together, including during retries, rechecks and history replay.
type devicePlan struct {
	alternates []decision
	facts      []devicePathFact
	reason     string
}

type devicePathFact struct {
	Name  string     `json:"name,omitempty"`
	Route string     `json:"route"`
	IP    netip.Addr `json:"ip"`
	Issue string     `json:"issue,omitempty"`
}

func (r *router) liveTail(id string) bool {
	l := r.links[id]
	return l != nil && l.cfg.Kind == "tail"
}

func (v *savedDevice) privateRoute(active func(string) bool) string {
	if v != nil {
		if active(v.Route) {
			return v.Route
		}
		for _, path := range v.Paths {
			if active(path.Route) {
				return path.Route
			}
		}
	}
	return ""
}

func (v *savedDevice) hasRoute(id string) bool {
	return id != "" && v.first().privateRoute(func(route string) bool { return route == id }) != ""
}

func (idx deviceIndex) pathFor(ip netip.Addr, route string) *savedDevice {
	for _, v := range idx.paths[ip] {
		if v.Route == route {
			return v
		}
	}
	return idx.virtual[ip]
}

func (pr *profile) deviceDecision(p packet, at time.Time, mode decisionMode, host func(any, any) error,
	activeTail func(string) bool, issueFor func(*savedDevice) string) decision {
	paths := pr.devices.paths[p.IP]
	if len(paths) == 0 {
		paths = []*savedDevice{pr.devices.virtual[p.IP]}
	}
	plan := &devicePlan{}
	var selected, denied decision
	var backups []decision
	// An automatic Tailscale backup must resolve to a single saved
	// account. Never choose between overlapping tailnets by accident.
	autoBackup := ""
	for _, v := range paths {
		if activeTail(v.Route) {
			if autoBackup != "" {
				autoBackup = ""
				break
			}
			autoBackup = v.Route
		}
	}
	for _, v := range paths {
		tail := ""
		if pr.TailRoutes && activeTail(v.Route) {
			tail = v.Route
		}
		d := pr.decideBound(p, at, tail, mode, host, v, true, autoBackup)
		d.automatic = tail
		var issue string
		if d.Route != "block" || mode == newFlow {
			issue = issueFor(v)
		}
		if mode == newFlow {
			plan.facts = append(plan.facts, devicePathFact{Route: v.Route, IP: v.IP, Issue: issue})
		}
		if issue != "" && d.Route != "block" {
			d.Route, d.Reason = "block", issue
		}
		if d.Route == "block" {
			// If a rule selected just one path, explain why that path
			// failed instead of a conflict on an unrelated path.
			if denied.device == nil || denied.Reason == "Device route conflict" {
				denied = d
			}
			continue
		}
		if d.deviceBackup {
			backups = append(backups, d)
		} else if selected.device == nil {
			selected = d
			if denied.device != nil {
				plan.reason = denied.skippedPathReason()
			}
		} else {
			plan.alternates = append(plan.alternates, d)
		}
	}
	if selected.device == nil && len(backups) > 0 {
		selected, backups = backups[0], backups[1:]
		if denied.device != nil {
			plan.reason = denied.skippedPathReason()
		}
	}
	plan.alternates = append(plan.alternates, backups...)
	if selected.device == nil {
		selected = denied
	}
	selected.plan = plan
	return selected
}

func (d decision) skippedPathReason() string {
	switch d.Reason {
	case "Device Wi-Fi unavailable":
		return "Selected Wi-Fi unavailable"
	case "Device route unavailable":
		if d.device.Route == "lan" {
			return "No local route"
		}
		return "Preferred VPN unavailable"
	case "Device route conflict":
		return "Rule selected another path"
	default:
		return "Preferred path blocked by policy"
	}
}

func (d decision) nextDeviceRoute() string {
	if d.plan != nil && len(d.plan.alternates) > 0 {
		return d.plan.alternates[0].Route
	}
	return d.Fallback
}

// A new preferred path is for new sockets. An established connection can
// stay on its own path only while that exact binding is still eligible.
func (d decision) currentPath(old decision) decision {
	if d.plan != nil && !d.sameDevice(old) {
		for _, candidate := range d.plan.alternates {
			if candidate.sameDevice(old) {
				return candidate
			}
		}
	}
	return d
}
