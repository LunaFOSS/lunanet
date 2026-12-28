package main

import (
	"maps"
	"slices"
	"time"
)

// Only metadata needed to expand a route or find its DNS servers crosses the
// replay boundary. A simulated link never opens a tunnel or owns a socket.
type simulationLink struct {
	ID, Kind, Provider, Group string
	DNS, Hops                 []string
}

type failureScenario struct {
	Trusted                      map[string]string
	Down, Private, Servers       []string
	DNS, Network, SSID, Expected string
}

func (s failureScenario) active() bool {
	return len(s.Down)+len(s.Private)+len(s.Servers)+len(s.Trusted) != 0 || s.DNS != "" || s.Network != "" || s.Expected != ""
}

func (s failureScenario) failed(id string) bool { return slices.Contains(s.Down, id) }

func (s failureScenario) pathFailed(id string, paths wirePaths) bool {
	return s.failed(id) || slices.ContainsFunc(paths[id], s.failed)
}

// A rule may monitor an individual source, including a transit hop. A
// failure upstream of that server invalidates even a recorded handshake.
func (s failureScenario) tunnelFailed(id string, paths wirePaths) bool {
	if len(s.Down) == 0 {
		return false
	}
	if s.pathFailed(id, paths) {
		return true
	}
	for _, hops := range paths {
		if i := slices.Index(hops, id); i >= 0 {
			return slices.ContainsFunc(hops[:i], s.failed)
		}
	}
	return false
}

const unknownResolver = "Network DNS"

func simulationRouter(pr *profile, links []simulationLink, scenario failureScenario) *router {
	r := &router{conf: settings{Profile: *pr}, links: map[string]*link{}}
	// Android's actual list belongs to a different network or time.
	r.conf.Env.Servers = []string{unknownResolver}
	enabled := make(map[string]bool, len(pr.Enabled))
	for _, id := range pr.Enabled {
		enabled[id] = true
	}
	for _, item := range links {
		c := connection{ID: item.ID, Kind: item.Kind, Provider: item.Provider, Group: item.Group, Hops: item.Hops}
		r.conf.Connections = append(r.conf.Connections, c)
		if enabled[item.ID] && !scenario.pathFailed(item.ID, pr.wirePaths) {
			l := &link{cfg: c}
			l.conf.DNS = item.DNS
			r.links[item.ID] = l
		}
	}
	return r
}

func (s failureScenario) apply(p *packet, pr *profile, links []connection) {
	// A different access point can have the same Wi-Fi name. An explicit
	// network override cannot inherit live or historical trust readings.
	if s.Network != "" {
		if s.Network != p.Network || s.SSID != p.SSID {
			p.Metered, p.Roaming = nil, nil
		}
		p.Network, p.SSID, p.Trusted = s.Network, s.SSID, nil
		if (p.Network == "mobile" || p.Network == "ethernet") && len(pr.shared.trusted) > 0 {
			p.Trusted = make(map[string]string, len(pr.shared.trusted))
			for id := range pr.shared.trusted {
				p.Trusted[id] = "away"
			}
		}
	}
	if len(s.Trusted) > 0 {
		readings := make(map[string]string, len(p.Trusted))
		maps.Copy(readings, p.Trusted)
		maps.Copy(readings, s.Trusted)
		p.Trusted = readings
	}
	needed := pr.stateTunnels
	if len(needed) == 0 || len(s.Down) == 0 && p.Network != "offline" {
		return
	}
	// Never modify the historical evidence used by the other comparison.
	p.TunnelStates = maps.Clone(p.TunnelStates)
	if p.TunnelStates == nil {
		p.TunnelStates = map[string]bool{}
	}
	for _, c := range links {
		if needed[c.ID] && (p.Network == "offline" || s.tunnelFailed(c.ID, pr.wirePaths)) {
			p.TunnelStates[c.ID] = false
		}
	}
}

