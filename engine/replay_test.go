package main

import (
	"encoding/json"
	"slices"
	"testing"
	"time"
)

func previewPlan(t *testing.T, current, proposed profile, tails ...string) *replayPlan {
	t.Helper()
	// Use the real JSON boundary so comparisons never share a rule slice.
	var links []simulationLink
	for _, id := range tails {
		links = append(links, simulationLink{ID: id, Kind: "tail"})
	}
	wire, err := json.Marshal(map[string]any{
		"op": "beginReplay", "current": current, "proposed": proposed, "links": links, "proposedLinks": links,
	})
	if err != nil {
		t.Fatal(err)
	}
	var response map[string]string
	if err := json.Unmarshal(request(wire, -1), &response); err != nil || response["id"] == "" {
		t.Fatal("couldn't prepare preview", response, err)
	}
	id := response["id"]
	t.Cleanup(func() { replays.Delete(id) })
	saved, _ := replays.Load(id)
	return saved.(*replayPlan)
}

func replaySample() replayRow {
	return replayRow{Time: time.Date(2026, 1, 1, 5, 0, 0, 0, time.UTC).UnixMilli(),
		IP: "192.0.2.4", App: "example.reader", Protocol: "tcp", DestPort: 443, Network: "wifi"}
}

func TestReplayPriorityAndStops(t *testing.T) {
	row := replaySample()
	split := rule{ID: "split", Name: "Reader", Enabled: true, Apps: row.App, Route: "direct"}
	block := rule{ID: "block", Name: "Reader", Enabled: true, Apps: row.App, IPs: row.IP, Route: "block"}
	policy := func(rules ...rule) profile { return profile{Route: "vpn", Rules: rules} }
	baseline := policy(split)
	plan := previewPlan(t, baseline, policy(split, block))
	result := plan.compare(&row, true)
	if !slices.Equal(result.Changes, []string{"blocked", "rules"}) || result.Current["route"] != "direct" ||
		result.Proposed["rule"] != "#2 · Reader" || !slices.Equal(result.Proposed["matches"].([]string), []string{"#1 · Reader", "#2 · Reader"}) {
		t.Fatalf("later denial or duplicate labels lost: %+v", result)
	}
	split.Stop = "match"
	reordered := previewPlan(t, policy(block, split), policy(split, block))
	summary := reordered.compare(&row, false)
	detail := reordered.compare(&row, true)
	if !slices.Equal(summary.Changes, []string{"allowed", "direct", "rules"}) || !slices.Equal(summary.Changes, detail.Changes) ||
		summary.Proposed != nil || detail.Proposed["stoppedBy"] != "#1 · Reader" || detail.Proposed["stop"] != "match" {
		t.Fatalf("wrong order or stop: %+v", detail)
	}
	split.Ports, split.Stop = "80", "miss"
	detail = previewPlan(t, policy(block), policy(split, block)).compare(&row, true)
	if detail.Proposed["stop"] != "miss" || detail.Proposed["route"] != "vpn" || len(detail.Proposed["matches"].([]string)) != 0 {
		t.Fatalf("condition miss applied an action: %+v", detail)
	}
}

func TestReplayNameEvidence(t *testing.T) {
	row := replaySample()
	row.Domain, row.Visibility = "reader.example", "tls"
	pr := profile{Route: "vpn"}
	draft := profile{Route: "vpn", Rules: []rule{{Name: "Site", Enabled: true, Domains: row.Domain, Route: "work"}}}
	plan := previewPlan(t, pr, draft)
	for _, tc := range []struct{ details, want string }{
		{"", "unknown"},
		{`{"dnsHint":"reader.example","lookupMultiple":true}`, "unknown"},
		{`{"websiteCheckMs":0,"dnsHint":"reader.example","lookupMultiple":true}`, "vpn"},
		{`{"dnsHint":"reader.example"}`, "work"},
		{`{"websiteCheckMs":0,"websiteSource":"tls","policyDomain":"elsewhere.example","dnsHint":"reader.example"}`, "vpn"},
		{`{"websiteCheckMs":1,"websiteSource":"outer","policyDomain":"cover.example","websiteDNS":"reader.example"}`, "work"},
		{`{"websiteCheckMs":1,"websiteSource":"quic","policyDomain":"reader.example"}`, "work"},
		{`{"websiteCheckMs":1,"websiteSource":"http","policyDomain":"reader.example"}`, "work"},
	} {
		row.Details = tc.details
		got := plan.compare(&row, true)
		if tc.want == "unknown" {
			if got.Unknown == "" || len(got.Changes) != 0 || got.Proposed != nil {
				t.Fatalf("late-only evidence treated as fact: %+v", got)
			}
		} else if got.Proposed["route"] != tc.want || got.Unknown != "" {
			t.Fatalf("wrong evidence in %s: %+v", tc.details, got)
		}
	}
	if plan.compare(&row, true).Current["domain"] != "" {
		t.Fatal("a profile without website inspection borrowed a later name")
	}
}

