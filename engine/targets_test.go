package main

import (
	"context"
	"encoding/json"
	"net"
	"net/netip"
	"testing"
	"time"
)

const sharedTargetID = "01234567-89ab-cdef-0123-456789abcdef"

func TestDestinationGroupValidation(t *testing.T) {
	group := destinationGroup{ID: sharedTargetID, Name: "Work", Domains: "*.private.test"}
	other := group
	other.ID = "01234567-89ab-cdef-0123-456789abcde0"
	for _, groups := range [][]destinationGroup{
		{group, group}, {group, other}, {{ID: group.ID, Name: "Work"}}, {{ID: group.ID, Name: "Work", IPs: "1.2.3.4/33"}},
		{{ID: group.ID, Name: "Work", Domains: "https://example.org"}}, {{ID: "", Name: "Missing", IPs: "local"}},
	} {
		pr := profile{DestinationGroups: groups}
		if pr.compile() == nil {
			t.Errorf("accepted invalid group: %v", groups)
		}
	}
	pr := profile{Rules: []rule{{DestinationGroup: group.ID}}}
	if pr.compile() == nil {
		t.Fatal("accepted broken group reference on a disabled rule")
	}
	pr.DestinationGroups = []destinationGroup{group}
	if err := pr.compile(); err != nil {
		t.Fatal(err)
	}
}

func TestDestinationGroupRulesAndNameInspection(t *testing.T) {
	group := destinationGroup{ID: sharedTargetID, Name: "Work", Domains: "*.private.test,=status.test", IPs: "8.8.8.0/24,2001:4860::1"}
	for _, extra := range []int{0, 8} {
		for _, anyTarget := range []bool{false, true} {
			pr := profile{Route: "base", DestinationGroups: []destinationGroup{group}, Rules: []rule{{
				Name: "Team", Enabled: true, Apps: "browser", DestinationGroup: group.ID, MatchAnyTarget: anyTarget, Route: "vpn", DNS: "vpn",
			}}}
			pr.Rules = append(pr.Rules, make([]rule, extra)...)
			if err := pr.compile(); err != nil {
				t.Fatal(err)
			}
			now := time.Now()
			for _, tc := range []struct {
				app, host, alternate, addr string
				dns, group, inspect        bool
			}{
				{"browser", "", "", "1.1.1.1", false, false, !anyTarget},
				{"other", "foo.private.test", "", "1.1.1.1", false, true, anyTarget},
				{"browser", "private.test", "", "1.1.1.1", false, false, !anyTarget},
				{"browser", "cover.test", "status.test", "1.1.1.1", false, true, !anyTarget},
				{"browser", "foo.status.test", "", "1.1.1.1", false, false, !anyTarget},
				{"browser", "", "", "8.8.8.8", false, true, false},
				{"browser", "", "", "2001:4860::1", false, true, false},
				{"browser", "status.test", "", "10.111.0.2", true, true, false},
				{"browser", "other.test", "", "8.8.8.8", true, false, false},
			} {
				p := packet{owner: owner{App: tc.app}, Domain: tc.host, otherName: tc.alternate, IP: netip.MustParseAddr(tc.addr), Port: 443, Protocol: "tcp", Query: tc.dns}
				if !p.Query && pr.needsWebsite(&p, now) != tc.inspect {
					t.Errorf("wrong inspection for %v OR=%t", tc, anyTarget)
				}
				if pr.groupMatch(group.ID, p) != tc.group {
					t.Errorf("wrong group for %v", tc)
				}
				hit := (p.App == "browser" && tc.group) || (anyTarget && (p.App == "browser" || tc.group))
				d := pr.decideFor(p, now, "", simulate, nil)
				if (d.Route == "vpn") != hit || (d.DNS == "vpn") != hit {
					t.Errorf("wrong decision %v for %+v OR=%t", d, tc, anyTarget)
				}
			}
		}
	}
}

