package main

import (
	"errors"
	"net/netip"
	"strings"
)

func validDomain(s string) bool {
	if exact, ok := strings.CutPrefix(s, "="); ok {
		return validDNSName(hostname(exact), true)
	}
	s = strings.TrimPrefix(strings.TrimPrefix(hostname(s), "*."), ".")
	return len(s) > 0 && len(s) <= 253 && !strings.ContainsAny(s, "* /\\?#:@|^") && !strings.Contains(s, "..")
}

// Index both forms by the same suffix so one rule can match only once.
type domainMatch uint8

const (
	apex domainMatch = 1 << iota
	descendants
)

type domainSet map[string]domainMatch

func compileDomains(value string) (domainSet, error) {
	if value == "" {
		return nil, nil
	}
	patterns := pieces(value)
	if len(patterns) == 0 {
		return nil, errors.New("Empty rule condition")
	}
	set := make(domainSet, len(patterns))
	for _, pattern := range patterns {
		if !validDomain(pattern) {
			return nil, errors.New("Invalid domain pattern")
		}
		set.add(hostname(pattern))
	}
	return set, nil
}

func (d domainSet) add(pattern string) {
	if base, ok := strings.CutPrefix(pattern, "="); ok {
		d[base] |= apex
	} else if base, ok := strings.CutPrefix(pattern, "*."); ok {
		d[base] |= descendants
	} else {
		d[strings.TrimPrefix(pattern, ".")] = apex | descendants
	}
}

func (d domainSet) matches(name string) bool {
	if len(d) == 0 {
		return false
	}
	if d[name]&apex != 0 {
		return true
	}
	for {
		var more bool
		_, name, more = strings.Cut(name, ".")
		if !more {
			return false
		}
		if d[name]&descendants != 0 {
			return true
		}
	}
}

// Store selectors as data. Function values would make the same policy
// compare unequal after recompilation and cancel pending approvals.
type addressSet struct {
	exact         map[netip.Addr]bool
	prefixes      []netip.Prefix
	ranges        []addressRange
	local, public bool
}

type addressRange struct{ low, high netip.Addr }

func (a *addressSet) exactOnly() bool {
	return len(a.prefixes) == 0 && len(a.ranges) == 0 && !a.local && !a.public
}

func (a *addressSet) add(s string) bool {
	switch s {
	case "local":
		a.local = true
		return true
	case "public":
		a.public = true
		return true
	}
	if ip, err := netip.ParseAddr(s); err == nil {
		if a.exact == nil {
			a.exact = make(map[netip.Addr]bool)
		}
		a.exact[ip] = true
		return true
	}
	if prefix, err := netip.ParsePrefix(s); err == nil {
		a.prefixes = append(a.prefixes, prefix)
		return true
	}
	left, right, ok := strings.Cut(s, "-")
	if !ok {
		return false
	}
	lo, err := netip.ParseAddr(left)
	if err != nil {
		return false
	}
	hi, err := netip.ParseAddr(right)
	if err != nil || lo.BitLen() != hi.BitLen() || hi.Less(lo) {
		return false
	}
	a.ranges = append(a.ranges, addressRange{lo, hi})
	return true
}

func (a *addressSet) matchesPacket(p *packet) bool {
	if p.mapped == nil {
		return a.matches(p.IP)
	}
	// "public" and "local" describe the actual network destination.
	// Explicit IPs and ranges also match the app-facing address.
	return a.matches(p.mapped.IP) || a.contains(p.IP)
}

func (a *addressSet) matches(ip netip.Addr) bool {
	if !ip.IsValid() {
		return false
	}
	if a.local && local(ip) {
		return true
	}
	if a.public && ip.IsGlobalUnicast() && !local(ip) && !isTailIP(ip) {
		return true
	}
	return a.contains(ip)
}

func (a *addressSet) contains(ip netip.Addr) bool {
	if a.exact[ip] {
		return true
	}
	for _, prefix := range a.prefixes {
		if prefix.Contains(ip) {
			return true
		}
	}
	for _, r := range a.ranges {
		if !ip.Less(r.low) && !r.high.Less(ip) {
			return true
		}
	}
	return false
}
