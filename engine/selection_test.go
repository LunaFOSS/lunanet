package main

import (
	"context"
	"encoding/json"
	"net"
	"net/netip"
	"slices"
	"strconv"
	"testing"
	"time"

	"golang.org/x/net/dns/dnsmessage"
)

func selectionRouter(t *testing.T, stick string) *router {
	t.Helper()
	r := testRouter(t, profile{
		ID: "personal", Route: "provider:Example", Enabled: []string{guardOne, guardTwo},
		ServerSelection: selectionPreferences{Stick: stick, Minutes: 5},
	})
	r.host = func(_ any, out any) error {
		if o, ok := out.(*owner); ok {
			o.App = "example.reader"
		}
		return nil
	}
	for _, id := range r.conf.Profile.Enabled {
		c := connection{ID: id, Kind: "wg", Provider: "Example", Group: "Travel"}
		l := addTestLink(r, c, &testPath{ready: true, dial: func(context.Context) (net.Conn, error) { return new(previewWire), nil }})
		l.conf.DNS = []string{"10.0.0.1"}
	}
	return r
}

func observeTCP(r *router, id string, latency time.Duration) {
	now := time.Now()
	r.links[id].quality.record(now, now.Add(-latency), latency > 0)
}

func TestServerSelectionKeepsFixedDefaultAcrossRuleExceptionsAndFailures(t *testing.T) {
	r := selectionRouter(t, "app")
	r.conf.Profile.Route = guardOne
	r.conf.Profile.Rules = []rule{
		{Enabled: true, Name: "Downloads", Apps: "example.reader", Ports: "8443", Route: "provider:Example"},
		{Enabled: true, Name: "Sync", Apps: "example.reader", Ports: "22", Route: guardTwo},
	}
	if err := r.conf.Profile.compile(); err != nil {
		t.Fatal(err)
	}
	observeTCP(r, guardOne, 90*time.Millisecond)
	observeTCP(r, guardTwo, 10*time.Millisecond)
	var attempts []string
	var offline string
	for id, link := range r.links {
		link.wire.(*testPath).dial = func(context.Context) (net.Conn, error) {
			attempts = append(attempts, id)
			if id == offline {
				return nil, errOffline
			}
			return new(previewWire), nil
		}
	}
	check := func(port uint16, want string) {
		t.Helper()
		attempts = nil
		c, err := r.dial(t.Context(), "tcp", source, netip.AddrPortFrom(target.Addr(), port))
		if c != nil {
			c.Close()
		}
		if !slices.Equal(attempts, []string{want}) || (err != nil) != (want == offline) {
			t.Fatalf("port %d with %q offline: attempted %v, error %v, want only %s", port, offline, attempts, err, want)
		}
	}
	// A successful provider choice for this app must stay scoped to that route.
	check(8443, guardTwo)
	check(443, guardOne)
	offline = guardOne
	for range 3 {
		check(443, guardOne)
	}
	check(22, guardTwo)
	offline = ""
	check(443, guardOne)
}

func TestServerSelectionTraceAndSuccessfulRetry(t *testing.T) {
	r := selectionRouter(t, "app")
	p := packet{owner: owner{App: "example.reader"}, IP: target.Addr(), Protocol: "tcp", Port: 443}
	observeTCP(r, guardOne, 90*time.Millisecond)
	observeTCP(r, guardTwo, 10*time.Millisecond)
	trace := func(id, reason string) {
		t.Helper()
		result, err := r.trace(r.conf, p, failureScenario{})
		if err != nil {
			t.Fatal(err)
		}
		out := result["outcome"].(simulatedOutcome)
		choice, ok := result["serverChoice"].(*serverChoice)
		if out.Route != id || out.Backup || !ok || choice.Reason != reason {
			t.Fatalf("trace got %+v (%+v)", out, choice)
		}
	}
	trace(guardTwo, "performance")
	if len(r.assignments.index) != 0 {
		t.Fatal("preview assigned a server")
	}
	r.links[guardTwo].wire.(*testPath).dial = nil
	c, err := r.dial(t.Context(), "tcp", source, target)
	if err != nil {
		t.Fatal(err)
	}
	defer c.Close()
	event := r.stats.poll()[0]
	info := event["details"].(map[string]any)
	if event["route"] != guardOne || info["attempts"] != 2 || info["backupUsed"] != nil {
		t.Fatalf("pool retry confused with a backup: %v", event)
	}
	encoded, err := json.Marshal(info["serverChoice"])
	var saved map[string]any
	if err != nil || json.Unmarshal(encoded, &saved) != nil || saved["strategy"] != "balanced" ||
		saved["reason"] != "retry" || saved["stick"] != "app" || saved["pool"] != "provider:Example" ||
		saved["quality"].(map[string]any)["LatencyMs"] != float64(90) {
		t.Fatalf("missing evidence from before successful retry: %s", encoded)
	}
	for range 15 {
		observeTCP(r, guardTwo, time.Millisecond)
	}
	trace(guardOne, "stable")
	other := p
	other.App = "example.other"
	if r.attempts(other, r.choose(other))[0].id != guardTwo || r.attempts(p, decision{Route: "group:Travel"})[0].id != guardTwo {
		t.Fatal("assignment crossed apps or pools")
	}
	for range 2 {
		observeTCP(r, guardOne, 0)
	}
	trace(guardTwo, "unavailable")
	r.stats.recheck(r, false)
	if r.stats.poll()[0]["status"] != "active" {
		t.Fatal("ranking change closed an established connection")
	}
}

