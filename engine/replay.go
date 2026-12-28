package main

import (
	"encoding/json"
	"errors"
	"maps"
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

// The caller sends only route identifiers for differences in eligible
// servers. No client configuration or credentials are needed for replay.
type replaySetup struct {
	Current, Proposed    *profile
	Links, ProposedLinks []simulationLink
	Simulation           failureScenario
	ChangedRoutes        []string
}

type replayPlan struct {
	current, proposed replayPolicy
	changedRoutes     map[string]bool
}

type replayPolicy struct {
	*profile
	labels                  map[string]string
	tails                   map[string]bool
	activeTails             map[string]bool
	differentTails          bool
	schedule, ssid, network bool
	simulation              failureScenario
	router                  *router
	usage                   *trafficSample
	compareRoutes           bool
}

func prepareReplay(pr *profile, links []simulationLink, scenario failureScenario, compareRoutes bool) replayPolicy {
	rp := replayPolicy{profile: pr, simulation: scenario, compareRoutes: compareRoutes, labels: make(map[string]string, len(pr.Rules)),
		tails: make(map[string]bool), activeTails: make(map[string]bool)}
	for _, c := range links {
		if c.Kind == "tail" {
			rp.tails[c.ID] = true
		}
	}
	rp.router = simulationRouter(pr, links, scenario)
	if len(pr.Budgets) != 0 {
		// An empty meter knows that disabled budgets are unspent. Active
		// budgets need evidence from the event, never today's balance.
		var sample packet
		rp.router.meter.sample(&sample, pr, time.Time{})
		rp.usage = sample.usage
	}
	for _, id := range pr.Enabled {
		if rp.tails[id] {
			rp.activeTails[id] = true
		}
	}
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

func beginReplay(setup replaySetup) (map[string]string, error) {
	current, proposed := setup.Current, setup.Proposed
	if current == nil || proposed == nil {
		return nil, errors.New("Choose two profiles to compare.")
	}
	for _, c := range setup.Links {
		current.addWirePath(c.ID, c.Hops)
	}
	for _, c := range setup.ProposedLinks {
		proposed.addWirePath(c.ID, c.Hops)
	}
	if err := current.compile(); err != nil {
		return nil, err
	}
	// A rule edit omits the unchanged list set. An explicit empty array
	// means the second configuration has no enabled filters.
	if proposed.Lists == nil {
		proposed.Lists = current.Lists
		if err := proposed.compileRules(); err != nil {
			return nil, err
		}
	} else if err := proposed.compile(); err != nil {
		return nil, err
	}
	compareRoutes := setup.Simulation.active()
	plan := &replayPlan{current: prepareReplay(current, setup.Links, failureScenario{}, compareRoutes),
		proposed:      prepareReplay(proposed, setup.ProposedLinks, setup.Simulation, compareRoutes),
		changedRoutes: make(map[string]bool, len(setup.ChangedRoutes))}
	for _, id := range setup.ChangedRoutes {
		plan.changedRoutes[id] = true
	}
	if current.TailRoutes && proposed.TailRoutes && !maps.Equal(plan.current.activeTails, plan.proposed.activeTails) {
		plan.current.differentTails, plan.proposed.differentTails = true, true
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
	DNSEvidence                                                        *dnsEvidence
	DNSAliases                                                         []string
	TrustedReadings                                                    map[string]string
	DevicePaths                                                        []devicePathFact
	DeviceID, DeviceIP, DeviceRoute, DevicePath                        string
	Charging, Locked, Metered, Roaming                                 *bool
	Battery                                                            *int
	TunnelStates                                                       map[string]bool
	AppForeground                                                      map[string]bool
	Operator, ASN                                                      string
	PolicyOffset                                                       *int
	PolicyTail                                                         *string
	WebsiteCheckMs                                                     *int64
	PolicyAt                                                           int64
	LookupScope                                                        string
	PolicyDomain, WebsiteSource, WebsiteDNS, DNSHint                   string
	LookupMultiple, WebsiteIncomplete                                  bool
	Country, RequestedRoute, FallbackRoute, TailBackupReason, LanMatch string
	DirectSkipped, LanUnknown                                          bool
}

type replayResult struct {
	Changes     []string       `json:"changes"`
	Unknown     string         `json:"unknown,omitempty"`
	Expectation string         `json:"expectation,omitempty"`
	Current     map[string]any `json:"current,omitempty"`
	Proposed    map[string]any `json:"proposed,omitempty"`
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
			ScreenOn: row.ScreenOn, Locked: f.Locked, Charging: f.Charging, Battery: f.Battery,
			AppForeground: f.AppForeground}},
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
const unknownTail = "History can’t confirm the automatic Tailscale route for these networks."

type replayDecision struct {
	backupResolver string
	rates          rateReport
	decision
	interactive             string
	name, otherName, source string
	magic                   bool
	dnsDecision             string
	outcome                 *simulatedOutcome
}

func (pr *replayPolicy) evaluate(row *replayRow, p packet, f replayFacts) (replayDecision, string) {
	if !p.Query && pr.IsolateDNS && f.LookupScope == "shared" {
		p.Domain, f.WebsiteDNS = "", ""
	}
	p.usage = pr.usage
	p.Trusted = pr.recordedTrust(f.TrustedReadings)
	if pr.simulation.active() {
		if pr.simulation.Network != "" {
			// An explicit network has no historical cost or roaming data.
			p.Metered, p.Roaming = nil, nil
		}
		pr.simulation.apply(&p, pr.profile, pr.router.conf.Connections)
	}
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
		default:
			// Default is also recorded when automatic routes were off.
			// Only an explicit empty match establishes there was none.
			known = false
		}
		// A previously unique name or private address could now overlap.
		// Keep explicit blocks and pinned routes decidable below.
		if tail != "" && tail != "block" && !pr.activeTails[tail] ||
			pr.differentTails && (tail != "" || p.Query || pendingPrivate(p)) {
			known, tail = false, ""
		}
		if v, reserved := pr.devices.lookup(p); reserved {
			known, tail = true, ""
			tail = v.privateRoute(pr.activeTail)
		}
	}
	if pr.simulation.unavailableTail(p, tail) {
		tail = "block"
	}
	var d decision
	if !p.Query && pr.devices.virtual[p.IP] != nil {
		var unknown bool
		d = pr.deviceDecision(p, at, replayFlow, nil, pr.activeTail, func(v *savedDevice) string {
			issue, confirmed := pr.recordedPath(v, p, row, f)
			unknown = unknown || !confirmed
			return issue
		})
		if unknown {
			return replayDecision{}, "History can’t confirm the saved device’s route on this network."
		}
		p.mapped, tail = d.device, d.automatic
	} else {
		d = pr.decideFor(p, at, tail, replayFlow, nil)
		d.automatic = tail
	}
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
		if alternative.Route != d.Route || !p.Query && alternative.Fallback != d.Fallback ||
			p.Query && d.Route != "block" && d.DNS != "block" && d.DNS != localAnswer {
			return replayDecision{}, unknownTail
		}
	}
	if issue := pr.missingCondition(p, at, f, d); issue != "" {
		return replayDecision{}, issue
	}

	var magic bool
	var dnsDecision string
	var targets []resolver
	if p.Query {
		id, m := pr.router.dnsRoute(d, tail)
		if unresolvedDNS(d, pr.profile, id, m) {
			return replayDecision{}, "The network’s DNS server list is unknown."
		}
		d.Route, magic, dnsDecision, targets = pr.router.dnsCandidates(p, &d, tail)
		d.Fallback = d.dnsBackup(pr.profile)
		if d.ProtectedBackup != "" && !slices.ContainsFunc(targets, func(t resolver) bool { return t.backupRoute }) {
			d.Fallback = ""
		}
		if magic || d.Route == "block" || d.Route == localAnswer {
			d.Fallback, d.Resolver = "", ""
		} else if pr.NoDirect && isDirect(d.Route) {
			dnsDecision = "route"
			d.selectionRule = ""
			d.Route, d.Fallback, d.Resolver, d.Reason = d.Fallback, "", pr.BackupResolver, "Restricted route"
			if d.Route == "" || isDirect(d.Route) {
				d.Route = "block"
			}
		}
	} else {
		d.DNSRule, d.Resolver = "", ""
		if d.device == nil && (pr.compareRoutes || len(d.limits) > 0) {
			if issue := pr.replayBackup(p, f, &d, known); issue != "" {
				return replayDecision{}, issue
			}
			pr.router.protectRoutes(&d)
		}
	}
	if d.Route != "block" && pr.Interactive.modeFor(p.App) != "" {
		target := targetFor(p, 0, d, d.Route, nil)
		if issue := pr.missingPermission(target, f.PolicyOffset == nil); issue != "" {
			return replayDecision{}, issue
		}
	}
	interactive := pr.previewAccess(p, &d, nil)
	if d.plan != nil && d.Route != "block" {
		d.Fallback = d.nextDeviceRoute()
	}
	if d.Route == "block" || d.Fallback == "block" || d.Fallback == d.Route && (!p.Query || pr.BackupResolver == d.Resolver) || pr.NoDirect && isDirect(d.Fallback) ||
		d.device == nil && !p.Query && d.Fallback == "lan" && !local(p.IP) {
		d.Fallback = ""
	}
	if issue := pr.router.missingBudget(p, d, magic, targets); issue != "" {
		return replayDecision{}, issue + " for this event."
	}
	var outcome *simulatedOutcome
	if pr.compareRoutes {
		var result simulatedOutcome
		if p.Query {
			result = pr.simulation.dnsOutcome(pr.router, p, d.Route, magic, targets, false)
		} else {
			result = pr.simulation.connectionOutcome(pr.router, p, d, false)
		}
		if result.Issue != "" {
			return replayDecision{}, result.Issue
		}
		outcome = &result
	}
	route := d.Route
	if outcome != nil {
		route = outcome.Route
	}
	if p.Query && !magic && route != "" && route != "block" && route != localAnswer && pr.inspectsAnswers(d) {
		if f.DNSEvidence == nil || f.DNSEvidence.At <= 0 {
			return replayDecision{}, "No upstream DNS answer was recorded for this lookup."
		}
		if f.DNSEvidence.Incomplete && !d.Bypass && checksEnabled(pr.CNAMEPolicy) {
			return replayDecision{}, "Only part of the CNAME chain was saved."
		}
		pr.checkAnswer(p, &d, f.DNSAliases, *f.DNSEvidence)
		if d.refusedAnswer() && outcome != nil {
			outcome.DNSRoute, outcome.Route = route, "block"
		}
	}
	if outcome != nil {
		outcome.check(pr.simulation.Expected, interactive)
	}
	var backupResolver string
	if p.Query && d.Fallback != "" {
		backupResolver = pr.BackupResolver
	}
	return replayDecision{
		backupResolver: backupResolver,
		rates:          pr.router.previewRates(d, route, magic),
		decision:       d, outcome: outcome, name: p.Domain, otherName: p.otherName, source: p.websiteSource,
		magic: magic && d.Route != "block", dnsDecision: dnsDecision, interactive: interactive,
	}, ""
}