func TestReplayOnlyRequiresRelevantEvidence(t *testing.T) {
	row := replaySample()
	pr := profile{Route: "vpn"}
	check := rule{Name: "Reader", Enabled: true, Apps: row.App, Route: "block", Hours: "00:00-01:00", Phase: "background", SSID: "Office", Expires: row.Time + 1}
	plan := previewPlan(t, pr, profile{Route: "vpn", Rules: []rule{check}})
	if plan.compare(&row, false).Unknown == "" {
		t.Fatal("missing evidence treated as a known miss")
	}
	row.Network = "mobile"
	if plan.compare(&row, false).Unknown != "" {
		t.Fatal("mobile traffic required Wi-Fi evidence")
	}
	row.Network, row.SSID = "wifi", "Office"
	bg := true
	row.Background = &bg
	if plan.compare(&row, false).Unknown == "" {
		t.Fatal("assumed current time zone")
	}
	row.Details = `{"policyOffset":-300}`
	if !slices.Contains(plan.compare(&row, false).Changes, "blocked") {
		t.Fatal("ignored historical local time")
	}
	row.Time++
	if got := plan.compare(&row, false); got.Unknown != "" || len(got.Changes) != 0 {
		t.Fatal("expired policy changed the result")
	}
	row = replaySample()
	stop := rule{Name: "Earlier", Enabled: true, Stop: "match", Route: "default"}
	plan = previewPlan(t, pr, profile{Route: "vpn", Rules: []rule{stop, check}})
	if plan.compare(&row, false).Unknown != "" {
		t.Fatal("a skipped rule required missing input")
	}
	row.App = "other"
	plan = previewPlan(t, pr, profile{Route: "vpn", Rules: []rule{check}})
	if plan.compare(&row, false).Unknown != "" {
		t.Fatal("unrelated app required missing input")
	}
}

func TestReplayDNSAndTailscale(t *testing.T) {
	row := replaySample()
	row.DNS, row.IP, row.DestPort, row.Domain = true, dnsV6.String(), 53, "service.example"
	row.Details = `{"policyTail":""}`
	pr := profile{Route: "vpn", TailRoutes: true, DNS: "route", DNSFallback: "other", Enabled: []string{"tail"}}
	draft := pr
	draft.Rules = []rule{{Name: "DNS", Enabled: true, Domains: row.Domain, DNS: "direct", Resolver: "192.0.2.53#dns.example"},
		{Name: "LAN", Enabled: true, IPs: "local", Route: "block"}}
	plan := previewPlan(t, pr, draft, "tail")
	if got := plan.compare(&row, true); !slices.Contains(got.Changes, "dns") || !slices.Contains(got.Changes, "direct") ||
		got.Proposed["resolver"] != "192.0.2.53#dns.example" || got.Proposed["fallback"] != "other" || got.Proposed["dnsRule"] != "#1 · DNS" {
		t.Fatalf("wrong DNS route: %+v", got)
	}
	row.Details = `{"policyTail":"tail"}`
	if got := plan.compare(&row, true); slices.Contains(got.Changes, "direct") || slices.Contains(got.Changes, "dns") ||
		got.Proposed["magicDNS"] != true || got.Proposed["fallback"] != "" || got.Proposed["route"] != "tail" || got.Proposed["resolver"] != "" {
		t.Fatalf("private name sent to a public resolver: %+v", got)
	}
	row.Details = ""
	if plan.compare(&row, false).Unknown == "" {
		t.Fatal("used live map for absent tailnet evidence")
	}
	row.Details = `{"policyTail":""}`
	draft.NoDirect = true
	plan = previewPlan(t, pr, draft, "tail")
	if got := plan.compare(&row, true); got.Proposed["route"] != "other" || slices.Contains(got.Changes, "direct") {
		t.Fatalf("ignored direct restriction: %+v", got)
	}
	draft.Rules[0].DNS = "block"
	if got := previewPlan(t, pr, draft, "tail").compare(&row, true); !slices.Contains(got.Changes, "blocked") || got.Proposed["fallback"] != "" {
		t.Fatalf("blocked DNS kept backup: %+v", got)
	}
}

