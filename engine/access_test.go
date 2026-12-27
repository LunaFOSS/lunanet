package main

import (
	"encoding/json"
	"net/netip"
	"slices"
	"strconv"
	"testing"
	"time"

	"golang.org/x/net/dns/dnsmessage"
)

func BenchmarkLearnedPermissions(b *testing.B) {
	for _, size := range []int{100, 10000} {
		pr := profile{Route: "vpn", Interactive: interactiveConfig{Mode: "ask"}}
		var target accessTarget
		for i := range size {
			id := strconv.Itoa(i)
			target = accessTarget{accessScope: accessScope{App: "reader", Domain: "host" + id + ".example"}}
			pr.Interactive.Grants = append(pr.Interactive.Grants, accessGrant{
				ID: id, Action: "allow", accessScope: target.accessScope,
			})
		}
		if err := pr.compile(); err != nil {
			b.Fatal(err)
		}
		b.Run(strconv.Itoa(size), func(b *testing.B) {
			b.ReportAllocs()
			for b.Loop() {
				if pr.accessPolicy(target) != "allow" {
					b.Fatal("missing approval")
				}
			}
		})
	}
}

func TestInteractiveGrantPolicy(t *testing.T) {
	const group = "00000000-0000-0000-0000-000000000001"
	var pr profile
	if err := json.Unmarshal([]byte(`{
		"route":"direct","destinationGroups":[{"id":"`+group+`","name":"Group","domains":"*.group.example","ips":"203.0.113.0/24"}],
		"interactive":{"mode":"ask","apps":["?","client"],"watches":[{"app":"learner","mode":"block"}],
			"grants":[
				{"id":"name","app":"learner","action":"allow","domain":"Site.example."},
				{"id":"net","app":"learner","action":"block","network":"mobile"},
				{"id":"group","destinationGroup":"`+group+`","action":"allow"},
				{"id":"owner","operator":"example networks","asn":"425","action":"allow","network":"wifi","ssid":"Office","protocol":"tcp","port":443},
				{"id":"company","app":"client","company":"google","action":"allow"},
				{"id":"blocked","domain":"blocked.group.example","action":"block"},
				{"id":"literal","ip":"2001:db8:0::2","action":"allow"}
			]
		}
	}`), &pr); err != nil {
		t.Fatal(err)
	}
	if err := pr.compile(); err != nil {
		t.Fatal(err)
	}
	for _, tc := range []struct{ app, domain, network, ip, want string }{
		{"client", "site.example", "wifi", "", "ask"},
		{"", "site.example", "wifi", "", "ask"},
		{"unwatched", "blocked.group.example", "wifi", "", "off"},
		{"learner", "site.example", "wifi", "", "allow"},
		{"learner", "site.example", "mobile", "", "block"},
		{"learner", "sub.site.example", "wifi", "", "block"},
		{"learner", "allowed.group.example", "wifi", "", "allow"},
		{"learner", "blocked.group.example", "wifi", "", "block"},
		{"learner", "", "wifi", "203.0.113.7", "allow"},
		{"client", "", "wifi", "2001:db8::2", "allow"},
		{"client", "a.1e100.net", "wifi", "", "allow"},
		{"client", "a.1e100.net", "mobile", "", "allow"},
		{"client", "other.example", "wifi", "", "ask"},
	} {
		p := packet{owner: owner{App: tc.app}, Domain: tc.domain, network: network{Network: tc.network}}
		p.IP, _ = netip.ParseAddr(tc.ip)
		p.Query = tc.ip == ""
		d := decision{Route: "direct"}
		if got := pr.previewAccess(p, &d, nil); got != tc.want || (d.Route == "block") != (tc.want == "block") {
			t.Errorf("%+v: %s / %+v", tc, got, d)
		}
		if check := pr.needsWebsite(&p, time.Now()); check != (tc.want != "off") {
			t.Errorf("incorrect inspection for %+v", tc)
		}
	}
	p := packet{owner: owner{App: "client"}, IP: netip.MustParseAddr("8.8.8.8"), operator: "Example Networks", asn: "425", Protocol: "tcp", Port: 443, network: network{Network: "wifi", SSID: "Office"}}
	for _, mutate := range []func(*packet){
		nil, func(p *packet) { p.Port++ }, func(p *packet) { p.Protocol = "udp" }, func(p *packet) { p.SSID = "office" },
		func(p *packet) { p.asn = "426" }, func(p *packet) { p.operator = "elsewhere" }, func(p *packet) { p.Query = true },
	} {
		sample := p
		if mutate != nil {
			mutate(&sample)
		}
		d := decision{Route: "direct"}
		if got := pr.previewAccess(sample, &d, nil); (got == "allow") != (mutate == nil) {
			t.Fatal("grant fields must be intersected", sample, got)
		}
	}
	p = packet{owner: owner{App: "learner"}, Domain: "site.example", otherName: "missing.example"}
	if pr.accessPolicy(targetFor(p, 0, decision{}, "direct", nil)) != "strict" {
		t.Fatal("a public cover name waived a missing approval")
	}
	p.otherName = "blocked.group.example"
	if pr.accessPolicy(targetFor(p, 0, decision{}, "direct", nil)) != "block" {
		t.Fatal("a public cover name waived a block")
	}
}

