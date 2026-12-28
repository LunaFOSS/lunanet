package main

import (
	"net/netip"
	"slices"
	"testing"
)

func TestRuleSelectionSeparatesTurnsAndAssignments(t *testing.T) {
	r := poolRouter(t, selectionPreferences{Strategy: "latency"})
	pr := &r.conf.Profile
	pr.Route = travelPool
	pr.PoolSelections = map[string]selectionPreferences{travelPool: {Strategy: "speed"}}
	turns := &selectionPreferences{Strategy: "roundRobin"}
	sticky := func(id string) *selectionPreferences {
		return &selectionPreferences{Strategy: "weighted", Stick: "app", Weights: map[string]int{id: 3}}
	}
	pr.Rules = []rule{
		{ID: "one", Enabled: true, Ports: "443", Route: travelPool, ServerSelection: turns},
		{ID: "two", Enabled: true, Ports: "444", Route: "default", ServerSelection: turns},
		{ID: "three", Enabled: true, Ports: "445", Route: travelPool, ServerSelection: sticky(guardOne)},
		{ID: "four", Enabled: true, Ports: "446", Route: travelPool, ServerSelection: sticky(guardTwo)},
	}
	if err := pr.compile(); err != nil {
		t.Fatal(err)
	}
	check := func(port uint16, want string) {
		t.Helper()
		c, err := r.dial(t.Context(), "tcp", source, netip.AddrPortFrom(target.Addr(), port))
		if err != nil {
			t.Fatal(err)
		}
		defer c.Close()
		live := c.(*tracked)
		choice := live.details["serverChoice"].(*serverChoice)
		if live.tunnel.ID != want || !choice.RuleOverride || choice.Override {
			t.Fatalf("port %d used %s, want %s from the rule: %+v", port, live.tunnel.ID, want, choice)
		}
	}
	for _, server := range []string{guardOne, guardTwo} {
		check(443, server)
		check(444, server)
		check(445, guardOne)
		check(446, guardTwo)
	}
	p := packet{IP: target.Addr(), Protocol: "udp", Port: 447}
	if c := r.attempts(p, r.choose(p))[0].choice; c.Strategy != "speed" || !c.Override || c.RuleOverride {
		t.Fatal("unmatched traffic lost folder settings", c)
	}
}

func TestRuleSelectionDNSAndBackup(t *testing.T) {
	r := poolRouter(t, selectionPreferences{Strategy: "speed"})
	pr := &r.conf.Profile
	pr.Route, pr.DNSFallback, pr.BackupResolver = travelPool, "provider:Example", "10.0.0.2"
	pr.Rules = []rule{
		{ID: "route", Enabled: true, Ports: "53", Route: "default", ServerSelection: &selectionPreferences{Strategy: "roundRobin"}},
		{ID: "resolver", Enabled: true, Domains: "custom.example", DNS: travelPool, ServerSelection: &selectionPreferences{Strategy: "leastBusy"}},
		{ID: "backup", Enabled: true, Ports: "8443", Route: "direct", Fallback: "default", ServerSelection: &selectionPreferences{Strategy: "latency"}},
	}
	if err := pr.compile(); err != nil {
		t.Fatal(err)
	}
	for domain, strategy := range map[string]string{"custom.example": "leastBusy", "other.example": "roundRobin"} {
		p := packet{IP: dnsV4, Protocol: "udp", Port: 53, Domain: domain, Query: true}
		d := r.choose(p)
		_, _, _, targets := r.protectedDNS(p, &d, "")
		if len(targets) != 4 || targets[0].choice.Strategy != strategy || targets[2].choice.Strategy != "speed" {
			t.Fatalf("%s did not use %s and the profile DNS backup: %+v", domain, strategy, targets)
		}
	}
	p := packet{IP: target.Addr(), Protocol: "tcp", Port: 8443}
	got := r.attempts(p, r.choose(p))
	if len(got) != 3 || got[0].choice != nil || got[1].choice.Strategy != "latency" {
		t.Fatalf("automatic backup ignored the rule: %+v", got)
	}
}

func TestReplayRuleSelectionOnly(t *testing.T) {
	row := replaySample()
	r := rule{ID: "reader", Name: "Reader", Enabled: true, Apps: row.App, Route: travelPool}
	current := profile{Route: "direct", Rules: []rule{r}}
	r.ServerSelection = &selectionPreferences{Strategy: "speed"}
	plan := previewPlan(t, current, profile{Route: "direct", Rules: []rule{r}})
	result := plan.compare(&row, true)
	if !slices.Equal(result.Changes, []string{"route"}) || result.Proposed["selectionRule"] != r.ID {
		t.Fatalf("missing rule strategy change: %+v", result)
	}
	row.App = "other.reader"
	if got := plan.compare(&row, false); len(got.Changes) != 0 {
		t.Fatalf("unmatched app was affected: %+v", got)
	}
}

func TestRuleSelectionDefaultFolderWithNamedChain(t *testing.T) {
	entry, exit := chainServer(guardOne, 1), chainServer(guardTwo, 2)
	standalone := chainServer("33333333-3333-4333-8333-333333333333", 3)
	chain := namedChain(namedID, entry.ID, exit.ID)
	entry.Group, exit.Group, standalone.Group, chain.Group = "Travel", "Travel", "Travel", "Travel"
	prefs := &selectionPreferences{Strategy: "weighted", Weights: map[string]int{chain.ID: 3}, IncludeWaiting: true}
	s := settings{Connections: []connection{entry, exit, standalone, chain}, Profile: profile{
		Route: travelPool, Enabled: []string{standalone.ID, chain.ID}, OnDemand: map[string]int{standalone.ID: 1, chain.ID: 1},
		Rules: []rule{{ID: "reader", Enabled: true, Route: "direct", Fallback: "default", ServerSelection: prefs}},
	}}
	r := new(router)
	t.Cleanup(func() { r.stop() })
	if err := r.configure(s, -1); err != nil {
		t.Fatal(err)
	}
	p := packet{IP: target.Addr(), Protocol: "tcp", Port: 443}
	count := 0
	for range 4 {
		options := r.planAttempts(p, r.choose(p), true)
		if len(options) != 3 || options[0].id != "direct" {
			t.Fatalf("chain hops were not scoped to the chain: %+v", options)
		}
		preferServer(r.assignments, p, options[1:], true)
		switch options[1].id {
		case chain.ID:
			count++
		case standalone.ID:
		default:
			t.Fatalf("unexpected backup %s", options[1].id)
		}
	}
	if count != 3 {
		t.Fatalf("weighted chain got %d of 4 turns", count)
	}
}