func (pr *replayPolicy) activeTail(id string) bool {
	return pr.activeTails[id] && !pr.simulation.failed(id)
}

// A cap can block an otherwise permitted path. A warning alone does not
// change a decision, and a local answer has no upstream traffic to count.
func (r *router) missingBudget(p packet, d decision, magic bool, targets []resolver) string {
	if d.Route == "block" || d.Route == localAnswer || magic || p.Network == "offline" {
		return ""
	}
	for i := range r.conf.Profile.Budgets {
		b := &r.conf.Profile.Budgets[i]
		if !b.Enabled || !b.Block || !b.matchesApp(p.App) {
			continue
		}
		unknownCost := b.Network == "metered" && p.Metered == nil
		unknownType := (b.Network == "mobile" || b.Network == "wifi") && p.Network == ""
		if !unknownCost && !unknownType && !matchesTrafficNetwork(b.Network, p.network) {
			continue
		}
		fact, known := p.budgetReading(b.ID)
		if known && (!fact.spent || !unknownCost && !unknownType) {
			continue
		}
		if !r.possibleBudgetRoute(b, d, targets) {
			continue
		}
		if !known {
			return "Data budget unavailable"
		}
		if unknownCost {
			return "Metering status unavailable"
		}
		return "Network type unavailable"
	}
	return ""
}

