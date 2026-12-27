package main

import (
	"context"
	"io"
	"net"
	"net/netip"
	"testing"
	"time"

	"golang.org/x/net/dns/dnsmessage"
)

const (
	guardOne = "11111111-1111-4111-8111-111111111111"
	guardTwo = "22222222-2222-4222-8222-222222222222"
)

func TestGlobalProtectionAcrossStopsProfilesAndApprovals(t *testing.T) {
	g := protection{ID: guardOne, Name: "Private browser", Enabled: true, Apps: "browser", Requirement: "vpn"}
	p := packet{owner: owner{App: "browser"}, Protocol: "tcp", IP: netip.MustParseAddr("192.0.2.2")}
	for _, pr := range []profile{
		{Route: "direct", Fallback: "a"},
		{Route: "a", Rules: []rule{{Enabled: true, Route: "direct", Bypass: true, Stop: "match", Name: "Exception"}}},
		{Route: "a", Rules: []rule{{Enabled: true, Apps: "browser", Network: "wifi", Stop: "miss", Name: "Home"}}, Fallback: "direct"},
	} {
		pr.Protections = []protection{g}
		r := testDNS(t, pr).r
		d, _, _ := r.routeDecision(p, time.Now(), newFlow)
		paths := r.attempts(p, d)
		if d.Route == "a" {
			if len(paths) != 1 || paths[0].id != "a" || d.ProtectedBackup != g.Name || d.Fallback != "" {
				t.Fatalf("direct backup survived: %+v", d)
			}
		} else if d.Route != "block" || d.Protection != g.Name || len(paths) != 0 {
			t.Fatalf("direct route survived: %+v", d)
		}
	}
	pr := profile{ID: "personal", Route: "direct", Protections: []protection{g}}
	r := testDNS(t, pr).r
	p.App = "unrelated"
	if d, _, _ := r.routeDecision(p, time.Now(), newFlow); d.Route != "direct" {
		t.Fatal("unrelated app blocked")
	}
	p.App = ""
	if d, _, _ := r.routeDecision(p, time.Now(), newFlow); d.Route != "block" {
		t.Fatal("unidentified owner escaped protection")
	}
	if (settings{Profile: profile{ID: "personal"}}).keepTemporary(r.conf) {
		t.Fatal("old temporary approvals carried over")
	}
}

func TestGlobalProtectionRestrictsConcreteGroupMembersAndOpenFlows(t *testing.T) {
	p := packet{IP: netip.MustParseAddr("fd00::1"), Protocol: "tcp"}
	g := protection{ID: guardOne, Name: "Work only", Enabled: true, IPs: "fd00::/8", Requirement: guardTwo}
	pr := profile{Route: "group:Servers", Fallback: "direct", Protections: []protection{g}}
	r := testDNS(t, pr).r
	for _, id := range []string{guardOne, guardTwo} {
		c := connection{ID: id, Kind: "wg", Group: "Servers"}
		r.conf.Connections = append(r.conf.Connections, c)
		r.links[id] = &link{cfg: c}
	}
	d, _, _ := r.routeDecision(p, time.Now(), newFlow)
	paths := r.attempts(p, d)
	if len(paths) != 1 || paths[0].id != guardTwo || paths[0].alternate {
		t.Fatalf("unexpected paths %+v", paths)
	}
	delete(r.links, guardTwo)
	if len(r.attempts(p, d)) != 0 {
		t.Fatal("different member used for unavailable VPN")
	}
	r.conf.Profile.Route = "direct"
	prior := decision{Route: "direct"}
	ev := r.startEvent(p, 1234, prior, "direct", "")
	a, b := net.Pipe()
	defer b.Close()
	tracked := ev.track(a)
	defer tracked.Close()
	r.stats.recheck(r, false)
	b.SetReadDeadline(time.Now().Add(time.Second))
	if _, err := b.Read(make([]byte, 1)); err != io.EOF {
		t.Fatalf("prohibited live flow wasn't closed: %v", err)
	}
}

