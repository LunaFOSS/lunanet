package main

import (
	"context"
	"encoding/json"
	"net"
	"net/netip"
	"slices"
	"sync"
	"testing"
	"testing/synctest"
	"time"

	"golang.org/x/net/dns/dnsmessage"
	"lunanet/wg"
)

const travelPool = "group:Travel"

func poolRouter(t *testing.T, prefs selectionPreferences) *router {
	t.Helper()
	r := selectionRouter(t, "app")
	r.conf.Profile.ServerSelection = prefs
	if err := r.conf.Profile.compile(); err != nil {
		t.Fatal(err)
	}
	return r
}

func openPool(t *testing.T, r *router) *tracked {
	t.Helper()
	c, err := r.dial(t.Context(), "tcp", source, target)
	if err != nil {
		t.Fatal(err)
	}
	return c.(*tracked)
}

func nextPoolServer(t *testing.T, r *router) string {
	t.Helper()
	c := openPool(t, r)
	c.Close()
	return c.tunnel.ID
}

func TestPoolWeightedTurnsAndOverrides(t *testing.T) {
	pr := selectionPreferences{Strategy: "weighted", Weights: map[string]int{guardOne: 3}}
	r := poolRouter(t, pr)
	r.conf.Profile.PoolSelections = map[string]selectionPreferences{travelPool: {Strategy: "roundRobin"}}
	if err := r.conf.Profile.compile(); err != nil {
		t.Fatal(err)
	}
	counts := map[string]int{}
	for i := 0; i < 40; i++ {
		p := packet{IP: target.Addr(), Protocol: "tcp"}
		preview := r.attempts(p, r.choose(p))[0]
		c := openPool(t, r)
		choice := c.details["serverChoice"].(*serverChoice)
		if preview.id != c.tunnel.ID || choice.TotalWeight != 4 || choice.Reason != "weighted" {
			t.Fatalf("turn %d: %v vs %+v", i, preview, choice)
		}
		raw, _ := json.Marshal(choice)
		var details map[string]any
		if json.Unmarshal(raw, &details) != nil || details["weights"] != nil {
			t.Fatalf("unrelated VPN ids in Activity: %s", raw)
		}
		counts[c.tunnel.ID]++
		c.Close()
	}
	if counts[guardOne] != 30 || counts[guardTwo] != 10 {
		t.Fatalf("weight distribution %v", counts)
	}
	r.conf.Profile.Route = travelPool
	for _, want := range []string{guardOne, guardTwo, guardOne, guardTwo} {
		c := openPool(t, r)
		if c.tunnel.ID != want || !c.details["serverChoice"].(*serverChoice).Override {
			t.Fatalf("folder override lost: %+v", c.details)
		}
		c.Close()
	}
}

func TestPoolTurnsConcurrentWithUnusedBackupAndDisabledMember(t *testing.T) {
	r := poolRouter(t, selectionPreferences{Strategy: "roundRobin"})
	r.conf.Profile.Route = guardOne
	r.conf.Profile.Fallback = travelPool
	if id := nextPoolServer(t, r); id != guardOne {
		t.Fatal("unexpected fixed route")
	}
	if len(r.assignments.turns) != 0 {
		t.Fatal("unused backup consumed a turn")
	}
	r.conf.Profile.Route, r.conf.Profile.Fallback = travelPool, ""
	r.conf.Connections = append(r.conf.Connections, connection{Kind: "wg", ID: "disabled", Group: "Travel"})
	var wg sync.WaitGroup
	results := make(chan string, 60)
	for range cap(results) {
		wg.Go(func() {
			c, err := r.dial(t.Context(), "tcp", source, target)
			if err != nil {
				t.Error(err)
				return
			}
			results <- c.(*tracked).tunnel.ID
			c.Close()
		})
	}
	wg.Wait()
	close(results)
	counts := map[string]int{}
	for id := range results {
		counts[id]++
	}
	if counts[guardOne] != 30 || counts[guardTwo] != 30 {
		t.Fatalf("concurrent turns %v", counts)
	}
}