// Withdrawing private routes doesn't disconnect the account, its MagicDNS
// directory or its exit node. Also recognize reverse lookups for lost IPs.
func privateTarget(p packet, matched bool) bool {
	ip := p.IP
	if p.Query {
		ip = reverseAddress(p.Domain)
		if !ip.IsValid() {
			return false
		}
	}
	return matched || local(ip) || isTailIP(ip)
}

func (s failureScenario) unavailableTail(p packet, tail string) bool {
	return tail != "" && tail != "block" && (s.failed(tail) ||
		slices.Contains(s.Private, tail) && privateTarget(p, true))
}

type simulatedOutcome struct {
	DNSRoute       string `json:"dnsRoute,omitempty"`
	choice         *serverChoice
	directAttempt  bool
	DirectEligible bool     `json:"directEligible,omitempty"`
	Route          string   `json:"route"`
	Candidates     []string `json:"candidates,omitempty"`
	Backup         bool     `json:"backup,omitempty"`
	Server         string   `json:"server,omitempty"`
	Skipped        []string `json:"skipped,omitempty"`
	Issue          string   `json:"issue,omitempty"`
	Expectation    string   `json:"expectation,omitempty"`
}

func (o *simulatedOutcome) check(expected, interactive string) {
	if expected == "" {
		return
	}
	if o.Issue != "" || interactive == "ask" && expected != "protected" {
		o.Expectation = "unknown"
		return
	}
	route := o.Route
	if o.DNSRoute != "" {
		route = o.DNSRoute
	}
	forwarded := route != "" && route != "block" && route != localAnswer
	pass := false
	switch expected {
	case "protected":
		pass = !o.DirectEligible
	case "failed":
		pass = o.Route == ""
	case "vpn":
		pass = forwarded && !isDirect(route)
	case "direct":
		pass = isDirect(route)
	case "block":
		pass = o.Route == "block"
	default:
		pass = route == expected
		if pooled(route) && slices.Contains(o.Candidates, expected) {
			o.Expectation = "unknown"
			return
		}
	}
	o.Expectation = "miss"
	if pass {
		o.Expectation = "met"
	}
}

func (s failureScenario) connectionOutcome(r *router, p packet, d decision, live bool) simulatedOutcome {
	if d.Route == "block" {
		return simulatedOutcome{Route: "block"}
	}
	if p.Network == "offline" {
		return simulatedOutcome{}
	}
	// History doesn't retain per-peer handshake times or latency. Compare
	// eligible paths rather than inventing the fastest server in a pool.
	udp := p.Protocol == "udp"
	attempts := r.routeAttempts(p, d, live)
	var out simulatedOutcome
	for _, a := range attempts {
		target := p
		if d.device != nil {
			target.IP = r.conf.Profile.devices.pathFor(p.IP, a.id).IP
		}
		if slices.Contains(s.Private, a.id) && privateTarget(target, a.id == d.automatic) {
			continue
		}
		if len(out.Candidates) == 0 {
			out.Backup = a.alternate
			if live {
				out.choice = a.choice
			}
		}
		out.Candidates = append(out.Candidates, a.id)
		out.DirectEligible = out.DirectEligible || isDirect(a.id)
	}
	if len(out.Candidates) == 0 {
		return out
	}
	out.Route = out.Candidates[0]
	if !live && len(out.Candidates) > 1 {
		if udp && !out.Backup && pooledOrWG(r, d.Route) && d.Fallback != "" &&
			(isDirect(d.Fallback) || r.metadata(d.Fallback).Kind == "tail") && slices.Contains(out.Candidates, d.Fallback) {
			out.Issue = "The UDP choice depends on the VPN handshake at that moment."
		}
		route := d.Route
		if out.Backup {
			route = d.Fallback
		}
		if pooled(route) {
			matches := 0
			for _, candidate := range r.candidates(route) {
				if d.denied(candidate.ID, "").name == "" {
					matches++
				}
			}
			if matches > 1 {
				out.Route = route
			}
		}
	}
	return out
}

