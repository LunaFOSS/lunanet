package main

import (
	"encoding/json"
	"errors"
	"net/netip"
	"slices"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"time"
)

// Each preview owns immutable compiled policies for the duration of one
// scan. No history rows, credentials, live clients or router locks are shared
// across batches. The caller closes the handle in finally, including on Back.
var (
	replays  sync.Map
	replayID atomic.Uint64
)

type replayPlan struct {
	current, proposed replayPolicy
	tails             map[string]bool
}

type replayPolicy struct {
	*profile
	labels                  map[string]string
	schedule, ssid, network bool
}

func prepareReplay(pr *profile) replayPolicy {
	rp := replayPolicy{profile: pr, labels: make(map[string]string, len(pr.Rules))}
	for i := range pr.Rules {
		r := &pr.Rules[i]
		if !r.Enabled {
			continue
		}
		// Names can repeat and priorities can move. Log stable identities,
		// then format the correct priority for each side of the comparison.
		key := r.ID
		if key == "" {
			key = r.Name
		}
		rp.labels[key] = "#" + strconv.Itoa(i+1) + " · " + r.Name
		r.Name = key
		rp.schedule = rp.schedule || r.Hours != "" || r.Schedule != ""
		rp.ssid = rp.ssid || r.SSID != ""
		rp.network = rp.network || r.Network != ""
	}
	return rp
}

func beginReplay(current, proposed *profile, tails []string) (map[string]string, error) {
	if current == nil || proposed == nil || proposed.Lists != nil {
		return nil, errors.New("Choose a saved profile and a rule change.")
	}
	if err := current.compile(); err != nil {
		return nil, err
	}
	// Only rules can change. A subscription may have millions of entries.
	proposed.Lists = current.Lists
	if err := proposed.compileRules(); err != nil {
		return nil, err
	}
	plan := &replayPlan{current: prepareReplay(current), proposed: prepareReplay(proposed), tails: map[string]bool{}}
	for _, id := range tails {
		plan.tails[id] = true
	}
	id := strconv.FormatUint(replayID.Add(1), 10)
	replays.Store(id, plan)
	return map[string]string{"id": id}, nil
}

type replayRow struct {
	ScreenOn                                             *bool
	Operator, ASN                                        string
	Time                                                 int64
	App, Network, SSID, IP, Domain, Visibility, Protocol string
	Background                                           *bool
	DestPort                                             int
	DNS                                                  bool
	Details, Failure, Reason, Country                    string
}

type replayFacts struct {
	Charging, Locked, Metered, Roaming               *bool
	Battery                                          *int
	TunnelStates                                     map[string]bool
	Operator, ASN                                    string
	PolicyOffset                                     *int
	PolicyTail                                       *string
	WebsiteCheckMs                                   *int64
	PolicyAt                                         int64
	PolicyDomain, WebsiteSource, WebsiteDNS, DNSHint string
	LookupMultiple, WebsiteIncomplete                bool
	Country, RequestedRoute                          string
}

type replayResult struct {
	Changes  []string       `json:"changes"`
	Unknown  string         `json:"unknown,omitempty"`
	Current  map[string]any `json:"current,omitempty"`
	Proposed map[string]any `json:"proposed,omitempty"`
}

func replayBatch(id string, rows []replayRow, details bool) (map[string][]replayResult, error) {
	saved, ok := replays.Load(id)
	if !ok || len(rows) > 256 || details && len(rows) != 1 {
		return nil, errors.New("Reopen the preview and try again.")
	}
	plan := saved.(*replayPlan)
	items := make([]replayResult, len(rows))
	for i := range rows {
		items[i] = plan.compare(&rows[i], details)
	}
	return map[string][]replayResult{"items": items}, nil
}

