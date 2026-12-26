package main

import (
	"encoding/json"
	"slices"
	"strings"
	"testing"
	"time"
)

func TestCatalogRuleScopes(t *testing.T) {
	pr := profile{Route: "base", Rules: []rule{
		{Name: "Scoped", Enabled: true, Category: "mobile_analytics", Company: "google", Network: "wifi",
			Apps: "browser", IPs: "192.0.2.0/24", MatchAnyTarget: true, Stop: "miss", Route: "special",
			ExceptDomains: "=safe.fcm.googleapis.com, *.test.fcm.googleapis.com\nskip.fcm.googleapis.com"},
		{Name: "Company", Enabled: true, Company: "google", DNS: "private"},
		{Name: "Category", Enabled: true, Category: "cdn", Route: "cdn"},
		{Name: "Later", Enabled: true, Route: "vpn"},
	}}
	// Check both the short sequential chain and the index used for longer profiles.
	for _, extra := range []int{0, 8} {
		pr.Rules = append(pr.Rules, make([]rule, extra)...)
		if err := pr.compile(); err != nil {
			t.Fatal(err)
		}
		for _, tc := range []struct {
			host, network, app, route, dns, stop string
			matchIP                              bool
		}{
			{"a.fcm.googleapis.com", "wifi", "browser", "special", "private", "", false},
			{"fcm.googleapis.com", "wifi", "other", "special", "private", "", true},
			{"fcm.googleapis.com", "wifi", "other", "vpn", "private", "", false},
			{"fcm.googleapis.com", "mobile", "browser", "base", "", "miss", false},
			{"safe.fcm.googleapis.com", "mobile", "browser", "vpn", "private", "", false},
			{"a.safe.fcm.googleapis.com", "wifi", "browser", "special", "private", "", false},
			{"test.fcm.googleapis.com", "wifi", "browser", "special", "private", "", false},
			{"a.test.fcm.googleapis.com", "wifi", "browser", "vpn", "private", "", false},
			{"a.skip.fcm.googleapis.com", "mobile", "browser", "vpn", "private", "", false},
			{"fonts.googleapis.com", "mobile", "browser", "cdn", "private", "", true},
			{"adjust.com", "mobile", "browser", "vpn", "", "", true},
			{"unrelated.example", "mobile", "browser", "vpn", "", "", true},
			{"", "mobile", "browser", "vpn", "", "", true},
		} {
			p := packet{Domain: tc.host, network: network{Network: tc.network}, owner: owner{App: tc.app}}
			if tc.matchIP {
				p.IP = target.Addr()
			}
			d := pr.decide(p, time.Now(), "")
			if d.Route != tc.route || d.DNS != tc.dns || d.log.stop != tc.stop {
				t.Fatalf("extra=%d %+v: %+v", extra, tc, d)
			}
		}
	}
}

func TestCatalogRejectsInvalidTargets(t *testing.T) {
	for _, r := range []rule{
		{Category: "not_a_category"}, {Company: "google,meta"}, {ExceptDomains: "site.example"},
		{Category: "cdn", ExceptDomains: ",\n"}, {Company: "google", ExceptDomains: "*"},
		{Category: "cdn", Stop: "miss"}, {Company: "google", ExceptDomains: "*.-invalid.example"},
	} {
		if r.compile() == nil {
			t.Errorf("invalid rule accepted: %+v", r)
		}
	}
	for _, name := range []string{
		"", "notgoogleapis.com", "googleapis.com.example", "-foo.googleapis.com", "a..googleapis.com",
		"http://a.googleapis.com", strings.Repeat("a", 64) + ".googleapis.com",
	} {
		if got := catalog().classify(name); got != (domainClass{}) {
			t.Errorf("classified %q as %+v", name, got)
		}
	}
}

