package main

import (
	"context"
	"encoding/json"
	"net"
	"net/netip"
	"slices"
	"testing"
	"time"

	"lunanet/tailnet"
)

func twoPathDevice() savedDevice {
	d := labDevices()[1]
	d.Route, d.Wifi = "lan", "Test network"
	d.Paths = []devicePath{{Route: guardTwo, IP: netip.MustParseAddr("100.64.0.18")}}
	return d
}

func pathRouter(t *testing.T, pr profile) (*router, *deviceTestPath, *deviceTestPath) {
	t.Helper()
	return pathRouterFor(t, pr, twoPathDevice())
}

func pathRouterFor(t *testing.T, pr profile, v savedDevice) (*router, *deviceTestPath, *deviceTestPath) {
	t.Helper()
	pr.Devices = []savedDevice{v}
	r := testRouter(t, pr)
	r.conf.Env = network{Network: "wifi", SSID: v.Wifi, LANRoutes: []netip.Prefix{netip.MustParsePrefix("192.168.1.0/24")}}
	lan, tail := &deviceTestPath{}, &deviceTestPath{}
	// Capture both upstream dials in memory, including the LAN attempt.
	addTestLink(r, connection{ID: "lan"}, &lan.testPath).wire = lan
	tail.status = tailnet.Status{State: "Running", Peers: []tailnet.Peer{{Name: "files.test", IPs: []string{v.Paths[0].IP.String()}}}}
	addTestLink(r, connection{ID: guardTwo, Kind: "tail", Name: "Personal"}, &tail.testPath).node = tail
	r.conf.Profile.Enabled = []string{guardTwo}
	return r, lan, tail
}

func TestDevicePathsUseExactNetworkAndFreshRoute(t *testing.T) {
	v := twoPathDevice()
	r, lan, tail := pathRouter(t, profile{Route: "direct", TailRoutes: true})
	dst := netip.AddrPortFrom(v.Virtual, 8096)
	connect := func(proto, route, real string) net.Conn {
		t.Helper()
		c, err := r.dial(t.Context(), proto, source, dst)
		if err != nil {
			t.Fatal(err)
		}
		for _, row := range r.stats.poll() {
			if row["status"] != "active" || row["route"] != route {
				continue
			}
			info := row["details"].(map[string]any)
			if row["ip"] != v.Virtual.String() || info["deviceIP"] != real || info["deviceRoute"] != route ||
				info["deviceId"] != v.ID || info["devicePathCount"] != 2 || info["devicePathAttempted"] != true {
				t.Fatal("wrong endpoint evidence", row)
			}
			return c
		}
		t.Fatal("missing live device activity", route)
		return nil
	}
	c := connect("tcp", "lan", v.IP.String())
	if !slices.Equal(lan.destinations, []string{"tcp 192.168.1.42:8096"}) || len(tail.destinations) != 0 {
		t.Fatal("raced another path before the LAN failed")
	}
	for i, ssid := range []string{"Other", "", "<unknown ssid>", "test network", v.Wifi} {
		r.conf.Env.SSID = ssid
		if i == 0 {
			r.stats.recheck(r, false)
			assertDeviceClosed(t, c)
		}
		if ssid == v.Wifi {
			r.conf.Env.LANRoutes = nil
		}
		away := connect("udp", guardTwo, v.Paths[0].IP.String())
		away.Close()
		if len(lan.destinations) != 1 || tail.destinations[i] != "udp 100.64.0.18:8096" {
			t.Fatal("unsafe LAN attempt", ssid)
		}
	}
	tail.status.Peers = nil
	if _, err := r.dial(t.Context(), "tcp", source, dst); err == nil || len(lan.destinations) != 1 || len(tail.destinations) != 5 {
		t.Fatal("private address escaped to the default route")
	}
}

