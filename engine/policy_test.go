package main

import (
	"encoding/json"
	"net/netip"
	"testing"
	"time"
)

func TestCombinedAndException(t *testing.T) {
	bg := true
	pr := profile{Route: "ch", DNS: "ch", Fallback: "direct", Rules: []rule{
		{Name: "home", Enabled: true, Apps: "browser, media", IPs: "10.2.0.0/16,fd01::/48", Phase: "background", Hours: "22:00-06:00", Network: "wifi", SSID: "My wifi", Protocol: "tcp", Ports: "443,8080-8090", Route: "private"},
		{Name: "browser", Enabled: true, Apps: "browser", Route: "nl", Fallback: "uk"},
		{Name: "private dns", Enabled: true, Domains: "*.internal", DNS: "local"},
	}}
	if err := pr.compile(); err != nil {
		t.Fatal(err)
	}
	at := time.Date(2026, 1, 2, 3, 0, 0, 0, time.UTC)
	p := packet{owner: owner{App: "browser", Background: &bg}, network: network{Network: "wifi", SSID: "My wifi", Offset: -300},
		IP: netip.MustParseAddr("fd01::123"), Port: 8080, Protocol: "tcp", Domain: "nas.internal"}
	d := pr.decide(p, at, "")
	if d.Route != "private" || d.Fallback != "" || d.DNS != "local" || d.Rule != "home" || d.DNSRule != "private dns" {
		t.Fatal(d)
	}
	for _, mod := range []func(*packet){
		func(p *packet) { p.Offset = 200 }, func(p *packet) { p.Background = nil }, func(p *packet) { p.Port = 8091 },
		func(p *packet) { p.Network = "mobile" }, func(p *packet) { p.Protocol = "udp" }, func(p *packet) { p.SSID = "Guest" },
	} {
		other := p
		mod(&other)
		d = pr.decide(other, at, "")
		if d.Route != "nl" || d.Fallback != "uk" {
			t.Fatal(other, d)
		}
	}
	p.IP = netip.MustParseAddr("10.2.1.1")
	p.Domain = ""
	d = pr.decide(p, at, "")
	if d.Route != "private" || d.DNS != "ch" {
		t.Fatal(d)
	}
}
func TestFiltersAndIPOnly(t *testing.T) {
	pr := profile{Route: "vpn", Fallback: "direct", Lists: []filterList{
		{Name: "trackers", Enabled: true, Text: "0.0.0.0 example.org # hosts\n||tracker.test^\n192.0.2.10-192.0.2.30\n2001:db8::/32"},
		{Name: "exception", Enabled: true, Allow: true, Text: "ok.example.org"},
	}}
	if err := pr.compile(); err != nil {
		t.Fatal(err)
	}
	for _, c := range []struct{ host, ip, want string }{
		{"ads.example.org", "1.2.3.4", "block"}, {"tracker.test", "1.2.3.4", "block"},
		{"notexample.org", "1.2.3.4", "vpn"}, {"ok.example.org", "1.2.3.4", "vpn"},
		{"", "192.0.2.30", "block"}, {"", "2001:db8::1", "block"}, {"", "192.0.2.31", "vpn"},
	} {
		d := pr.decide(packet{Domain: c.host, IP: netip.MustParseAddr(c.ip)}, time.Now(), "")
		if d.Route != c.want || d.Route == "block" && d.Fallback != "" {
			t.Fatal(c, d)
		}
	}
}

func TestReplacingAllowlistRevokesRemovedExceptions(t *testing.T) {
	pr := profile{Route: "vpn", Lists: []filterList{
		{Name: "Restricted", Enabled: true, Text: "192.0.2.0/24\n2001:db8::/32\nexample.org"},
		{Name: "Exceptions", Enabled: true, Allow: true, Text: "192.0.2.10\n2001:db8::/48\nexample.org"},
	}}
	check := func(want string) {
		t.Helper()
		if err := pr.compile(); err != nil {
			t.Fatal(err)
		}
		for _, p := range []packet{
			{IP: netip.MustParseAddr("192.0.2.10")},
			{IP: netip.MustParseAddr("2001:db8::10")},
			{Domain: "example.org"},
		} {
			if got := pr.decide(p, time.Now(), "").Route; got != want {
				t.Errorf("%v %q routed to %s, want %s", p.IP, p.Domain, got, want)
			}
		}
	}
	check("vpn")
	pr.Lists[1].Text = "*.example.org"
	check("block")
	if got := pr.decide(packet{Domain: "ok.example.org"}, time.Now(), "").Route; got != "vpn" {
		t.Errorf("new wildcard exception routed to %s", got)
	}
	pr.Lists[1].Text = "# no entries"
	if err := pr.compile(); err == nil {
		t.Error("empty replacement accepted")
	}
}

