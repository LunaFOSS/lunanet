package main

import (
	"bytes"
	"context"
	"net"
	"net/netip"
	"slices"
	"sync/atomic"
	"testing"
	"time"

	"golang.org/x/net/dns/dnsmessage"
	"lunanet/tailnet"
)

const stateTestVPN = "56781234-1234-1234-1234-123456789abc"

func TestStateConditionsCombineAndValidate(t *testing.T) {
	for _, s := range []stateCondition{
		{BatteryMin: "-1"}, {BatteryMin: "40", BatteryMax: "20"}, {BatteryMax: "101"},
		{Metered: "true"}, {Roaming: "false"}, {ScreenOn: "on"}, {Locked: "nope"}, {Charging: "1"},
		{TunnelState: "up"}, {TunnelID: stateTestVPN}, {TunnelID: "removed", TunnelState: "down"},
		{ObservedApp: "example.player"}, {ObservedPhase: "foreground"},
		{ObservedApp: "?", ObservedPhase: "background"}, {ObservedApp: "example.player", ObservedPhase: "running"},
	} {
		if err := s.compileState(); err == nil {
			t.Fatal("accepted invalid condition", s)
		}
	}
	condition := stateCondition{BatteryMin: "0", BatteryMax: "20", Charging: "no", Locked: "yes", ScreenOn: "yes", Metered: "yes", Roaming: "no"}
	rule1 := rule{stateCondition: condition, Apps: "reader", Name: "Battery saver", Enabled: true, Route: "other", Stop: "miss"}
	pr := profile{Route: "normal", Rules: []rule{rule1, {Enabled: true, Name: "Later", Route: "backup"}}}
	if err := pr.compile(); err != nil {
		t.Fatal(err)
	}
	yes, no, level := true, false, 20
	p := packet{owner: owner{App: "reader", deviceState: deviceState{Charging: &no, Locked: &yes, ScreenOn: &yes, Battery: &level}},
		network: network{Metered: &yes, Roaming: &no}, IP: target.Addr(), Protocol: "tcp", Port: 443}
	decide := func() decision { return pr.decide(p, time.Now(), "") }
	for _, v := range []int{20, 0} {
		level = v
		if d := decide(); d.Route != "other" || d.log.count != 2 {
			t.Fatal("inclusive threshold", d)
		}
	}
	p.Locked = &no
	if d := decide(); d.Route != "normal" || d.log.stop != "miss" {
		t.Fatal("lock independent from screen", d)
	}
	p.Locked = &yes
	p.Metered = nil
	if d := decide(); d.Route != "block" || d.log.stop != "" || d.Reason != "Metering status unavailable" {
		t.Fatal("undetermined reading", d)
	}
	level = 21
	if d := decide(); d.Route != "normal" || d.log.stop != "miss" {
		t.Fatal("known miss must settle a conjunction", d)
	}
	level = 20
	p.App = "other"
	if d := decide(); d.Route != "backup" {
		t.Fatal("unrelated missing reading", d)
	}
}

func TestObservedAppIsIndependentFromOwner(t *testing.T) {
	pr := profile{Route: "vpn", Rules: []rule{{
		Name: "Reader", Enabled: true, Apps: "example.reader", Route: "direct", DNS: "block", Phase: "foreground",
		stateCondition: stateCondition{ObservedApp: "example.player", ObservedPhase: "background"},
	}}}
	if err := pr.compile(); err != nil {
		t.Fatal(err)
	}
	bg := false
	p := packet{owner: owner{App: "example.reader", Background: &bg}, Protocol: "tcp", IP: target.Addr(), Port: 443}
	decide := func() decision { return pr.decide(p, time.Now(), "") }
	p.AppForeground = map[string]bool{"example.other": false}
	if d := decide(); d.Route != "block" || d.Reason != "App activity unavailable" {
		t.Fatal("a missing event cannot establish background activity", d)
	}
	bg = true
	if d := decide(); d.Route != "vpn" {
		t.Fatal("known owner mismatch must settle the rule", d)
	}
	bg = false
	p.AppForeground["example.player"] = true
	if d := decide(); d.Route != "vpn" {
		t.Fatal("wrong observed phase", d)
	}
	p.AppForeground["example.player"] = false
	if d := decide(); d.Route != "direct" {
		t.Fatal("observed pause did not allow direct routing", d)
	}
	p.Query, p.Protocol, p.IP, p.Port = true, "udp", dnsV4, 53
	if d := decide(); d.DNS != "block" {
		t.Fatal("DNS ignored the observed app condition", d)
	}
}

