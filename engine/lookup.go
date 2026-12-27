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
	ID, Name     string
	Servers      []string
	Registration bool
}

type lookupMenu struct {
	Epoch        uint64
	Registration string
	Default      string
	Routes       []lookupRoute
}

const peerDirectory = "MagicDNS"

var errLookupChanged = errors.New("This route or its DNS changed. Reload routes and DNS servers.")

// A configured resolver (including DNS over TLS) stays on its own route.
// This applies to both the independent DNS check and the registry hostnames.
func (pr *profile) diagnosticServers(id string, defaults []string) []string {
	dns := pr.DNS
	if dns == "" || dns == "route" {
		dns = pr.Route
	}
	if pr.Resolver != "" && dns == id {
		return []string{pr.Resolver}
	}
	return defaults
}

func (pr *profile) exitResolvers(id string) []string {
	if pr.Resolver != "" && (pr.DNS == id || pr.DNS == "route" || pr.DNS == "") {
		return []string{pr.Resolver}
	}
	return nil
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
	f.servers = r.conf.Profile.diagnosticServers(id, f.servers)
	return f, nil
}

func (r *router) lookupOptions(value string) lookupMenu {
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
	private := match != ""
	if private {
		menu.Registration = ""
	}
	pr := &r.conf.Profile
	add := func(id, label string, servers []string, magic bool) {
		route := lookupRoute{ID: id, Name: label}
		if magic && pr.allowsTool(packet{Domain: name, Query: true}, id, peerDirectory) {
			route.Servers = append(route.Servers, peerDirectory)
		}
		if len(servers) > 0 {
			if !private {
				for _, server := range servers {
					if server != "" && validResolver(server) && !slices.Contains(route.Servers, server) &&
						pr.allowsTool(packet{Domain: name, Query: true}, id, server) {
						route.Servers = append(route.Servers, server)
					}
				}
			}
			route.Registration = menu.Registration != "" && pr.allowsTool(p, id, "")
		}
		if len(route.Servers) > 0 || route.Registration {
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
			add(c.ID, c.Name, pr.diagnosticServers(c.ID, l.conf.DNS), false)
		case c.Kind == "tail" && l.node != nil:
			status := l.node.Status()
			if status.State == "Running" {
				var servers []string
				if status.ExitReady {
					servers = pr.exitResolvers(c.ID)
				}
				add(c.ID, c.Name, servers, true)
			}
		}
		l.mu.RUnlock()
	}
	if !pr.NoDirect {
		add("direct", "Regular internet · no VPN", pr.diagnosticServers("direct", r.conf.Env.Servers), false)
	}
	return menu
}

// A tailnet can claim a name or subnet without changing the session epoch.
// Check the original input (including the address for PTR) on the chosen route.
func (r *router) lookupChoice(id, value string, epoch uint64) lookupRoute {
	menu := r.lookupOptions(value)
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

func (r *router) lookupDNS(id, value, record, server string, epoch uint64) (any, error) {
	name, err := lookupName(value, record)
	if err != nil {
		return nil, err
	}
	allowed := func() bool {
		return slices.Contains(r.lookupChoice(id, value, epoch).Servers, server)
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
	route, err := r.diagnosticRoute(id)
	if err != nil || route.epoch != epoch || !slices.Contains(route.servers, server) {
		return nil, errLookupChanged
	}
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
	transport := "UDP"
	if strings.Contains(server, "#") {
		transport = "TLS"
	}
	reply, err := f.exchange(ctx, f.id, "udp", server, wire, allowed)
	if err != nil || !validReply(q, reply) {
		return dnsmessage.Message{}, transport, errOffline
	}
	if transport == "UDP" && reply[2]&2 != 0 && (allowed == nil || allowed()) {
		transport = "TCP"
		reply, err = f.exchange(ctx, f.id, "tcp", server, wire, allowed)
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
	result.Code = dnsCode(msg.RCode)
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