func (row *replayRow) opening() (packet, replayFacts, string) {
	var f replayFacts
	ip, err := netip.ParseAddr(row.IP)
	if err != nil || row.Time <= 0 || row.DestPort < 1 || row.DestPort > 65535 ||
		row.Protocol != "udp" && row.Protocol != "tcp" || row.DNS != (row.DestPort == 53) ||
		row.Details != "" && json.Unmarshal([]byte(row.Details), &f) != nil {
		return packet{}, f, "This record is missing connection details."
	}
	p := packet{
		IP: ip, Port: row.DestPort, Protocol: row.Protocol, Query: row.DNS,
		network: network{Network: row.Network, SSID: row.SSID, Metered: f.Metered, Roaming: f.Roaming},
		owner: owner{App: row.App, Background: row.Background, deviceState: deviceState{
			ScreenOn: row.ScreenOn, Locked: f.Locked, Charging: f.Charging, Battery: f.Battery}},
		TunnelStates: f.TunnelStates,
	}
	if f.PolicyOffset != nil {
		p.Offset = *f.PolicyOffset
	}
	if f.Operator != "" && f.ASN != "" {
		p.operator, p.asn = f.Operator, f.ASN
	} else {
		p.operator, p.asn = row.Operator, row.ASN
	}
	for _, code := range []string{f.Country, row.Country} {
		if code == "?" || validCountry(code) {
			p.country = code
			break
		}
	}
	switch row.Reason {
	case "Startup protection", "VPN recovery", "Service error":
		return p, f, "Luna was protecting traffic while the profile was unavailable."
	}
	if p.Query {
		p.Domain = hostname(row.Domain)
		if p.Domain == "" {
			return p, f, "The DNS question was unavailable."
		}
	} else if !f.LookupMultiple {
		// A later TLS or HTTP label may replace the display name in
		// Activity. Only the original unambiguous DNS match is evidence.
		p.Domain = f.DNSHint
	}
	return p, f, ""
}

const unknownOpening = "Luna didn’t record the opening message needed to check this website rule."
const unknownTail = "The automatic Tailscale route wasn’t recorded for this destination."

type replayDecision struct {
	decision
	interactive             string
	name, otherName, source string
	magic                   bool
	dnsDecision             string
}

func (pr *replayPolicy) evaluate(row *replayRow, p packet, f replayFacts, tails map[string]bool) (replayDecision, string) {
	at := time.UnixMilli(row.Time)
	if !p.Query && pr.needsWebsite(&p, at) {
		switch {
		case f.WebsiteIncomplete || row.Failure == incompleteRequest || row.Failure == clientClosed:
			return replayDecision{}, "The opening message was incomplete."
		case f.WebsiteSource != "":
			name := f.PolicyDomain
			if name == "" && f.WebsiteSource == row.Visibility {
				name = row.Domain
			}
			if name == "" {
				return replayDecision{}, unknownOpening
			}
			p.Domain, p.otherName, p.websiteSource = name, f.WebsiteDNS, f.WebsiteSource
		case f.WebsiteCheckMs == nil && p.Domain == "":
			return replayDecision{}, unknownOpening
		}
		if f.PolicyAt != 0 {
			at = time.UnixMilli(f.PolicyAt)
		} else if f.WebsiteCheckMs != nil {
			at = at.Add(time.Duration(*f.WebsiteCheckMs) * time.Millisecond)
		}
	}
	tail, known := "", true
	if pr.TailRoutes {
		switch {
		case f.PolicyTail != nil:
			tail = *f.PolicyTail
		case strings.HasPrefix(row.Reason, "Tailnet") && f.RequestedRoute != "":
			tail = f.RequestedRoute
		case strings.HasPrefix(row.Reason, "Default"):
			// No automatic override at opening.
		default:
			known = false
		}
		if tail != "" && tail != "block" && (!tails[tail] || !slices.Contains(pr.Enabled, tail)) {
			known, tail = false, ""
		}
	}
	d := pr.decideFor(p, at, tail, simulate, nil)
	if d.stateIssue != "" {
		return replayDecision{}, d.stateIssue + " for this event."
	}
	if d.Reason == "Network operator data unavailable" {
		return replayDecision{}, "The destination network operator couldn’t be checked."
	}
	if d.Reason == "Country data unavailable" {
		return replayDecision{}, "The destination country couldn’t be checked."
	}
	if !known {
		// A pinned app route or an explicit denial may settle the result
		// without a map. Check whether a private match could change it.
		alternative := pr.decideFor(p, at, "tail:unknown", recheckFlow, nil)
		if alternative.Route != d.Route || p.Query && d.Route != "block" && d.DNS != "block" {
			return replayDecision{}, unknownTail
		}
	}
	if issue := pr.missingCondition(p, at, f, d); issue != "" {
		return replayDecision{}, issue
	}
	magic := false
	var dnsDecision string
	if p.Query {
		d.Route, magic, dnsDecision = selectDNS(d, tail, func(id string) bool { return tails[id] })
		d.Fallback = pr.DNSFallback
		if magic || d.Route == "block" {
			d.Fallback, d.Resolver = "", ""
		} else if pr.NoDirect && isDirect(d.Route) {
			dnsDecision = "route"
			d.Route, d.Fallback, d.Resolver, d.Reason = d.Fallback, "", "", "Restricted route"
			if d.Route == "" || isDirect(d.Route) {
				d.Route = "block"
			}
		}
	} else {
		d.DNSRule, d.Resolver = "", ""
	}
	if d.Route != "block" && pr.Interactive.modeFor(p.App) != "" {
		target := targetFor(p, 0, d, d.Route, nil)
		if issue := pr.missingPermission(target, f.PolicyOffset == nil); issue != "" {
			return replayDecision{}, issue
		}
	}
	interactive := pr.previewAccess(p, &d, nil)
	if d.Route == "block" || d.Fallback == "block" || d.Fallback == d.Route || pr.NoDirect && isDirect(d.Fallback) ||
		!p.Query && d.Fallback == "lan" && !local(p.IP) {
		d.Fallback = ""
	}
	return replayDecision{
		decision: d, name: p.Domain, otherName: p.otherName, source: p.websiteSource,
		magic: magic && d.Route != "block", dnsDecision: dnsDecision, interactive: interactive,
	}, ""
}

