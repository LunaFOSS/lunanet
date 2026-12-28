package main

import (
	"context"
	"net"
	"net/netip"
	"testing"
	"testing/synctest"
	"time"

	"golang.org/x/net/dns/dnsmessage"
)

func TestRotationIntervalCyclesWithoutMovingOpenStreams(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		r := poolRouter(t, selectionPreferences{Strategy: "roundRobin", Stick: "app", Rotation: "interval", Minutes: 1})
		const third = "33333333-3333-4333-8333-333333333333"
		addTestLink(r, connection{Kind: "wg", Provider: "Example", ID: third}, &testPath{ready: true, dial: func(context.Context) (net.Conn, error) { return new(previewWire), nil }}).conf.DNS = []string{"10.0.0.1"}
		original := openPool(t, r)
		defer original.Close()
		if original.tunnel.ID != guardOne {
			t.Fatal("wrong initial member")
		}
		for _, want := range []string{guardTwo, third, guardOne, guardTwo} {
			time.Sleep(time.Minute)
			r.assignments.expire(time.Now())
			c := openPool(t, r)
			if c.tunnel.ID != want || c.details["serverChoice"].(*serverChoice).Reason != "interval" {
				t.Fatalf("expected %s after timer, got %s", want, c.tunnel.ID)
			}
			c.Close()
			r.stats.recheck(r, false)
			if nextPoolServer(t, r) != want || !r.stats.active[original] {
				t.Fatal("rotation moved the existing stream or missed the new assignment")
			}
		}
		// A lookup can be the first request in the next interval.
		time.Sleep(time.Minute)
		if via := rotationLookup(t, r, "example.reader"); via != third || nextPoolServer(t, r) != via {
			t.Fatal("switching between DNS and data skipped a server")
		}
	})
}

func rotationLookup(t *testing.T, r *router, app string) string {
	t.Helper()
	q, msg := dnsQuery(t, "files.example.test", dnsmessage.TypeA)
	var via string
	s := dnsSession{ctx: t.Context(), epoch: r.epoch, r: r, open: func(_ context.Context, _ uint64, id, proto string, addr netip.AddrPort) (net.Conn, error) {
		via = id
		return dnsPeer(proto, func([]byte) []byte { return addressAnswer(msg, []netip.Addr{target.Addr()}) }), nil
	}}
	p := packet{owner: owner{App: app}, IP: dnsV4, Protocol: "udp", Port: 53}
	if len(parseDNS(t, s.resolve(p, source.Port(), q)).Answers) != 1 {
		t.Fatal("missing DNS answer")
	}
	return via
}

func TestRotationSessionIncludesAllStreamsEvenAcrossFailover(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		r := poolRouter(t, selectionPreferences{Strategy: "roundRobin", Stick: "app", Rotation: "session", Minutes: 1})
		stream := openPool(t, r)
		time.Sleep(2 * time.Minute)
		if nextPoolServer(t, r) != stream.tunnel.ID {
			t.Fatal("idle timer ran while streaming")
		}
		observeTCP(r, guardOne, 0)
		observeTCP(r, guardOne, 0)
		if nextPoolServer(t, r) != guardTwo {
			t.Fatal("failed to switch a degraded member")
		}
		observeTCP(r, guardOne, time.Millisecond)
		time.Sleep(2 * time.Minute)
		if nextPoolServer(t, r) != guardTwo {
			t.Fatal("lost the still-open stream on the first server")
		}
		stream.Close()
		time.Sleep(59 * time.Second)
		if nextPoolServer(t, r) != guardTwo {
			t.Fatal("rotated before break finished")
		}
		time.Sleep(time.Minute)
		rotated := openPool(t, r)
		defer rotated.Close()
		if rotated.tunnel.ID != guardOne || rotated.details["serverChoice"].(*serverChoice).Reason != "session" {
			t.Fatal("did not rotate after the last stream closed")
		}
	})
}

