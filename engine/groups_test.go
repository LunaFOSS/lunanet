package main

import (
	"encoding/json"
	"slices"
	"testing"
	"time"
)

func sharedPolicy() profile {
	return profile{
		ID: "shared", Route: "vpn",
		AppGroups:     []appGroup{{ID: sharedTargetID, Name: "Readers", Apps: "example.reader, browser"}},
		NetworkGroups: []networkGroup{{ID: sharedTargetID, Name: "Home", SSIDs: []string{"Home", "A, B"}}},
		ServiceGroups: []serviceGroup{{ID: sharedTargetID, Name: "Web", Services: []service{
			{Protocol: "tcp", Ports: "443,1000-1010,999-1005, 444"}, {Protocol: "udp", Ports: "53"}, {Ports: "80"},
		}}},
		Schedules: []schedule{{ID: sharedTargetID, Name: "Evening", Windows: []timeWindow{
			{Days: []int{7, 3}, Hours: "21:00-01:00"}, {Days: []int{5}},
		}}},
	}
}

func TestSharedGroupValidation(t *testing.T) {
	for _, mutate := range []func(*profile){
		func(p *profile) { p.AppGroups[0].Apps = ", " },
		func(p *profile) { p.AppGroups[0].Name = " " },
		func(p *profile) { p.AppGroups = append(p.AppGroups, p.AppGroups[0]) },
		func(p *profile) { p.NetworkGroups[0].SSIDs = nil },
		func(p *profile) { p.NetworkGroups[0].SSIDs = []string{"Home", ""} },
		func(p *profile) { p.NetworkGroups[0].SSIDs = []string{"Home", "Home"} },
		func(p *profile) { p.NetworkGroups[0].ID = "invalid" },
		func(p *profile) { p.ServiceGroups[0].Services = nil },
		func(p *profile) { p.ServiceGroups[0].Services = []service{{}} },
		func(p *profile) { p.ServiceGroups[0].Services = []service{{Protocol: "sctp", Ports: "443"}} },
		func(p *profile) { p.ServiceGroups[0].Services = []service{{Ports: "65536"}} },
		func(p *profile) { p.ServiceGroups[0].Services = []service{{Ports: "9-8"}} },
		func(p *profile) { p.Schedules[0].Windows = nil },
		func(p *profile) { p.Schedules[0].Windows[0].Days = []int{0} },
		func(p *profile) { p.Schedules[0].Windows[0].Days = nil },
		func(p *profile) { p.Schedules[0].Windows[0].Hours = "07:00-07:00" },
		func(p *profile) { p.Schedules[0].Windows[0].Hours = "07:00-24:00" },
		func(p *profile) { p.Schedules[0].Windows[0].Hours = "7:00-08:00" },
		func(p *profile) { p.Interactive.AppGroup = "missing" },
	} {
		p := sharedPolicy()
		mutate(&p)
		if p.compile() == nil {
			t.Fatal("invalid group accepted", p)
		}
	}
	for _, r := range []rule{
		{AppGroup: "missing"}, {NetworkGroup: "missing"}, {ServiceGroup: "missing"},
		{Schedule: "missing"}, {ExceptNetworkGroup: true},
		{NetworkGroup: sharedTargetID, SSID: "Unknown"},
		{NetworkGroup: sharedTargetID, SSID: "Home", ExceptNetworkGroup: true},
	} {
		p := sharedPolicy()
		p.Rules = []rule{r}
		if p.compile() == nil {
			t.Fatal("accepted missing group on disabled rule", r)
		}
	}
	for _, s := range []accessScope{
		{AppGroup: "missing"}, {NetworkGroup: "missing"}, {App: "reader", AppGroup: sharedTargetID},
		{App: "reader", ServiceGroup: "missing"}, {App: "reader", Schedule: "missing"},
		{ExceptNetworkGroup: true, App: "reader"}, {NetworkGroup: sharedTargetID, SSID: "Unknown"},
	} {
		p := sharedPolicy()
		p.Interactive.Grants = []accessGrant{{ID: "approval", Action: "allow", accessScope: s}}
		if p.compile() == nil {
			t.Fatal("accepted invalid grant", s)
		}
	}
}

