package main

import (
	"encoding/json"
	"net/netip"
	"slices"
	"testing"
)

func simulatedReplay(t *testing.T, policy profile, links []simulationLink, scenario failureScenario, row replayRow) replayResult {
	t.Helper()
	setup := replaySetup{Current: &policy, Proposed: &policy, Links: links, ProposedLinks: links, Simulation: scenario}
	// Both profiles are compiled independently like the native JSON call.
	raw, err := json.Marshal(setup)
	if err != nil {
		t.Fatal(err)
	}
	var decoded replaySetup
	if err = json.Unmarshal(raw, &decoded); err != nil {
		t.Fatal(err)
	}
	handle, err := beginReplay(decoded)
	if err != nil {
		t.Fatal(err)
	}
	defer replays.Delete(handle["id"])
	saved, _ := replays.Load(handle["id"])
	return saved.(*replayPlan).compare(&row, true)
}

func TestSimulationCombinesNetworkVPNAndStateFailures(t *testing.T) {
	row := replaySample()
	row.Details = `{"tunnelStates":{"` + stateTestVPN + `":true},"metered":false}`
	p := profile{Enabled: []string{stateTestVPN, "spare"}, Route: stateTestVPN, Rules: []rule{{
		Name: "Mobile", Enabled: true, Network: "mobile", Route: "spare", Fallback: "direct",
		stateCondition: stateCondition{TunnelID: stateTestVPN, TunnelState: "down"},
	}}}
	links := []simulationLink{{ID: stateTestVPN, Kind: "wg"}, {ID: "spare", Kind: "wg"}}
	s := failureScenario{Network: "mobile", Down: []string{stateTestVPN, "spare"}, Expected: "protected"}
	result := simulatedReplay(t, p, links, s, row)
	if result.Expectation != "miss" || !slices.Contains(result.Changes, "direct") ||
		result.Current["route"] != stateTestVPN || result.Proposed["route"] != "spare" ||
		!result.Proposed["outcome"].(*simulatedOutcome).Backup {
		t.Fatal(result)
	}

	p.Protections = []protection{{Name: "Always VPN", Enabled: true, ID: guardOne, Requirement: "vpn"}}
	result = simulatedReplay(t, p, links, s, row)
	if !slices.Contains(result.Changes, "failed") || result.Expectation != "met" || result.Proposed["protectedBackup"] != "Always VPN" {
		t.Fatal(result)
	}
	p.Rules[0].Metered = "no"
	if got := simulatedReplay(t, p, links, s, row); got.Unknown == "" {
		t.Fatalf("borrowed Wi-Fi metering for mobile data: %+v", got)
	}
}

func TestSimulationDefaultBackupRespectsProtectionsAndSeparateDNS(t *testing.T) {
	row := replaySample()
	row.Protocol = "udp"
	pr := profile{Route: "direct", DNS: "route", DNSFallback: guardTwo, Enabled: []string{guardOne, guardTwo},
		Rules: []rule{{Enabled: true, Name: "Reader", Route: guardOne, Fallback: "default"}}}
	links := []simulationLink{{ID: guardOne, Kind: "wg", DNS: []string{"10.0.0.1"}},
		{ID: guardTwo, Kind: "wg", DNS: []string{"10.1.0.1"}}}
	down := failureScenario{Down: []string{guardOne}, Expected: "direct"}
	r := selectionRouter(t, "app")
	r.conf.Profile = pr
	p := packet{IP: target.Addr(), Protocol: "udp", Port: 443}
	if got, err := r.trace(r.conf, p, down); err != nil || got["defaultBackup"] != true ||
		got["outcome"].(simulatedOutcome).Expectation != "met" {
		t.Fatal("UDP could not start on the default", got, err)
	}
	down.Expected = "failed"
	pr.NoDirect = true
	if got := simulatedReplay(t, pr, links, down, row); got.Expectation != "met" || got.Proposed["fallback"] != "" {
		t.Fatal("restricted default became an eligible backup", got)
	}
	pr.NoDirect = false
	pr.Protections = []protection{{Name: "Always VPN", Enabled: true, ID: guardOne, Requirement: "vpn"}}
	if got := simulatedReplay(t, pr, links, down, row); got.Expectation != "met" || got.Proposed["protectedBackup"] != "Always VPN" {
		t.Fatal("rule default bypassed a global protection", got)
	}
	row.DNS, row.Domain, row.DestPort = true, "service.example", 53
	if got := simulatedReplay(t, pr, links, failureScenario{DNS: "primary", Expected: guardTwo}, row); got.Expectation != "met" {
		t.Fatal("connection backup displaced the DNS backup", got)
	}
}