func TestRotationByAppWithDNSAndNoUsableAlternative(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		r := poolRouter(t, selectionPreferences{Strategy: "roundRobin", Stick: "app", Rotation: "interval", Minutes: 1})
		app := "example.reader"
		r.host = func(_ any, out any) error {
			if o, ok := out.(*owner); ok {
				o.App = app
			}
			return nil
		}
		if nextPoolServer(t, r) != guardOne {
			t.Fatal("unexpected first choice")
		}
		time.Sleep(30 * time.Second)
		app = "example.player"
		if nextPoolServer(t, r) != guardTwo {
			t.Fatal("first app's choice leaked to a different app")
		}
		time.Sleep(31 * time.Second)
		app = "example.reader"
		observeTCP(r, guardTwo, 0)
		observeTCP(r, guardTwo, 0)
		c := openPool(t, r)
		if c.tunnel.ID != guardOne || c.details["serverChoice"].(*serverChoice).Reason != "noAlternative" {
			t.Fatal("rotated to a failing peer")
		}
		c.Close()
		observeTCP(r, guardTwo, time.Millisecond)
		if got := nextPoolServer(t, r); got != guardTwo {
			t.Fatal("missed recovered peer")
		}
		app = "example.player"
		if nextPoolServer(t, r) != guardTwo {
			t.Fatal("timer shared across apps")
		}
		time.Sleep(30 * time.Second)
		if via := rotationLookup(t, r, app); via != guardOne || nextPoolServer(t, r) != via {
			t.Fatal("DNS did not rotate and establish the new server for that app")
		}
		app = "example.reader"
		if nextPoolServer(t, r) != guardTwo {
			t.Fatal("another app's DNS moved this assignment")
		}
	})
}

func TestRotationConcurrentUDPIsTentativeUntilReply(t *testing.T) {
	r := poolRouter(t, selectionPreferences{Strategy: "roundRobin", Stick: "app", Rotation: "interval", Minutes: 1})
	open := func() *tracked {
		t.Helper()
		c, err := r.dial(t.Context(), "udp", source, target)
		if err != nil {
			t.Fatal(err)
		}
		return c.(*tracked)
	}
	a, b := open(), open()
	if a.tunnel.ID != b.tunnel.ID || len(r.assignments.index) != 0 {
		t.Fatal("overlapping UDP openings split the app or committed before a reply")
	}
	a.Close()
	b.Close()
	if len(r.assignments.pending) != 0 || len(r.assignments.index) != 0 || nextPoolServer(t, r) != guardTwo {
		t.Fatal("unanswered UDP locked the app to its tentative server")
	}
}

func TestRotationRespectsServerAvailabilityAndRouteScope(t *testing.T) {
	r := poolRouter(t, selectionPreferences{Stick: "app", Rotation: "interval", Minutes: 1})
	p := packet{owner: owner{App: "example.reader"}, Protocol: "tcp", IP: target.Addr()}
	d := r.choose(p)
	restricted := d
	restricted.limits = []constraint{{"Work", guardOne}}
	first := r.attempts(p, d)[0]
	r.assignments.record(p, guardOne, first.choice, time.Now().Add(-time.Hour))
	if a := r.attempts(p, restricted); len(a) != 1 || a[0].id != guardOne || a[0].choice.Reason != "noAlternative" {
		t.Fatal("rotation escaped a protection")
	}
	observeTCP(r, guardOne, 2*time.Millisecond)
	if preview := r.attempts(p, d)[0]; preview.id != guardTwo {
		t.Fatal("overdue rotation ignored in preview")
	}
	r.assignments.retainMembers(map[string]*link{guardTwo: r.links[guardTwo]})
	r.links[guardOne].close()
	delete(r.links, guardOne)
	if nextPoolServer(t, r) != guardTwo || r.attempts(p, d)[0].choice.Reason != "stable" {
		t.Fatal("deleted member still owned the app assignment")
	}
}

func TestPoolRejectsUnsafeSettings(t *testing.T) {
	for _, s := range []selectionPreferences{
		{Rotation: "interval"},
		{Rotation: "session", Stick: "destination"},
		{Rotation: "other", Stick: "app"},
		{Strategy: "weighted", Weights: map[string]int{guardTwo: 101}},
		{Strategy: "weighted", Weights: map[string]int{guardTwo: 0}},
		{Strategy: "weighted", Weights: map[string]int{"direct": 1}},
		{Strategy: "latency", IncludeWaiting: true},
	} {
		pr := profile{PoolSelections: map[string]selectionPreferences{travelPool: s}}
		if pr.compile() == nil {
			t.Fatalf("accepted invalid preferences %+v", s)
		}
	}
}