func TestSharedGroupsMatchAppsAndWebsites(t *testing.T) {
	for _, count := range []int{1, 10} {
		p := sharedPolicy()
		p.Rules = make([]rule, count)
		if err := json.Unmarshal([]byte(`{"enabled":true,"appGroup":"`+sharedTargetID+`","apps":"extra","domains":"example.org","dns":"custom","route":"custom"}`), &p.Rules[0]); err != nil {
			t.Fatal(err)
		}
		now := time.Now()
		for _, anyTarget := range []bool{false, true} {
			p.Rules[0].MatchAnyTarget = anyTarget
			if err := p.compile(); err != nil {
				t.Fatal(err)
			}
			for _, app := range []string{"browser", "example.reader", "extra", "other", ""} {
				member := app != "" && app != "other"
				for _, name := range []string{"example.org", "other.org"} {
					pkt := packet{owner: owner{App: app}, Domain: name, Protocol: "tcp", Port: 443}
					if got := p.needsWebsite(&pkt, now); got != (member != anyTarget) {
						t.Errorf("inspection for %q OR=%v: %v", app, anyTarget, got)
					}
					match := member && name == "example.org" || anyTarget && (member || name == "example.org")
					for _, dns := range []bool{false, true} {
						if dns {
							pkt.Query, pkt.IP, pkt.Protocol, pkt.Port = true, dnsV4, "udp", 53
						}
						d := p.decide(pkt, now, "")
						if (d.Route == "custom") != match || (d.DNS == "custom") != match {
							t.Errorf("wrong decision for app=%q name=%q OR=%v dns=%v", app, name, anyTarget, dns)
						}
					}
				}
			}
		}
	}
}

func TestSharedGroupConditions(t *testing.T) {
	p := sharedPolicy()
	p.Rules = []rule{{Name: "Route", Enabled: true, AppGroup: sharedTargetID, ServiceGroup: sharedTargetID, NetworkGroup: sharedTargetID, Schedule: sharedTargetID, Route: "direct", Stop: "miss"}, {Enabled: true, Name: "Last", Route: "last"}}
	if err := p.compile(); err != nil {
		t.Fatal(err)
	}
	// 2026-01-05 is Monday. Midnight UTC is 21:00 on Sunday at UTC−03:00.
	monday := time.Date(2026, 1, 5, 0, 0, 0, 0, time.UTC)
	pkt := packet{owner: owner{App: "browser"}, network: network{Offset: -180, Network: "wifi", SSID: "A, B"}, Port: 443, Protocol: "tcp"}
	for _, tc := range []struct {
		minute int
		hit    bool
	}{
		{-1, false}, {0, true}, {179, true}, {180, true}, {239, true}, {240, false}, {3 * 1440, true},
		{4*1440 + 179, false}, {4*1440 + 180, true}, {5*1440 + 179, true}, {5*1440 + 180, false},
	} {
		got := p.decide(pkt, monday.Add(time.Duration(tc.minute)*time.Minute), "")
		if (got.Route == "direct") != tc.hit || (got.log.stop == "miss") == tc.hit {
			t.Errorf("minute %d: %+v", tc.minute, got)
		}
	}
	for _, tc := range []struct {
		protocol string
		port     int
		hit      bool
	}{{"tcp", 443, true}, {"udp", 443, false}, {"tcp", 53, false}, {"udp", 53, true}, {"udp", 80, true}, {"tcp", 80, true}, {"tcp", 999, true}, {"tcp", 1010, true}, {"tcp", 1011, false}} {
		sample := pkt
		sample.Port, sample.Protocol = tc.port, tc.protocol
		if got := p.decide(sample, monday, ""); (got.Route == "direct") != tc.hit {
			t.Errorf("service pair %v: %+v", tc, got)
		}
	}
	for _, except := range []bool{false, true} {
		p.Rules[0].ExceptNetworkGroup = except
		for _, tc := range []struct {
			network, ssid string
			member        bool
		}{{"wifi", "Home", true}, {"wifi", "home", false}, {"mobile", "", false}, {"ethernet", "", false}} {
			sample := pkt
			sample.Network, sample.SSID = tc.network, tc.ssid
			if got := p.decide(sample, monday, ""); (got.Route == "direct") != (tc.member != except) {
				t.Errorf("network %v except=%v: %+v", tc, except, got)
			}
		}
		sample := pkt
		sample.SSID = ""
		if got := p.decide(sample, monday, ""); got.Route != "block" || got.Reason != "Wi-Fi name unavailable" || got.log.stop != "" {
			t.Fatalf("unknown Wi-Fi: %+v", got)
		}
		sample.Port = 123
		if got := p.decide(sample, monday, ""); got.Route != "vpn" || got.log.stop != "miss" {
			t.Fatalf("known miss: %+v", got)
		}
		sample.App = "other"
		if got := p.decide(sample, monday, ""); got.Route != "last" {
			t.Fatalf("unrelated app: %+v", got)
		}
	}
}

