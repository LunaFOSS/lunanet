package main

import (
	"context"
	"crypto/rand"
	"encoding/binary"
	"errors"
	"fmt"
	"net/netip"
	"slices"
	"strings"
	"time"

	"golang.org/x/net/dns/dnsmessage"
	"lunanet/tailnet"
)

// These are explicit, independent checks. Neither preview nor lookup writes to
// the passive name cache, the activity ledger or the original connection.
type lookupRoute struct {
	ID, Name                                       string
	Servers                                        []string
	Registration                                   bool
	Custom                                         bool
	PrimaryServers, BackupServers, RegistryServers []string
	PeerOnly                                       bool
}

type lookupMenu struct {
	Epoch        uint64
	Registration string
	Default      string
	Routes       []lookupRoute
}

const peerDirectory = "MagicDNS"

var errLookupChanged = errors.New("This route or its DNS changed. Reload routes and DNS servers.")

func (pr *profile) primaryDNS() string {
	if pr.DNS == "" || pr.DNS == "route" {
		return pr.Route
	}
	return pr.DNS
}

type routeResolvers struct {
	primary, backup, preferred []string
}

// Diagnostics and downloads use one route's selected servers. A comparison
// can explicitly pick its backup, even when both roles use the same VPN.
func (pr *profile) resolversFor(c connection, defaults []string) routeResolvers {
	out := routeResolvers{preferred: defaults}
	primary := pr.primaryDNS()
	if c.ID == pr.DNSFallback || c.inPool(pr.DNSFallback) {
		out.backup = defaults
		if pr.BackupResolver != "" {
			out.backup = []string{pr.BackupResolver}
		}
		out.preferred = out.backup
	}
	if c.ID == primary || c.inPool(primary) {
		out.primary = defaults
		if pr.Resolver != "" {
			out.primary = []string{pr.Resolver}
		}
		out.preferred = out.primary
	} else if c.Kind == "tail" && len(out.preferred) == 0 && pr.Resolver != "" && (pr.DNS == "route" || pr.DNS == "") {
		out.preferred = []string{pr.Resolver}
	}
	return out
}

func (r *router) resolverReachable(id string, ip netip.Addr, status *tailnet.Status) bool {
	if _, reserved := r.conf.Profile.devices.virtual[ip]; reserved {
		return false
	}
	if id == "lan" {
		return local(ip)
	}
	if status == nil {
		return r.links[id].covers(ip)
	}
	if status.ExitReady && ip.IsGlobalUnicast() && !ip.IsPrivate() && !isTailIP(ip) {
		return true
	}
	if history := r.claims[id]; history != nil {
		ok, _ := history.observe(status).match(packet{IP: ip}, false)
		return ok
	}
	return false
}

func (r *router) diagnosticRoute(id string) (downloadRoute, error) {
	f, err := r.downloadRoute(id)
	if err != nil {
		return f, err
	}
	r.mu.RLock()
	defer r.mu.RUnlock()
	if f.epoch != r.epoch || f.ctx.Err() != nil {
		return downloadRoute{}, errOffline
	}
	f.open = r.opener(socketOrigin{reason: "check"})
	return f, nil
}

