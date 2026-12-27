package main

import (
	"errors"
	"net/netip"
	"strings"
)

// Protections constrain a choice. They never select a route, grant access,
// enable a tunnel or participate in the normal priority and stop chain.
type protection struct {
	ID, Name, Apps, Domains, IPs, Requirement string
	Enabled                                   bool
	apps                                      map[string]bool
	domains                                   domainSet
	addresses                                 addressSet
}

func (pr *profile) compileProtections() error {
	if len(pr.Protections) == 0 {
		return nil
	}
	ids, names := map[string]bool{}, map[string]bool{}
	for i := range pr.Protections {
		g := &pr.Protections[i]
		name := strings.ToLower(strings.TrimSpace(g.Name))
		if name == "" || !validID.MatchString(g.ID) || ids[g.ID] || names[name] {
			return errors.New("Give each global protection a unique name and ID")
		}
		ids[g.ID], names[name] = true, true
		switch g.Requirement {
		case "vpn", "direct", "lan", "block":
		case "privateDns":
			if g.IPs != "" {
				return errors.New("Use website names for private DNS protection")
			}
		default:
			if !validID.MatchString(g.Requirement) {
				return errors.New("Choose a global protection requirement")
			}
		}
		selectors := rule{Apps: g.Apps, Domains: g.Domains, IPs: g.IPs}
		if err := selectors.compile(); err != nil {
			return err
		}
		g.apps, g.domains, g.addresses = selectors.apps, selectors.domains, selectors.addresses
	}
	return nil
}

func (g *protection) appliesTo(app string) bool {
	// Android occasionally cannot identify the originating app, especially
	// for DNS. A missing owner must not be an escape from an app restriction.
	return g.Enabled && (app == "" || len(g.apps) == 0 || g.apps[app])
}

func (pr *profile) protectedWebsite(app string) bool {
	for i := range pr.Protections {
		g := &pr.Protections[i]
		if len(g.domains) != 0 && g.Requirement != "privateDns" && g.appliesTo(app) {
			return true
		}
	}
	return false
}

// Keep the small matching constraints, not references to an entire compiled
// list of app and destination selectors, on an open connection.
type constraint struct{ name, requirement string }

func (pr *profile) constraints(p packet) []constraint {
	var matches []constraint
	for i := range pr.Protections {
		g := &pr.Protections[i]
		if !g.appliesTo(p.App) || g.Requirement == "privateDns" && !p.Query {
			continue
		}
		if g.IPs != "" || g.Domains != "" {
			if !g.domains.matches(p.Domain) && !g.domains.matches(p.otherName) &&
				(p.Query || !g.addresses.matchesPacket(&p)) {
				continue
			}
		}
		matches = append(matches, constraint{g.Name, g.Requirement})
	}
	return matches
}

func (d *decision) needsPrivateDNS() bool {
	for _, g := range d.limits {
		if g.requirement == "privateDns" || g.requirement == "lan" {
			return true
		}
	}
	return false
}

func privateResolver(server string) bool {
	if server == peerDirectory {
		return true
	}
	raw, _, _ := strings.Cut(server, "#")
	ip, err := netip.ParseAddr(raw)
	return err == nil && !ip.Is4In6() && (ip.IsPrivate() || ip.IsLinkLocalUnicast())
}

// A nonempty server means an actual DNS endpoint. Always check the chosen
// resolver, never the synthetic destination Android gave the application.
func (d *decision) denied(id, server string) constraint {
	for _, g := range d.limits {
		switch g.requirement {
		case "vpn":
			if isDirect(id) {
				return g
			}
		case "direct":
			if !isDirect(id) {
				return g
			}
		case "lan":
			if !isDirect(id) || server != "" && !privateResolver(server) {
				return g
			}
		case "privateDns":
			if server != "" && !privateResolver(server) {
				return g
			}
		case "block":
			return g
		default:
			if id != g.requirement {
				return g
			}
		}
	}
	return constraint{}
}

func (d *decision) deny(g constraint, route string) {
	d.Protection, d.Restriction = g.name, g.requirement
	d.deniedRoute = route
	d.Route, d.Fallback, d.Reason = "block", "", "Global protection"
}