func TestSharedGroupFirewallAndReplay(t *testing.T) {
	p := sharedPolicy()
	p.Interactive = interactiveConfig{Mode: "ask", Apps: []string{"explicit"}, AppGroup: sharedTargetID, Watches: []appWatch{{App: "browser", Mode: "off"}}, Grants: []accessGrant{
		{ID: "reader", Action: "allow", accessScope: accessScope{AppGroup: sharedTargetID, ServiceGroup: sharedTargetID, NetworkGroup: sharedTargetID, Schedule: sharedTargetID}},
	}}
	if err := p.compile(); err != nil {
		t.Fatal(err)
	}
	for app, mode := range map[string]string{"browser": "", "explicit": "ask", "example.reader": "ask", "another": ""} {
		if got := p.Interactive.modeFor(app); got != mode {
			t.Fatalf("app %s: %s", app, got)
		}
	}
	row := replaySample()
	row.SSID = "Home"
	row.Details = `{"policyOffset":-300,"websiteCheckMs":0}`
	base := sharedPolicy()
	plan := previewPlan(t, base, p)
	assert := func(want string) {
		t.Helper()
		got := plan.compare(&row, true)
		if want == "unknown" && got.Unknown == "" || want != "unknown" && (got.Unknown != "" || got.Proposed["interactive"] != want) {
			t.Fatalf("wanted %s: %+v", want, got)
		}
	}
	assert("allow") // Thursday at midnight follows Wednesday evening.
	row.SSID = ""
	assert("unknown")
	row.SSID = "Home"
	row.Details = `{"websiteCheckMs":0}`
	assert("unknown")
	row.Protocol = "udp"
	assert("ask") // Neither missing input can affect UDP 443.
	row.Protocol = "tcp"
	row.Details = `{"policyOffset":-240,"websiteCheckMs":0}`
	assert("ask")
	p.Interactive.Grants[0].ExceptNetworkGroup = true
	plan = previewPlan(t, base, p)
	row.Details = `{"policyOffset":-300,"websiteCheckMs":0}`
	assert("ask")
	row.Network, row.SSID = "mobile", ""
	assert("allow")
	row.Network = "wifi"
	assert("unknown")
}

func TestSharedGroupPreviewChangesAndTemporaryGrants(t *testing.T) {
	base, next := sharedPolicy(), sharedPolicy()
	base.Rules = []rule{{Enabled: true, Name: "Deny", AppGroup: sharedTargetID, Schedule: sharedTargetID, Route: "block"}}
	next.Rules = slices.Clone(base.Rules)
	next.AppGroups[0].Apps = "another"
	row := replaySample()
	plan := previewPlan(t, base, next)
	if got := plan.compare(&row, true); got.Unknown == "" {
		t.Fatal("schedule assumed UTC", got)
	}
	row.Details = `{"policyOffset":-300}`
	if got := plan.compare(&row, true); !slices.Contains(got.Changes, "allowed") {
		t.Fatal("missed change of membership", got)
	}
	if (settings{Profile: base}).keepTemporary(settings{Profile: next}) {
		t.Fatal("temporary approvals survived a membership change")
	}
	p := sharedPolicy()
	p.Route = "defaultVPN"
	p.Interactive = interactiveConfig{Mode: "ask", AppGroup: sharedTargetID}
	r := testRouter(t, p)
	var attempts []string
	instrumentWebRoutes(r, &attempts)
	req := openPrompt(t, r, "reader.example")
	prompt := awaitRequests(t, r, 1, 1)[0]
	if err := r.respond(prompt.ID, "allow", 60, &accessScope{AppGroup: sharedTargetID, ServiceGroup: sharedTargetID}); err != nil {
		t.Fatal(err)
	}
	if conn := takeResult(t, req); conn == nil {
		t.Fatal("group grant did not allow pending request")
	} else {
		conn.Close()
	}
	if conn := takeResult(t, openPrompt(t, r, "elsewhere.example")); conn == nil {
		t.Fatal("temporary group did not match again")
	} else {
		conn.Close()
	}
}

