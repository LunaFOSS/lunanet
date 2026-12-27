package main

import (
	"context"
	"encoding/json"
	"errors"
	"io"
	"net"
	"net/netip"
	"testing"
	"time"

	"golang.org/x/net/dns/dnsmessage"
	"lunanet/tailnet"
	"lunanet/wg"
)

func labDevices() []savedDevice {
	actual := netip.MustParseAddr("192.168.1.42")
	return []savedDevice{
		{ID: guardOne, Name: "Home", Hostname: "nas.home", Virtual: netip.MustParseAddr("198.18.0.1"), devicePath: devicePath{Route: guardOne, IP: actual}},
		{ID: guardTwo, Name: "Work", Hostname: "nas.work", Virtual: netip.MustParseAddr("198.18.0.2"), devicePath: devicePath{Route: guardTwo, IP: actual},
			Services: []deviceService{{ID: guardTwo, Name: "Media", Protocol: "tcp", Port: 8096}}},
	}
}

type deviceTestPath struct {
	testPath
	destinations []string
	servers      []net.Conn
}

func (l *deviceTestPath) Dial(_ context.Context, proto, addr string) (net.Conn, error) {
	l.destinations = append(l.destinations, proto+" "+addr)
	a, b := net.Pipe()
	l.servers = append(l.servers, b)
	return a, nil
}
func (l *deviceTestPath) Close() {
	for _, c := range l.servers {
		c.Close()
	}
}

func addLabNetwork(r *router, device savedDevice, routes ...string) *deviceTestPath {
	path := &deviceTestPath{}
	path.status = tailnet.Status{State: "Running", Peers: []tailnet.Peer{{Name: "router.test", Routes: routes}}}
	link := addTestLink(r, connection{ID: device.Route, Name: device.Name, Kind: "tail"}, &path.testPath)
	link.node = path
	return path
}

func TestVirtualAddressesKeepOverlappingTailnetsSeparate(t *testing.T) {
	devices := labDevices()
	r := testRouter(t, profile{Route: guardOne, Fallback: "direct", DNS: "direct", TailRoutes: true, Devices: devices})
	home := addLabNetwork(r, devices[0], "192.168.1.0/24")
	work := addLabNetwork(r, devices[1], "192.168.1.0/24")
	r.conf.Profile.Enabled = []string{guardOne, guardTwo}
	dest := netip.AddrPortFrom(devices[1].Virtual, 8096)
	query, err := r.dial(t.Context(), "udp", source, netip.AddrPortFrom(dnsV4, 53))
	if err != nil {
		t.Fatal(err)
	}
	defer query.Close()
	query.SetDeadline(time.Now().Add(2 * time.Second))
	wire, _ := dnsQuery(t, "NAS.Work", dnsmessage.TypeA)
	if err = writeFrame(query, false, wire); err != nil {
		t.Fatal(err)
	}
	reply, err := readFrame(query, false)
	if err != nil {
		t.Fatal(err)
	}
	msg := parseDNS(t, reply)
	if len(msg.Answers) != 1 || msg.Answers[0].Body.(*dnsmessage.AResource).A != dest.Addr().As4() {
		t.Fatal("wrong device answer", msg)
	}
	dnsRow := r.stats.poll()[0]
	if dnsRow["route"] != localAnswer || dnsRow["details"].(map[string]any)["deviceId"] != guardTwo {
		t.Fatal("alias DNS was not local", dnsRow)
	}
	r.cache.clear()
	c, err := r.dial(t.Context(), "tcp", source, dest)
	if err != nil {
		t.Fatal(err)
	}
	defer c.Close()
	if len(home.destinations) != 0 || len(work.destinations) != 1 || work.destinations[0] != "tcp 192.168.1.42:8096" {
		t.Fatal("wrong upstream", home.destinations, work.destinations)
	}
	row := r.stats.poll()[0]
	info := row["details"].(map[string]any)
	if row["ip"] != dest.Addr().String() || row["route"] != guardTwo || info["deviceServiceId"] != guardTwo || info["deviceIP"] != "192.168.1.42" || info["viaSubnet"] != "192.168.1.0/24" {
		t.Fatal("missing history evidence", row)
	}
	// A default exit on Work cannot replace a withdrawn subnet.
	work.status.Peers = []tailnet.Peer{{Routes: []string{"0.0.0.0/0", "0.0.0.0/1", "128.0.0.0/1"}}}
	r.stats.recheck(r, false)
	assertDeviceClosed(t, c)
	if _, err = r.dial(t.Context(), "udp", source, dest); err == nil {
		t.Fatal("fell back to a different network")
	}
	if len(home.destinations) != 0 || len(work.destinations) != 1 {
		t.Fatal("attempted an unapproved socket")
	}
	c, err = r.dial(t.Context(), "udp", source, netip.AddrPortFrom(devices[0].Virtual, 8096))
	if err != nil {
		t.Fatal("lost independent Home mapping", err)
	}
	c.Close()
	if len(home.destinations) != 1 || home.destinations[0] != "udp 192.168.1.42:8096" {
		t.Fatal("wrong UDP mapping", home.destinations)
	}
	res, err := r.trace(r.conf, packet{Query: true, Domain: "nas.work", Protocol: "udp", Port: 53}, failureScenario{})
	if err != nil {
		t.Fatal(err)
	}
	follow := res["connections"].([]map[string]any)[0]["result"].(map[string]any)
	if follow["decision"].(decision).Reason != "Device route unavailable" || follow["deviceId"] != guardTwo {
		t.Fatal("preview disagrees with withdrawal", follow)
	}
}