func TestCatalogTraceAndExceptions(t *testing.T) {
	for _, tc := range []struct{ host, app, want string }{
		{"Test.Kaspersky-Labs.com.", "browser", "block"},
		{"test.kaspersky-labs.com", "other", "vpn"},
		{"ok.kaspersky-labs.com", "browser", "vpn"},
		{"other.example", "browser", "vpn"},
	} {
		out := request([]byte(`{"op":"trace","settings":{"profile":{"route":"vpn","rules":[
			{"name":"Block","enabled":true,"company":"AO Kaspersky Lab","category":"extensions",
			"exceptDomains":"ok.kaspersky-labs.com","route":"block","apps":"browser","stop":"match"}
		]}},"packet":{"domain":"`+tc.host+`","app":"`+tc.app+`","query":true}}`), -1)
		var result struct {
			Decision       decision
			DNSRoute, Stop string
		}
		if json.Unmarshal(out, &result) != nil || result.Decision.Route != tc.want || result.DNSRoute != tc.want ||
			(result.Stop == "match") != (tc.want == "block") {
			t.Fatalf("trace for %+v: %s", tc, out)
		}
	}
}

func TestCatalogNeverRoutesFromDisplayHint(t *testing.T) {
	r := testRouter(t, profile{Route: "vpn", Rules: []rule{
		{Enabled: true, Name: "Block", Category: "mobile_analytics", Route: "block"},
	}})
	const host = "sample.fcm.googleapis.com"
	expires := time.Now().Add(time.Minute)
	for _, tc := range []struct {
		lookup association
		route  string
	}{
		{association{domain: host, expires: expires}, "block"},
		{association{hint: host, expires: expires, hintExpires: expires}, "vpn"},
	} {
		r.cache.table = map[cacheKey]association{{ip: target.Addr()}: tc.lookup}
		_, _ = r.dial(t.Context(), "tcp", source, target)
		row := r.stats.poll()[0]
		if row["domain"] != host || row["route"] != tc.route {
			t.Fatalf("expected %s: %v", tc.route, row)
		}
	}
}

func TestDomainInfoUsesEnabledDomainLists(t *testing.T) {
	out := request([]byte(`{"op":"domainInfo","text":"Test.Files.GoLang.org.","settings":{"profile":{"lists":[
		{"name":"Disabled","text":"invalid","enabled":false},
		{"name":"Hosts","text":"0.0.0.0 files.golang.org # hosts","enabled":true},
		{"name":"Allow","text":"=test.files.golang.org","allow":true,"enabled":true},
		{"name":"IP","text":"192.0.2.0/24","enabled":true},
		{"name":"Suffix","text":"||golang.org^\n*.files.golang.org","enabled":true},
		{"name":"Exact","text":"=files.golang.org","enabled":true}
	]}}}`), -1)
	var result struct {
		Blocks, Allows []string
		PublicDomain   string
	}
	if json.Unmarshal(out, &result) != nil || !slices.Equal(result.Blocks, []string{"Hosts", "Suffix"}) ||
		!slices.Equal(result.Allows, []string{"Allow"}) || result.PublicDomain != "golang.org" {
		t.Fatal(string(out))
	}
	for _, name := range []string{"nas.home.arpa", "peer.tail.ts.net", "local", "https://golang.org", "8.8.8.8"} {
		out := request([]byte(`{"op":"domainInfo","text":"`+name+`"}`), -1)
		if json.Unmarshal(out, &result) != nil || result.PublicDomain != "" || result.Blocks == nil ||
			result.Allows == nil || len(result.Blocks)+len(result.Allows) != 0 {
			t.Fatalf("unexpected result for %q: %s", name, out)
		}
	}
}

func BenchmarkCatalogDecision(b *testing.B) {
	pr := profile{Route: "vpn"}
	for company := range catalog().companies {
		pr.Rules = append(pr.Rules, rule{Enabled: true, Name: company, Company: company, Route: "block"})
	}
	if err := pr.compile(); err != nil {
		b.Fatal(err)
	}
	p := packet{Domain: "sample.fcm.googleapis.com"}
	at := time.Now()
	b.ReportAllocs()
	for b.Loop() {
		if d := pr.decide(p, at, ""); d.Rule != "google" {
			b.Fatal(d)
		}
	}
}