func TestObservedAppChangesRecheckOpenFlows(t *testing.T) {
	pr := profile{Route: "direct", Rules: []rule{{
		Name: "Quiet", Enabled: true, Apps: "example.reader", Route: "block",
		stateCondition: stateCondition{ObservedApp: "example.player", ObservedPhase: "foreground"},
	}}}
	for _, next := range []map[string]bool{{"example.player": true}, nil} {
		r := testRouter(t, pr)
		apps := map[string]bool{"example.player": false}
		r.host = func(_ any, out any) error {
			if d, ok := out.(*deviceState); ok {
				d.AppForeground = apps
			}
			return nil
		}
		r.poll()
		for _, pkg := range []string{"example.reader", "example.other"} {
			p := packet{inspected: true, IP: target.Addr(), Protocol: "tcp", Port: 443,
				owner: owner{App: pkg, deviceState: r.readDevice()}}
			client, server := net.Pipe()
			defer server.Close()
			active := r.stats.start(p, source.Port(), decision{Route: "direct"}).track(client)
			defer active.Close()
		}
		apps = next
		rows := r.poll()["events"].([]map[string]any)
		if len(rows) != 2 {
			t.Fatal(rows)
		}
		for _, row := range rows {
			if (row["status"] == "closed") != (row["app"] == "example.reader") {
				t.Fatal("changing or losing the observation should close only the affected flow", row)
			}
		}
	}
}

func TestDeviceStatusDNSAndWebsite(t *testing.T) {
	r := testRouter(t, profile{Route: "defaultVPN", Rules: []rule{
		{stateCondition: stateCondition{Charging: "no"}, Name: "Reader", Enabled: true, Domains: "reader.example", Route: "selected", DNS: "block"},
	}})
	var attempts []string
	instrumentWebRoutes(r, &attempts)
	r.host = func(in, out any) error {
		var device *deviceState
		switch result := out.(type) {
		case *owner:
			result.App = "reader"
			device = &result.deviceState
		case *deviceState:
			device = result
		default:
			return nil
		}
		charging := false
		device.Charging = &charging
		return nil
	}
	q, _ := dnsQuery(t, "reader.example", dnsmessage.TypeA)
	sock := r.dnsSocket(packet{IP: dnsV4, Protocol: "udp", Port: 53}, source.Port(), nil)
	defer sock.Close()
	sock.SetDeadline(time.Now().Add(2 * time.Second))
	if err := writeFrame(sock, false, q); err != nil {
		t.Fatal(err)
	}
	reply, err := readFrame(sock, false)
	if err != nil || parseDNS(t, reply).RCode != dnsmessage.RCodeRefused {
		t.Fatal("conditional DNS block", err)
	}
	conn, err := r.dialCaptured(t.Context(), "tcp", source, target, nil, websiteClient(logTestHello("reader.example", nil)))
	if err != nil {
		t.Fatal(err)
	}
	conn.Close()
	if !slices.Equal(attempts, []string{"selected"}) {
		t.Fatal("wrong website route", attempts)
	}
	for _, row := range r.stats.poll() {
		if row["details"].(map[string]any)["charging"] != false || row["rule"] != "Reader" {
			t.Fatal("missing state evidence", row)
		}
	}
}

func TestDNSDeviceRecheckWithTailscaleBackup(t *testing.T) {
	wire, q := dnsQuery(t, "reader.example", dnsmessage.TypeA)
	reply := answer(q, nil, dnsmessage.RCodeSuccess)
	for _, current := range []int{40, 10} {
		s := testDNS(t, profile{Route: "block", Rules: []rule{{
			Name: "Reader", Enabled: true, Domains: "reader.example", Route: "direct", Fallback: matchingTail,
			stateCondition: stateCondition{BatteryMin: "20"},
		}}})
		s.r.host = func(in, out any) error {
			if d, ok := out.(*deviceState); ok {
				d.Battery = &current
			}
			return nil
		}
		var sent atomic.Bool
		s.open = func(_ context.Context, _ uint64, id, proto string, _ netip.AddrPort) (net.Conn, error) {
			if id != "direct" {
				t.Fatalf("unexpected resolver route %q", id)
			}
			return dnsPeer(proto, func([]byte) []byte {
				sent.Store(true)
				return reply
			}), nil
		}
		level := 41
		p := packet{IP: dnsV4, Port: 53, Protocol: "udp", owner: owner{deviceState: deviceState{Battery: &level}}}
		got := s.resolve(p, 1234, wire)
		if want := current >= 20; sent.Load() != want || bytes.Equal(got, reply) != want {
			t.Fatalf("battery %d, sent %v, response matched %v", current, sent.Load(), bytes.Equal(got, reply))
		}
	}
}

