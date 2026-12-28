package main

// The raw setting identifies the resolver in Activity and failure scenarios.
// Keep the validated endpoint with its route through filtering, ranking and
// dialing so the transport and destination agree at every step.
type resolver struct {
	choice      *serverChoice
	c           connection
	server      string
	endpoint    resolverEndpoint
	backupRoute bool
}

func (r *router) dnsRoute(d decision, private string) (id string, magic bool) {
	id, magic, _ = r.dnsChoice(d, private)
	return id, magic
}

func (r *router) dnsChoice(d decision, private string) (id string, magic bool, source string) {
	isTail := func(id string) bool { return r.metadata(id).Kind == "tail" }
	id = d.DNS
	source = "profile"
	if id == "" || id == "route" {
		id = d.Route
		if d.Resolver == "" {
			source = "route"
		}
	}
	if d.Route == "block" {
		if d.Reason == "Local DNS name" {
			return "block", false, "reserved"
		}
		return "block", false, "route"
	}
	if id == "block" {
		return "block", false, "block"
	}
	if id == localAnswer {
		return localAnswer, false, localAnswer
	}
	if d.DNSRule != "" {
		source = "rule"
	}
	// Keep a MagicDNS name inside its tailnet even when the profile pins a different resolver.
	if private != "" {
		if d.DNSRule != "" && isTail(id) {
			return id, true, "rule"
		}
		if isTail(d.Route) {
			return d.Route, true, "private"
		}
		return private, private != "block", "private"
	}
	return id, isTail(id) && d.Resolver == "", source
}

func (r *router) dnsTargets(id string, d decision, client string) []resolver {
	var targets []resolver
	type destination struct {
		id       string
		endpoint resolverEndpoint
	}
	seen := make(map[destination]bool)
	for i, route := range []string{id, d.dnsBackup(&r.conf.Profile)} {
		if route == "" || route == "block" {
			continue
		}
		for _, candidate := range r.candidates(route) {
			target := candidate.ID
			if !pooled(route) {
				candidate = r.metadata(target)
			}
			var servers []string
			switch {
			case i == 0 && d.Resolver != "":
				servers = []string{d.Resolver}
			case i == 1 && r.conf.Profile.BackupResolver != "":
				servers = []string{r.conf.Profile.BackupResolver}
			case isDirect(target):
				servers = r.conf.Env.Servers
			default:
				if link := r.links[target]; link != nil {
					servers = link.conf.DNS
				}
			}
			for _, server := range servers {
				endpoint, valid := parseResolver(server, client)
				if !valid && server != unknownResolver {
					continue
				}
				if l := r.links[target]; l != nil && l.life != nil && !pooled(route) && !l.covers(endpoint.addr.Addr()) {
					continue
				}
				key := destination{target, endpoint}
				if seen[key] {
					continue
				}
				seen[key] = true
				targets = append(targets, resolver{
					c: candidate, server: server,
					endpoint: endpoint, backupRoute: i != 0,
				})
			}
		}
	}
	return targets
}

func (r *router) protectedDNS(p packet, d *decision, private string) (string, bool, string, []resolver) {
	id, magic, source, targets := r.planDNS(p, d, private)
	for i := range targets {
		preferServer(r.assignments, p, targets[i:], false)
	}
	return id, magic, source, targets
}

func (r *router) planDNS(p packet, d *decision, private string) (string, bool, string, []resolver) {
	id, magic, source, targets := r.dnsCandidates(p, d, private)
	if len(targets) != 0 && p.usage != nil && p.usage.restricted {
		targets = r.limitResolvers(p, d, targets)
		if d.Reason == "Data budget" {
			return "block", false, "budget", nil
		}
	}
	if len(targets) != 0 {
		targets = r.rankResolvers(p, id, d.dnsBackup(&r.conf.Profile), d.selectionRule, targets)
	}
	return id, magic, source, targets
}