func (r *router) lookupOptions(value string, custom bool) lookupMenu {
	target, _ := registrationTarget(value)
	r.mu.RLock()
	defer r.mu.RUnlock()
	menu := lookupMenu{Registration: target, Epoch: r.epoch, Default: r.conf.Profile.Route}
	if r.session == nil || r.session.Err() != nil || r.interrupted() {
		return menu
	}
	// Known Tailscale names and identities stay inside a chosen tailnet.
	name := hostname(value)
	ip, parseErr := netip.ParseAddr(value)
	p := packet{IP: ip, Query: parseErr != nil, Domain: name}
	// Manual checks also respect private identities while another account's
	// first map is pending and when automatic routing is disabled.
	match, _ := r.matchTail(p, false)
	pr := &r.conf.Profile
	if _, reserved := pr.devices.lookup(p); reserved || pr.localNames.reserved(name, time.Now()) {
		menu.Registration = ""
		return menu
	}
	if match != "" {
		menu.Registration = ""
	}
	if custom {
		menu.Default = pr.primaryDNS()
	}
	question := packet{Domain: name, Query: true}
	add := func(c connection, defaults []string, tail *tailnet.Status) {
		id := c.ID
		route := lookupRoute{ID: id, Name: c.Name, PeerOnly: tail != nil && !tail.ExitReady}
		if tail != nil && pr.allowsTool(question, id, peerDirectory) {
			route.Servers = append(route.Servers, peerDirectory)
		}
		if match == "" {
			route.Custom = custom && pr.allowsTool(question, id, "")
			servers := pr.resolversFor(c, defaults)
			internet := id != "lan" && (tail == nil || tail.ExitReady)
			include := func(candidates []string, role *[]string) {
				for _, server := range candidates {
					endpoint, ok := parseResolver(server, "udp")
					if !ok || !r.resolverReachable(id, endpoint.addr.Addr(), tail) || !pr.allowsTool(question, id, server) {
						continue
					}
					if !slices.Contains(route.Servers, server) {
						route.Servers = append(route.Servers, server)
					}
					if !slices.Contains(*role, server) {
						*role = append(*role, server)
					}
				}
			}
			include(servers.primary, &route.PrimaryServers)
			include(servers.backup, &route.BackupServers)
			include(servers.preferred, &route.RegistryServers)
			route.Registration = internet && len(route.RegistryServers) > 0 && menu.Registration != "" && pr.allowsTool(p, id, "")
			if !route.Registration {
				route.RegistryServers = nil
			}
		}
		if len(route.Servers) > 0 || route.Registration || route.Custom {
			menu.Routes = append(menu.Routes, route)
		}
	}
	for _, c := range r.conf.Connections {
		l := r.links[c.ID]
		if l == nil || !slices.Contains(pr.Enabled, c.ID) {
			continue
		}
		l.mu.RLock()
		switch {
		case c.Kind == "wg" && (l.wire != nil || l.onDemand()):
			add(c, l.conf.DNS, nil)
		case c.Kind == "tail" && l.node != nil:
			status := l.node.Status()
			if status.State == "Running" {
				add(c, nil, &status)
			}
		}
		l.mu.RUnlock()
	}
	if !pr.NoDirect {
		add(connection{ID: "direct", Name: "Regular internet · no VPN"}, r.conf.Env.Servers, nil)
		if pr.primaryDNS() == "lan" || pr.DNSFallback == "lan" {
			add(connection{ID: "lan", Name: "Local network only · no VPN"}, r.conf.Env.Servers, nil)
		}
	}
	return menu
}

// A tailnet can claim a name or subnet without changing the session epoch.
// Check the original input (including the address for PTR) on the chosen route.
func (r *router) lookupChoice(id, value string, epoch uint64) lookupRoute {
	menu := r.lookupOptions(value, true)
	if menu.Epoch == epoch {
		for _, route := range menu.Routes {
			if route.ID == id {
				return route
			}
		}
	}
	return lookupRoute{}
}

var dnsKinds = map[string]dnsmessage.Type{
	"A": dnsmessage.TypeA, "AAAA": dnsmessage.TypeAAAA, "CNAME": dnsmessage.TypeCNAME,
	"MX": dnsmessage.TypeMX, "NS": dnsmessage.TypeNS, "TXT": dnsmessage.TypeTXT,
	"SOA": dnsmessage.TypeSOA, "PTR": dnsmessage.TypePTR, "SRV": dnsmessage.TypeSRV,
}

func lookupName(value, record string) (string, error) {
	ip, err := netip.ParseAddr(value)
	if record == "PTR" {
		if err != nil || ip.Zone() != "" || ip.Is4In6() || ip.IsMulticast() || ip.IsUnspecified() {
			return "", errors.New("Choose a single IP address for reverse DNS.")
		}
		if ip.Is4() {
			v := ip.As4()
			return fmt.Sprintf("%d.%d.%d.%d.in-addr.arpa", v[3], v[2], v[1], v[0]), nil
		}
		v := ip.As16()
		var b strings.Builder
		for i := len(v) - 1; i >= 0; i-- {
			fmt.Fprintf(&b, "%x.%x.", v[i]&15, v[i]>>4)
		}
		return b.String() + "ip6.arpa", nil
	}
	name := hostname(value)
	if err == nil || !validDNSName(name, true) || (record != "addresses" && dnsKinds[record] == 0) {
		return "", errors.New("Choose a valid DNS name and record type.")
	}
	return name, nil
}

type lookupRecord struct {
	Name, Type, Value string
	TTL               uint32
}
type lookupResponse struct {
	Question, Type, Code, Transport string
	Records                         []lookupRecord
	Duration                        int64
	Truncated                       bool
}