func TestInvalidPolicyDoesNotBroadenMatch(t *testing.T) {
	for _, r := range []rule{
		{Domains: "*"}, {Ports: "4-1"}, {IPs: "bad/72"}, {Hours: "28:00-12:00"}, {Resolver: "resolver.test"},
		{IPs: ","}, {Stop: "unknown"}, {Stop: "miss", Apps: "web"},
	} {
		if r.compile() == nil {
			t.Fatalf("accepted %#v", r)
		}
	}
}
func TestAndroidTracePayload(t *testing.T) {
	out := request([]byte(`{"op":"trace","settings":{"profile":{"route":"block","rules":[{"name":"allow","enabled":true,"network":"wifi","apps":"org.web","ips":"local","route":"lan"}]}},"packet":{"protocol":"tcp","port":80,"network":"wifi","app":"org.web","ip":"192.168.10.2"}}`), -1)
	var result struct {
		Decision  decision
		Available []string
	}
	if json.Unmarshal(out, &result) != nil || result.Decision.Route != "lan" || len(result.Available) != 1 {
		t.Fatal(string(out))
	}
}
func TestExplicitDefaultDenyAndExpiry(t *testing.T) {
	now := time.Now()
	pr := profile{Route: "block", Rules: []rule{{Enabled: true, Route: "vpn", Expires: now.Add(time.Minute).UnixMilli(), Apps: "media", IPs: "10.0.0.3"}}}
	if err := pr.compile(); err != nil {
		t.Fatal(err)
	}
	p := packet{owner: owner{App: "media"}, IP: netip.MustParseAddr("10.0.0.3")}
	if pr.decide(p, now, "").Route != "vpn" || pr.decide(p, now.Add(time.Minute), "").Route != "block" {
		t.Fatal("temporary grant")
	}
	p.IP = p.IP.Next()
	if pr.decide(p, now, "").Route != "block" {
		t.Fatal("unmatched flow")
	}
}

func TestLANExceptionCannotRedirectProviderDNS(t *testing.T) {
	pr := profile{Route: "vpn", DNS: "route", Rules: []rule{
		{Name: "Local bypass", Enabled: true, IPs: "local", Route: "direct"},
	}}
	if err := pr.compile(); err != nil {
		t.Fatal(err)
	}
	for _, ip := range []netip.Addr{dnsV4, dnsV6} {
		p := packet{IP: ip, Protocol: "udp", Port: 53, Query: true}
		if pr.decide(p, time.Now(), "").Route != "vpn" {
			t.Fatal("redirected to local network")
		}
	}
}