func TestDevicePathsRetryTranslatesOnceAndRechecksActualPath(t *testing.T) {
	v := twoPathDevice()
	r, _, tail := pathRouter(t, profile{Route: "direct", Rules: []rule{
		{Name: "Local rule", Enabled: true, IPs: "local", Route: "direct"},
		{Name: "Remote rule", Enabled: true, IPs: v.Paths[0].IP.String(), Route: guardTwo},
	}})
	var tried int
	r.links["lan"].wire = &testPath{dial: func(ctx context.Context) (net.Conn, error) {
		deadline, ok := ctx.Deadline()
		if !ok || time.Until(deadline) > 2*time.Second {
			t.Fatal("unbounded local attempt")
		}
		tried++
		return nil, errOffline
	}}
	c, err := r.dial(t.Context(), "tcp", source, netip.AddrPortFrom(v.Virtual, 8096))
	if err != nil {
		t.Fatal(err)
	}
	defer c.Close()
	row := r.stats.poll()[0]
	info := row["details"].(map[string]any)
	if tried != 1 || !slices.Equal(tail.destinations, []string{"tcp 100.64.0.18:8096"}) || row["rule"] != "Remote rule" ||
		row["route"] != guardTwo || info["requestedRoute"] != "lan" || info["backupUsed"] != true ||
		info["deviceDirectIP"] != v.IP.String() || info["directFailure"] == nil || info["devicePathReason"] != "Local connection failed" ||
		info["deviceIP"] != v.Paths[0].IP.String() || info["deviceServiceId"] != guardTwo || info["attempts"] != 2 {
		t.Fatal("misattributed retry", row)
	}
	r.stats.recheck(r, false)
	if rows := r.stats.poll(); len(rows) != 1 || rows[0]["status"] != "active" {
		t.Fatal("healthy backup closed on recheck", rows)
	}
	tail.status.Peers = nil
	r.stats.recheck(r, false)
	assertDeviceClosed(t, c)
}

func TestDevicePathWifiSelectionAndReplay(t *testing.T) {
	named := twoPathDevice()
	named.OtherWifi = []string{"Study, 2"}
	anyWifi := twoPathDevice()
	anyWifi.Wifi, anyWifi.AnyWifi = "", true
	for _, tc := range []struct {
		name   string
		device savedDevice
		ssid   string
	}{
		{"second name", named, "Study, 2"},
		{"any without location", anyWifi, ""},
		{"any visible name", anyWifi, "Other"},
	} {
		t.Run(tc.name, func(t *testing.T) {
			v := tc.device
			r, lan, tail := pathRouterFor(t, profile{Route: "direct"}, v)
			r.conf.Env.SSID = tc.ssid
			dst := netip.AddrPortFrom(v.Virtual, 8096)
			c, err := r.dial(t.Context(), "tcp", source, dst)
			if err != nil || len(lan.destinations) != 1 || len(tail.destinations) != 0 {
				t.Fatal("preferred Wi-Fi was skipped", err)
			}
			defer c.Close()
			metadata, err := json.Marshal(r.stats.poll()[0]["details"])
			if err != nil {
				t.Fatal(err)
			}
			row := replaySample()
			row.IP, row.DestPort, row.SSID, row.Details = v.Virtual.String(), int(dst.Port()), tc.ssid, string(metadata)
			current := r.conf.Profile
			next := current
			next.Devices = []savedDevice{twoPathDevice()}
			got := previewPlan(t, current, next, guardTwo).compare(&row, true)
			if got.Unknown != "" || got.Current["route"] != "lan" || got.Proposed["route"] != guardTwo {
				t.Fatal("replay ignored Wi-Fi selection", got)
			}
			for _, kind := range []string{"mobile", "ethernet", "wifi"} {
				r.conf.Env.Network = kind
				if kind == "wifi" {
					r.conf.Env.LANRoutes = nil
				}
				away, err := r.dial(t.Context(), "udp", source, dst)
				if err != nil || len(lan.destinations) != 1 {
					t.Fatal("used LAN without matching Wi-Fi and a local route", kind, err)
				}
				away.Close()
			}
		})
	}
}