func TestGlobalProtectionChecksBothNamesAndOverlappingRequirements(t *testing.T) {
	g := protection{ID: guardOne, Name: "Bank", Enabled: true, Domains: "bank.example", Apps: "browser", Requirement: "direct"}
	r := testDNS(t, profile{Route: "a", Rules: []rule{{Name: "Done", Enabled: true, Stop: "match", Route: "a", Bypass: true}}, Protections: []protection{g}}).r
	p := packet{owner: owner{App: "browser"}, Domain: "front.example", otherName: "www.bank.example", Protocol: "udp", IP: netip.MustParseAddr("192.0.2.1")}
	if !r.conf.Profile.needsWebsite(&p, time.Now()) {
		t.Fatal("early stop skipped protected website inspection")
	}
	if d, _, _ := r.routeDecision(p, time.Now(), newFlow); d.Protection != g.Name {
		t.Fatal("DNS name hidden by outer name")
	}
	p.App = "other"
	if r.conf.Profile.needsWebsite(&p, time.Now()) {
		t.Fatal("unrelated app held for a name")
	}
	p.App = "browser"
	p.Domain, p.otherName = "bank.example", ""
	g2 := protection{ID: guardTwo, Name: "VPN", Enabled: true, Requirement: "vpn"}
	r = testDNS(t, profile{Route: "direct", Protections: []protection{g, g2}}).r
	if d, _, _ := r.routeDecision(p, time.Now(), newFlow); d.Protection != g2.Name {
		t.Fatal("a matching protection overrode a second one")
	}
}

func TestGlobalProtectionGuardsRealResolversIncludingBackup(t *testing.T) {
	wire, _ := dnsQuery(t, "service.work.example", dnsmessage.TypeAAAA)
	p := packet{owner: owner{App: "reader"}, IP: dnsV6, Port: 53, Protocol: "udp"}
	for _, test := range []struct{ requirement, route, dns, server string }{
		{"vpn", "a", "direct", ""},
		{"direct", "direct", "b", ""},
		{"lan", "direct", "direct", "2001:db8::1"},
		{"privateDns", "a", "a", "192.0.2.99#dns.example"},
		{"block", "a", "a", ""},
	} {
		t.Run(test.requirement, func(t *testing.T) {
			g := protection{ID: guardOne, Name: "Office", Enabled: true, Domains: "work.example", Requirement: test.requirement}
			s := testDNS(t, profile{Route: test.route, DNS: test.dns, Resolver: test.server, DNSFallback: "direct", Protections: []protection{g}})
			if resp := parseDNS(t, s.resolve(p, 1000, wire)); resp.RCode != dnsmessage.RCodeRefused {
				t.Fatal("query was not refused locally")
			}
			row := s.r.stats.poll()[0]
			if row["status"] != "blocked" || row["reason"] != "Global protection" || row["details"].(map[string]any)["protection"] != g.Name {
				t.Fatalf("lost block attribution: %v", row)
			}
		})
	}
	g := protection{ID: guardOne, Name: "Private", Enabled: true, Requirement: "privateDns"}
	s := testDNS(t, profile{Route: "a", DNSFallback: "direct", Protections: []protection{g}})
	s.r.conf.Env.Servers = []string{"192.0.2.8"}
	calls := 0
	s.open = func(_ context.Context, _ uint64, id, proto string, dst netip.AddrPort) (net.Conn, error) {
		calls++
		if id != "a" || dst.String() != "10.1.0.1:53" {
			t.Fatalf("query leaked to %s %s", id, dst)
		}
		return nil, errOffline
	}
	if resp := parseDNS(t, s.resolve(p, 1001, wire)); resp.RCode != dnsmessage.RCodeServerFailure || calls != 1 {
		t.Fatal("expected one private attempt only")
	}
	if s.r.stats.poll()[0]["details"].(map[string]any)["protectedBackup"] != g.Name {
		t.Fatal("missing backup explanation")
	}
	if s.r.conf.Profile.needsWebsite(&p, time.Now()) {
		t.Fatal("DNS-only protection delayed other connections")
	}
}

func TestToolsCannotCircumventProtections(t *testing.T) {
	g := protection{ID: guardOne, Name: "Local", Enabled: true, Requirement: "lan"}
	s := testDNS(t, profile{Route: "direct", Protections: []protection{g}})
	f := downloadRoute{dnsSession: s, id: "direct", servers: []string{"192.0.2.2"}}
	if _, err := f.dial(t.Context(), "192.0.2.8", 443); err == nil {
		t.Fatal("external tool allowed")
	}
	if _, err := f.lookup(t.Context(), "service.example", dnsmessage.TypeA); err == nil {
		t.Fatal("external DNS allowed")
	}
	if !f.allowsTool(packet{Query: true}, "192.168.0.1") {
		t.Fatal("LAN resolver incorrectly blocked")
	}
}
