package main

import (
	"encoding/json"
	"net/netip"
	"slices"
	"strings"
	"testing"
	"time"
)

func homePolicy() profile {
	return profile{ID: "test", Route: "vpn", TrustedNetworks: []trustedNetwork{
		{ID: guardOne, Fingerprint: strings.Repeat("1", 64)},
		{ID: guardTwo, Fingerprint: strings.Repeat("2", 64)},
	}}
}

func TestTrustedNetworkRulesGroupsAndStops(t *testing.T) {
	pr := homePolicy()
	pr.NetworkGroups = []networkGroup{{ID: sharedTargetID, Name: "Family", SSIDs: []string{"Kitchen"}, TrustedNetworks: []string{guardOne, guardTwo}}}
	pr.Rules = []rule{
		{Name: "Home", Enabled: true, TrustedNetwork: guardOne, Apps: "browser", Domains: "test.example", Route: "direct", Stop: "miss"},
		{Name: "Remote", Enabled: true, TrustedNetwork: guardOne, ExceptTrustedNetwork: true, Apps: "remote", Route: "direct"},
		{Name: "Shared", Enabled: true, NetworkGroup: sharedTargetID, Apps: "media", Route: "direct"},
		{Name: "Away", Enabled: true, NetworkGroup: sharedTargetID, ExceptNetworkGroup: true, Apps: "away", Route: "direct"},
		{Name: "Both", Enabled: true, NetworkGroup: sharedTargetID, TrustedNetwork: guardOne, ExceptTrustedNetwork: true, SSID: "Kitchen", Apps: "both", Route: "direct"},
	}
	if err := pr.compile(); err != nil {
		t.Fatal(err)
	}
	for _, tc := range []struct{ app, ssid, one, two, want string }{
		{"browser", "Family", "match", "away", "direct"},
		{"browser", "Family", "away", "away", "vpn"},
		{"browser", "Family", "unknown", "away", "block"},
		{"remote", "Family", "away", "away", "direct"},
		{"remote", "Family", "", "match", "block"},
		{"media", "Kitchen", "unknown", "unknown", "direct"},
		{"media", "Lab", "unknown", "match", "direct"},
		{"media", "Lab", "unknown", "away", "block"},
		{"away", "Lab", "unknown", "away", "block"},
		{"away", "Lab", "away", "away", "direct"},
		{"both", "Lab", "unknown", "away", "vpn"},
		{"both", "Kitchen", "unknown", "away", "block"},
		{"both", "Kitchen", "away", "away", "direct"},
		{"unrelated", "Lab", "unknown", "unknown", "vpn"},
	} {
		pkt := packet{IP: target.Addr(), Port: 443, Protocol: "tcp", owner: owner{App: tc.app}, Domain: "test.example",
			network: network{Network: "wifi", SSID: tc.ssid, Trusted: map[string]string{guardOne: tc.one, guardTwo: tc.two}}}
		for _, dns := range []bool{false, true} {
			if dns {
				pkt.IP, pkt.Query, pkt.Port, pkt.Protocol = dnsV4, true, 53, "udp"
			}
			d := pr.decide(pkt, time.Now(), "")
			if d.Route != tc.want || tc.want == "block" && (d.Reason != trustedUnknown || d.log.stop != "") ||
				tc.app == "browser" && (tc.one == "away") != (d.log.stop == "miss") {
				t.Fatalf("case %+v DNS=%v: %+v", tc, dns, d)
			}
		}
	}
}

func TestTrustedNetworkEvidenceUsedForApprovalsAndHistoricalChanges(t *testing.T) {
	pr := homePolicy()
	pr.Interactive = interactiveConfig{Mode: "ask", Grants: []accessGrant{{ID: "1", Action: "allow", accessScope: accessScope{TrustedNetwork: guardOne}}}}
	r := testRouter(t, pr)
	r.conf.Env = network{Network: "wifi", SSID: "Family", Handle: "123", Trusted: map[string]string{guardOne: "match", guardTwo: "away"}}
	row := replaySample()
	row.SSID = r.conf.Env.SSID
	pkt := packet{IP: netip.MustParseAddr(row.IP), owner: owner{App: row.App}, Domain: "test.example", websiteSource: "tls",
		Port: row.DestPort, Protocol: row.Protocol, network: r.conf.Env}
	d := r.choose(pkt)
	if got := r.conf.Profile.previewAccess(pkt, &d, nil); got != "allow" {
		t.Fatal(got)
	}
	metadata, err := json.Marshal(r.startEvent(pkt, 1234, d, d.Route, "").details)
	if err != nil {
		t.Fatal(err)
	}
	row.Details = string(metadata)
	next := pr
	next.Rules = []rule{{Name: "Remote only", Enabled: true, TrustedNetwork: guardTwo, ExceptTrustedNetwork: true, Route: "block"}}
	result := previewPlan(t, pr, next).compare(&row, true)
	if result.Unknown != "" || result.Current["interactive"] != "allow" || result.Proposed["route"] != "block" {
		t.Fatal("saved evidence didn't support a new rule", result)
	}
	next = pr
	next.TrustedNetworks = slices.Clone(pr.TrustedNetworks)
	next.TrustedNetworks[0].Fingerprint = strings.Repeat("3", 64)
	if result := previewPlan(t, pr, next).compare(&row, true); result.Unknown == "" {
		t.Fatal("historical permission inherited another definition", result)
	}
	scenario := failureScenario{Trusted: map[string]string{guardOne: "away"}}
	if result := simulatedReplay(t, pr, nil, scenario, row); result.Unknown != "" || result.Current["interactive"] != "allow" || result.Proposed["interactive"] != "ask" {
		t.Fatal("simulation reused current permission or changed historical evidence", result)
	}
	s := r.conf
	s.Env.Trusted = map[string]string{guardOne: "unknown", guardTwo: "away"}
	if r.conf.keepTemporary(s) {
		t.Fatal("temporary access crossed an unverified network with the same name")
	}
	pkt.network = s.Env
	for _, action := range []string{"allow", "block"} {
		pr.Interactive.Grants[0].Action = action
		if err := pr.compile(); err != nil {
			t.Fatal(err)
		}
		status := pr.previewAccess(pkt, &d, nil)
		if action == "allow" && status != "ask" || action == "block" && status != "block" {
			t.Fatalf("missing trust with %s grant: %s", action, status)
		}
	}
}