func isDirect(id string) bool { return id == "direct" || id == "lan" }

func (d *replayDecision) addsDirectAccess(previous *replayDecision) bool {
	if previous.Route == "direct" {
		return false
	}
	if d.Route == "direct" || d.Fallback == "direct" && previous.Fallback != "direct" {
		return true
	}
	return previous.Route != "lan" && (d.Route == "lan" || d.Fallback == "lan" && !isDirect(previous.Fallback))
}

func (d *replayDecision) describe(labels map[string]string) map[string]any {
	out := map[string]any{
		"route": d.Route, "fallback": d.Fallback, "resolver": d.Resolver, "magicDNS": d.magic,
		"rule": labels[d.Rule], "dnsRule": labels[d.DNSRule], "reason": d.Reason,
		"dnsDecision": d.dnsDecision, "websiteSource": d.source,
		"interactive": d.interactive,
		"list":        d.List, "bypass": d.Bypass, "domain": d.name, "otherName": d.otherName,
	}
	d.log.write(out, false)
	matches := out["matches"].([]string)
	for i, key := range matches {
		matches[i] = labels[key]
	}
	if d.log.stop != "" {
		out["stoppedBy"] = labels[d.log.stoppedBy]
	}
	return out
}

func (plan *replayPlan) compare(row *replayRow, details bool) replayResult {
	result := replayResult{Changes: []string{}}
	p, f, issue := row.opening()
	if issue != "" {
		result.Unknown = issue
		return result
	}
	a, issue := plan.current.evaluate(row, p, f, plan.tails)
	if issue != "" {
		result.Unknown = issue
		return result
	}
	b, issue := plan.proposed.evaluate(row, p, f, plan.tails)
	if issue != "" {
		result.Unknown = issue
		return result
	}
	switch {
	case a.Route != "block" && b.Route == "block":
		result.Changes = append(result.Changes, "blocked")
	case a.Route == "block" && b.Route != "block":
		result.Changes = append(result.Changes, "allowed")
	case a.Route != b.Route || a.Fallback != b.Fallback || a.Resolver != b.Resolver || a.magic != b.magic:
		if p.Query {
			result.Changes = append(result.Changes, "dns")
		} else {
			result.Changes = append(result.Changes, "route")
		}
	}
	if b.addsDirectAccess(&a) {
		result.Changes = append(result.Changes, "direct")
	}
	if a.interactive != b.interactive || a.Rule != b.Rule || a.DNSRule != b.DNSRule || a.List != b.List || a.Bypass != b.Bypass ||
		a.log.stop != b.log.stop || a.log.stoppedBy != b.log.stoppedBy || a.log.first != b.log.first || !slices.Equal(a.log.multiple, b.log.multiple) {
		result.Changes = append(result.Changes, "rules")
	}
	if details {
		result.Current = a.describe(plan.current.labels)
		result.Proposed = b.describe(plan.proposed.labels)
	}
	return result
}

