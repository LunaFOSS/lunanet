package main

import (
	"bytes"
	"context"
	"encoding/base64"
	"io"
	"net"
	"net/netip"
	"slices"
	"strings"
	"testing"
	"time"

	"golang.org/x/net/dns/dnsmessage"
)

const namedID = "44444444-4444-4444-8444-444444444444"

func namedChain(id string, hops ...string) connection {
	return connection{ID: id, Name: "Both", Kind: "wg", Provider: "Example", Hops: hops}
}

// The exit's envelope is forwarded only from inside the entry peer. Both
// servers use identical private addresses and different service markers.
func chainPeers(t *testing.T) (connection, connection) {
	t.Helper()
	entry, _, stack := providerNetwork(t, guardOne, 1)
	exit, _ := isolatedProvider(t, guardTwo, 2)
	entry.Name, exit.Name = "Entry", "Exit"
	entry.Provider, exit.Provider = "Example", "Example"

	_, endpoint, ok := strings.Cut(exit.Config, "Endpoint=")
	if !ok {
		t.Fatal("missing exit address")
	}
	upstream, err := net.Dial("udp", strings.TrimSpace(endpoint))
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { upstream.Close() })
	inside, err := stack.DialUDPAddrPort(netip.MustParseAddrPort("10.81.0.2:42001"), netip.MustParseAddrPort("10.81.0.1:42002"))
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { inside.Close() })
	go io.Copy(upstream, inside)
	go io.Copy(inside, upstream)
	exit.Config = strings.Replace(exit.Config, "[Interface]", "[Interface]\nListenPort=42002", 1)
	exit.Config = strings.Replace(exit.Config, strings.TrimSpace(endpoint), "exit.example.test:42001", 1)

	// The inner hostname exists only in the entry VPN. Force a DNS retry
	// over TCP there before the exit can start.
	resolver := netip.AddrPortFrom(providerService.Addr(), 53)
	entry.Config = strings.Replace(entry.Config, "DNS=10.81.0.2", "DNS="+resolver.Addr().String(), 1)
	udp, err := stack.ListenUDPAddrPort(resolver)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { udp.Close() })
	tcp, err := stack.ListenTCPAddrPort(resolver)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { tcp.Close() })
	go func() {
		var buf [512]byte
		for {
			n, addr, err := udp.ReadFrom(buf[:])
			if err != nil {
				return
			}
			var query dnsmessage.Message
			if query.Unpack(buf[:n]) != nil {
				continue
			}
			m := responseFor(query, dnsmessage.RCodeSuccess)
			m.Truncated = true
			reply, _ := m.Pack()
			udp.WriteTo(reply, addr)
		}
	}()
	go func() {
		for {
			c, err := tcp.Accept()
			if err != nil {
				return
			}
			c.SetDeadline(time.Now().Add(3 * time.Second))
			b, err := readFrame(c, true)
			var q dnsmessage.Message
			if err == nil && q.Unpack(b) == nil && len(q.Questions) == 1 && q.Questions[0].Name.String() == "exit.example.test." {
				writeFrame(c, true, addressAnswer(q, []netip.Addr{netip.MustParseAddr("10.81.0.2")}))
			}
			c.Close()
		}
	}()
	return entry, exit
}