func TestSplitTunnelTargets(t *testing.T) {
	pr := profile{Route: "vpn", DNS: "vpn", Rules: []rule{
		{Enabled: true, Name: "Restricted", Domains: "admin.example", Route: "block"},
		{Enabled: true, Name: "Bypass VPN", MatchAnyTarget: true, Route: "direct", Apps: "bank, media",
			IPs: "192.0.2.7,10.1.0.0/16\n2001:db8::1-2001:db8::3", Domains: "*.games.example, .HOME.Example. *.home.example"},
		{Enabled: true, Name: "Home DNS", Domains: "home.example", DNS: "private"},
	}, Lists: []filterList{{Name: "Blocked sites", Text: "ads.example", Enabled: true}}}
	if err := pr.compile(); err != nil {
		t.Fatal(err)
	}
	for _, tc := range []struct{ app, ip, domain, want string }{
		{"bank", "203.0.113.1", "", "direct"},
		{"media", "203.0.113.1", "games.example", "direct"},
		{"browser", "192.0.2.7", "", "direct"},
		{"browser", "10.1.2.3", "", "direct"},
		{"browser", "2001:db8::3", "", "direct"},
		{"browser", "203.0.113.1", "play.games.example", "direct"},
		{"browser", "203.0.113.1", "home.example", "direct"},
		{"browser", "203.0.113.1", "games.example", "vpn"},
		{"browser", "192.0.2.8", "nothome.example", "vpn"},
		{"bank", "192.0.2.7", "admin.example", "block"},
		{"media", "10.1.2.3", "ads.example", "block"},
	} {
		p := packet{owner: owner{App: tc.app}, IP: netip.MustParseAddr(tc.ip), Domain: tc.domain}
		d := pr.decide(p, time.Now(), "")
		if d.Route != tc.want || d.Route == "direct" && d.Rule != "Bypass VPN" {
			t.Fatalf("%+v: %+v", tc, d)
		}
	}
	lookup := packet{IP: dnsV4, Port: 53, Query: true, Domain: "unrelated.example"}
	if d := pr.decide(lookup, time.Now(), ""); d.Route != "vpn" || d.DNS != "vpn" {
		t.Fatal(d)
	}
	lookup.Domain = "nas.home.example"
	if d := pr.decide(lookup, time.Now(), ""); d.Route != "direct" || d.DNS != "private" || d.DNSRule != "Home DNS" {
		t.Fatal(d)
	}
	pr.NoDirect = true
	if d := pr.decide(lookup, time.Now(), ""); d.Route != "block" || d.Reason != "Restricted route" {
		t.Fatal(d)
	}
}

func (r *rule) matches(p packet, at time.Time) bool {
	scope := ruleScope{domainClass: catalog().classify(p.Domain), host: platform}
	match, _ := r.evaluate(&p, &scope, at)
	return match
}

func TestSplitTunnelStillRequiresOtherConditions(t *testing.T) {
	r := rule{Enabled: true, MatchAnyTarget: true, Apps: "music, ?", IPs: "local", Protocol: "tcp",
		Network: "wifi", SSID: "Office", Phase: "foreground", Hours: "08:00-18:00", Ports: "80,443"}
	if err := r.compile(); err != nil {
		t.Fatal(err)
	}
	at := time.Date(2026, 1, 2, 12, 0, 0, 0, time.UTC)
	p := packet{owner: owner{App: "music", Background: new(bool)}, IP: netip.MustParseAddr("192.0.2.1"),
		network: network{Network: "wifi", SSID: "Office"}, Port: 443, Protocol: "tcp"}
	if !r.matches(p, at) || r.matches(p, at.Add(6*time.Hour)) {
		t.Fatal("wrong time window")
	}
	for _, modify := range []func(*packet){
		func(q *packet) { q.Port = 22 }, func(q *packet) { q.Protocol = "udp" },
		func(q *packet) { q.Network = "mobile" }, func(q *packet) { q.SSID = "Home" },
		func(q *packet) { q.Background = nil }, func(q *packet) { q.App = "other" },
	} {
		q := p
		modify(&q)
		if r.matches(q, at) {
			t.Fatalf("ignored a condition: %+v", q)
		}
	}
	p.App = ""
	if !r.matches(p, at) {
		t.Fatal("unknown-app target did not match")
	}
	r.Apps, r.IPs = "", ""
	if r.compile() == nil || r.matches(p, at) {
		t.Fatal("empty targets must never match, even with port and network conditions")
	}
}

func TestSplitTunnelAndroidTrace(t *testing.T) {
	for _, mode := range []string{"", `"matchAnyTarget":false,`, `"matchAnyTarget":true,`} {
		out := request([]byte(`{"op":"trace","settings":{"profile":{"route":"vpn","rules":[{`+mode+
			`"name":"Bypass","enabled":true,"apps":"bank","ips":"10.0.0.0/8","route":"direct"}]}},`+
			`"packet":{"app":"browser","ip":"10.1.2.3","protocol":"tcp","port":443}}`), -1)
		var trace struct {
			Decision decision
			Matches  []string
		}
		if err := json.Unmarshal(out, &trace); err != nil {
			t.Fatal(err)
		}
		if mode == `"matchAnyTarget":true,` {
			if trace.Decision.Route != "direct" || len(trace.Matches) != 1 || trace.Matches[0] != "Bypass" {
				t.Fatal(string(out))
			}
		} else if trace.Decision.Route != "vpn" || len(trace.Matches) != 0 {
			t.Fatal(string(out))
		}
	}
}