func TestReplayFilterReplacementUsesEachVersionsOwnRules(t *testing.T) {
	row := replaySample()
	deny := filterList{Name: "Blocked addresses", Text: row.IP, Enabled: true}
	blocked := profile{Route: "vpn", Lists: []filterList{deny}}
	clear := profile{Route: "vpn", Lists: []filterList{}}
	got := previewPlan(t, blocked, clear).compare(&row, true)
	if !slices.Contains(got.Changes, "allowed") || got.Proposed["list"] != "" || got.Current["list"] != deny.Name {
		t.Fatalf("an explicitly empty selection inherited the earlier list: %+v", got)
	}
	if !slices.Contains(previewPlan(t, clear, blocked).compare(&row, false).Changes, "blocked") {
		t.Fatal("ignored a newly enabled list")
	}
}

func TestReplayIndependentTailnetsAndServerSelection(t *testing.T) {
	row := replaySample()
	before := profile{Route: "group:Office", DNS: "tail", Fallback: "vpn"}
	after := before
	cmd, err := beginReplay(replaySetup{Current: &before, Proposed: &after, Links: []simulationLink{{ID: "tail", Kind: "tail"}}, ChangedRoutes: []string{"group:Office"}})
	if err != nil {
		t.Fatal(err)
	}
	defer replays.Delete(cmd["id"])
	saved, _ := replays.Load(cmd["id"])
	plan := saved.(*replayPlan)
	if got := plan.compare(&row, false); !slices.Equal(got.Changes, []string{"route"}) {
		t.Fatalf("same route name hid a different server selection: %+v", got)
	}
	row.DNS, row.IP, row.DestPort, row.Domain = true, dnsV4.String(), 53, "service.example"
	got := plan.compare(&row, true)
	if !slices.Equal(got.Changes, []string{"dns"}) || got.Current["magicDNS"] != true || got.Proposed["magicDNS"] != false {
		t.Fatalf("MagicDNS identity carried across versions: %+v", got)
	}
}

func TestReplayEnablingAutomaticRoutesNeedsHistoricalEvidence(t *testing.T) {
	row := replaySample()
	row.IP, row.Reason = "192.168.1.42", "Default"
	before := profile{Route: "direct", Enabled: []string{"home"}}
	after := before
	after.TailRoutes = true
	plan := previewPlan(t, before, after, "home")
	if got := plan.compare(&row, false); got.Unknown != unknownTail {
		t.Fatalf("assumed private destination had no route: %+v", got)
	}
	row.Details = `{"policyTail":"home"}`
	if got := plan.compare(&row, true); got.Proposed["route"] != "home" || !slices.Equal(got.Changes, []string{"route"}) {
		t.Fatalf("lost recorded private route: %+v", got)
	}
	before = after
	after.Enabled = []string{"home", "work"}
	plan = previewPlan(t, before, after, "home", "work")
	if got := plan.compare(&row, false); got.Unknown != unknownTail {
		t.Fatalf("assumed no new overlap with another tailnet: %+v", got)
	}
	after.Rules = []rule{{Name: "Block reader", Enabled: true, Apps: row.App, Route: "block"}}
	before.Rules = after.Rules
	if got := previewPlan(t, before, after, "home", "work").compare(&row, true); got.Proposed["route"] != "block" {
		t.Fatalf("missing map hid an unconditional block: %+v", got)
	}
}

func TestReplayDefaultBackup(t *testing.T) {
	row := replaySample()
	before := profile{Route: "normal", Rules: []rule{{Enabled: true, Name: "Reader", Route: "first", Fallback: "default"}}}
	after := before
	after.Route = "direct"
	if got := previewPlan(t, before, after).compare(&row, true); !slices.Contains(got.Changes, "direct") ||
		got.Current["fallback"] != "normal" || got.Proposed["fallback"] != "direct" || got.Proposed["defaultBackup"] != true {
		t.Fatal("missed new direct backup", got)
	}
	row.IP = "192.168.42.5"
	after.Enabled, after.TailRoutes = []string{"home"}, true
	if got := previewPlan(t, before, after, "home").compare(&row, true); got.Unknown != unknownTail {
		t.Fatal("pinned primary hid an unknown private backup", got)
	}
}

