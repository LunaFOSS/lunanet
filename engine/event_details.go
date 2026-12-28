package main

import (
	"encoding/binary"
	"net/netip"
	"time"
	"unicode/utf8"
)

// Snapshot only the labels needed for the history entry. Do not hold an
// entire profile, provider configuration or changing network map in history.
// The router's read lock covers this call and the corresponding decision.
func (r *router) startEvent(p packet, src uint16, d decision, route, fallback string) *event {
	e := r.stats.start(p, src, d)
	e.meter = &r.meter
	e.wirePaths = r.wirePaths
	if r.conf.Protection != "" && d.Route == "block" && d.Reason == "Default" {
		e.reason = eventLabel(r.conf.Protection)
	}
	info := e.details
	r.noteDevice(info, d.device, p)
	if d.plan != nil {
		info["devicePathAttempted"] = false
		for i, path := range d.plan.facts {
			if c := r.metadata(path.Route); c.Name != path.Route {
				d.plan.facts[i].Name = eventLabel(c.Name)
			}
		}
		info["devicePaths"] = d.plan.facts
		if d.plan.reason != "" {
			info["devicePathReason"] = d.plan.reason
		}
	}
	if d.device != nil && !p.Query {
		switch d.Reason {
		case "Device route unavailable", "Virtual address conflict", "Device Wi-Fi unavailable", trustedUnknown, trustedAway:
			info["devicePath"] = d.Reason
		default:
			if d.Route != "block" {
				info["devicePath"] = "available"
			}
		}
	}
	if readings := r.conf.Profile.trustedReadings(p.Trusted); len(readings) != 0 {
		info["trustedReadings"] = readings
	}
	p.noteState(info)
	if sample := r.lastTunnels.Load(); len(p.TunnelStates) > 0 && sample != nil {
		info["tunnelNames"] = sample.names
	}
	d.log.write(info, true)
	// Replay must never borrow today's time zone or a different tailnet's
	// network map. An empty match is distinct from an unrecorded match.
	info["policyOffset"] = p.Offset
	if r.conf.Profile.TailRoutes {
		info["policyTail"] = d.automatic
	}
	if p.websiteSource != "" {
		info["websiteSource"] = p.websiteSource
		info["policyDomain"] = p.Domain
		if p.otherName != "" {
			info["websiteDNS"] = p.otherName
		}
	}
	if p.source.IsValid() {
		info["sourceIp"] = p.source.String()
	}
	if p.UID != nil && *p.UID >= 0 {
		info["uid"] = *p.UID
	}
	if name := r.conf.Profile.Name; name != "" {
		info["profile"] = eventLabel(name)
	}
	if r.conf.RuleRevision > 0 {
		info["ruleRevision"] = r.conf.RuleRevision
	}
	if p.Query && d.DNSRule != "" {
		info["dnsRule"] = eventLabel(d.DNSRule)
	}
	if d.Bypass {
		info["bypassFilters"] = true
	}
	saveRoute := func(id, key string) {
		if id == "" {
			return
		}
		info[key+"Route"] = eventLabel(id)
		if id != "block" && !isDirect(id) {
			if name := r.metadata(id).Name; name != "" && name != id {
				info[key+"Name"] = eventLabel(name)
			}
		}
	}
	saveRoute(route, "requested")
	if d.Protection != "" {
		info["protection"] = eventLabel(d.Protection)
		info["restriction"] = eventLabel(d.Restriction)
		if validID.MatchString(d.Restriction) {
			info["requiredName"] = eventLabel(r.metadata(d.Restriction).Name)
		}
		saveRoute(d.deniedRoute, "denied")
	}
	if d.ProtectedBackup != "" {
		info["protectedBackup"] = eventLabel(d.ProtectedBackup)
	}
	saveRoute(fallback, "fallback")
	if d.defaultBackup && fallback != "" {
		info["defaultBackup"] = true
	}
	if p.Query && d.Route != route {
		saveRoute(d.Route, "app")
	}
	// A matching rule may explicitly keep the profile's route.
	if isDirect(d.Route) || isDirect(d.Fallback) {
		info["routePinned"] = d.pinned
	}
	if d.directSkipped {
		info["directSkipped"] = true
	}
	if d.lanMatch.IsValid() {
		info["lanMatch"] = d.lanMatch.String()
	}
	if d.lanUnknown {
		info["lanUnknown"] = true
	}
	if d.tailBlock != "" {
		info["tailBlock"] = d.tailBlock
	}
	if d.backupIssue != "" {
		info["tailBackupReason"] = d.backupIssue
	}
	return e
}

// Retain the original request and failed attempts, but attribute traffic,
// approval and rule matches to the endpoint actually being opened.
func (r *router) retryDevice(e *event, d decision) {
	info := e.details
	info["devicePathAttempted"] = false
	if isDirect(e.d.Route) {
		info["devicePathReason"] = "Local connection failed"
	} else {
		info["devicePathReason"] = "Previous VPN connection failed"
	}
	e.d, e.p.mapped, e.reason = d, d.device, d.Reason
	e.tunnel = connection{ID: d.Route}
	e.p.operator, e.p.asn = "", ""
	for _, key := range []string{"operator", "asn", "country", "matches", "matchCount", "stop", "stoppedBy", "bypassFilters", "fallbackName"} {
		delete(info, key)
	}
	if d.Bypass {
		info["bypassFilters"] = true
	}
	if _, exists := info["policyTail"]; exists {
		info["policyTail"] = d.automatic
	}
	info["fallbackRoute"] = d.Route
	if c := r.metadata(d.Route); c.Name != d.Route {
		info["fallbackName"] = eventLabel(c.Name)
	}
	if isDirect(d.Route) {
		info["routePinned"] = true
	}
	d.log.write(info, true)
	r.noteDevice(info, d.device, e.p)
}

