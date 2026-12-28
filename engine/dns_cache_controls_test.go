package main

import (
	"net/netip"
	"testing"
)

func rememberDNS(a *associations, app, name, address string, ttl, alias uint32) {
	ip := netip.MustParseAddr(address)
	e := &event{id: "lookup", p: packet{owner: owner{App: app}, Query: true, Domain: name}}
	a.saveChain(e, dnsChain{addresses: []netip.Addr{ip}, ttls: map[netip.Addr]uint32{ip: ttl}, aliasTTL: alias})
}

func TestDNSCacheIsolation(t *testing.T) {
	r := &router{session: t.Context(), epoch: 5}
	ip := "192.0.2.15"
	reader := packet{owner: owner{App: "reader.example"}, IP: netip.MustParseAddr(ip)}
	browser := packet{owner: owner{App: "browser.example"}, IP: reader.IP}
	for _, isolate := range []bool{false, true} {
		for _, resolver := range []string{"", "com.android.resolv", "android"} {
			r.cache.configure(isolate)
			rememberDNS(&r.cache, resolver, "shared.example", ip, 3600, 900)
			rememberDNS(&r.cache, browser.App, "private.example", ip, 900, 20)
			if got := r.cache.lookup(browser); got.domain != "private.example" || got.shared {
				t.Fatal("lost same-app evidence")
			}
			for _, p := range []packet{reader, {IP: reader.IP}} {
				got := r.cache.lookup(p)
				if isolate && got.domain != "" || !isolate && (got.domain != "shared.example" || !got.shared) {
					t.Fatal("incorrect shared resolver fallback")
				}
			}
			view, err := r.dnsCache(0, nil)
			if err != nil || !view.Running || view.Isolated != isolate || len(view.Entries) != 2 {
				t.Fatalf("unexpected cache view: %+v, %v", view, err)
			}
			for _, row := range view.Entries {
				ttl, effective := uint32(900), int64(20000)
				if row.App == "" {
					ttl, effective = 3600, 300000
				}
				if row.Lookup != "lookup" || row.TTL != ttl || row.Expires-row.ReplyMs != effective || row.NameExpires != row.Expires {
					t.Fatalf("lost address or alias lifetime: %+v", row)
				}
			}
		}
	}
}

func TestDNSCacheClearScopes(t *testing.T) {
	r := &router{session: t.Context(), epoch: 3}
	ip := "192.0.2.17"
	for _, app := range []string{"android", "reader.example", "browser.example"} {
		rememberDNS(&r.cache, app, "news.example", ip, 300, 300)
		rememberDNS(&r.cache, app, "cdn.example", "2001:db8::2", 300, 300)
	}
	before, _ := r.dnsCache(0, nil)
	if _, err := r.dnsCache(2, &dnsCacheFilter{Scope: "all", Through: before.Through}); err == nil {
		t.Fatal("a stale session cleared the cache")
	}
	for _, scope := range []string{"", "other", "entry", "name", "app"} {
		if _, err := r.dnsCache(before.Epoch, &dnsCacheFilter{Scope: scope, Through: before.Through}); err == nil {
			t.Fatalf("accepted incomplete selection %q", scope)
		}
	}
	rememberDNS(&r.cache, "browser.example", "news.example", ip, 310, 310)
	clear := func(f dnsCacheFilter, removed, remaining int) dnsCacheView {
		t.Helper()
		f.Through = before.Through
		view, err := r.dnsCache(before.Epoch, &f)
		if err != nil || view.Removed != removed || len(view.Entries) != remaining {
			t.Fatalf("unexpected result clearing %s: %+v, %v", f.Scope, view, err)
		}
		return view
	}
	clear(dnsCacheFilter{Scope: "name", Name: "news.example"}, 2, 4)
	clear(dnsCacheFilter{Scope: "shared"}, 1, 3)
	clear(dnsCacheFilter{Scope: "app", App: "reader.example"}, 1, 2)
	last := clear(dnsCacheFilter{Scope: "all"}, 1, 1)
	if last.Entries[0].TTL != 310 {
		t.Fatal("a fresh replacement was cleared")
	}
	before = last
	clear(dnsCacheFilter{Scope: "entry", Entry: last.Entries[0].Entry}, 1, 0)
}

func TestDNSCacheConflictingAnswers(t *testing.T) {
	r := &router{session: t.Context(), epoch: 1}
	ip := "2001:db8::7"
	rememberDNS(&r.cache, "", "one.example", ip, 120, 120)
	rememberDNS(&r.cache, "", "two.example", ip, 30, 30)
	view, _ := r.dnsCache(0, nil)
	row := view.Entries[0]
	if !row.Multiple || row.Name != "two.example" || row.NameExpires >= row.Expires || r.cache.lookup(packet{IP: row.IP}).domain != "" {
		t.Fatal("conflicting answers became usable as a rule match")
	}
	rememberDNS(&r.cache, "", "expired.example", ip, 0, 0)
	rememberDNS(&r.cache, "", "expired.example", "192.0.2.4", 0, 0)
	view, _ = r.dnsCache(0, nil)
	row = view.Entries[0]
	if len(view.Entries) != 1 || !row.Multiple || row.Name != "" || row.Lookup != "" {
		t.Fatal("expired hints should leave only the temporary conflict marker")
	}
}

func TestReplayDNSCacheIsolation(t *testing.T) {
	row := replaySample()
	current := profile{Route: "vpn", Rules: []rule{{Name: "Site", Enabled: true, Domains: "reader.example", Route: "work"}}}
	next := current
	next.IsolateDNS = true
	plan := previewPlan(t, current, next)
	for _, tc := range []struct{ details, want string }{
		{`{"websiteCheckMs":0,"lookupScope":"shared","dnsHint":"reader.example"}`, "vpn"},
		{`{"websiteCheckMs":1,"lookupScope":"shared","websiteSource":"outer","policyDomain":"cover.example","websiteDNS":"reader.example"}`, "vpn"},
		{`{"websiteCheckMs":1,"lookupScope":"shared","websiteSource":"tls","policyDomain":"reader.example"}`, "work"},
		{`{"websiteCheckMs":0,"lookupScope":"app","dnsHint":"reader.example"}`, "work"},
	} {
		row.Details = tc.details
		got := plan.compare(&row, true)
		if got.Current["route"] != "work" || got.Proposed["route"] != tc.want {
			t.Fatalf("incorrect isolated result: %+v", got)
		}
	}
}