func TestReplayBackupAndCountry(t *testing.T) {
	row := replaySample()
	row.IP, row.Country = "8.8.8.8", "CA"
	row.Details = `{"country":"US"}`
	pr := profile{Route: "vpn"}
	draft := profile{Route: "vpn", Rules: []rule{{Name: "Backup", Enabled: true, Countries: "US", Route: "vpn", Fallback: "direct"}}}
	plan := previewPlan(t, pr, draft)
	if got := plan.compare(&row, true); !slices.Equal(got.Changes, []string{"route", "direct", "rules"}) || got.Proposed["country"] != "US" {
		t.Fatalf("lost country or backup: %+v", got)
	}
	row.Details = ""
	if got := plan.compare(&row, false); len(got.Changes) > 0 || got.Unknown != "" {
		t.Fatal("ignored offline country")
	}
	row.Country = ""
	if got := plan.compare(&row, false); got.Unknown == "" || len(got.Changes) > 0 {
		t.Fatal("predicted block on missing database")
	}
}

func TestReplaySessionsAndBadData(t *testing.T) {
	if _, err := beginReplay(replaySetup{Current: &profile{}, Proposed: &profile{Rules: []rule{{Ports: "99999"}}}}); err == nil {
		t.Fatal("invalid draft accepted")
	}
	cmd, err := beginReplay(replaySetup{Current: &profile{Route: "vpn"}, Proposed: &profile{Route: "block"}})
	if err != nil {
		t.Fatal(err)
	}
	id := cmd["id"]
	ok := replaySample()
	bad := ok
	bad.Details = "{"
	out, err := replayBatch(id, []replayRow{bad, ok}, false)
	if err != nil || out["items"][0].Unknown == "" || !slices.Contains(out["items"][1].Changes, "blocked") {
		t.Fatal("bad row tainted valid neighbor")
	}
	wire, _ := json.Marshal(map[string]string{"op": "closeReplay", "id": id})
	request(wire, -1)
	if _, err := replayBatch(id, []replayRow{ok}, true); err == nil {
		t.Fatal("session still accessible after close")
	}
}

func TestReplayRequiredPhaseBeforeWebsiteInspection(t *testing.T) {
	row := replaySample()
	// Enough entries to exercise the domain index instead of a linear scan.
	rules := make([]rule, 10)
	rules[0] = rule{Name: "Office", Enabled: true, Domains: "service.example", Phase: "background", Route: "block"}
	plan := previewPlan(t, profile{Route: "vpn"}, profile{Route: "vpn", Rules: rules})
	if plan.compare(&row, false).Unknown == "" {
		t.Fatal("an unknown app phase suppressed a possible website rule")
	}
	foreground := false
	row.Background = &foreground
	if got := plan.compare(&row, false); got.Unknown != "" || len(got.Changes) > 0 {
		t.Fatal("known phase miss required website evidence")
	}
}

func TestReplayRecordedOpeningFacts(t *testing.T) {
	r := testRouter(t, profile{Name: "Home", Route: "vpn", TailRoutes: true})
	p := packet{IP: target.Addr(), Protocol: "tcp", Port: 443, Domain: "service.example", websiteSource: "outer",
		otherName: "reader.example", network: network{Offset: -300}}
	d := decision{Route: "work", Reason: "Rule", automatic: "tail"}
	event := r.startEvent(p, 1234, d, d.Route, "")
	entry := event.record("closed")
	raw, err := json.Marshal(entry["details"])
	if err != nil {
		t.Fatal(err)
	}
	row := replaySample()
	row.IP, row.Details, row.Domain, row.Visibility = p.IP.String(), string(raw), "late.example", "tls"
	pr := profile{Route: "vpn", TailRoutes: true, Enabled: []string{"tail"}}
	draft := pr
	draft.Rules = []rule{{Name: "Earlier", Enabled: true, Domains: p.otherName, Route: "work", Hours: "00:00-01:00"}}
	got := previewPlan(t, pr, draft, "tail").compare(&row, true)
	if got.Current["route"] != "tail" || got.Proposed["route"] != "work" || got.Proposed["domain"] != p.Domain ||
		got.Proposed["websiteSource"] != "outer" || got.Proposed["otherName"] != p.otherName {
		t.Fatalf("lost evidence from the original event: %+v", got)
	}
}

func TestReplayDNSBackupChangeOnSameRoute(t *testing.T) {
	row := replaySample()
	row.DNS, row.IP, row.DestPort, row.Domain = true, dnsV4.String(), 53, "site.example"
	pr := profile{Route: "direct", DNS: "direct", Resolver: "192.0.2.2#https://dns.test/dns-query", DNSFallback: "direct", BackupResolver: "192.0.2.3#dns.test"}
	draft := pr
	draft.BackupResolver = "192.0.2.3#quic://dns.test"
	got := previewPlan(t, pr, draft).compare(&row, true)
	if !slices.Contains(got.Changes, "dns") || got.Proposed["fallback"] != "direct" || got.Proposed["backupResolver"] != draft.BackupResolver {
		t.Fatalf("same-route backup was lost: %+v", got)
	}
}