func TestPoolTrafficAndOpenConnections(t *testing.T) {
	r := poolRouter(t, selectionPreferences{Strategy: "leastBusy"})
	for _, l := range r.links {
		l.life = newWireLifecycle(0)
		l.deviceIPs = []netip.Addr{source.Addr()}
		l.deviceRoutes = []netip.Prefix{netip.MustParsePrefix("0.0.0.0/0")}
	}
	first := openPool(t, r)
	defer first.Close()
	if nextPoolServer(t, r) != guardTwo || nextPoolServer(t, r) != guardTwo {
		t.Fatal("ignored open connection")
	}
	r.conf.Profile.ServerSelection.Strategy = "lowestTraffic"
	if _, err := first.Write(make([]byte, 5000)); err != nil {
		t.Fatal(err)
	}
	if nextPoolServer(t, r) != guardTwo || nextPoolServer(t, r) != guardTwo {
		t.Fatal("ignored small upload")
	}
	second := openPool(t, r)
	if _, err := second.Write(make([]byte, 10000)); err != nil {
		t.Fatal(err)
	}
	second.Close()
	if nextPoolServer(t, r) != guardOne {
		t.Fatal("did not reconsider load on the next connection")
	}
}

func TestPoolDNSBalancingKeepsResolversTogether(t *testing.T) {
	r := poolRouter(t, selectionPreferences{Strategy: "roundRobin"})
	r.links[guardOne].conf.DNS = []string{"10.0.0.1", "10.0.0.2"}
	r.links[guardTwo].conf.DNS = []string{"10.0.0.3", "10.0.0.4"}
	q, msg := dnsQuery(t, "www.example.test", dnsmessage.TypeA)
	var requests []string
	s := dnsSession{ctx: t.Context(), epoch: r.epoch, r: r, open: func(_ context.Context, _ uint64, id, proto string, addr netip.AddrPort) (net.Conn, error) {
		requests = append(requests, addr.Addr().String())
		if len(requests)%2 == 1 {
			return nil, errOffline
		}
		return dnsPeer(proto, func([]byte) []byte { return addressAnswer(msg, []netip.Addr{target.Addr()}) }), nil
	}}
	p := packet{owner: owner{App: "example.reader"}, IP: dnsV4, Protocol: "udp", Port: 53}
	for _, want := range []string{guardOne, guardTwo} {
		if len(parseDNS(t, s.resolve(p, source.Port(), q)).Answers) != 1 {
			t.Fatal("missing DNS answer")
		}
		if id := nextPoolServer(t, r); id != want {
			t.Fatalf("DNS consumed a connection turn; got %s", id)
		}
	}
	if !slices.Equal(requests, []string{"10.0.0.1", "10.0.0.2", "10.0.0.3", "10.0.0.4"}) {
		t.Fatalf("resolver order %v", requests)
	}
}

func TestPoolWaitingVPNsAndRestrictions(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		r := poolRouter(t, selectionPreferences{Strategy: "roundRobin"})
		spare := demandLink(t, time.Minute, func(context.Context, wg.Config) (wirePath, error) { return pipePath(t), nil })
		spare.mu.Lock()
		spare.cfg.Provider = "Example"
		spare.mu.Unlock()
		r.links[spare.cfg.ID] = spare
		r.conf.Connections = append(r.conf.Connections, spare.cfg)
		for range 6 {
			if nextPoolServer(t, r) == spare.cfg.ID {
				t.Fatal("woke waiting VPN when running ones available")
			}
		}
		if spare.status().State != "Sleeping" {
			t.Fatal("selection started standby VPN")
		}
		r.conf.Profile.ServerSelection.IncludeWaiting = true
		spare.mu.Lock()
		spare.life.retryAt = time.Now().Add(time.Second)
		spare.mu.Unlock()
		p := packet{IP: target.Addr(), Protocol: "tcp"}
		if r.attempts(p, r.choose(p))[0].id == spare.cfg.ID {
			t.Fatal("selected a VPN that cannot start yet")
		}
		time.Sleep(time.Second)
		if nextPoolServer(t, r) != spare.cfg.ID {
			t.Fatal("waiting VPN missed its turn")
		}
		for _, strategy := range []string{"random", "roundRobin", "weighted", "leastBusy", "lowestTraffic"} {
			r.conf.Profile.ServerSelection.Strategy = strategy
			routes := r.attempts(p, decision{Route: r.conf.Profile.Route, limits: []constraint{{"Only", guardTwo}}})
			if len(routes) != 1 || routes[0].id != guardTwo {
				t.Fatalf("%s widened a restriction", strategy)
			}
		}
	})
}