func TestSimulationResolverTimeoutBudgetAndBackup(t *testing.T) {
	row := replaySample()
	row.DNS, row.Domain, row.DestPort, row.Protocol = true, "service.example", 53, "udp"
	p := profile{Route: "a", DNS: "route", DNSFallback: "b", Enabled: []string{"a", "b"}}
	links := []simulationLink{{ID: "a", Kind: "wg", DNS: []string{"10.0.0.1", "10.0.0.2"}},
		{ID: "b", Kind: "wg", DNS: []string{"10.1.0.1"}}}
	for _, tc := range []struct{ dns, expected, server string }{
		{"first", "a", "10.0.0.2"}, {"primary", "b", "10.1.0.1"}, {"all", "failed", ""},
	} {
		r := simulatedReplay(t, p, links, failureScenario{DNS: tc.dns, Expected: tc.expected}, row)
		if r.Expectation != "met" || r.Proposed["outcome"].(*simulatedOutcome).Server != tc.server {
			t.Fatal(tc, r)
		}
	}
	links[0].DNS = append(links[0].DNS, "10.0.0.3")
	s := failureScenario{DNS: "primary", Expected: "failed"}
	if r := simulatedReplay(t, p, links, s, row); r.Expectation != "met" {
		t.Fatalf("offered a backup past the shared DNS deadline: %+v", r)
	}
	p.NoDirect, p.DNSFallback = true, "direct"
	s.DNS, s.Down = "", []string{"a"}
	if r := simulatedReplay(t, p, links, s, row); r.Expectation != "met" || slices.Contains(r.Changes, "direct") {
		t.Fatalf("simulated a forbidden backup: %+v", r)
	}
}

func TestSimulationPooledEligibilityAfterProtections(t *testing.T) {
	row := replaySample()
	links := []simulationLink{{ID: guardOne, Kind: "wg", Group: "Office", DNS: []string{"10.0.0.1"}},
		{ID: guardTwo, Kind: "wg", Group: "Office", DNS: []string{"10.0.0.2"}}}
	p := profile{Route: "group:Office", DNS: "route", Enabled: []string{guardOne, guardTwo}, Protections: []protection{{
		Name: "Pinned", ID: guardOne, Enabled: true, Requirement: guardTwo,
	}}}
	for _, dns := range []bool{false, true} {
		if dns {
			row.DNS, row.Domain, row.DestPort = true, "service.example", 53
		}
		s := failureScenario{Expected: guardTwo}
		if got := simulatedReplay(t, p, links, s, row); got.Expectation != "met" ||
			got.Proposed["outcome"].(*simulatedOutcome).Route != guardTwo {
			t.Fatal(got)
		}
		s.Down = []string{guardTwo}
		if got := simulatedReplay(t, p, links, s, row); got.Expectation != "miss" ||
			got.Proposed["outcome"].(*simulatedOutcome).Route == guardOne {
			t.Fatal(got)
		}
	}
}

func TestSimulationPrivateOutageLeavesMagicDNSAndRealRoutesIntact(t *testing.T) {
	r, _ := directFirstRouter(t)
	r.conf.Profile.Rules = nil
	r.conf.Profile.DNSFallback = "direct"
	s := failureScenario{Private: []string{"home"}, DNS: "all", Down: []string{"vpn"}}
	check := func(p packet, scenario failureScenario, want string) {
		t.Helper()
		out, err := r.trace(r.conf, p, scenario)
		if err != nil {
			t.Fatal(err)
		}
		if got := out["outcome"].(simulatedOutcome); got.Route != want {
			t.Fatalf("got %+v, want %s", got, want)
		}
	}
	ip := packet{IP: netip.MustParseAddr("192.168.42.1"), Protocol: "tcp", Port: 443}
	q := packet{Domain: "nas.home.ts.net", Query: true, Port: 53, Protocol: "udp"}
	check(ip, s, "block")
	check(q, s, "home")
	check(q, failureScenario{Down: []string{"home"}}, "block")
	check(ip, failureScenario{}, "home")
	if r.links["vpn"] == nil || r.links["home"] == nil {
		t.Fatal("test removed a live link")
	}
}