func TestDeviceWifiBackupKeepsItsOwnScope(t *testing.T) {
	v := twoPathDevice()
	v.OtherWifi = []string{"Study"}
	v.devicePath, v.Paths[0] = v.Paths[0], v.devicePath
	pr := profile{Route: "direct", Devices: []savedDevice{v}}
	r := testRouter(t, pr)
	r.conf.Env = network{Network: "wifi", SSID: "Study", LANRoutes: []netip.Prefix{netip.MustParsePrefix("192.168.1.0/24")}}
	lan := &deviceTestPath{}
	addTestLink(r, connection{ID: "lan"}, &lan.testPath).wire = lan
	dst := netip.AddrPortFrom(v.Virtual, 8096)
	c, err := r.dial(t.Context(), "udp", source, dst)
	if err != nil || len(lan.destinations) != 1 {
		t.Fatal("approved LAN backup unavailable", err)
	}
	defer c.Close()
	// Reordering names does not change a path, but losing the match does.
	next := twoPathDevice()
	next.Wifi, next.OtherWifi = "Study", []string{next.Wifi}
	next.devicePath, next.Paths[0] = next.Paths[0], next.devicePath
	r.conf.Profile.Devices = []savedDevice{next}
	if err := r.conf.Profile.compileDevices(); err != nil {
		t.Fatal(err)
	}
	r.stats.recheck(r, false)
	if rows := r.stats.poll(); len(rows) != 1 || rows[0]["status"] != "active" {
		t.Fatal("reordering Wi-Fi names closed the approved backup")
	}
	r.conf.Env.SSID = "Guest"
	r.stats.recheck(r, false)
	assertDeviceClosed(t, c)
	if _, err := r.dial(t.Context(), "udp", source, dst); err == nil || len(lan.destinations) != 1 {
		t.Fatal("private backup escaped onto another Wi-Fi")
	}
}

func TestDevicePathsEnforceRulesPerEndpoint(t *testing.T) {
	v := twoPathDevice()
	alias, remote := v.Virtual.String(), v.Paths[0].IP.String()
	ruleFor := func(ips, route, backup string) rule {
		return rule{Name: "Service", Enabled: true, IPs: ips, Ports: "8096", Apps: "example.reader", Route: route, Fallback: backup}
	}
	for _, tc := range []struct {
		name       string
		pr         profile
		home, away string
	}{
		{"private only", profile{Route: "block", TailRoutes: true}, guardTwo, guardTwo},
		{"no direct", profile{Route: "direct", NoDirect: true}, guardTwo, guardTwo},
		{"device deny", profile{Route: "direct", Rules: []rule{ruleFor(alias, "block", "")}}, "block", "block"},
		{"pin to LAN", profile{Route: "direct", Rules: []rule{ruleFor(alias, "direct", "")}}, "lan", "block"},
		{"pin to VPN", profile{Route: "direct", Rules: []rule{ruleFor(alias, guardTwo, "")}}, guardTwo, guardTwo},
		{"explicit backup", profile{Route: "direct", Rules: []rule{ruleFor(alias, "direct", guardTwo)}}, "lan", guardTwo},
		{"local service backup", profile{Route: "direct", Rules: []rule{ruleFor(alias, "lan", guardTwo)}}, "lan", guardTwo},
		{"auto backup", profile{Route: "direct", Rules: []rule{ruleFor(alias, "direct", matchingTail)}}, "lan", guardTwo},
		{"local auto backup", profile{Route: "direct", Rules: []rule{ruleFor(alias, "lan", matchingTail)}}, "lan", guardTwo},
		{"remaining device paths", profile{Route: "direct", Rules: []rule{ruleFor(alias, "lan", "default")}}, "lan", guardTwo},
		{"unapproved primary", profile{Route: "direct", Rules: []rule{ruleFor(alias, guardOne, "default")}}, "block", "block"},
		{"foreign network", profile{Route: "direct", Rules: []rule{ruleFor(alias, guardOne, guardTwo)}}, "block", "block"},
		{"real IP denied", profile{Route: "direct", Rules: []rule{ruleFor(remote, "block", "")}}, "lan", "block"},
		{"global restriction", profile{Route: "direct", Protections: []protection{{ID: guardOne, Enabled: true, Name: "VPN only", IPs: alias, Requirement: "vpn"}}}, guardTwo, guardTwo},
		{"filtered alternate", profile{Route: "direct", Lists: []filterList{{Enabled: true, Name: "Restricted", Text: remote}}}, "lan", "block"},
	} {
		t.Run(tc.name, func(t *testing.T) {
			r, _, _ := pathRouter(t, tc.pr)
			p := packet{IP: v.Virtual, Protocol: "tcp", Port: 8096, owner: owner{App: "example.reader"}}
			for i, want := range []string{tc.home, tc.away} {
				if i == 1 {
					r.conf.Env.Network = "mobile"
				}
				p.network = r.conf.Env
				d := r.choose(p)
				if d.Route != want {
					t.Fatalf("expected %s, got %s (%s)", want, d.Route, d.Reason)
				}
				if tc.away == "block" && len(r.attempts(p, d)) > 1 {
					t.Fatal("forbidden backup")
				}
			}
		})
	}
}