func (r *router) possibleBudgetRoute(b *dataBudget, d decision, targets []resolver) bool {
	if len(targets) != 0 {
		return slices.ContainsFunc(targets, func(t resolver) bool { return b.matchesRoute(t.c) })
	}
	if d.plan != nil {
		return b.matchesRoute(r.metadata(d.Route)) || slices.ContainsFunc(d.plan.alternates, func(next decision) bool {
			return b.matchesRoute(r.metadata(next.Route))
		})
	}
	for _, id := range []string{d.Route, d.Fallback} {
		if id == "" || id == "block" || id == d.Route && d.directSkipped || id == d.Fallback && d.backupIssue != "" {
			continue
		}
		if pooled(id) {
			for _, c := range r.candidates(id) {
				if d.denied(c.ID, "").name == "" && b.matchesRoute(c) {
					return true
				}
			}
		} else if d.denied(id, "").name == "" && b.matchesRoute(r.metadata(id)) {
			return true
		}
	}
	return false
}

// Availability is evidence from the original network. A new binding
// cannot inherit another endpoint's reachability or today's route table.
func (pr *replayPolicy) recordedPath(v *savedDevice, p packet, row *replayRow, f replayFacts) (string, bool) {
	if v.Route != "lan" && !slices.Contains(pr.Enabled, v.Route) || pr.simulation.pathFailed(v.Route, pr.wirePaths) ||
		slices.Contains(pr.simulation.Private, v.Route) {
		return "Device route unavailable", true
	}
	if issue := v.networkIssue(p.network); issue != "" {
		return issue, issue != trustedUnknown || p.Trusted[v.TrustedNetwork] == "unknown"
	}
	if v.Route == "lan" && pr.simulation.Network != "" {
		return "", false
	}
	if f.DeviceID == v.ID && p.Network == row.Network && p.SSID == row.SSID {
		for _, path := range f.DevicePaths {
			if path.Route == v.Route && path.IP == v.IP && path.Issue != "Device Wi-Fi unavailable" &&
				path.Issue != trustedUnknown && path.Issue != trustedAway {
				return path.Issue, true
			}
		}
		if f.DeviceIP == v.IP.String() && f.DeviceRoute == v.Route {
			switch f.DevicePath {
			case "available":
				return "", true
			case "Device route unavailable", "Virtual address conflict":
				return f.DevicePath, true
			}
		}
	}
	return "", false
}