func (r *router) lookupDNS(id, value, record, server string, epoch uint64, custom bool, token string) (any, error) {
	name, err := lookupName(value, record)
	if err != nil {
		return nil, err
	}
	allowed := func() bool {
		choice := r.lookupChoice(id, value, epoch)
		if !custom {
			return slices.Contains(choice.Servers, server)
		}
		endpoint, valid := parseResolver(server, "udp")
		if !choice.Custom || !valid {
			return false
		}
		r.mu.RLock()
		defer r.mu.RUnlock()
		return r.epoch == epoch && r.resolverReachable(id, endpoint.addr.Addr(), r.tailStatus(id)) &&
			r.conf.Profile.allowsTool(packet{Domain: name, Query: true}, id, server)
	}
	if !allowed() {
		return nil, errLookupChanged
	}
	if server == peerDirectory {
		r.mu.RLock()
		defer r.mu.RUnlock()
		if r.epoch != epoch || r.session == nil || r.session.Err() != nil {
			return nil, errLookupChanged
		}
		return peerLookup(r.tailStatus(id), value, record)
	}
	// A peer DNS server or LAN resolver needs no internet exit. Use the
	// chosen route for this one question only, never for registration.
	r.mu.RLock()
	ctx, version := r.sessionLocked()
	r.mu.RUnlock()
	if version != epoch || !allowed() {
		return nil, errLookupChanged
	}
	if token != "" {
		var done func()
		ctx, done, err = dnsChecks.start(ctx, token)
		if err != nil {
			return nil, err
		}
		defer done()
	}
	route := downloadRoute{id: id, dnsSession: dnsSession{r, ctx, epoch, r.opener(socketOrigin{reason: "check"})}}
	return route.manualDNS(name, record, server, allowed)
}

func peerLookup(status *tailnet.Status, value, record string) (any, error) {
	if status == nil || status.State != "Running" {
		return nil, errOffline
	}
	if record != "PTR" && record != "addresses" && record != "A" && record != "AAAA" {
		return nil, errors.New("The Tailscale device list only provides names and addresses.")
	}
	var rows []map[string]string
	ip, _ := netip.ParseAddr(value)
	for _, peer := range status.Peers {
		if record == "PTR" {
			if ip.IsValid() && slices.ContainsFunc(peer.IPs, func(addr string) bool {
				parsed, err := netip.ParseAddr(addr)
				return err == nil && parsed == ip
			}) {
				rows = append(rows, map[string]string{"label": "Device name", "value": peer.Name})
			}
		} else if peerName(hostname(value), peer.Name) {
			for _, addr := range peer.IPs {
				kind := "A"
				if strings.Contains(addr, ":") {
					kind = "AAAA"
				}
				if record == kind || record == "addresses" {
					rows = append(rows, map[string]string{"label": kind, "value": addr})
				}
			}
		}
		if len(rows) >= 64 {
			break
		}
	}
	return map[string]any{"fields": rows, "server": peerDirectory}, nil
}

// No fallback to other DNS servers, routes or the system resolver.
func (f downloadRoute) manualDNS(name, record, server string, allowed func() bool) (any, error) {
	ctx, stop := context.WithTimeout(f.ctx, 10*time.Second)
	defer stop()
	types := []string{record}
	if record == "addresses" {
		types = []string{"A", "AAAA"}
	}
	var results []lookupResponse
	for _, kind := range types {
		if f.ctx.Err() != nil {
			return nil, errOffline
		}
		wait, cancel := context.WithTimeout(ctx, 4*time.Second)
		start := time.Now()
		result, err := f.recordLookup(wait, name, kind, server, allowed)
		cancel()
		if f.ctx.Err() != nil {
			return nil, errOffline
		}
		if !allowed() {
			return nil, errLookupChanged
		}
		result.Duration = time.Since(start).Milliseconds()
		if err != nil {
			result.Code = "No valid reply"
		}
		results = append(results, result)
	}
	return map[string]any{"answers": results, "server": server}, nil
}