func TestTrustedDeviceFallbackRecheckAndTrace(t *testing.T) {
	v := twoPathDevice()
	v.Wifi, v.TrustedNetwork = "", guardOne
	r, lan, tail := pathRouterFor(t, homePolicy(), v)
	r.conf.Env.SSID = "Family"
	r.conf.Env.Trusted = map[string]string{guardOne: "match"}
	dst := netip.AddrPortFrom(v.Virtual, 8096)
	c, err := r.dial(t.Context(), "tcp", source, dst)
	if err != nil || len(lan.destinations) != 1 || len(tail.destinations) != 0 {
		t.Fatal("trusted LAN not used", err)
	}
	defer c.Close()
	p := packet{IP: v.Virtual, Port: 8096, Protocol: "tcp", network: network{Network: "wifi", SSID: "Family"}}
	trace := func(scenario failureScenario) []devicePathTrace {
		t.Helper()
		info, err := r.trace(r.conf, p, scenario)
		if err != nil {
			t.Fatal(err)
		}
		rows := info["devicePaths"].([]devicePathTrace)
		if len(rows) != 2 || rows[0].Route != "lan" || rows[1].Route != guardTwo {
			t.Fatal(rows)
		}
		return rows
	}
	if rows := trace(failureScenario{}); !rows[0].Selected || !rows[1].Backup {
		t.Fatal("live order", rows)
	}
	if rows := trace(failureScenario{Network: "wifi", SSID: "Family"}); rows[0].Issue != trustedUnknown || !rows[1].Selected {
		t.Fatal("same-name network inherited verified trust", rows)
	}
	if rows := trace(failureScenario{Trusted: map[string]string{guardOne: "away"}}); rows[0].Issue != trustedAway || !rows[1].Selected {
		t.Fatal("override did not apply", rows)
	}
	r.conf.Env.Trusted = map[string]string{guardOne: "unknown"}
	r.stats.recheck(r, false)
	assertDeviceClosed(t, c)
	away, err := r.dial(t.Context(), "udp", source, dst)
	if err != nil || len(lan.destinations) != 1 || len(tail.destinations) != 1 {
		t.Fatal("failed to limit LAN after trust lost", err)
	}
	defer away.Close()
	r.conf.Env.Trusted = map[string]string{guardOne: "match"}
	r.conf.Profile.Rules = []rule{{Name: "VPN only", Enabled: true, IPs: v.Virtual.String(), Route: guardTwo}}
	if rows := trace(failureScenario{}); rows[0].Issue != "Device route conflict" || rows[0].Rule != "VPN only" || !rows[1].Selected {
		t.Fatal(rows)
	}
	r.conf.Profile.Rules = nil
	r.conf.Profile.Interactive = interactiveConfig{Mode: "ask", Grants: []accessGrant{{ID: "deny", Action: "block", accessScope: accessScope{IP: v.Paths[0].IP.String()}}}}
	if rows := trace(failureScenario{}); !rows[0].Selected || rows[0].Interactive != "ask" || rows[1].Backup || rows[1].Issue != "Interactive firewall" {
		t.Fatal("denied backup shown as available", rows)
	}
}

func TestTrustedDeviceRequiresFreshVerifiedSocketBinding(t *testing.T) {
	v := twoPathDevice()
	v.Wifi, v.TrustedNetwork = "", guardOne
	pr := homePolicy()
	pr.Devices = []savedDevice{v}
	r := testRouter(t, pr)
	r.conf.Env = network{Network: "wifi", Handle: "123", SSID: "Family", Trusted: map[string]string{guardOne: "match"}}
	var checked bool
	r.host = func(msg, result any) error {
		q := msg.(map[string]any)
		checked = q["op"] == "bindWifi" && q["wifi"] == "" && q["anyWifi"] == false && q["trustedNetwork"] == guardOne &&
			q["fingerprint"] == pr.TrustedNetworks[0].Fingerprint && q["handle"] == "123"
		*result.(*bool) = false
		return nil
	}
	conn, err := r.openSocket(t.Context(), r.epoch, "direct", "udp", netip.MustParseAddrPort("127.0.0.1:8096"), r.conf.Profile.devices.virtual[v.Virtual], socketOrigin{})
	if conn != nil {
		conn.Close()
	}
	if !checked || err == nil {
		t.Fatal("did not require current definition at bind time", err)
	}
}