func (d *replayDecision) addsDirectAccess(previous *replayDecision) bool {
	if d.outcome != nil && (isDirect(d.outcome.Route) && !isDirect(previous.outcome.Route) ||
		d.outcome.directAttempt && !previous.outcome.directAttempt) {
		return true
	}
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
		"route": d.Route, "fallback": d.Fallback, "resolver": d.Resolver, "backupResolver": d.backupResolver, "magicDNS": d.magic,
		"rule": labels[d.Rule], "dnsRule": labels[d.DNSRule], "reason": d.Reason,
		"dnsDecision": d.dnsDecision, "websiteSource": d.source,
		"interactive": d.interactive,
		"list":        d.List, "bypass": d.Bypass, "domain": d.name, "otherName": d.otherName,
	}
	if d.selectionRule != "" {
		out["selectionRule"] = d.selectionRule
	}
	if d.defaultBackup && d.Route != "block" {
		out["defaultBackup"] = true
	}
	if len(d.dnsChecks) > 0 {
		out["dnsChecks"] = d.dnsChecks
	}
	if d.rates != (rateReport{}) {
		out["bandwidth"] = d.rates
	}
	if d.outcome != nil {
		out["outcome"] = d.outcome
	}
	if d.Route == localAnswer {
		out["answers"] = d.answers
		if d.device != nil {
			out["dnsRule"] = d.device.Name
		}
	}
	if d.device != nil {
		out["deviceName"], out["deviceIP"], out["deviceVirtual"] = d.device.Name, d.device.IP.String(), d.device.Virtual.String()
	}
	if d.dnsNoFallback {
		out["dnsNoFallback"] = true
	}
	out["protection"], out["restriction"], out["protectedBackup"] = d.Protection, d.Restriction, d.ProtectedBackup
	out["deniedRoute"] = d.deniedRoute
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

func (plan *replayPlan) selectionChanged(a, b *replayDecision, dns bool) bool {
	for i, pool := range []string{b.Route, b.Fallback} {
		if !pooled(pool) {
			continue
		}
		x, y := a.selectionRule, b.selectionRule
		if dns && i == 1 {
			x, y = "", ""
		}
		before, _ := plan.current.selectionFor(pool, x)
		after, _ := plan.proposed.selectionFor(pool, y)
		if x != y || !before.equal(after) {
			return true
		}
	}
	return false
}