func TestDevicePathsTraceAndReplay(t *testing.T) {
	v := twoPathDevice()
	r, _, _ := pathRouter(t, profile{Route: "direct", TailRoutes: true})
	pr := r.conf.Profile
	p := packet{network: r.conf.Env, IP: v.Virtual, Port: 8096, Protocol: "tcp"}
	out, err := r.trace(r.conf, p, failureScenario{Private: []string{guardTwo}})
	if err != nil || !slices.Equal(out["available"].([]string), []string{"lan"}) {
		t.Fatal("withdrawn path in trace", out, err)
	}
	out, err = r.trace(r.conf, p, failureScenario{Network: "mobile"})
	if err != nil || out["deviceIP"] != v.Paths[0].IP.String() || out["devicePathReason"] != "Selected Wi-Fi unavailable" {
		t.Fatal("trace used current LAN on mobile", out, err)
	}
	query := packet{IP: dnsV4, Domain: v.Hostname, Port: 53, Protocol: "udp", Query: true}
	r.conf.Profile.Route = "block"
	if d := r.choose(query); d.DNS != localAnswer || !slices.Equal(d.answers, []netip.Addr{v.Virtual}) {
		t.Fatal("private alias unreachable", d)
	}
	r.conf.Profile.Route = "direct"
	d := r.choose(p)
	metadata, err := json.Marshal(r.startEvent(p, 1234, d, d.Route, d.nextDeviceRoute()).details)
	if err != nil {
		t.Fatal(err)
	}
	row := replaySample()
	row.IP, row.DestPort, row.SSID, row.Details = v.Virtual.String(), p.Port, p.SSID, string(metadata)
	next := pr
	next.NoDirect = true
	got := previewPlan(t, pr, next, guardTwo).compare(&row, true)
	if got.Unknown != "" || got.Current["route"] != "lan" || got.Proposed["route"] != guardTwo || got.Proposed["deviceIP"] != v.Paths[0].IP.String() {
		t.Fatal("replay lost alternate evidence", got)
	}
	changed := twoPathDevice()
	changed.Paths[0].IP = netip.MustParseAddr("100.64.0.19")
	next.Devices = []savedDevice{changed}
	if previewPlan(t, pr, next, guardTwo).compare(&row, true).Unknown == "" {
		t.Fatal("invented reachability of a changed address")
	}
}

func TestDevicePathsRejectUnsafeBindings(t *testing.T) {
	for _, change := range []func(*savedDevice){
		func(v *savedDevice) { v.Wifi = "" },
		func(v *savedDevice) { v.Wifi = "<unknown ssid>" },
		func(v *savedDevice) { v.AnyWifi = true },
		func(v *savedDevice) { v.OtherWifi = []string{v.Wifi} },
		func(v *savedDevice) { v.OtherWifi = []string{"Other", "Other"} },
		func(v *savedDevice) { v.OtherWifi = []string{"<unknown ssid>"} },
		func(v *savedDevice) { v.OtherWifi = []string{"Office\nHome"} },
		func(v *savedDevice) { v.Wifi, v.OtherWifi = "", []string{"Office"} },
		func(v *savedDevice) { v.Paths[0].AnyWifi = true },
		func(v *savedDevice) { v.Paths[0].OtherWifi = []string{"Office"} },
		func(v *savedDevice) { v.Paths[0].Wifi = "Guest" },
		func(v *savedDevice) { v.Paths[0].IP = netip.MustParseAddr("203.0.113.44") },
		func(v *savedDevice) { v.Paths[0].IP = netip.MustParseAddr("fd00::1") },
		func(v *savedDevice) { v.Paths = append(v.Paths, v.Paths[0]) },
	} {
		v := twoPathDevice()
		change(&v)
		pr := profile{Route: "direct", Devices: []savedDevice{v}}
		if pr.compile() == nil {
			t.Fatal("unsafe binding accepted", v)
		}
	}
}