// Bound repeated copies of labels from imported profiles and peer maps.
func eventLabel(name string) string {
	if len(name) <= 256 {
		return name
	}
	end := 256
	for end > 0 && !utf8.RuneStart(name[end]) {
		end--
	}
	return name[:end] + "…"
}

func (e *event) noteAttempt(a attempt, start time.Time, err error) {
	if !isDirect(a.id) {
		if e.d.tailBackup && a.alternate {
			e.details["tailAttemptMs"] = time.Since(start).Milliseconds()
		}
		return
	}
	if a.alternate {
		e.details["directBackupAttempt"] = true
	}
	if e.d.device != nil {
		e.details["deviceDirectIP"] = e.d.device.IP.String()
	}
	if e.d.tailBackup || e.d.device != nil || err != nil {
		e.details["directAttemptMs"] = time.Since(start).Milliseconds()
	}
	if err != nil {
		e.details["directFailure"] = e.p.dialFailure(connection{ID: a.id}, err)
	}
}

func (e *event) noteLookup(match association) {
	if match.domain == "" {
		if match.hint == "" || !time.Now().Before(match.hintExpires) {
			return
		}
		e.details["lookupMultiple"] = true
		e.details["dnsHint"] = match.hint
		match.expires = match.hintExpires
	} else {
		e.details["dnsHint"] = match.domain
	}
	scope := "app"
	if match.shared {
		scope = "shared"
	}
	e.details["lookupScope"] = scope
	e.details["lookupId"] = match.id
	e.details["lookupTime"] = match.replyMs
	e.details["lookupExpires"] = match.expires.UnixMilli()
	e.details["lookupTtl"] = match.ttl
}

// The original packet describes the app-facing side. Capture the actual
// upstream separately, including if the final attempt itself fails.
func (e *event) noteResolver(target resolver) {
	endpoint := target.endpoint
	if !endpoint.addr.IsValid() {
		return
	}
	e.details["dnsEndpoint"] = target.server
	e.details["dnsResolver"] = endpoint.addr.Addr().String()
	e.details["dnsPort"] = int(endpoint.addr.Port())
	e.details["dnsTransport"] = endpoint.transport
	if endpoint.host != "" {
		e.details["dnsServerName"] = endpoint.host
	} else {
		delete(e.details, "dnsServerName")
	}
}

func (e *event) noteReply(status string, reply []byte) {
	if len(reply) < 12 {
		return
	}
	if status != "closed" || e.details["dnsTransport"] == "magic" || e.details["dnsTransport"] == localAnswer {
		e.details["dnsLocalReply"] = true
		if e.details["dnsTransport"] == nil {
			e.details["dnsTransport"] = "local"
		}
	}
	e.details["dnsCount"] = binary.BigEndian.Uint16(reply[6:8])
	bits := binary.BigEndian.Uint16(reply[2:4])
	var flags []string
	for _, flag := range [...]struct {
		mask uint16
		key  string
	}{{0x400, "AA"}, {0x200, "TC"}, {0x100, "RD"}, {0x80, "RA"}, {0x20, "AD"}, {0x10, "CD"}} {
		if bits&flag.mask != 0 {
			flags = append(flags, flag.key)
		}
	}
	if len(flags) > 0 {
		e.details["dnsFlags"] = flags
	}
}

// Build these indexes alongside each immutable peer snapshot. Never poll a
// tailnet for diagnostic data or search an account other than the one used.
type tailLabels struct {
	devices map[netip.Addr]string
	subnets map[netip.Prefix]string
}

func notePeer[K comparable](labels map[K]string, key K, name string) {
	if old, ok := labels[key]; ok && old != name {
		labels[key] = "" // no unique device name
		return
	}
	labels[key] = name
}

func (e *event) noteTailnet(c *tailClaims) {
	if c == nil || e.tunnel.ID == "" || e.details["kind"] != "tail" {
		return
	}
	c.mu.Lock()
	labels := c.labels
	c.mu.Unlock()
	if labels == nil {
		return
	}
	ip := e.p.IP
	if e.d.device != nil && !e.p.Query {
		ip = e.d.device.IP
	}
	name, direct := labels.devices[ip]
	if !direct && !isTailIP(ip) {
		var best netip.Prefix
		for prefix, candidate := range labels.subnets {
			if prefix.Bits() > best.Bits() && prefix.Contains(ip) {
				best, name = prefix, candidate
			}
		}
		if best.IsValid() {
			e.details["viaSubnet"] = best.String()
		}
	}
	if name != "" {
		e.details["peer"] = eventLabel(name)
	}
}

func (e *event) noteWake(name string) {
	// DNS polls can read the pending lookup during startup.
	e.book.mu.Lock()
	defer e.book.mu.Unlock()
	if previous, ok := e.details["onDemandStart"].(string); ok {
		name = previous + " · " + name
	}
	e.details["onDemandStart"] = eventLabel(name)
}
