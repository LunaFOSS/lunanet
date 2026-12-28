package main

import (
	"errors"
	"strconv"
	"strings"
)

// A group is one target. A website OR an address can satisfy it, even
// when a rule requires all its targets (for example, app AND group).
type destinationGroup struct {
	ID        string `json:"id"`
	Name      string `json:"name"`
	Domains   string `json:"domains"`
	IPs       string `json:"ips"`
	domains   domainSet
	addresses addressSet
}

func (pr *profile) compileGroups() error {
	pr.groups = nil
	if len(pr.DestinationGroups) == 0 {
		return nil
	}
	pr.groups = make(map[string]*destinationGroup, len(pr.DestinationGroups))
	names := make(map[string]bool)
	for i := range pr.DestinationGroups {
		g := &pr.DestinationGroups[i]
		name := strings.ToLower(strings.TrimSpace(g.Name))
		if !validID.MatchString(g.ID) || pr.groups[g.ID] != nil || name == "" || names[name] {
			return errors.New("Give each destination group a unique name and ID")
		}
		var err error
		if g.domains, err = compileDomains(g.Domains); err != nil {
			return err
		}
		g.addresses = addressSet{}
		ips := pieces(g.IPs)
		if len(g.domains)+len(ips) == 0 {
			return errors.New("Add a website or IP address to the destination group")
		}
		for _, ip := range ips {
			if !g.addresses.add(ip) {
				return errors.New("Invalid group address, range or CIDR")
			}
		}
		names[name], pr.groups[g.ID] = true, g
	}
	return nil
}

func (g *destinationGroup) matches(p *packet, named bool) bool {
	return g != nil && (named && g.domains.matches(p.Domain) || !p.Query && g.addresses.matchesPacket(p))
}

func (pr *profile) groupMatch(id string, p packet) bool {
	g := pr.groups[id]
	return g.matches(&p, true) || g != nil && p.otherName != "" && g.domains.matches(p.otherName)
}

func (r *rule) needsName() bool {
	return r.Domains != "" || r.Category != "" || r.Company != "" || r.group != nil && len(r.group.domains) != 0
}

func (r *rule) hasOwner() bool { return r.Operators != "" || r.ASNs != "" }

func (r *rule) compileOwner() error {
	r.operators, r.asns = nil, nil
	if !r.hasOwner() {
		return nil
	}
	if r.Route == "" && !r.bandwidthAction.enabled() || r.DNS != "" || r.Resolver != "" {
		return errors.New("Network operator rules cannot change DNS lookups")
	}
	if r.Operators != "" {
		r.operators = make(map[string]bool)
		// Commas are part of many operator names.
		for line := range strings.SplitSeq(r.Operators, "\n") {
			if name := strings.TrimSpace(line); name != "" {
				r.operators[strings.ToLower(name)] = true
			}
		}
		if len(r.operators) == 0 {
			return errors.New("Enter a network operator name")
		}
	}
	if r.ASNs != "" {
		r.asns = make(map[string]bool)
		for _, value := range pieces(r.ASNs) {
			if value == "?" {
				r.asns[value] = true
				continue
			}
			id, err := strconv.ParseUint(strings.TrimPrefix(strings.ToUpper(value), "AS"), 10, 32)
			if err != nil || id == 0 {
				return errors.New("Enter a valid network number such as AS13335")
			}
			r.asns[strconv.FormatUint(id, 10)] = true
		}
		if len(r.asns) == 0 {
			return errors.New("Enter at least one network number")
		}
	}
	return nil
}

// An unmapped public address is distinct from a missing or unreadable file.
func (p packet) networkOwner(host func(any, any) error) (operator, asn string, ok bool) {
	if p.Query || !publicAddress(p.IP) {
		return "", "", false
	}
	if p.operator != "" && p.asn != "" {
		return p.operator, p.asn, true
	}
	var data *struct{ Operator, ASN string }
	if host == nil || host(map[string]any{"op": "networkOwner", "ip": p.IP.String()}, &data) != nil || data == nil {
		return "", "", false
	}
	operator = strings.TrimSpace(data.Operator)
	if operator == "" {
		operator = "?"
	}
	asn = data.ASN
	if asn == "" {
		asn = "?"
	} else if asn != "?" {
		n, err := strconv.ParseUint(asn, 10, 32)
		if err != nil || n == 0 {
			return "", "", false
		}
		asn = strconv.FormatUint(n, 10)
	}
	return operator, asn, true
}

func (s *ruleScope) matchesOwner(p *packet, r *rule) bool {
	if s.operator == "" {
		if p.Query || !publicAddress(p.IP) {
			return false
		}
		var ok bool
		s.operator, s.asn, ok = p.networkOwner(s.host)
		if !ok {
			s.unavailable, s.ownerUnavailable = r, true
			return false
		}
	}
	return r.matchesOwner(s.operator, s.asn)
}

func (r *rule) matchesOwner(operator, asn string) bool {
	return (r.asns == nil || r.asns[asn]) && (r.operators == nil || r.operators[strings.ToLower(operator)])
}