func TestInteractiveWatchesAndEarlierDenials(t *testing.T) {
	pr := profile{Route: "defaultVPN", Interactive: interactiveConfig{Mode: "off", Watches: []appWatch{{App: "browser", Mode: "block"}},
		Grants: []accessGrant{{ID: "allowed", Action: "allow", accessScope: accessScope{App: "browser", Domain: "approved.example"}}}}}
	r := testRouter(t, pr)
	var attempts []string
	instrumentWebRoutes(r, &attempts)
	c := takeResult(t, openPrompt(t, r, "approved.example"))
	if c == nil || !slices.Equal(attempts, []string{"defaultVPN"}) {
		t.Fatal("grant ignored")
	}
	c.Close()
	if c := takeResult(t, openPrompt(t, r, "unfamiliar.example")); c != nil || len(attempts) != 1 || len(approvalSnapshot(r)) != 0 {
		t.Fatal("strict mode asked or forwarded")
	}
	if row := r.stats.poll()[1]; row["reason"] != "Outside allowlist" || row["status"] != "blocked" {
		t.Fatal(row)
	}
	pr.Lists = []filterList{{Enabled: true, Name: "denied", Text: "approved.example"}}
	s := testDNS(t, pr)
	p := packet{owner: owner{App: "browser"}, Protocol: "udp", Port: 53, IP: dnsV4}
	for _, name := range []string{"approved.example", "other.example"} {
		wire, _ := dnsQuery(t, name, dnsmessage.TypeA)
		if msg := parseDNS(t, s.resolve(p, 4040, wire)); msg.RCode != dnsmessage.RCodeRefused {
			t.Fatal("grant bypassed list or strict mode", name)
		}
	}
	rows := s.r.stats.poll()
	if rows[0]["reason"] != "Filter" || rows[1]["reason"] != "Outside allowlist" {
		t.Fatal("lost decisive reason", rows)
	}
}

func TestInteractivePreviewHasNoSideEffects(t *testing.T) {
	pr := profile{Route: "vpn", Interactive: interactiveConfig{Mode: "ask"}}
	r := testRouter(t, pr)
	row := replaySample()
	row.Domain, row.Details = "site.example", `{"websiteSource":"tls","policyDomain":"site.example"}`
	p := packet{Domain: row.Domain, owner: owner{App: row.App}, IP: netip.MustParseAddr(row.IP), Protocol: "tcp", Port: 443}
	view, err := r.trace(settings{Profile: pr}, p, failureScenario{})
	if err != nil || view["interactive"] != "ask" || view["websiteCheck"] != true || view["decision"].(decision).Route != "vpn" {
		t.Fatal(view, err)
	}
	next := pr
	next.Interactive.Mode = "block"
	for _, dns := range []bool{false, true} {
		if dns {
			p.Query, p.Port, p.IP = true, 53, dnsV4
			row.DNS, row.DestPort, row.IP = true, 53, dnsV4.String()
		}
		view, err = r.trace(settings{Profile: next}, p, failureScenario{})
		if err != nil || view["interactive"] != "block" || view["decision"].(decision).Route != "block" || dns && view["dnsRoute"] != "block" {
			t.Fatal(view, err)
		}
		out := previewPlan(t, pr, next).compare(&row, true)
		if out.Unknown != "" || !slices.Contains(out.Changes, "blocked") || out.Current["interactive"] != "ask" || out.Proposed["interactive"] != "block" {
			t.Fatal(out)
		}
		out = previewPlan(t, pr, profile{Route: "vpn"}).compare(&row, true)
		if !slices.Contains(out.Changes, "rules") || out.Proposed["interactive"] != "off" {
			t.Fatal(out)
		}
	}
	if len(approvalSnapshot(r)) != 0 || len(r.stats.poll()) != 0 {
		t.Fatal("simulation modified live state")
	}
}

func TestInteractiveRejectsInvalidScopes(t *testing.T) {
	for _, scope := range []accessScope{
		{}, {Port: 443}, {Protocol: "tcp"}, {App: "a", Port: 65536}, {Network: "invalid"}, {SSID: "A", Network: "mobile"},
		{Domain: "*"}, {Domain: "site.example/path"}, {IP: "192.0.2.0/24"}, {Company: "missing-company"}, {ASN: "x"},
		{DestinationGroup: "missing"},
	} {
		pr := profile{Interactive: interactiveConfig{Grants: []accessGrant{{ID: "a", Action: "allow", accessScope: scope}}}}
		if pr.compile() == nil {
			t.Fatal("invalid permission", scope)
		}
	}
	for _, cfg := range []interactiveConfig{
		{Mode: "invalid"}, {Mode: "ask", Timeout: 1}, {Timeout: 121}, {Expiry: "ask"}, {Watches: []appWatch{{App: "a"}}},
	} {
		pr := profile{Interactive: cfg}
		if pr.compile() == nil {
			t.Fatal("invalid config", cfg)
		}
	}
}

func TestInteractiveReplayNeedsRelevantGrantFacts(t *testing.T) {
	row := replaySample()
	row.IP = "8.8.8.8"
	row.Details = `{"websiteCheckMs":0}`
	base := profile{Route: "vpn"}
	proposed := profile{Route: "vpn", Interactive: interactiveConfig{Mode: "ask", Grants: []accessGrant{
		{ID: "s", Action: "block", accessScope: accessScope{App: row.App, ASN: "123", SSID: "Office"}},
	}}}
	plan := previewPlan(t, base, proposed)
	if plan.compare(&row, false).Unknown == "" {
		t.Fatal("unavailable operator and SSID were assumed")
	}
	row.Network = "mobile"
	if plan.compare(&row, false).Unknown != "" {
		t.Fatal("requested missing data for a Wi-Fi grant on mobile")
	}
	row.Network, row.SSID, row.Operator, row.ASN = "wifi", "Office", "Operator", "123"
	if got := plan.compare(&row, true); got.Unknown != "" || !slices.Contains(got.Changes, "blocked") {
		t.Fatal(got)
	}
}