func TestServerSelectionDNSFollowsPoolWithoutOverridingResolverPolicy(t *testing.T) {
	r := selectionRouter(t, "appDestination")
	r.conf.Profile.DNSFallback = "direct"
	r.links[guardOne].conf.DNS = []string{"10.0.0.1", "10.0.0.2"}
	r.links[guardTwo].conf.DNS = []string{"10.0.0.3"}
	question, q := dnsQuery(t, "files.example", dnsmessage.TypeA)
	p := packet{owner: owner{App: "example.reader"}, IP: dnsV4, Protocol: "udp", Port: 53}
	var sent []string
	s := dnsSession{ctx: t.Context(), epoch: r.epoch, r: r, open: func(_ context.Context, _ uint64, id, proto string, dst netip.AddrPort) (net.Conn, error) {
		sent = append(sent, dst.Addr().String())
		if id != guardTwo {
			return nil, errOffline
		}
		return dnsPeer(proto, func([]byte) []byte { return addressAnswer(q, []netip.Addr{target.Addr()}) }), nil
	}}
	if reply := parseDNS(t, s.resolve(p, source.Port(), question)); len(reply.Answers) != 1 || !slices.Equal(sent, []string{"10.0.0.1", "10.0.0.2", "10.0.0.3"}) {
		t.Fatalf("resolver order %v, answers %v", sent, reply.Answers)
	}
	info := r.stats.poll()[0]["details"].(map[string]any)
	if info["serverChoice"].(*serverChoice).Reason != "retry" || info["backupUsed"] != nil {
		t.Fatal("resolver retry failed to preserve pool evidence")
	}
	observeTCP(r, guardOne, 5*time.Millisecond)
	c, err := r.dial(t.Context(), "tcp", source, target)
	if err != nil {
		t.Fatal(err)
	}
	c.Close()
	if r.stats.poll()[0]["route"] != guardTwo {
		t.Fatal("connection did not reuse the server from DNS")
	}
	observeTCP(r, guardTwo, 700*time.Millisecond)
	p.Query, p.Domain = true, "Files.Example."
	if _, _, _, targets := r.protectedDNS(p, &decision{Route: r.conf.Profile.Route, DNS: guardOne}, ""); targets[0].c.ID != guardOne || targets[0].choice != nil {
		t.Fatal("explicit DNS choice changed")
	}
	for _, app := range []string{"", "android", "com.android.resolv", "example.other", "example.reader"} {
		p.App = app
		d := r.choose(p)
		_, _, _, targets := r.protectedDNS(p, &d, "")
		choice := targets[0].choice
		if (targets[0].c.ID == guardTwo) != (app == "example.reader") || choice.UnknownApp != (app == "" || app == "android" || app == "com.android.resolv") {
			t.Fatalf("DNS for %q chose %v via %+v", app, targets[0].c.ID, choice)
		}
	}
}

func TestServerSelectionUDPWaitsForReplyAndRespectsAllowedIPs(t *testing.T) {
	r := selectionRouter(t, "app")
	path := r.links[guardOne].wire.(*testPath)
	a, b := net.Pipe()
	defer b.Close()
	path.dial = func(context.Context) (net.Conn, error) { return a, nil }
	r.links[guardOne].wire = v4Wire{path}
	c, err := r.dial(t.Context(), "udp", source, target)
	if err != nil {
		t.Fatal(err)
	}
	defer c.Close()
	if len(r.assignments.index) != 0 {
		t.Fatal("unanswered datagram assigned a server")
	}
	go b.Write([]byte{1})
	if _, err = c.Read(make([]byte, 1)); err != nil {
		t.Fatal(err)
	}
	p := packet{owner: owner{App: "example.reader"}, IP: target.Addr(), Protocol: "udp"}
	d := r.choose(p)
	if first := r.attempts(p, d)[0]; first.id != guardOne || first.choice.Reason != "stable" {
		t.Fatal("response did not assign a server")
	}
	path.ready = false
	if first := r.attempts(p, d)[0]; first.id != guardTwo {
		t.Fatal("old assignment outranked a confirmed UDP peer")
	}
	path.ready = true
	p.IP = netip.MustParseAddr("2001:db8::1")
	routes := r.attempts(p, d)
	if len(routes) != 1 || routes[0].id != guardTwo {
		t.Fatal("v4-only assignment offered for IPv6")
	}
	r.assignments.record(p, guardTwo, routes[0].choice, time.Now())
	p.IP = target.Addr()
	if first := r.attempts(p, d)[0]; first.id != guardOne {
		t.Fatal("a restricted destination displaced the app's working IPv4 route")
	}
}