func TestWiFiNameOnlyRequiredInsideScope(t *testing.T) {
	for _, kind := range []string{"name", "group", "outside"} {
		p := sharedPolicy()
		item := rule{Name: "Work", Enabled: true, Apps: "browser", Domains: "private.test", Route: "direct", DNS: "direct"}
		g := accessScope{App: "browser", Domain: "private.test"}
		if kind == "name" {
			item.SSID, g.SSID = "Home", "Home"
		} else {
			item.NetworkGroup, g.NetworkGroup = sharedTargetID, sharedTargetID
			item.ExceptNetworkGroup = kind == "outside"
			g.ExceptNetworkGroup = kind == "outside"
		}
		p.Rules = []rule{item}
		if err := p.compile(); err != nil {
			t.Fatal(err)
		}
		row := replaySample()
		row.DNS, row.Domain, row.App, row.IP, row.DestPort, row.Protocol = true, "private.test", "browser", dnsV4.String(), 53, "udp"
		pkt := packet{owner: owner{App: row.App}, network: network{Network: "wifi"}, Domain: row.Domain, IP: dnsV4, Port: 53, Protocol: "udp", Query: true}
		now := time.Now()
		for _, ssid := range []string{"", "<unknown ssid>"} {
			pkt.SSID = ssid
			if got := p.decide(pkt, now, ""); got.Route != "block" || got.Reason != "Wi-Fi name unavailable" {
				t.Errorf("unreadable name in %s: %+v", kind, got)
			}
			pkt.Domain = "other.test"
			if got := p.decide(pkt, now, ""); got.Route != "vpn" {
				t.Errorf("unrelated domain in %s: %+v", kind, got)
			}
			pkt.Domain = row.Domain
		}
		pkt.Network, pkt.SSID = "mobile", "Home"
		if got := p.decide(pkt, now, ""); (got.Route == "direct") != (kind == "outside") {
			t.Errorf("unexpected mobile match in %s: %+v", kind, got)
		}
		if got := previewPlan(t, sharedPolicy(), p).compare(&row, true); got.Unknown == "" {
			t.Errorf("assumed Wi-Fi name during %s replay", kind)
		}
		p.Rules = nil
		p.Interactive = interactiveConfig{Mode: "ask", Grants: []accessGrant{{ID: "g", Action: "allow", accessScope: g}}}
		pkt.Network, pkt.SSID = "wifi", ""
		for _, action := range []string{"allow", "block"} {
			p.Interactive.Grants[0].Action = action
			if err := p.compile(); err != nil {
				t.Fatal(err)
			}
			d := decision{Route: "vpn"}
			got := p.previewAccess(pkt, &d, nil)
			if action == "allow" && got != "ask" || action == "block" && got != "block" {
				t.Errorf("unknown %s was %s for %s", kind, got, action)
			}
			other := pkt
			other.App = "other"
			if p.previewAccess(other, &decision{Route: "vpn"}, nil) != "ask" {
				t.Errorf("%s grant affected unrelated app", kind)
			}
			if got := previewPlan(t, sharedPolicy(), p).compare(&row, true); got.Unknown == "" {
				t.Errorf("assumed Wi-Fi name for %s grant replay", kind)
			}
		}
	}
}