func assertDeviceClosed(t *testing.T, c net.Conn) {
	t.Helper()
	c.SetWriteDeadline(time.Now().Add(time.Second))
	if _, err := c.Write([]byte{0}); !errors.Is(err, io.ErrClosedPipe) && !errors.Is(err, net.ErrClosed) {
		t.Fatal("expected the flow to have closed", err)
	}
}

func TestVirtualDeviceOnPrivateOnlyTailnet(t *testing.T) {
	dev := labDevices()[1]
	r := testRouter(t, profile{Route: "block", TailRoutes: true, Devices: []savedDevice{dev}})
	addLabNetwork(r, dev, "192.168.1.0/24")
	r.conf.Profile.Enabled = []string{dev.Route}
	p := packet{IP: dev.Virtual, Port: 8096, Protocol: "tcp"}
	q := packet{Query: true, IP: dnsV4, Port: 53, Protocol: "udp", Domain: dev.Hostname}
	if d := r.choose(q); d.DNS != localAnswer || d.Route != dev.Route {
		t.Fatal("private lookup blocked", d)
	}
	c, err := r.dial(t.Context(), "tcp", source, netip.AddrPortFrom(p.IP, uint16(p.Port)))
	if err != nil {
		t.Fatal(err)
	}
	defer c.Close()
	// New WG ranges take effect before replacement links can start.
	r.startingWG = []*link{{deviceRoutes: []netip.Prefix{virtualV4}}}
	r.stats.recheck(r, false)
	assertDeviceClosed(t, c)
	if d := r.choose(p); d.Route != "block" || d.Reason != "Virtual address conflict" {
		t.Fatal("accepted a new flow during replacement", d)
	}
	r.startingWG = nil
	r.conf.Profile.TailRoutes = false
	if r.choose(q).Route != "block" || r.choose(p).Route != "block" {
		t.Fatal("saved address overrode default denial without automatic routing")
	}
}

func TestVirtualReverseLookupNeverLeavesPhone(t *testing.T) {
	dev := labDevices()[1]
	for _, retired := range []bool{false, true} {
		pr := profile{Route: "direct"}
		if retired {
			pr.RetiredVirtual = []netip.Addr{dev.Virtual}
		} else {
			pr.Devices = []savedDevice{dev}
		}
		s := testDNS(t, pr)
		wire, _ := dnsQuery(t, "2.0.18.198.in-addr.arpa", dnsmessage.TypePTR)
		msg := parseDNS(t, s.resolve(packet{IP: dnsV4, Port: 53, Protocol: "udp"}, 40062, wire))
		if retired {
			if msg.RCode != dnsmessage.RCodeRefused {
				t.Fatal("retired address still resolvable", msg)
			}
		} else if len(msg.Answers) != 1 || msg.Answers[0].Body.(*dnsmessage.PTRResource).PTR.String() != dev.Hostname+"." {
			t.Fatal("missing local reverse lookup", msg)
		}
	}
}

func TestVirtualReplayRequiresSameBinding(t *testing.T) {
	dev := labDevices()[1]
	row := replaySample()
	row.IP = dev.Virtual.String()
	current := profile{Route: "block", TailRoutes: true, Devices: []savedDevice{dev}, Enabled: []string{dev.Route}}
	proposed := current
	proposed.Rules = []rule{{Enabled: true, Name: "Private deny", IPs: dev.IP.String(), Route: "block"}}
	plan := previewPlan(t, current, proposed, dev.Route)
	if got := plan.compare(&row, true); got.Unknown == "" {
		t.Fatal("invented device availability", got)
	}
	facts, _ := json.Marshal(map[string]string{"deviceId": dev.ID, "deviceRoute": dev.Route, "deviceIP": dev.IP.String(), "devicePath": "available"})
	row.Details = string(facts)
	if got := plan.compare(&row, true); got.Unknown != "" || got.Current["route"] != dev.Route || got.Proposed["route"] != "block" {
		t.Fatal("did not reapply new rules to the mapped address", got)
	}
}

