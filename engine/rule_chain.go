package main

import "time"

type decisionMode uint8

const (
	newFlow decisionMode = iota
	recheckFlow
	simulate
	replayFlow
)

// Keep a single event's encrypted metadata small enough for a SQLite cursor
// even if thousands of long rule names match. Always keep the count, the
// decisive rule and the stop reason. The simulator shows the entire chain.
const matchLabelBudget = 64 << 10

// Keep the common zero/one-match case allocation-free. Both the simulator
// and live events use this record, including a stop on a failed condition.
type ruleLog struct {
	usage           *trafficEvidence
	operator, asn   string
	first           string
	multiple        []string
	stop, stoppedBy string
	country         string
	count, bytes    int
}

func (l *ruleLog) match(name string, mode decisionMode) {
	if mode == recheckFlow {
		return
	}
	l.count++
	if mode == newFlow {
		if l.bytes >= matchLabelBudget {
			return
		}
		name = eventLabel(name)
		l.bytes += len(name) + 3
	}
	if l.count == 1 {
		l.first = name
	} else if l.multiple == nil {
		l.multiple = []string{l.first, name}
	} else {
		l.multiple = append(l.multiple, name)
	}
}

func (l ruleLog) write(out map[string]any, history bool) {
	l.usage.write(out)
	if l.operator != "" {
		out["operator"], out["asn"] = l.operator, l.asn
	}
	if l.country != "" {
		out["country"] = l.country
	}
	if l.multiple != nil {
		if l.count > len(l.multiple) {
			out["matchCount"] = l.count
		}
		out["matches"] = l.multiple
	} else if l.count == 1 && (!history || l.stop != "") {
		out["matches"] = []string{l.first}
	} else if !history {
		out["matches"] = []string{}
	}
	if l.stop != "" {
		name := l.stoppedBy
		if history {
			name = eventLabel(name)
		}
		out["stop"], out["stoppedBy"] = l.stop, name
	}
}

type ruleScope struct {
	stateIssue       string
	operator, asn    string
	ownerUnavailable bool
	domainClass
	host        func(any, any) error
	country     string
	unavailable *rule
}

type targetMatch uint8

const (
	outsideTarget targetMatch = iota
	insideTarget
	dependsOnName
)

// A nil class means the opening message is still pending. Even then an
// app or IP can settle an OR target, but never a category or company.
func (r *rule) target(p *packet, at time.Time, class *domainClass) (targetMatch, bool) {
	if !r.Enabled || r.Expires != 0 && at.UnixMilli() >= r.Expires {
		return outsideTarget, false
	}
	if class != nil && (r.Category != "" && r.Category != class.category || r.Company != "" && r.Company != class.company ||
		r.exceptDomains != nil && r.exceptDomains.matches(p.Domain)) {
		return outsideTarget, false
	}
	app := r.apps[p.App] || p.App == "" && r.apps["?"]
	if !r.MatchAnyTarget && len(r.apps) != 0 && !app {
		return outsideTarget, false
	}
	// Reject cheap condition misses before scanning any address ranges.
	pass := r.conditions(p, at)
	if !pass && r.Stop != "miss" {
		return outsideTarget, false
	}
	pending := class == nil && (r.Category != "" || r.Company != "")
	groupHit := r.group.matches(p, class != nil)
	groupPending := !groupHit && class == nil && r.group != nil && len(r.group.domains) > 0
	if r.MatchAnyTarget {
		if !app && !groupHit && !(class != nil && r.domains.matches(p.Domain)) && !r.addresses.matchesPacket(p) {
			if class != nil || r.Domains == "" && !groupPending {
				return outsideTarget, false
			}
			pending = true
		}
	} else {
		if r.Domains != "" && class != nil && !r.domains.matches(p.Domain) || r.IPs != "" && !r.addresses.matchesPacket(p) {
			return outsideTarget, false
		}
		if r.group != nil && !groupHit && !groupPending {
			return outsideTarget, false
		}
		pending = pending || groupPending || class == nil && r.Domains != ""
	}
	if pending {
		return dependsOnName, pass
	}
	return insideTarget, pass
}

// A failed condition can end the chain only inside the rule's target scope.
func (r *rule) evaluate(p *packet, scope *ruleScope, at time.Time) (match, stop bool) {
	target, pass := r.target(p, at, &scope.domainClass)
	if target != insideTarget {
		return false, false
	}
	// Both kinds of stop respect offline location and operator filters. Delay the offline lookup
	// until the other targets and conditions can affect the decision.
	if r.countries != nil && !scope.matchesCountry(p, r) || r.hasOwner() && !scope.matchesOwner(p, r) {
		return false, false
	}
	if pass {
		if issue := r.unknownCondition(p); issue != "" {
			scope.unavailable, scope.stateIssue = r, issue
			return false, false
		}
	}
	return pass, !pass || r.Stop == "match"
}