func TestWireChainRouteAndDNS(t *testing.T) {
	entry, exit := chainPeers(t)
	r := &router{host: func(_, _ any) error { return nil }}
	t.Cleanup(func() { r.stop() })
	setup := func() settings {
		return settings{Connections: []connection{exit, entry, namedChain(namedID, entry.ID, exit.ID)}, Profile: profile{
			Route: "provider:Example", DNS: "route", Enabled: []string{namedID}, NoDirect: true,
			OnDemand: map[string]int{namedID: 1},
		}}
	}
	if err := r.configure(setup(), -1); err != nil {
		t.Fatal(err)
	}
	if len(r.candidates("provider:Example")) != 1 || len(r.candidates(entry.ID)) != 0 || len(r.candidates(exit.ID)) != 0 || len(r.links) != 1 {
		t.Fatal("transit leaked into eligible routes")
	}
	if _, err := r.downloadRoute(entry.ID); err == nil {
		t.Fatal("transit available to tools")
	}
	hops := r.poll()["links"].([]health)[0].Hops
	if len(hops) != 2 || hops[0].State != "Sleeping" || hops[1].State != "Sleeping" {
		t.Fatal("status started the chain", hops)
	}
	query := sendTestDNS(t, r, source, "host.example.test")
	wire, err := readFrame(query, false)
	query.Close()
	if err != nil {
		t.Fatal(err)
	}
	reply := parseDNS(t, wire)
	if len(reply.Answers) != 1 {
		t.Fatalf("unexpected DNS response: %s", reply.RCode)
	}
	if a, ok := reply.Answers[0].Body.(*dnsmessage.AResource); !ok || a.A != [4]byte{192, 0, 2, 2} {
		t.Fatal("DNS escaped the exit")
	}
	stream := markerStream(t, r, source, providerService)
	checkMarker(t, stream, 2)
	events := r.stats.poll()
	if len(events) < 2 {
		t.Fatal("missing DNS or TCP event")
	}
	for _, row := range events {
		if row["route"] != namedID || row["tunnel"] != "Both" {
			t.Fatal("a source server replaced the named route in history")
		}
		got := row["details"].(map[string]any)["wireHops"]
		if path, ok := got.([]wireHop); !ok || !slices.Equal(path, []wireHop{{entry.ID, entry.Name}, {exit.ID, exit.Name}}) {
			t.Fatalf("wrong path in history: %v", got)
		}
	}
	hops = r.poll()["links"].([]health)[0].Hops
	if len(hops) != 2 || hops[0].ID != entry.ID || hops[1].ID != exit.ID || hops[0].Name != entry.Name || hops[1].Name != exit.Name ||
		hops[0].Handshake == 0 || hops[1].Handshake == 0 {
		t.Fatal("missing per-hop handshake evidence", hops)
	}
	prev := r.links[namedID]
	both := setup()
	both.Profile.Enabled = append(both.Profile.Enabled, entry.ID)
	if err := r.configure(both, -1); err != nil {
		t.Fatal(err)
	}
	if r.links[entry.ID] != prev.parent || r.links[namedID] != prev || len(r.transit) != 0 {
		t.Fatal("making the entry independently available disrupted its existing chain")
	}
	checkMarker(t, stream, 2)
	edit := setup()
	edit.Connections[1].Name = "Renamed"
	if err := r.configure(edit, -1); err != nil {
		t.Fatal(err)
	}
	if prev != r.links[namedID] || r.transit[entry.ID].status().Demand.Users != 1 {
		t.Fatal("label change replaced the chain or dropped the parent lease")
	}
	checkMarker(t, stream, 2)
	bad := setup()
	bad.Profile.Enabled = append(bad.Profile.Enabled, exit.ID)
	if err := r.configure(bad, -1); err != errWireChainConflict {
		t.Fatal("accepted a competing direct session", err)
	}
	checkMarker(t, stream, 2)
	bad = setup()
	bad.Connections[2].Hops = []string{entry.ID, exit.ID, entry.ID}
	if err := r.configure(bad, -1); err == nil || err.Error() != "WireChainLoop" {
		t.Fatal("accepted a loop", err)
	}
	checkMarker(t, stream, 2)
	edit = setup()
	edit.Connections[1].Config += "\n# refresh\n"
	if err := r.configure(edit, -1); err != nil {
		t.Fatal(err)
	}
	if prev == r.links[namedID] || prev.ctx.Err() == nil || prev.parent.ctx.Err() == nil {
		t.Fatal("old path survived replacement of entry VPN")
	}
	checkMarker(t, markerStream(t, r, source, providerService), 2)
	child := r.links[namedID]
	single := setup()
	single.Profile.Enabled = []string{exit.ID}
	single.Profile.OnDemand = map[string]int{exit.ID: 1}
	if err := r.configure(single, -1); err != nil {
		t.Fatal(err)
	}
	if child.ctx.Err() == nil || child.parent.ctx.Err() == nil || len(r.transit) != 0 || r.links[exit.ID].parent != nil {
		t.Fatal("removing a chain kept an old client")
	}
}

