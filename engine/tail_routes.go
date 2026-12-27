package main

import (
	"net/netip"
	"slices"
	"strings"
	"sync"

	"lunanet/tailnet"
)

var tailV4 = netip.MustParsePrefix("100.64.0.0/10")
var tailV6 = netip.MustParsePrefix("fd7a:115c:a1e0::/48")

func isTailIP(ip netip.Addr) bool { return tailV4.Contains(ip) || tailV6.Contains(ip) }

func pendingPrivate(p packet) bool {
	if p.Query {
		return p.Domain != "" && !strings.Contains(p.Domain, ".")
	}
	return local(p.IP) || isTailIP(p.IP)
}

// Retain only the addresses and names previously routed to an account, never its login URL.
type scope struct {
	names    map[string]bool
	suffixes map[string]bool
	routes   map[netip.Prefix]bool
	subnets  []netip.Prefix
}

func newScope() *scope {
	return &scope{names: map[string]bool{}, suffixes: map[string]bool{}, routes: map[netip.Prefix]bool{}}
}

func (s *scope) addRoute(prefix netip.Prefix) {
	prefix = prefix.Masked()
	if !prefix.IsSingleIP() && !s.routes[prefix] {
		s.subnets = append(s.subnets, prefix)
	}
	s.routes[prefix] = true
}

// Only rule tests need the most specific prefix. Regular flows stop at the
// first match and never format addresses in the routing path.
func (s *scope) match(p packet, explain bool) (bool, string) {
	if s == nil {
		return false, ""
	}
	if p.Query {
		if p.Domain == "" {
			return false, ""
		}
		if s.names[p.Domain] {
			return true, p.Domain
		}
		for suffix := range s.suffixes {
			if p.Domain == suffix || strings.HasSuffix(p.Domain, "."+suffix) {
				return true, suffix
			}
		}
		return false, ""
	}
	if !p.IP.IsValid() {
		return false, ""
	}
	best := netip.PrefixFrom(p.IP, p.IP.BitLen())
	if !s.routes[best] {
		best = netip.Prefix{}
	} else if !explain {
		return true, ""
	}
	for _, prefix := range s.subnets {
		if prefix.Contains(p.IP) {
			if !explain {
				return true, ""
			}
			if prefix.Bits() > best.Bits() {
				best = prefix
			}
		}
	}
	if !best.IsValid() {
		return false, ""
	}
	if best.IsSingleIP() && isTailIP(p.IP) {
		return true, p.IP.String()
	}
	return true, best.Masked().String()
}

type tailClaims struct {
	writer            sync.Mutex
	saved             int
	checked           *scope
	prepared          *scope
	mu                sync.Mutex
	previous, current *scope
	peers             []tailnet.Peer
	suffix            string
	labels            *tailLabels
}

func (c *tailClaims) observe(status *tailnet.Status) *scope {
	if status == nil || status.State != "Running" {
		return nil
	}
	c.mu.Lock()
	defer c.mu.Unlock()
	// Node publishes a new immutable slice when its peer snapshot changes.
	if c.current != nil && c.suffix == status.Suffix && len(c.peers) == len(status.Peers) &&
		(len(c.peers) == 0 || &c.peers[0] == &status.Peers[0]) {
		return c.current
	}
	if c.previous == nil {
		c.previous = newScope()
	}
	active := newScope()
	labels := &tailLabels{devices: make(map[netip.Addr]string), subnets: make(map[netip.Prefix]string)}
	suffix := hostname(status.Suffix)
	if validDNSName(suffix, true) {
		active.suffixes[suffix] = true
		c.previous.suffixes[suffix] = true
	}
	for _, peer := range status.Peers {
		if name := hostname(peer.Name); active.suffixes[suffix] && validDNSName(name, true) {
			short, _, _ := strings.Cut(name, ".")
			active.names[name], active.names[short] = true, true
			c.previous.names[name], c.previous.names[short] = true, true
		}
		for _, text := range peer.IPs {
			if ip, err := netip.ParseAddr(text); err == nil {
				prefix := netip.PrefixFrom(ip, ip.BitLen())
				active.routes[prefix], c.previous.routes[prefix] = true, true
				notePeer(labels.devices, ip, peer.Name)
			}
		}
		for _, text := range peer.Routes {
			if prefix, err := netip.ParsePrefix(text); err == nil && prefix.Bits() > 0 {
				active.addRoute(prefix)
				c.previous.addRoute(prefix)
				notePeer(labels.subnets, prefix.Masked(), peer.Name)
			}
		}
	}
	c.peers, c.suffix, c.current, c.labels = status.Peers, status.Suffix, active, labels
	return active
}

func (c *tailClaims) claimed(p packet) bool {
	c.mu.Lock()
	defer c.mu.Unlock()
	matched, _ := c.previous.match(p, false)
	return matched
}

func (r *router) tailStatus(id string) *tailnet.Status {
	l := r.links[id]
	if l == nil || l.cfg.Kind != "tail" {
		return nil
	}
	status := l.status().Tail
	if c := r.claims[id]; c != nil {
		c.observe(status)
	}
	return status
}

// Evaluate once against the same live snapshot used for the decision. The
// detail is the matching destination, or a reason when no unique route exists.
func (r *router) tailRoute(p packet, explain bool) (route, detail string) {
	if !r.conf.Profile.TailRoutes {
		return "", ""
	}
	// The saved address disambiguates overlapping private routes. Only
	// its own Tailscale link can grant automatic private access. The
	// socket still requires a current route to the actual device.
	if v, reserved := r.conf.Profile.devices.lookup(p); reserved {
		return v.privateRoute(r.liveTail), ""
	}
	return r.matchTail(p, explain)
}

func (r *router) matchTail(p packet, explain bool) (route, detail string) {
	// Reverse DNS contains the address in the question. Check it against the
	// same account boundaries, leaving the actual DNS packet and rules intact.
	if p.Query {
		if ip := reverseAddress(p.Domain); ip.IsValid() {
			p.IP, p.Query = ip, false
		}
	}
	unavailable, pending := false, false
	for id, history := range r.claims {
		var active *scope
		if l := r.links[id]; l != nil && l.cfg.Kind == "tail" {
			active = history.observe(l.status().Tail)
			if active == nil && !l.mapped.Load() {
				pending = true
			}
		} else if slices.Contains(r.conf.Profile.Enabled, id) {
			pending = true
		}
		if ok, match := active.match(p, explain); ok {
			if route != "" {
				return "block", "overlap"
			}
			route, detail = id, match
		} else if history.claimed(p) {
			if !explain {
				return "block", "unavailable"
			}
			// Show an active overlap first, regardless of map iteration order.
			unavailable = true
		}
	}
	if unavailable {
		return "block", "unavailable"
	}
	// The first connected account cannot establish that a private name or
	// subnet is unique until the other selected accounts have also reported.
	if pending && (route != "" || pendingPrivate(p)) {
		return "block", "pending"
	}
	if route == "" && (!p.Query && isTailIP(p.IP) || p.Query && strings.HasSuffix(p.Domain, ".ts.net")) {
		return "block", "unknown"
	}
	return route, detail
}