func pooledOrWG(r *router, id string) bool {
	return pooled(id) || r.metadata(id).Kind == "wg"
}

func (s failureScenario) dnsOutcome(r *router, p packet, id string, magic bool, targets []resolver, live bool) simulatedOutcome {
	if id == "block" || id == localAnswer {
		return simulatedOutcome{Route: id}
	}
	if p.Network == "offline" {
		return simulatedOutcome{}
	}
	if magic {
		if l := r.links[id]; l != nil {
			if live {
				status := l.status().Tail
				if status == nil || status.State != "Running" || status.Suffix == "" {
					return simulatedOutcome{}
				}
			}
			return simulatedOutcome{Route: id, Server: "MagicDNS"}
		}
		return simulatedOutcome{}
	}

	var out simulatedOutcome
	for _, t := range targets {
		if isDirect(t.c.ID) {
			out.DirectEligible = true
		}
	}
	for _, t := range targets {
		if time.Duration(len(out.Skipped))*dnsAttemptTimeout >= dnsLookupTimeout {
			break
		}
		if slices.Contains(s.Private, t.c.ID) && privateResolver(t.server) {
			continue
		}
		if t.c.ID == "lan" && t.server != unknownResolver && !local(t.endpoint.addr.Addr()) {
			continue
		}
		if isDirect(t.c.ID) {
			out.directAttempt = true
		}
		failed := s.DNS == "all" || s.DNS == "primary" && !t.backupRoute ||
			s.DNS == "first" && len(out.Skipped) == 0 || slices.Contains(s.Servers, t.server)
		if t.server == unknownResolver && (len(s.Servers) > 0 || failed && s.DNS != "all") {
			out.Issue = "The network’s DNS server list is unknown."
			return out
		}
		if failed {
			out.Skipped = append(out.Skipped, t.server)
			continue
		}
		out.Route, out.Backup, out.Server = t.c.ID, t.backupRoute, t.server
		if live {
			out.choice = t.choice
		}
		if !live {
			requested := id
			if t.backupRoute {
				requested = r.conf.Profile.DNSFallback
			}
			if pooled(requested) {
				s.dnsPool(&out, requested, targets)
			}
		}
		return out
	}
	return out
}

// Compare only resolvers the policy permits. A protection may narrow a
// provider pool to one VPN even when many others are selected.
func (s failureScenario) dnsPool(out *simulatedOutcome, route string, targets []resolver) {
	var failed bool
	for _, t := range targets {
		if t.backupRoute != out.Backup {
			continue
		}
		if slices.Contains(s.Servers, t.server) {
			failed = true
			continue
		}
		if !slices.Contains(out.Candidates, t.c.ID) {
			out.Candidates = append(out.Candidates, t.c.ID)
		}
	}
	if len(out.Candidates) > 1 {
		out.Route, out.Server = route, ""
		if failed {
			out.Issue = "A DNS timeout in this group depends on the server order at that moment."
		}
	} else if failed && time.Duration(len(targets)-1)*dnsAttemptTimeout >= dnsLookupTimeout {
		out.Issue = "The lookup may time out before reaching a working server in this group."
	}
}

func unresolvedDNS(d decision, pr *profile, id string, magic bool) bool {
	if !d.needsPrivateDNS() || magic || pr.NoDirect || id == "block" || id == localAnswer || d.Route == "block" || d.Resolver != "" && !privateResolver(d.Resolver) {
		return false
	}
	// A private-only policy on a simulated network cannot assume that the
	// unknown DHCP resolvers are either public or private.
	return isDirect(id) && d.Resolver == "" && d.denied(id, "").name == "" ||
		isDirect(d.dnsBackup(pr)) && pr.BackupResolver == "" && d.denied(pr.DNSFallback, "").name == ""
}