func TestOperatorScope(t *testing.T) {
	for _, r := range []rule{{ASNs: "0", Route: "block"}, {ASNs: "AS4294967296", Route: "block"}, {Operators: "  ", Route: "block"},
		{ASNs: "123", DNS: "direct"}, {Operators: "Example", Route: "block", Resolver: "1.1.1.1"}} {
		if r.compile() == nil {
			t.Errorf("invalid operator rule: %+v", r)
		}
	}
	pr := profile{Route: "base", Fallback: "direct", Rules: []rule{
		{Name: "Other", Enabled: true, ASNs: "99", Route: "block", Stop: "match", Apps: "browser"},
		{Name: "Owner", Enabled: true, ASNs: "AS13335, 200", Operators: "Example Networks, Inc.\nOther", Apps: "browser", Route: "vpn", Network: "wifi", Stop: "miss"},
		{Name: "Unknown", Enabled: true, ASNs: "?", Apps: "browser", Route: "block"},
		{Name: "Next", Enabled: true, Route: "direct"},
	}}
	if err := pr.compile(); err != nil {
		t.Fatal(err)
	}
	for _, tc := range []struct {
		ip, app, network, answer, route string
		calls                           int
		dns                             bool
	}{
		{"1.1.1.1", "browser", "wifi", `{"operator":"EXAMPLE NETWORKS, INC.","asn":"13335"}`, "vpn", 1, false},
		{"1.1.1.1", "browser", "wifi", `{"operator":"Other","asn":"13336"}`, "direct", 1, false},
		{"1.1.1.1", "browser", "mobile", `{"operator":"Other","asn":"200"}`, "base", 1, false},
		{"1.1.1.1", "browser", "mobile", `{"operator":"Elsewhere","asn":"200"}`, "direct", 1, false},
		{"1.1.1.1", "browser", "wifi", `{}`, "block", 1, false},
		{"1.1.1.1", "browser", "wifi", `null`, "block", 1, false},
		{"1.1.1.1", "other", "wifi", "", "direct", 0, false},
		{"1.1.1.1", "browser", "wifi", "", "direct", 0, true},
		{"192.168.1.1", "browser", "wifi", "", "direct", 0, false},
	} {
		calls := 0
		host := func(in, out any) error {
			calls++
			q := in.(map[string]any)
			if len(q) != 2 || q["op"] != "networkOwner" || q["ip"] != tc.ip {
				t.Fatal("unexpected request")
			}
			return json.Unmarshal([]byte(tc.answer), out)
		}
		p := packet{IP: netip.MustParseAddr(tc.ip), owner: owner{App: tc.app}, network: network{Network: tc.network}, Query: tc.dns}
		d := pr.decideFor(p, time.Now(), "", simulate, host)
		if calls != tc.calls || d.Route != tc.route {
			t.Errorf("wrong decision (%d requests): %+v for %+v", calls, d, tc)
		}
		if tc.answer == "null" && (d.Reason != "Network operator data unavailable" || d.Fallback != "") {
			t.Fatal("database failure didn't block safely", d)
		}
	}
}

func TestOperatorDatabaseReplacement(t *testing.T) {
	r := testRouter(t, profile{Route: "vpn", Rules: []rule{{Name: "Deny", Enabled: true, ASNs: "100", Route: "block"}}})
	calls, number := 0, "200"
	r.host = func(input, out any) error {
		if input.(map[string]any)["op"] == "networkOwner" {
			calls++
			return json.Unmarshal([]byte(`{"operator":"Network","asn":"`+number+`"}`), out)
		}
		return nil
	}
	client, peer := net.Pipe()
	defer peer.Close()
	addTestLink(r, connection{ID: "vpn", Kind: "wg"}, &testPath{dial: func(context.Context) (net.Conn, error) { return client, nil }})
	conn, err := r.dial(t.Context(), "tcp", source, netip.MustParseAddrPort("1.1.1.1:443"))
	if err != nil {
		t.Fatal(err)
	}
	defer conn.Close()
	r.stats.recheck(r, false)
	if row := r.stats.poll()[0]; calls != 1 || row["status"] != "active" || row["details"].(map[string]any)["asn"] != "200" {
		t.Fatal("operator record wasn't reused", row)
	}
	number = "100"
	r.operatorChanged()
	if calls != 2 || r.stats.poll()[0]["status"] == "active" {
		t.Fatal("operator changed without recheck")
	}
}

func TestOperatorGroupReplay(t *testing.T) {
	ruleSet := []rule{{Name: "Deny", Enabled: true, ASNs: "100", DestinationGroup: sharedTargetID, Route: "block"}}
	saved := profile{Route: "vpn", Rules: ruleSet, DestinationGroups: []destinationGroup{{ID: sharedTargetID, Name: "Work", IPs: "8.8.8.8"}}}
	draft := saved
	draft.DestinationGroups = []destinationGroup{{ID: sharedTargetID, Name: "Work", IPs: "1.1.1.1"}}
	plan := previewPlan(t, saved, draft)
	row := replaySample()
	row.IP = "1.1.1.1"
	if result := plan.compare(&row, true); result.Unknown == "" {
		t.Fatal("missing data treated as known", result)
	}
	row.Operator, row.ASN = "Network", "100"
	if result := plan.compare(&row, true); result.Unknown != "" || result.Proposed["route"] != "block" {
		t.Fatal("missed owner", result)
	}
	row.Details = `{"operator":"Original","asn":"200"}`
	if result := plan.compare(&row, true); result.Unknown != "" || len(result.Changes) != 0 {
		t.Fatal("lost owner at rule check", result)
	}
}