func (plan *replayPlan) compare(row *replayRow, details bool) replayResult {
	result := replayResult{Changes: []string{}}
	p, f, issue := row.opening()
	if issue != "" {
		result.Unknown = issue
		return result
	}
	a, issue := plan.current.evaluate(row, p, f)
	if issue != "" {
		result.Unknown = issue
		return result
	}
	b, issue := plan.proposed.evaluate(row, p, f)
	if issue != "" {
		result.Unknown = issue
		return result
	}
	newFailure := false
	differentPath := false
	if b.outcome != nil {
		result.Expectation = b.outcome.Expectation
		newFailure = a.outcome.Route != "" && b.outcome.Route == ""
		differentPath = a.outcome.Route != b.outcome.Route || a.outcome.Backup != b.outcome.Backup || a.outcome.Server != b.outcome.Server ||
			!slices.Equal(a.outcome.Candidates, b.outcome.Candidates) || !slices.Equal(a.outcome.Skipped, b.outcome.Skipped)
	}
	wasBlocked := a.Route == "block" || a.refusedAnswer()
	blocked := b.Route == "block" || b.refusedAnswer()
	switch {
	case newFailure:
		result.Changes = append(result.Changes, "failed")
	case !wasBlocked && blocked:
		result.Changes = append(result.Changes, "blocked")
	case wasBlocked && !blocked:
		result.Changes = append(result.Changes, "allowed")
	case differentPath || !slices.Equal(a.dnsChecks, b.dnsChecks) || a.Route != b.Route || a.Fallback != b.Fallback || a.Resolver != b.Resolver || a.backupResolver != b.backupResolver || a.magic != b.magic ||
		p.Query && b.Route != "block" && (a.dnsNoFallback != b.dnsNoFallback || !slices.Equal(a.answers, b.answers)) ||
		plan.changedRoutes[b.Route] || plan.changedRoutes[b.Fallback] || plan.selectionChanged(&a, &b, p.Query):
		if p.Query {
			result.Changes = append(result.Changes, "dns")
		} else {
			result.Changes = append(result.Changes, "route")
		}
	}
	if b.addsDirectAccess(&a) {
		result.Changes = append(result.Changes, "direct")
	}
	if a.rates != b.rates || a.rates.DependsOnServer && !slices.EqualFunc(a.bandwidth, b.bandwidth, func(x, y *bandwidthRule) bool { return x.bandwidthAction == y.bandwidthAction }) ||
		a.Protection != b.Protection || a.Restriction != b.Restriction || a.ProtectedBackup != b.ProtectedBackup ||
		a.interactive != b.interactive || a.Rule != b.Rule || a.DNSRule != b.DNSRule || a.List != b.List || a.Bypass != b.Bypass ||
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
	if len(pr.shared.trusted) != 0 || networkIssue(t.Network, t.SSID) != "" || missingOffset && len(pr.Schedules) > 0 || t.Operator == "" && publicAddress(t.addr) {
		for _, grants := range pr.Interactive.candidates(t) {
			for _, grant := range grants {
				g := grant.accessScope
				probe, issue := t, ""
				if probe.Network == "" && g.Network != "" {
					probe.Network, issue = g.Network, "The network type wasn’t recorded."
				}
				if _, missing := g.wifiCondition(pr.profile, probe); missing != "" {
					g.SSID, g.NetworkGroup, g.TrustedNetwork = "", "", ""
					issue = missing + " for this event."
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

// A direct-first rule needs the recorded LAN and tailnet decisions. Today's
// Android routing table cannot resolve a historical overlap or a handoff.
func (pr *replayPolicy) replayBackup(p packet, f replayFacts, d *decision, known bool) string {
	if !isDirect(d.Route) || d.Fallback == "" || d.Fallback == "block" {
		return ""
	}
	if d.Fallback == matchingTail {
		switch {
		case pr.TailRoutes && known:
			d.Fallback = d.automatic
		case f.TailBackupReason != "":
			d.Fallback = ""
		case f.RequestedRoute == d.Route && pr.activeTails[f.FallbackRoute] && !pr.differentTails:
			d.Fallback = f.FallbackRoute
		default:
			return unknownTail
		}
	}
	if d.Fallback == "block" {
		d.Fallback = ""
	}
	if !pr.tails[d.Fallback] || !privateTarget(p, false) {
		return ""
	}
	if pr.simulation.unavailableTail(p, d.Fallback) || !pr.activeTails[d.Fallback] ||
		f.FallbackRoute == d.Fallback && f.TailBackupReason != "" {
		d.Fallback = ""
		return ""
	}
	if pr.simulation.Network != "" || f.FallbackRoute != d.Fallback ||
		!f.DirectSkipped && !f.LanUnknown && f.LanMatch == "" {
		return "History can’t confirm a local route for this network."
	}
	d.directSkipped = f.DirectSkipped
	return ""
}