func (pr *replayPolicy) missingPermission(t accessTarget, missingOffset bool) string {
	if networkIssue(t.Network, t.SSID) != "" || missingOffset && len(pr.Schedules) > 0 || t.Operator == "" && publicAddress(t.addr) {
		for _, grants := range pr.Interactive.candidates(t) {
			for _, grant := range grants {
				g := grant.accessScope
				probe, issue := t, ""
				if probe.Network == "" && g.Network != "" {
					probe.Network, issue = g.Network, "The network type wasn’t recorded."
				}
				if g.SSID != "" && missingSSID(probe.SSID) && (probe.Network == "wifi" || probe.Network == "") {
					probe.Network, probe.SSID, issue = "wifi", g.SSID, "The Wi-Fi name wasn’t recorded."
				}
				if g.NetworkGroup != "" && networkIssue(probe.Network, probe.SSID) != "" {
					g.NetworkGroup, issue = "", "The network group couldn’t be checked."
				}
				if g.Schedule != "" && missingOffset {
					g.Schedule, issue = "", "The local time zone wasn’t recorded."
				}
				if (g.Operator != "" || g.ASN != "") && probe.Operator == "" && publicAddress(probe.addr) {
					probe.Operator, probe.ASN, issue = g.Operator, g.ASN, "The destination network operator couldn’t be checked."
					if probe.Operator == "" {
						probe.Operator = "?"
					}
				}
				if issue != "" && g.matches(pr.profile, probe, false) {
					return issue
				}
			}
		}
	}
	if t.OtherName != "" {
		return pr.missingPermission(t.other(), missingOffset)
	}
	return ""
}

// A missing fact matters only if the rule can be reached and all its known
// constraints could pass. Fill the gaps in a temporary copy, then use the
// normal target matcher, including OR targets and country restrictions.
func (pr *replayPolicy) missingCondition(p packet, at time.Time, facts replayFacts, d decision) string {
	if d.Reason == "Unknown app" || !(pr.usesPhase && p.Background == nil ||
		pr.schedule && facts.PolicyOffset == nil || pr.ssid && (p.Network == "wifi" || p.Network == "") && missingSSID(p.SSID) ||
		pr.network && p.Network == "") {
		return ""
	}
	if p.Query && (p.IP == dnsV4 || p.IP == dnsV6) {
		p.IP = netip.Addr{}
	}
	primary, other := pr.catalog.classify(p.Domain), pr.catalog.classify(p.otherName)
	var issue string
	probeRule := func(r *rule) bool {
		if !r.Enabled {
			return true
		}
		keepGoing := d.log.stop == "" || r.Name != d.log.stoppedBy
		probe, sample := *r, p
		var missing string
		if r.Network != "" && sample.Network == "" {
			sample.Network = r.Network
			missing = "The network type wasn’t recorded."
		}
		if r.SSID != "" && (sample.Network == "wifi" || sample.Network == "") && missingSSID(sample.SSID) {
			sample.Network, sample.SSID = "wifi", r.SSID
			missing = "The Wi-Fi name wasn’t recorded."
		}
		if r.Phase != "" && sample.Background == nil {
			background := r.Phase == "background"
			sample.Background = &background
			missing = "Luna couldn’t tell whether the app was in the background."
		}
		if (r.Hours != "" || r.Schedule != "") && facts.PolicyOffset == nil {
			probe.Hours = ""
			probe.window = nil
			missing = "The local time zone wasn’t recorded."
		}
		if missing == "" {
			return keepGoing
		}
		if !p.Query && p.Domain == "" && facts.WebsiteCheckMs == nil && r.affectsWebsite() {
			if target, pass := probe.target(&sample, at, nil); pass && target == dependsOnName &&
				(r.countries == nil || publicAddress(p.IP) && (p.country == "" || r.countries[p.country])) &&
				(!r.hasOwner() || publicAddress(p.IP) && (p.operator == "" || r.matchesOwner(p.operator, p.asn))) {
				issue = missing
				return false
			}
		}
		scope := ruleScope{domainClass: primary}
		match, _ := probe.evaluate(&sample, &scope, at)
		if !match && p.otherName != "" {
			sample.Domain, scope.domainClass = p.otherName, other
			match, _ = probe.evaluate(&sample, &scope, at)
		}
		if match || scope.unavailable != nil {
			issue = missing
			return false
		}
		return keepGoing
	}
	pr.visitRules(&p, primary, other, probeRule)
	if issue == "" && !p.Query && p.Domain == "" && facts.WebsiteCheckMs == nil {
		// A missing phase or clock can prevent name inspection itself.
		// In that case the normal domain index has no name to visit.
		pr.websites.index.visit(pr.Rules, &p, primary, other, probeRule)
	}
	return issue
}