func TestTunnelConditionEvidenceAndRemoval(t *testing.T) {
	condition := stateCondition{TunnelID: stateTestVPN, TunnelState: "down"}
	rule1 := rule{stateCondition: condition, Name: "Unconfirmed", Enabled: true, Route: "direct"}
	pr := profile{Route: "vpn", Enabled: []string{stateTestVPN}, Rules: []rule{rule1}}
	r := testRouter(t, pr)
	s := settings{Profile: pr, Connections: []connection{{ID: stateTestVPN, Name: "Office", Kind: "wg"}}}
	sample := packet{IP: target.Addr(), Protocol: "tcp", Port: 443}
	check := func(settings settings, down, want string) {
		t.Helper()
		out, err := r.trace(settings, sample, failureScenario{Down: []string{down}})
		if err != nil {
			t.Fatal(err)
		}
		if d := out["decision"].(decision); d.Route != want {
			t.Fatalf("expected %s, got %+v", want, d)
		}
	}
	check(settings{Profile: pr}, "", "block")
	check(s, "", "direct")
	sample.TunnelStates = map[string]bool{stateTestVPN: true}
	check(s, "", "vpn")
	check(s, stateTestVPN, "direct")
	check(settings{Profile: pr}, "", "block")
	sample.Network = "offline"
	check(s, "", "direct")
	sample.Network = ""
	sample.TunnelStates = nil
	path := &testPath{last: time.Now()}
	addTestLink(r, s.Connections[0], path)
	r.poll()
	check(s, "", "vpn")
	check(s, stateTestVPN, "direct")
	path.last = time.Now().Add(-4 * time.Minute)
	r.poll()
	check(s, "", "direct")
	addTestLink(r, connection{ID: "other", Kind: "tail"}, &testPath{status: tailnet.Status{State: "Running"}})
	r.poll()
	check(s, "", "direct")

	row := replaySample()
	plan := previewPlan(t, profile{Route: "vpn"}, pr)
	if result := plan.compare(&row, true); result.Unknown == "" {
		t.Fatal("borrowed today's status", result)
	}
	row.Details = `{"tunnelStates":{"` + stateTestVPN + `":false}}`
	if result := plan.compare(&row, true); result.Proposed["route"] != "direct" {
		t.Fatal("lost evidence", result)
	}
}

func TestStateRecheckAcrossMinuteAndDeviceChanges(t *testing.T) {
	now := time.Now().UTC()
	hours := func(start, end int) string {
		return now.Add(time.Duration(start)*time.Hour).Format("15:04") + "-" + now.Add(time.Duration(end)*time.Hour).Format("15:04")
	}
	pr := profile{Route: "direct", Rules: []rule{
		{Name: "During", Enabled: true, Apps: "scheduled", Route: "block", Hours: hours(-1, 1)},
		{stateCondition: stateCondition{Locked: "yes"}, Name: "Locked", Enabled: true, Apps: "secret", Route: "block"},
	}, Schedules: []schedule{{ID: stateTestVPN, Name: "Later", Windows: []timeWindow{{Days: []int{1, 2, 3, 4, 5, 6, 7}, Hours: hours(2, 3)}}}},
		Interactive: interactiveConfig{Mode: "block", Apps: []string{"granted", "unrelated"}, Grants: []accessGrant{
			{ID: "temporary-window", Action: "allow", accessScope: accessScope{App: "granted", Schedule: stateTestVPN}},
			{ID: "always", Action: "allow", accessScope: accessScope{App: "unrelated"}},
		}}}
	r := testRouter(t, pr)
	var locked atomic.Bool
	r.host = func(in, out any) error {
		if d, ok := out.(*deviceState); ok {
			v := locked.Load()
			d.Locked = &v
		}
		return nil
	}
	r.poll()
	for _, app := range []string{"granted", "scheduled", "secret", "unrelated"} {
		p := packet{inspected: true, IP: target.Addr(), Protocol: "tcp", Port: 443, owner: owner{App: app, deviceState: r.readDevice()}}
		client, server := net.Pipe()
		defer server.Close()
		ev := r.stats.start(p, source.Port(), decision{Route: "direct"})
		active := ev.track(client)
		defer active.Close()
	}
	r.lastMinute.Store(now.Unix()/60 - 1)
	check := func(expected map[string]string) {
		t.Helper()
		rows := r.poll()["events"].([]map[string]any)
		if len(rows) != len(expected) {
			t.Fatal("event count", rows)
		}
		for _, row := range rows {
			if want := expected[row["app"].(string)]; row["status"] != want {
				t.Fatalf("expected %s, got %v", want, row)
			}
		}
	}
	check(map[string]string{"scheduled": "closed", "granted": "closed", "secret": "active", "unrelated": "active"})
	locked.Store(true)
	check(map[string]string{"secret": "closed", "unrelated": "active"})
}

func TestDeviceChangeDuringDialInvalidatesResult(t *testing.T) {
	r := testRouter(t, profile{Route: "vpn", Rules: []rule{{Enabled: true, Route: "block", Name: "Locked", stateCondition: stateCondition{Locked: "yes"}}}})
	locked := false
	r.host = func(_ any, out any) error {
		sample := locked
		switch v := out.(type) {
		case *owner:
			v.Locked = &sample
		case *deviceState:
			v.Locked = &sample
		}
		return nil
	}
	addTestLink(r, connection{ID: "vpn"}, &testPath{dial: func(context.Context) (net.Conn, error) {
		locked = true
		return new(previewWire), nil
	}})
	if c, err := r.dial(t.Context(), "tcp", source, target); err == nil || c != nil {
		t.Fatal("opened despite lock")
	}
	if row := r.stats.poll()[0]; row["status"] != "failed" || row["failure"] == "" {
		t.Fatal(row)
	}
}