func (d *decision) protect(p packet) {
	if d.Route == "block" || len(d.limits) == 0 {
		return
	}
	for _, g := range d.limits {
		if g.requirement == "block" || g.requirement == "lan" && !p.Query && !local(p.destination()) {
			d.deny(g, d.Route)
			return
		}
	}
	// Wait for MagicDNS, explicit DNS choices and pool expansion.
	if p.Query {
		return
	}
	if !pooled(d.Route) {
		if g := d.denied(d.Route, ""); g.name != "" {
			d.deny(g, d.Route)
			return
		}
	}
	if d.Fallback != "" && d.Fallback != "block" && d.Fallback != matchingTail && !pooled(d.Fallback) {
		if g := d.denied(d.Fallback, ""); g.name != "" {
			d.ProtectedBackup, d.Fallback = g.name, ""
		}
	}
}

func (r *router) routeRestriction(d *decision, id string) constraint {
	if id == "" || id == "block" || len(d.limits) == 0 {
		return constraint{}
	}
	if !pooled(id) {
		return d.denied(id, "")
	}
	// An exact requirement may narrow a pool to a single configured
	// member. Availability is separate and must never widen that scope.
	for _, c := range r.conf.Connections {
		if c.Kind == "wg" && (id == "group:"+c.Group || id == "provider:"+c.Provider) &&
			d.denied(c.ID, "").name == "" {
			return constraint{}
		}
	}
	return d.denied(id, "")
}

func (r *router) protectRoutes(d *decision) {
	if len(d.limits) == 0 || d.Route == "block" {
		return
	}
	if g := r.routeRestriction(d, d.Route); g.name != "" {
		d.deny(g, d.Route)
	} else if g := r.routeRestriction(d, d.Fallback); g.name != "" {
		d.ProtectedBackup, d.Fallback = g.name, ""
		d.tailBackup, d.autoTail, d.directSkipped = false, false, false
		d.backupIssue, d.backupMatch = "", ""
		d.lanMatch, d.lanUnknown = netip.Prefix{}, false
	}
}

func (r *router) protectedDNS(p packet, d *decision, private string) (string, bool, string, []resolver) {
	id, magic, source := r.dnsChoice(*d, private)
	// A local answer never opens a socket. Block protections were applied
	// to the question above, and route constraints apply to the next flow.
	if id == "block" || id == localAnswer {
		return id, false, source, nil
	}
	if g := r.routeRestriction(d, id); g.name != "" {
		d.deny(g, id)
		return "block", false, "protection", nil
	}
	if magic {
		return id, true, source, nil
	}
	targets := r.dnsTargets(id, *d)
	if len(d.limits) == 0 {
		return id, false, source, r.rankResolvers(p, id, d.dnsBackup(&r.conf.Profile), targets)
	}
	if g := r.routeRestriction(d, d.dnsBackup(&r.conf.Profile)); g.name != "" {
		d.ProtectedBackup = g.name
	}
	if d.Resolver != "" && d.needsPrivateDNS() && !privateResolver(d.Resolver) {
		for _, g := range d.limits {
			if g.requirement == "privateDns" || g.requirement == "lan" {
				d.deny(g, id)
				return "block", false, "protection", nil
			}
		}
	}
	allowed := targets[:0]
	var refused constraint
	var refusedRoute string
	for _, t := range targets {
		if g := d.denied(t.c.ID, t.server); g.name != "" {
			refused, refusedRoute = g, t.c.ID
			if t.backupRoute {
				d.ProtectedBackup = g.name
			}
			continue
		}
		t.fallback = t.backupRoute || len(allowed) > 0
		allowed = append(allowed, t)
	}
	if len(allowed) == 0 && refused.name != "" {
		d.deny(refused, refusedRoute)
		return "block", false, "protection", nil
	}
	return id, false, source, r.rankResolvers(p, id, d.dnsBackup(&r.conf.Profile), allowed)
}

func (pr *profile) allowsTool(p packet, id, server string) bool {
	if len(pr.Protections) == 0 {
		return true
	}
	p.App = "com.lunanet.app"
	p.Domain = hostname(p.Domain)
	d := decision{Route: id, limits: pr.constraints(p)}
	d.protect(p)
	return d.Route != "block" && d.denied(id, server).name == ""
}

func (f downloadRoute) allowsTool(p packet, server string) bool {
	f.r.mu.RLock()
	defer f.r.mu.RUnlock()
	return f.epoch == f.r.epoch && f.ctx.Err() == nil && f.r.conf.Profile.allowsTool(p, f.id, server)
}