func TestVirtualPoliciesUseBothAddresses(t *testing.T) {
	dev := labDevices()[1]
	p := packet{IP: dev.Virtual, Protocol: "tcp", Port: 8096}
	for _, target := range []string{dev.IP.String(), dev.Virtual.String(), "192.168.1.0/24", "local", "198.18.0.0/16"} {
		rules := make([]rule, 9)
		rules[0] = rule{Name: "Service", Enabled: true, IPs: target, Ports: "8096", Route: "block"}
		pr := profile{Route: "direct", Rules: rules, Devices: []savedDevice{dev}}
		if err := pr.compile(); err != nil {
			t.Fatal(err)
		}
		if d := pr.decide(p, time.Now(), ""); d.Route != "block" || d.Rule != "Service" {
			t.Fatal("IP block missed", target, d)
		}
	}
	for _, pr := range []profile{
		{Route: "block"},
		{Route: "direct", Rules: []rule{{Enabled: true, Route: guardOne}}},
		{Route: guardOne, Protections: []protection{{ID: guardOne, Enabled: true, Name: "No NAS", IPs: dev.IP.String(), Requirement: "block"}}},
		{Route: "direct", Lists: []filterList{{Enabled: true, Name: "Home", Text: dev.IP.String()}}},
		{Route: guardTwo, DestinationGroups: []destinationGroup{{ID: guardOne, Name: "Devices", IPs: dev.IP.String()}}, Rules: []rule{{Enabled: true, DestinationGroup: guardOne, Route: "block"}}},
	} {
		pr.Devices = []savedDevice{dev}
		if err := pr.compile(); err != nil {
			t.Fatal(err)
		}
		if d := pr.decide(p, time.Now(), ""); d.Route != "block" || d.Fallback != "" {
			t.Fatal("unexpected permission", d)
		}
	}
	pr := profile{Route: "direct", Devices: []savedDevice{dev}, Interactive: interactiveConfig{Mode: "ask", Grants: []accessGrant{
		{ID: guardOne, Action: "block", accessScope: accessScope{IP: dev.IP.String()}},
	}}}
	if err := pr.compile(); err != nil {
		t.Fatal(err)
	}
	d := pr.decide(p, time.Now(), "")
	if pr.previewAccess(p, &d, nil) != "block" {
		t.Fatal("interactive IP denial missed")
	}
}

func TestMappedIPv6AndAddressConflicts(t *testing.T) {
	dev := labDevices()[0]
	dev.IP = netip.MustParseAddr("fd00:1::4")
	dev.Virtual = netip.MustParseAddr("fd91:7573:2::4")
	r := testRouter(t, profile{Route: "direct", Fallback: "direct", Devices: []savedDevice{dev}})
	path := &deviceTestPath{}
	l := addTestLink(r, connection{ID: dev.Route, Kind: "wg"}, &path.testPath)
	l.wire = path
	l.conf.Peers = []wg.Peer{{}}
	l.deviceRoutes = []netip.Prefix{netip.MustParsePrefix("::/0")}
	c, err := r.dial(t.Context(), "udp", source, netip.AddrPortFrom(dev.Virtual, 123))
	if err != nil {
		t.Fatal(err)
	}
	c.Close()
	if path.destinations[0] != "udp [fd00:1::4]:123" {
		t.Fatal("wrong IPv6 translation")
	}
	p := packet{IP: dev.Virtual, Port: 123, Protocol: "udp"}
	check := func(want string) {
		t.Helper()
		if d := r.choose(p); d.Route != "block" || d.Reason != want || d.Fallback != "" {
			t.Fatal(want, d)
		}
	}
	r.conf.Env.LANRoutes = []netip.Prefix{netip.MustParsePrefix("fd91:7573:2::/64")}
	check("Virtual address conflict")
	r.conf.Env.LANRoutes = nil
	l.deviceRoutes = []netip.Prefix{netip.MustParsePrefix("fd00:2::/64")}
	check("Device route unavailable")
	l.deviceRoutes = []netip.Prefix{netip.MustParsePrefix("fd91:7573:2::/96")}
	check("Virtual address conflict")
	r.conf.Profile = profile{Route: "direct", RetiredVirtual: []netip.Addr{dev.Virtual}}
	if err := r.conf.Profile.compile(); err != nil {
		t.Fatal(err)
	}
	check("Retired virtual address")
	r.conf.Profile.Devices = []savedDevice{dev}
	if r.conf.Profile.compile() == nil {
		t.Fatal("allowed reuse of a retired address")
	}
}

func TestSavedLANRequiresCurrentSubnetAndPermission(t *testing.T) {
	device := labDevices()[0]
	device.Route = "lan"
	r := testRouter(t, profile{Route: "vpn", Devices: []savedDevice{device}})
	p := packet{IP: device.Virtual, Port: 80, Protocol: "tcp"}
	for _, table := range [][]netip.Prefix{nil, {}, {netip.MustParsePrefix("0.0.0.0/0"), netip.MustParsePrefix("192.168.2.0/24")}} {
		r.conf.Env.LANRoutes = table
		if d := r.choose(p); d.Route != "block" {
			t.Fatal("assumed LAN reachability", d)
		}
	}
	r.conf.Env.LANRoutes = []netip.Prefix{netip.MustParsePrefix("192.168.1.0/24")}
	d := r.choose(p)
	if d.Route != "lan" || len(r.attempts(p, d)) != 1 {
		t.Fatal("LAN unreachable", d)
	}
	r.conf.Profile.NoDirect = true
	if r.choose(p).Route != "block" {
		t.Fatal("bypassed direct block")
	}
}