// Only Luna Net's own lookups construct a new question. Forwarded DNS
// traffic keeps the requesting app's complete message.
func newLookupQuery(host string, kind dnsmessage.Type) (dnsmessage.Message, []byte, error) {
	name, err := dnsmessage.NewName(host + ".")
	if err != nil {
		return dnsmessage.Message{}, nil, err
	}
	var nonce [2]byte
	rand.Read(nonce[:])
	q := dnsmessage.Message{
		Header:    dnsmessage.Header{ID: binary.BigEndian.Uint16(nonce[:]), RecursionDesired: true},
		Questions: []dnsmessage.Question{{Name: name, Type: kind, Class: dnsmessage.ClassINET}},
	}
	wire, err := q.Pack()
	return q, wire, err
}

// Only Luna's own lookups retry truncated UDP replies. Forwarded replies
// retain the TC flag so the requesting app can decide whether to retry.
func (f downloadRoute) queryResolver(ctx context.Context, server string, q dnsmessage.Message, wire []byte, allowed func() bool) (dnsmessage.Message, string, error) {
	if len(q.Questions) != 1 || !f.allowsTool(packet{Domain: q.Questions[0].Name.String(), Query: true}, server) {
		return dnsmessage.Message{}, "", errOffline
	}
	return f.dnsSession.queryEndpoint(ctx, f.id, server, q, wire, allowed)
}

func (s dnsSession) queryEndpoint(ctx context.Context, id, server string, q dnsmessage.Message, wire []byte, allowed func() bool) (dnsmessage.Message, string, error) {
	endpoint, valid := parseResolver(server, "udp")
	if !valid {
		return dnsmessage.Message{}, "", errOffline
	}
	transport := strings.ToUpper(endpoint.transport)
	reply, err := s.exchange(ctx, id, endpoint, wire, allowed, nil)
	if err != nil || !validReply(q, reply) {
		return dnsmessage.Message{}, transport, errOffline
	}
	if transport == "UDP" && reply[2]&2 != 0 && (allowed == nil || allowed()) {
		endpoint.transport = "tcp"
		transport = "TCP"
		reply, err = s.exchange(ctx, id, endpoint, wire, allowed, nil)
		if err != nil || !validReply(q, reply) {
			return dnsmessage.Message{}, transport, errOffline
		}
	}
	var msg dnsmessage.Message
	if msg.Unpack(reply) != nil || msg.Truncated {
		return dnsmessage.Message{}, transport, errOffline
	}
	return msg, transport, nil
}

func (f downloadRoute) recordLookup(ctx context.Context, name, kind, server string, allowed func() bool) (lookupResponse, error) {
	result := lookupResponse{Question: name, Type: kind, Transport: "UDP"}
	q, wire, err := newLookupQuery(name, dnsKinds[kind])
	if err != nil {
		return result, err
	}
	msg, transport, err := f.queryResolver(ctx, server, q, wire, allowed)
	result.Transport = transport
	if err != nil {
		return result, err
	}
	code := msg.RCode
	for i := range msg.Additionals {
		if h := &msg.Additionals[i].Header; h.Type == dnsmessage.TypeOPT {
			code = h.ExtendedRCode(code)
			break
		}
	}
	result.Code = dnsCode(code)
	for _, rr := range msg.Answers {
		if len(result.Records) >= 64 {
			result.Truncated = true
			break
		}
		var text string
		switch v := rr.Body.(type) {
		case *dnsmessage.AResource:
			text = netip.AddrFrom4(v.A).String()
		case *dnsmessage.AAAAResource:
			text = netip.AddrFrom16(v.AAAA).String()
		case *dnsmessage.CNAMEResource:
			text = v.CNAME.String()
		case *dnsmessage.PTRResource:
			text = v.PTR.String()
		case *dnsmessage.NSResource:
			text = v.NS.String()
		case *dnsmessage.TXTResource:
			text = strings.Join(v.TXT, "")
		case *dnsmessage.MXResource:
			text = fmt.Sprintf("%d %s", v.Pref, v.MX.String())
		case *dnsmessage.SRVResource:
			text = fmt.Sprintf("%d %d %d %s", v.Priority, v.Weight, v.Port, v.Target.String())
		case *dnsmessage.SOAResource:
			text = fmt.Sprintf("%s %s %d %d %d %d %d", v.NS.String(), v.MBox.String(), v.Serial, v.Refresh, v.Retry, v.Expire, v.MinTTL)
		default:
			continue
		}
		if len(text) > 4096 {
			text = text[:4096] + "…"
			result.Truncated = true
		}
		result.Records = append(result.Records, lookupRecord{rr.Header.Name.String(), strings.TrimPrefix(rr.Header.Type.String(), "Type"), text, rr.Header.TTL})
	}
	return result, nil
}