func (pr *profile) applyRules(d *decision, p *packet, at time.Time, mode decisionMode, host func(any, any) error, autoBackup string) {
	var route, deny, dns *rule
	reserved := p.Query && pr.localNames.reserved(p.Domain, at)
	scope := ruleScope{domainClass: pr.catalog.classify(p.Domain), host: host}
	other := pr.catalog.classify(p.otherName)
	pr.visitRules(p, scope.domainClass, other, func(r *rule) bool {
		match, stop := r.evaluate(p, &scope, at)
		// Test all of a rule's domain conditions against the same name.
		// Both names share a single priority order, country lookup and log.
		if !match && !stop && scope.unavailable == nil && p.otherName != "" &&
			r.needsName() {
			alt := *p
			alt.Domain = p.otherName
			primary := scope.domainClass
			scope.domainClass = other
			match, stop = r.evaluate(&alt, &scope, at)
			scope.domainClass = primary
		}
		if scope.unavailable != nil {
			return false
		}
		if match {
			d.log.match(r.Name, mode)
			if r.band != nil {
				d.bandwidth = append(d.bandwidth, r.band)
			}
			if mode != recheckFlow {
				d.log.noteTraffic(r, p)
			}
			// Only one connection and resolver can carry a request. Priority
			// breaks ties, but any explicit denial beats a permitted route.
			if r.Route != "" && route == nil {
				route = r
			}
			if deny == nil && (r.Route == "block" || r.Route == "lan" && !r.permitsLocal(p, d.device, autoBackup)) {
				deny = r
			}
			// A catch-all resolver cannot take a private name away from a
			// more specific answer. DNS blocks still apply to every name.
			if (r.DNS != "" || r.Resolver != "") && (dns == nil || r.DNS == "block" && dns.DNS != "block") &&
				(!reserved || r.DNS == "block" || r.namesDomain(p.Domain)) {
				dns = r
			}
			d.Bypass = d.Bypass || r.Bypass
		}
		if stop {
			d.log.stop, d.log.stoppedBy = r.Stop, r.Name
		}
		return !stop
	})
	d.log.country = scope.country
	d.log.operator, d.log.asn = scope.operator, scope.asn
	if deny != nil {
		d.Route, d.Fallback, d.Rule, d.Reason = "block", "", deny.Name, "Rule"
	} else if scope.unavailable != nil {
		d.Route, d.Fallback, d.Rule, d.Reason = "block", "", scope.unavailable.Name, "Country data unavailable"
		if scope.ownerUnavailable {
			d.Reason = "Network operator data unavailable"
		}
		if scope.stateIssue != "" {
			d.Reason, d.stateIssue = scope.stateIssue, scope.stateIssue
		}
	} else if route != nil {
		d.Rule, d.Reason = route.Name, "Rule"
		if route.Route != "default" {
			d.pinned = true
			d.Fallback = route.Fallback
			if route.Fallback == "default" {
				d.defaultBackup = d.device == nil && !p.Query
				d.Fallback = pr.defaultForRetry(p, d, route.Route)
			}
			d.Route = route.Route
		}
	}
	if dns != nil {
		d.DNS, d.Resolver, d.DNSRule = dns.DNS, dns.Resolver, dns.Name
		if p.Query {
			d.answers, d.dnsNoFallback = dns.answers, dns.DNSNoFallback
		}
	}
	// DNS following the connection shares its assignment. An explicit DNS
	// route instead uses the preferences of the rule that chose it.
	selector := route
	if p.Query && d.DNS != "" && d.DNS != "route" {
		selector = dns
	}
	if selector != nil && selector.ServerSelection != nil {
		d.selectionRule = selector.ID
	}
	if reserved && dns == nil && d.device == nil && d.Route != "block" && d.DNS != "block" {
		d.Route, d.Fallback, d.Reason = "block", "", "Local DNS name"
	}
}

// Resolve once against the destination's default before replacing it with
// the pinned primary. The profile's own backup is a separate choice.
func (pr *profile) defaultForRetry(p *packet, d *decision, primary string) string {
	if d.device != nil && !p.Query {
		// bindDevice admits only approved paths, each with its own policy.
		return d.device.Route
	}
	// A local-only route and ordinary direct access use the same socket
	// for an eligible LAN address.
	if d.Route == "block" || d.Route == primary || isDirect(d.Route) && (pr.NoDirect || isDirect(primary)) ||
		d.Route == "lan" && !local(p.destination()) {
		return ""
	}
	return d.Route
}

func (r *rule) permitsLocal(p *packet, device *savedDevice, autoBackup string) bool {
	if local(p.destination()) || p.Query && (r.DNS == localAnswer || device != nil) {
		return true
	}
	// A saved LAN service may have a distinct Tailscale address outside
	// RFC 1918. Only an explicit backup may use that address.
	return device != nil && device.hasRoute("lan") && (r.Fallback == "default" || r.Fallback == device.Route ||
		r.Fallback == matchingTail && autoBackup == device.Route)
}