// One account with a common client identity and distinct server peers.
func chainServer(id string, peer byte) connection {
	key := func(value byte) string { return base64.StdEncoding.EncodeToString(bytes.Repeat([]byte{value}, 32)) }
	return connection{ID: id, Kind: "wg", Config: `[Interface]
PrivateKey=` + key(17) + `
Address=10.0.0.2/32
[Peer]
PublicKey=` + key(peer) + `
AllowedIPs=0.0.0.0/0
Endpoint=192.0.2.1:51820`}
}

func TestWireChainIndependentRoutes(t *testing.T) {
	a, b := chainServer(guardOne, 1), chainServer(guardTwo, 2)
	c := chainServer("33333333-3333-4333-8333-333333333333", 3)
	ab := namedChain(namedID, a.ID, b.ID)
	ba := namedChain("55555555-5555-4555-8555-555555555555", b.ID, a.ID)
	abc := namedChain("66666666-6666-4666-8666-666666666666", a.ID, b.ID, c.ID)
	s := settings{Connections: []connection{a, b, c}}
	r := new(router)
	t.Cleanup(func() { r.stop() })
	selectRoutes := func(enabled ...string) {
		t.Helper()
		s.Profile = profile{Route: enabled[0], Enabled: enabled, OnDemand: map[string]int{}}
		for _, id := range enabled {
			s.Profile.OnDemand[id] = 1
		}
		if err := r.configure(s, -1); err != nil {
			t.Fatal(err)
		}
		if len(r.links) != len(enabled) {
			t.Fatal("a transit server became selectable")
		}
		for _, id := range enabled {
			if r.links[id] == nil || r.links[id].status().ID != id {
				t.Fatal("missing selectable route", id)
			}
		}
	}
	selectRoutes(a.ID, b.ID)
	left, right := r.links[a.ID], r.links[b.ID]
	s.Connections = append(s.Connections, ab, ba, abc)
	selectRoutes(a.ID, b.ID)
	if r.links[a.ID] != left || r.links[b.ID] != right || right.parent != nil {
		t.Fatal("saving paths disturbed the standalone routes")
	}
	selectRoutes(ab.ID)
	if r.links[ab.ID].parent != left || right.ctx.Err() == nil {
		t.Fatal("wrong lifetime for the shared entry or standalone exit")
	}
	selectRoutes(abc.ID, ab.ID)
	middle, end := r.links[ab.ID], r.links[abc.ID]
	if end.parent != middle || middle.parent != left {
		t.Fatal("shared prefix started a second client")
	}
	selectRoutes(abc.ID)
	if r.transit[b.ID] != middle || r.links[abc.ID] != end {
		t.Fatal("removing the shorter route disturbed the longer one")
	}
	selectRoutes(ab.ID, abc.ID)
	if r.links[ab.ID] != middle || r.links[abc.ID] != end {
		t.Fatal("promoting the middle hop disturbed the longer route")
	}
	selectRoutes(ba.ID)
	reversed := r.links[ba.ID]
	if reversed.parent != r.transit[b.ID] || reversed.cfg.sourceID() != a.ID || reversed.parent.parent != nil {
		t.Fatal("the reverse route didn't use B then A")
	}
	selectRoutes(b.ID)
	if r.links[b.ID] != reversed.parent || r.links[b.ID].parent != nil || len(r.transit) != 0 {
		t.Fatal("returning to standalone B left a nested path")
	}
}