func TestDevicePathsInteractiveDenyAppliesToRetry(t *testing.T) {
	v := twoPathDevice()
	cfg := profile{Route: "direct", DestinationGroups: []destinationGroup{
		{ID: guardOne, Name: "Remote", IPs: v.Paths[0].IP.String()},
	}, Interactive: interactiveConfig{Mode: "ask", Grants: []accessGrant{
		{ID: guardOne, Action: "allow", accessScope: accessScope{IP: v.IP.String()}},
		{ID: guardTwo, Action: "block", accessScope: accessScope{DestinationGroup: guardOne}},
	}}}
	r, _, tail := pathRouter(t, cfg)
	r.links["lan"].wire = &testPath{}
	ctx, cancel := context.WithTimeout(t.Context(), time.Second)
	defer cancel()
	if _, err := r.dial(ctx, "tcp", source, netip.AddrPortFrom(v.Virtual, 8096)); err == nil {
		t.Fatal("denied VPN opened")
	}
	row := r.stats.poll()[0]
	info := row["details"].(map[string]any)
	if len(tail.destinations) != 0 || row["status"] != "blocked" || info["interactive"] != "saved" ||
		info["devicePathAttempted"] != false || info["attempts"] != 1 {
		t.Fatal("retry inherited LAN permission", row)
	}
}

func TestDevicePathsThirdChoiceAndRawActivity(t *testing.T) {
	v := twoPathDevice()
	v.Paths = append(v.Paths, devicePath{Route: guardOne, IP: netip.MustParseAddr("10.9.0.7")})
	r := testRouter(t, profile{Route: "direct", Devices: []savedDevice{v}})
	wg := &deviceTestPath{}
	addTestLink(r, connection{ID: guardOne, Kind: "wg", Name: "Private VPN"}, &wg.testPath).wire = wg
	r.conf.Env = network{Network: "wifi", SSID: "Guest", LANRoutes: []netip.Prefix{netip.MustParsePrefix("192.168.1.0/24")}}
	c, err := r.dial(t.Context(), "tcp", source, netip.AddrPortFrom(v.Virtual, 8096))
	if err != nil {
		t.Fatal(err)
	}
	defer c.Close()
	event := r.stats.poll()[0]
	info := event["details"].(map[string]any)
	if !slices.Equal(wg.destinations, []string{"tcp 10.9.0.7:8096"}) || info["devicePathCount"] != 3 ||
		info["deviceRoute"] != guardOne || info["devicePaths"].([]devicePathFact)[2].Name != "Private VPN" {
		t.Fatal("third path not recorded", event)
	}
	ev := r.stats.start(packet{network: r.conf.Env, IP: v.IP}, 1234, decision{Route: "direct"})
	r.noteEndpoint(ev, "direct")
	if ev.details["deviceId"] != nil {
		t.Fatal("associated an unrelated LAN device")
	}
	ev.p.SSID = v.Wifi
	r.noteEndpoint(ev, "direct")
	if ev.details["deviceId"] != v.ID {
		t.Fatal("local traffic was not attributed")
	}
}

func TestDevicePathsRefuseUnboundWifiSocket(t *testing.T) {
	r := testRouter(t, profile{Route: "direct"})
	named, anyWifi := twoPathDevice(), twoPathDevice()
	named.OtherWifi = []string{"Office"}
	if err := named.compileWifi(true); err != nil {
		t.Fatal(err)
	}
	anyWifi.Wifi, anyWifi.AnyWifi = "", true
	// Refuse the bind before the loopback socket sends any packets.
	for _, tc := range []struct {
		ssid, want string
		device     savedDevice
	}{
		{named.Wifi, named.Wifi, named},
		{"Office", "Office", named},
		{"Office", "", anyWifi},
		{"", "", anyWifi},
	} {
		r.conf.Env = network{Network: "wifi", SSID: tc.ssid, Handle: "123"}
		var checked bool
		r.host = func(msg, result any) error {
			q := msg.(map[string]any)
			checked = q["op"] == "bindWifi" && q["wifi"] == tc.want && q["anyWifi"] == tc.device.AnyWifi &&
				q["handle"] == "123" && q["ip"] == "127.0.0.1"
			*result.(*bool) = false
			return nil
		}
		conn, err := r.openSocket(t.Context(), r.epoch, "direct", "udp", netip.MustParseAddrPort("127.0.0.1:8096"), &tc.device, socketOrigin{})
		if conn != nil {
			conn.Close()
		}
		if err == nil || !checked {
			t.Fatal("Wi-Fi socket didn't require a successful bind to the selected network", tc, err)
		}
	}
}