func TestServerAssignmentsExpiryRacesAndLimits(t *testing.T) {
	r := selectionRouter(t, "destination")
	now := time.Now()
	p := packet{IP: target.Addr(), Protocol: "tcp", Domain: "ONE.example."}
	key := p.assignmentKey("group:Travel", "destination")
	d := decision{Route: "group:Travel"}
	start := r.attempts(p, d)
	if start[0].choice.Reason != "unmeasured" {
		t.Fatal("invented a measurement")
	}
	r.assignments.record(p, guardOne, start[0].choice, now)
	p.Domain = "one.example"
	p.App = "example.other"
	reuse := r.attempts(p, d)
	if reuse[0].choice.Reason != "stable" {
		t.Fatal("did not share the hostname assignment")
	}
	r.assignments.record(p, guardOne, reuse[0].choice, now.Add(time.Minute))
	r.assignments.record(p, guardTwo, start[1].choice, now.Add(2*time.Minute))
	if first := r.assignments.current(key, now.Add(4*time.Minute)); first.server != guardOne {
		t.Fatal("late concurrent success replaced assignment")
	}
	r.assignments.expire(now.Add(5 * time.Minute))
	if len(r.assignments.index) != 0 {
		t.Fatal("reuse extended the timeout")
	}
	for i := 0; i <= assignmentLimit; i++ {
		p.Domain = strconv.Itoa(i) + ".example"
		r.assignments.record(p, guardOne, start[0].choice, now)
	}
	p.Domain = "0.example"
	if len(r.assignments.index) != assignmentLimit || r.assignments.current(p.assignmentKey("group:Travel", "destination"), now).server != "" {
		t.Fatal("oldest assignment not evicted")
	}
}

func TestServerAssignmentsStayWithinProfileAndNetwork(t *testing.T) {
	r := selectionRouter(t, "app")
	for _, change := range []func(*settings){
		func(s *settings) { s.Env.Handle = "next" },
		func(s *settings) { s.Profile.ID = "other" },
		func(s *settings) { s.Profile.ServerSelection.Minutes = 90 },
	} {
		prev := r.assignments
		s := settings{Profile: r.conf.Profile, Env: r.conf.Env}
		change(&s)
		if err := r.configure(s, -1); err != nil || r.assignments == nil || r.assignments == prev {
			t.Fatalf("stale assignments after switch: %v", err)
		}
	}
}

func TestServerSelectionLargePoolReservesHandshakeAndBackup(t *testing.T) {
	for _, primary := range []int{1, 50, 99, 100} {
		routes := make([]attempt, 100)
		var total time.Duration
		for i := range routes {
			routes[i].alternate = i >= primary
		}
		if primary < 99 {
			routes[98].alternate = false
		}
		budgets := allocateTimeouts(routes)
		for i := range routes {
			wait := budgets.timeout(i)
			if wait <= 0 || (i == 0 || i == primary) && wait < 2*time.Second {
				t.Fatalf("no usable time for candidate %d of %d primary routes", i, primary)
			}
			total += wait
		}
		if total > 18*time.Second {
			t.Fatalf("total wait %s", total)
		}
	}
}

func TestServerSelectionCannotWidenProtectionsOrReorderBackup(t *testing.T) {
	r := selectionRouter(t, "app")
	p := packet{owner: owner{App: "example.reader"}, IP: target.Addr(), Protocol: "tcp"}
	preferred := r.attempts(p, r.choose(p))[0]
	r.assignments.record(p, preferred.id, preferred.choice, time.Now())
	limited := decision{Route: "provider:Example", Fallback: "direct", limits: []constraint{{"Work", guardTwo}}}
	if routes := r.attempts(p, limited); len(routes) != 1 || routes[0].id != guardTwo || routes[0].alternate {
		t.Fatalf("reuse widened a restriction: %+v", routes)
	}
	p.Query, p.Protocol, p.Domain = true, "udp", "files.example"
	r.conf.Profile.DNSFallback = "direct"
	r.conf.Env.Servers = []string{"192.0.2.53"}
	_, _, _, targets := r.protectedDNS(p, &limited, "")
	if len(targets) != 1 || targets[0].c.ID != guardTwo || targets[0].backupRoute {
		t.Fatalf("DNS added an unauthorized route: %+v", targets)
	}
	r.conf.Profile.DNSFallback = "provider:Example"
	_, _, _, targets = r.protectedDNS(p, &decision{Route: guardTwo}, "")
	if len(targets) < 2 || targets[0].c.ID != guardTwo || targets[0].choice != nil || !targets[1].backupRoute ||
		targets[1].c.ID != preferred.id || targets[1].choice.Reason != "stable" {
		t.Fatalf("DNS promoted backup over explicit resolver: %+v", targets)
	}
	r.links[guardTwo].conf.DNS = nil
	r.conf.Profile.DNSFallback = ""
	_, _, _, targets = r.protectedDNS(p, &limited, "")
	if len(targets) != 0 {
		t.Fatal("missing resolver loosened the restriction")
	}
}
