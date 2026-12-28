package main

import (
	"net/netip"
	"testing"
	"testing/synctest"
	"time"
)

func TestTraceOfflineCountersRespectWindowsAndLivePriority(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		r := new(router)
		threshold := trafficCondition{TrafficMetric: "upload", TrafficLimit: "100", TrafficWindow: "minute", BudgetID: guardOne}
		budget := dataBudget{ID: guardOne, Name: "Shared", Enabled: true, Limit: 100, Period: "day"}
		s := settings{Profile: profile{ID: "shared", Route: "direct", Budgets: []dataBudget{budget}, Rules: []rule{
			{Enabled: true, Name: "Pause", Route: "block", trafficCondition: threshold},
		}}, Env: network{Network: "wifi"}}
		p := packet{IP: target.Addr(), Port: 443, Protocol: "tcp", owner: owner{App: "example.reader"}, network: s.Env}
		check := func(want string, unknown bool) {
			t.Helper()
			result, err := r.trace(s, p, failureScenario{})
			if err != nil {
				t.Fatal(err)
			}
			got := result["outcome"].(simulatedOutcome)
			if got.Route != want || (got.Issue != "") != unknown {
				t.Fatalf("got %+v, want %q, unknown=%v", got, want, unknown)
			}
		}
		check("", true)
		if err := s.Profile.compile(); err != nil {
			t.Fatal(err)
		}
		prior := new(trafficMeter)
		prior.configure(&s, nil, time.Now())
		prior.addSample(p.App, time.Now(), 100, 0, 0)
		prior.budgets[0].total.Used = 100
		cp := prior.drain(time.Now(), true)[s.Profile.ID]
		s.Usage = &cp
		check("block", false)
		p.TrafficValue = "0"
		check("direct", false)
		p.TrafficValue = ""
		check("block", false)
		if r.meter.active.Load() || r.meter.account != nil {
			t.Fatal("test installed the simulated counters")
		}
		r.conf = s
		r.meter.configure(&r.conf, nil, time.Now())
		check("direct", false)
		r.meter.drain(time.Now(), true)
		time.Sleep(time.Minute)
		check("direct", false)
	})
}

func TestTraceLocalAnswerKeepsTrafficAndBudgetOverrides(t *testing.T) {
	s := settings{Profile: profile{Route: "direct", Budgets: []dataBudget{{ID: guardOne, Name: "Limit", Enabled: true, Block: true, Period: "day", Limit: 100}}, Rules: []rule{
		{Name: "Service", Enabled: true, Domains: "=local.example", DNS: localAnswer, Answer: "192.168.0.3"},
		{Name: "Burst", Enabled: true, Ports: "443", Route: "block", trafficCondition: trafficCondition{TrafficMetric: "connections", TrafficWindow: "minute", TrafficLimit: "50"}},
	}}}
	for _, tc := range []struct {
		opens  string
		spent  bool
		reason string
	}{
		{"50", false, "Rule"}, {"49", true, "Data budget"}, {"49", false, "Default"},
	} {
		p := packet{Query: true, Domain: "local.example", Port: 53, Protocol: "udp", TrafficConnections: tc.opens, BudgetSpent: &tc.spent}
		result, err := new(router).trace(s, p, failureScenario{})
		if err != nil {
			t.Fatal(err)
		}
		if result["dnsRoute"] != localAnswer || result["outcome"].(simulatedOutcome).Issue != "" {
			t.Fatalf("local answer blocked: %+v", result)
		}
		next := result["connections"].([]map[string]any)[0]["result"].(map[string]any)
		if d := next["decision"].(decision); d.Reason != tc.reason || next["outcome"].(simulatedOutcome).Issue != "" {
			t.Fatalf("follow-up %s: %+v", tc.reason, next)
		}
	}
}

func TestReplayNeedsBudgetEvidenceOnlyForPossibleTraffic(t *testing.T) {
	row := replaySample()
	cap := dataBudget{ID: guardOne, Name: "Shared", Apps: row.App, Network: "wifi", Route: "direct", Enabled: true, Block: true, Limit: 100, Period: "day"}
	base := profile{Route: "block"}
	draft := profile{Route: "direct", Budgets: []dataBudget{cap}}
	compare := func(wantUnknown bool) {
		t.Helper()
		got := previewPlan(t, base, draft).compare(&row, true)
		if (got.Unknown != "") != wantUnknown || wantUnknown && len(got.Changes) != 0 {
			t.Fatalf("unexpected budget preview %+v", got)
		}
	}
	compare(true)
	row.Network = "mobile"
	compare(false)
	row.Network = "wifi"
	row.App = "example.other"
	compare(false)
	row.App = cap.Apps
	draft.Route = "block"
	compare(false)
	draft.Route = "direct"
	draft.Budgets[0].Block = false
	compare(false)
	draft.Budgets[0].Enabled = false
	draft.Rules = []rule{{Name: "Once spent", Enabled: true, Route: "block", trafficCondition: trafficCondition{BudgetID: guardOne}}}
	compare(false)
	draft.Budgets[0].Enabled = true
	compare(true)
}

func TestReplayBudgetScopeIncludesResolverAndPoolAlternatives(t *testing.T) {
	row := replaySample()
	links := []simulationLink{{ID: guardOne, Kind: "wg", Group: "Travel", DNS: []string{"192.0.2.53"}}, {ID: guardTwo, Kind: "wg", Group: "Travel", DNS: []string{"192.0.2.54"}}}
	policy := profile{Route: "group:Travel", DNS: "direct", Enabled: []string{guardOne, guardTwo},
		Budgets: []dataBudget{{ID: guardOne, Name: "One", Route: guardOne, Network: "metered", Enabled: true, Block: true, Period: "day", Limit: 100}}}
	compare := func(unknown bool) {
		t.Helper()
		got := simulatedReplay(t, policy, links, failureScenario{}, row)
		if (got.Unknown != "") != unknown {
			t.Fatalf("unexpected result %+v", got)
		}
	}
	compare(true)
	row.Details = `{"metered":false}`
	compare(false)
	row.Details = `{"metered":true}`
	policy.Protections = []protection{{ID: guardOne, Name: "Pinned", Enabled: true, Requirement: guardTwo}}
	compare(false)
	policy.Protections = nil
	row.DNS, row.DestPort, row.Domain, row.Protocol = true, 53, "service.example", "udp"
	compare(false)
	policy.DNSFallback = "group:Travel"
	compare(true)
}

func TestTraceUnavailableHardCapDoesNotPredictAllow(t *testing.T) {
	s := settings{Profile: profile{Route: "direct", Budgets: []dataBudget{{ID: guardOne, Name: "Plan", Enabled: true, Block: true, Period: "day", Limit: 10}}}}
	p := packet{IP: netip.MustParseAddr("192.0.2.50"), Port: 443, Protocol: "tcp"}
	check := func(expected string) {
		t.Helper()
		result, err := new(router).trace(s, p, failureScenario{Expected: "direct"})
		if err != nil {
			t.Fatal(err)
		}
		if out := result["outcome"].(simulatedOutcome); out.Expectation != expected {
			t.Fatalf("got %+v, want %s", out, expected)
		}
	}
	check("unknown")
	spent := false
	p.BudgetSpent = &spent
	check("met")
	spent = true
	check("miss")
	s.Profile.Budgets[0].Network = "metered"
	check("unknown")
	unmetered := false
	p.Metered = &unmetered
	check("met")
}