func TestWireChainConflictsAndInvalidSources(t *testing.T) {
	a, b := chainServer(guardOne, 1), chainServer(guardTwo, 2)
	alias := chainServer("33333333-3333-4333-8333-333333333333", 2)
	ab := namedChain(namedID, a.ID, b.ID)
	ba := namedChain("55555555-5555-4555-8555-555555555555", b.ID, a.ID)
	s := settings{Connections: []connection{a, b, alias, ab, ba}}
	for _, other := range []string{ba.ID, b.ID, alias.ID} {
		s.Profile.Enabled = []string{other, ab.ID}
		if _, err := s.prepareClients(); err != errWireChainConflict {
			t.Fatalf("conflict with %q accepted: %v", other, err)
		}
	}
	s.Profile.Enabled = []string{a.ID}
	for _, tc := range []struct {
		hops []string
		want string
	}{
		{[]string{a.ID}, "InvalidWireChain"},
		{[]string{a.ID, "66666666-6666-4666-8666-666666666666"}, "InvalidWireChain"},
		{[]string{a.ID, ba.ID}, "InvalidWireChain"},
		{[]string{b.ID, alias.ID}, "WireChainIdentity"},
	} {
		s.Connections[3].Hops = tc.hops
		if _, err := s.prepareClients(); err == nil || err.Error() != tc.want {
			t.Fatalf("saved invalid path %v: %v", tc.hops, err)
		}
	}
}

func TestWireChainFailureSimulation(t *testing.T) {
	const middle = "33333333-3333-4333-8333-333333333333"
	links := []simulationLink{
		{ID: guardOne, Kind: "wg"}, {ID: middle, Kind: "wg"}, {ID: guardTwo, Kind: "wg"},
		{ID: namedID, Kind: "wg", Hops: []string{guardOne, middle, guardTwo}, DNS: []string{"10.0.0.2"}},
		{ID: "spare", Kind: "wg", DNS: []string{"10.2.0.2"}},
	}
	for _, id := range []string{guardOne, middle, guardTwo, namedID} {
		for _, dns := range []bool{false, true} {
			pr := profile{Route: namedID, DNS: "route", Enabled: []string{namedID, "spare"}}
			row := replaySample()
			if dns {
				row.DNS, row.Protocol, row.Domain, row.DestPort = true, "udp", "host.example.test", 53
			}
			scenario := failureScenario{Down: []string{id}, Expected: "failed"}
			if res := simulatedReplay(t, pr, links, scenario, row); res.Expectation != "met" || !slices.Contains(res.Changes, "failed") {
				t.Fatalf("failed hop left a usable path: %+v", res)
			}
			pr.Fallback, pr.DNSFallback = "spare", "spare"
			scenario.Expected = "spare"
			if res := simulatedReplay(t, pr, links, scenario, row); res.Expectation != "met" || !res.Proposed["outcome"].(*simulatedOutcome).Backup {
				t.Fatalf("explicit backup unavailable: %+v", res)
			}
		}
	}
}

func TestWireChainSourceConditionInTraceAndReplay(t *testing.T) {
	chain := namedChain(namedID, guardOne, guardTwo)
	s := settings{
		Connections: []connection{{ID: guardOne, Kind: "wg"}, {ID: guardTwo, Kind: "wg"}, chain},
		Profile: profile{Route: namedID, Enabled: []string{namedID}, Rules: []rule{{
			Name: "Offline", Enabled: true, Route: "block", stateCondition: stateCondition{TunnelID: guardTwo, TunnelState: "down"},
		}}},
	}
	links := []simulationLink{{ID: guardOne, Kind: "wg"}, {ID: guardTwo, Kind: "wg"}, {ID: namedID, Kind: "wg", Hops: chain.Hops}}
	scenario := failureScenario{Down: []string{guardOne}, Expected: "block"}
	p := packet{IP: target.Addr(), Protocol: "tcp", Port: 443, TunnelStates: map[string]bool{guardTwo: true}}
	result, err := new(router).trace(s, p, scenario, links...)
	if err != nil {
		t.Fatal(err)
	}
	if result["decision"].(decision).Route != "block" {
		t.Fatal("trace treated an isolated exit as confirmed")
	}
	row := replaySample()
	row.Details = `{"tunnelStates":{"` + guardTwo + `":true}}`
	replay := simulatedReplay(t, s.Profile, links, scenario, row)
	if replay.Current["route"] != namedID || replay.Expectation != "met" {
		t.Fatalf("replay failed to apply an entry outage to the exit condition: %+v", replay)
	}
}

func TestWireChainParentFailureReleasesLease(t *testing.T) {
	entry, exit := chainPeers(t)
	// This address has no service in the entry VPN.
	entry.Config = strings.Replace(entry.Config, "DNS="+providerService.Addr().String(), "DNS=10.81.0.9", 1)
	entry.Config = strings.Replace(entry.Config, "10.81.0.2/32", "10.81.0.0/24", 1)
	r := new(router)
	t.Cleanup(func() { r.stop() })
	s := settings{Connections: []connection{entry, exit, namedChain(namedID, entry.ID, exit.ID)}, Profile: profile{
		Enabled: []string{namedID}, Route: "block", OnDemand: map[string]int{namedID: 1},
	}}
	if err := r.configure(s, -1); err != nil {
		t.Fatal(err)
	}
	ctx, cancel := context.WithTimeout(t.Context(), 100*time.Millisecond)
	defer cancel()
	if c, err := r.links[namedID].dialFor(ctx, "tcp", providerService, socketOrigin{}); err == nil {
		c.Close()
		t.Fatal("bypassed parent DNS")
	}
	limit := time.Now().Add(2 * time.Second)
	for r.transit[entry.ID].status().Demand.Users != 0 {
		if time.Now().After(limit) {
			t.Fatal("canceled setup leaked an entry reservation")
		}
		time.Sleep(time.Millisecond)
	}
}

func TestWireChainStatusNeedsEveryHop(t *testing.T) {
	now := time.Now()
	parent := &link{cfg: connection{ID: guardOne, Kind: "wg"}, transit: true, wire: &testPath{last: now.Add(-4 * time.Minute)}}
	child := &link{cfg: namedChain(namedID, guardOne, guardTwo), wire: &testPath{last: now}, parent: parent}
	r := &router{links: map[string]*link{namedID: child}, transit: map[string]*link{guardOne: parent}}
	r.conf.Profile = profile{wirePaths: wirePaths{namedID: {guardOne, guardTwo}}, stateTunnels: map[string]bool{guardOne: true, guardTwo: true, namedID: true}}
	r.conf.Connections = []connection{parent.cfg, {ID: guardTwo, Kind: "wg"}, child.cfg}
	r.wirePaths = r.wirePathLabels()
	r.publishTunnels()
	h := r.poll()["links"].([]health)[0]
	if h.State != "Unconfirmed" || h.Hops[0].State != "Unconfirmed" || h.Hops[1].State != "Handshake" || r.tunnelSnapshot()[guardTwo] {
		t.Fatal("a recent exit handshake hid a stale parent")
	}
	parent.wire = &testPath{last: now}
	if r.poll()["links"].([]health)[0].State != "Handshake" || !r.tunnelSnapshot()[guardOne] || !r.tunnelSnapshot()[guardTwo] || !r.tunnelSnapshot()[namedID] {
		t.Fatal("VPN conditions did not see a confirmed parent and exit")
	}
}

func TestWireChainUDPRequiresEveryHop(t *testing.T) {
	r := selectionRouter(t, "")
	parent := &link{wire: &testPath{last: time.Now()}}
	exit := r.links[guardOne]
	exit.parent = parent
	p := packet{IP: target.Addr(), Protocol: "udp", Port: 443}
	fixed := decision{Route: guardOne, Fallback: guardTwo}
	for _, d := range []decision{fixed, {Route: "provider:Example"}} {
		attempts := r.routeAttempts(p, d, true)
		if len(attempts) != 2 || attempts[0].id != guardTwo {
			t.Fatalf("unconfirmed entry preferred for %s: %+v", d.Route, attempts)
		}
	}
	ctx, cancel := context.WithCancel(t.Context())
	cancel()
	if err := exit.waitForPeer(ctx, exit.wire, p.IP); err != context.Canceled {
		t.Fatalf("accepted a datagram before entry confirmed: %v", err)
	}
	parent.wire = &testPath{ready: true, last: time.Now().Add(-4 * time.Minute)}
	exit.wire.(*testPath).last = time.Now()
	if m, _ := r.member(guardOne, netip.Addr{}, true); m.ready {
		t.Fatal("pool treated a stale entry as confirmed")
	}
	if attempts := r.routeAttempts(p, fixed, true); len(attempts) != 2 || attempts[0].id != guardOne {
		t.Fatalf("confirmed chain skipped: %+v", attempts)
	}
}
