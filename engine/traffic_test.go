package main

import (
	"context"
	"encoding/json"
	"net"
	"net/netip"
	"sync"
	"sync/atomic"
	"testing"
	"testing/synctest"
	"time"

	"golang.org/x/net/dns/dnsmessage"
)

const readerApp = "example.reader"

func budgetRouter(t *testing.T, pr profile) *router {
	t.Helper()
	r := selectionRouter(t, "app")
	pr.ID = "personal"
	if pr.Route == "" {
		pr.Route = guardOne
	}
	pr.Enabled = r.conf.Profile.Enabled
	r.conf.Profile = pr
	if err := r.conf.Profile.compile(); err != nil {
		t.Fatal(err)
	}
	r.conf.Env = network{Network: "mobile"}
	r.meter.configure(&r.conf, nil, time.Now())
	return r
}

func TestBudgetSharedCapAcrossActiveConnections(t *testing.T) {
	shared := dataBudget{ID: guardOne, Name: "Family mobile", Network: "mobile", AppGroup: sharedTargetID, Route: "provider:Example", Period: "month", Day: 15, Limit: 103, Enabled: true, Block: true}
	r := budgetRouter(t, profile{
		Route: "provider:Example", Fallback: "direct",
		AppGroups: []appGroup{{ID: sharedTargetID, Name: "Readers", Apps: readerApp + ", browser"}},
		Budgets:   []dataBudget{shared, {ID: guardTwo, Name: "All", Period: "day", Limit: 1000, Enabled: true}},
	})
	idle := openPool(t, r)
	var count atomic.Int64
	var writers sync.WaitGroup
	for i := range 16 {
		if i == 8 {
			r.host = func(_ any, out any) error {
				if o, ok := out.(*owner); ok {
					o.App = "browser"
				}
				return nil
			}
		}
		c := openPool(t, r)
		t.Cleanup(func() { c.Close() })
	}
	for c := range r.stats.active {
		if c == idle {
			continue
		}
		writers.Go(func() {
			n, err := c.Write(make([]byte, 25))
			if n < 25 && err != errBudget {
				t.Errorf("short write %d, %v", n, err)
			}
			count.Add(int64(n))
		})
	}
	writers.Wait()
	if count.Load() != shared.Limit {
		t.Fatalf("delivered %d", count.Load())
	}
	r.closeOverBudget()
	if len(r.stats.active) != 0 || idle.details["budgetName"] != shared.Name {
		t.Fatal("idle flow survived shared limit")
	}
	p := packet{owner: owner{App: readerApp}, network: r.conf.Env, IP: target.Addr(), Protocol: "tcp"}
	r.meter.sample(&p, &r.conf.Profile, time.Now())
	if d := r.choose(p); d.Route != "block" || d.Fallback != "" || d.Reason != "Data budget" {
		t.Fatalf("spent pool chose %q/%q (%s)", d.Route, d.Fallback, d.Reason)
	}
	p.App = "unrelated"
	r.meter.sample(&p, &r.conf.Profile, time.Now())
	if d := r.choose(p); d.Route == "block" {
		t.Fatal("blocked unrelated app")
	}
	for _, b := range r.meter.drain(time.Now(), false)["personal"].Budgets {
		if b.Used != shared.Limit {
			t.Fatalf("overlapping budgets disagree: %+v", b)
		}
	}
}

func TestBudgetCountsBothDirectionsAndHonorsPoolMembership(t *testing.T) {
	r := budgetRouter(t, profile{Budgets: []dataBudget{
		{ID: guardOne, Name: "First", Route: guardOne, Period: "day", Limit: 10, Enabled: true, Block: true},
		{ID: guardTwo, Name: "Folder", Route: travelPool, Period: "day", Limit: 1000, Enabled: true},
	}})
	wire := new(previewWire)
	wire.input.Reset([]byte("abcdefgh"))
	r.links[guardOne].wire.(*testPath).dial = func(context.Context) (net.Conn, error) { return wire, nil }
	c := openPool(t, r)
	if n, err := c.Write([]byte("hello")); n != 5 || err != nil {
		t.Fatal(n, err)
	}

	if n, err := c.Read(make([]byte, 8)); n != 5 || err != errBudget || c.details["budgetUsed"] != int64(10) {
		t.Fatal(n, err, c.details)
	}
	c.Close()
	if _, err := r.dial(t.Context(), "tcp", source, target); err == nil {
		t.Fatal("spent explicit route allowed")
	}
	r.conf.Profile.Route = travelPool
	if via := nextPoolServer(t, r); via != guardTwo {
		t.Fatal("pool reused spent member", via)
	}
	if id := rotationLookup(t, r, readerApp); id != guardTwo {
		t.Fatal("DNS used spent member", id)
	}
	cp := r.meter.drain(time.Now(), true)["personal"]
	if cp.Budgets[guardOne].Used != 10 || cp.Budgets[guardTwo].Used <= 10 {
		t.Fatal("DNS accounting", cp)
	}
}

func TestBudgetDatagramsAndResolverFailure(t *testing.T) {
	r := budgetRouter(t, profile{Fallback: guardTwo, Budgets: []dataBudget{{ID: guardOne, Name: "Tiny", Period: "day", Limit: 7, Enabled: true, Block: true}}})
	c, err := r.dial(t.Context(), "udp", source, target)
	if err != nil {
		t.Fatal(err)
	}
	if n, err := c.Write(make([]byte, 8)); n != 0 || err != errBudget {
		t.Fatal("partial datagram", n, err)
	}
	c.Close()
	q, _ := dnsQuery(t, "files.example.test", dnsmessage.TypeA)
	var opens int
	s := dnsSession{ctx: t.Context(), r: r, epoch: r.epoch, open: func(_ context.Context, _ uint64, id, proto string, _ netip.AddrPort) (net.Conn, error) {
		opens++
		return dnsPeer(proto, func([]byte) []byte { t.Error("query reached resolver"); return nil }), nil
	}}
	p := packet{owner: owner{App: readerApp}, IP: dnsV4, Protocol: "udp", Port: 53}
	if msg := parseDNS(t, s.resolve(p, source.Port(), q)); msg.RCode != dnsmessage.RCodeRefused || opens != 0 {
		t.Fatal("expected local refusal", msg.RCode, opens)
	}
	rows := r.stats.poll()
	if info := rows[len(rows)-1]["details"].(map[string]any); info["budgetName"] != "Tiny" || info["budgetQuerySent"] != nil || info["budgetSpent"] != false {
		t.Fatal("incorrect DNS limit evidence", info)
	}
	if total := r.meter.drain(time.Now(), false)["personal"].Budgets[guardOne]; total.Used != 0 {
		t.Fatal("charged undelivered data", total)
	}
}

func TestTrafficThresholdsAndBudgetStateSurviveRestart(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		scope := trafficCondition{TrafficMetric: "upload", TrafficLimit: "5", TrafficWindow: "minute", TrafficNetwork: "mobile", BudgetID: guardOne}
		pr := profile{Budgets: []dataBudget{{ID: guardOne, Name: "Travel", Period: "week", Day: 7, Limit: 5, Enabled: true}},
			Rules: []rule{{Enabled: true, Name: "Conserve", trafficCondition: scope, Route: guardTwo}}}
		r := budgetRouter(t, pr)
		c := openPool(t, r)
		if _, err := c.Write([]byte("12345")); err != nil {
			t.Fatal(err)
		}
		c.Close()
		if nextPoolServer(t, r) != guardTwo {
			t.Fatal("did not change server")
		}
		if rotationLookup(t, r, "another") != guardOne {
			t.Fatal("mixed app usage")
		}
		raw, err := json.Marshal(r.meter.drain(time.Now(), true)["personal"])
		var cp usageCheckpoint
		if err != nil || json.Unmarshal(raw, &cp) != nil {
			t.Fatal("checkpoint", err)
		}
		seed, err := readAccount(&cp)
		if err != nil {
			t.Fatal(err)
		}
		r.meter.configure(&r.conf, seed, time.Now())
		if rotationLookup(t, r, readerApp) != guardTwo {
			t.Fatal("lost usage on restart")
		}
		time.Sleep(time.Minute)
		if nextPoolServer(t, r) != guardOne {
			t.Fatal("minute did not expire")
		}
		r.conf.Profile.Budgets[0].Reset = guardTwo
		r.meter.configure(&r.conf, nil, time.Now())
		if got := r.meter.drain(time.Now(), false)["personal"].Budgets[guardOne].Used; got != 0 {
			t.Fatal("manual reset retained usage", got)
		}
	})
}

func TestBudgetLocalCalendarAndCycleRollover(t *testing.T) {
	b := dataBudget{ID: guardOne, Name: "Month", Period: "month", Day: 31, Limit: 20, Enabled: true, Block: true}
	zone := time.FixedZone("", 19800)
	date := func(m time.Month, d int) time.Time { return time.Date(2028, m, d, 0, 0, 0, 0, zone) }
	start, end := b.period(date(time.March, 4), 330)
	if start != date(time.February, 29).UnixMilli() || end != date(time.March, 31).UnixMilli() {
		t.Fatal("leap day billing", start, end)
	}
	s := settings{Profile: profile{Budgets: []dataBudget{b}}, Env: network{Offset: 330}}
	if err := s.Profile.compile(); err != nil {
		t.Fatal(err)
	}
	m := new(trafficMeter)
	m.configure(&s, nil, date(time.March, 4))
	m.budgets[0].total.Used = 20
	p := packet{}
	m.sample(&p, &s.Profile, date(time.March, 31).Add(-time.Second))
	if !p.usage.budgets[b.ID].blocked {
		t.Fatal("reset early")
	}
	m.sample(&p, &s.Profile, date(time.March, 31))
	if f := p.usage.budgets[b.ID]; f.blocked || f.used != 0 {
		t.Fatal("did not reset", f)
	}
}

func TestTrafficConnectionThresholdCountsSuccessfulOpensOnSelectedNetwork(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		r := budgetRouter(t, profile{Rules: []rule{{
			Name: "Mobile burst", Enabled: true, Apps: readerApp, Route: "block",
			trafficCondition: trafficCondition{TrafficMetric: "connections", TrafficWindow: "minute", TrafficLimit: "2", TrafficNetwork: "mobile"},
		}}})
		first := openPool(t, r)
		defer first.Close()
		// DNS messages add data but are not connection opens.
		if rotationLookup(t, r, readerApp) != guardOne {
			t.Fatal("unexpected DNS path")
		}
		r.conf.Env.Network = "wifi"
		r.meter.configure(&r.conf, nil, time.Now())
		for range 3 {
			if nextPoolServer(t, r) != guardOne {
				t.Fatal("counted Wi-Fi against mobile threshold")
			}
		}
		r.conf.Env.Network = "mobile"
		r.meter.configure(&r.conf, nil, time.Now())
		conn, err := r.dial(t.Context(), "udp", source, target)
		if err != nil {
			t.Fatal(err)
		}
		conn.Close()
		if _, err = r.dial(t.Context(), "tcp", source, target); err == nil {
			t.Fatal("allowed third mobile connection")
		}
		r.stats.recheck(r, false)
		if !r.stats.active[first] {
			t.Fatal("ordinary rule stopped an existing stream")
		}
		time.Sleep(time.Minute)
		if nextPoolServer(t, r) != guardOne {
			t.Fatal("expired opens still counted")
		}
	})
}

func TestBudgetFailedDNSAttemptReleasesAllowance(t *testing.T) {
	q, msg := dnsQuery(t, "files.example.test", dnsmessage.TypeA)
	reply := addressAnswer(msg, []netip.Addr{target.Addr()})
	limit := int64(len(q) + len(reply))
	r := budgetRouter(t, profile{Budgets: []dataBudget{{ID: guardOne, Name: "Lookups", Limit: limit, Period: "day", Block: true, Enabled: true}}})
	r.links[guardOne].conf.DNS = []string{"10.0.0.1", "10.0.0.2"}
	s := dnsSession{ctx: t.Context(), r: r, epoch: r.epoch, open: func(_ context.Context, _ uint64, id, proto string, addr netip.AddrPort) (net.Conn, error) {
		if addr.Addr().String() == "10.0.0.1" {
			return nil, errOffline
		}
		return dnsPeer(proto, func([]byte) []byte { return reply }), nil
	}}
	p := packet{owner: owner{App: readerApp}, IP: dnsV4, Protocol: "udp", Port: 53}
	if len(parseDNS(t, s.resolve(p, source.Port(), q)).Answers) != 1 {
		t.Fatal("failed resolver held allowance against retry")
	}
	if total := r.meter.drain(time.Now(), false)["personal"].Budgets[guardOne]; total.Used != limit || total.reserved != 0 {
		t.Fatal(total)
	}
	if msg := parseDNS(t, s.resolve(p, source.Port(), q)); msg.RCode != dnsmessage.RCodeRefused {
		t.Fatal("allowed a query after exhaustion")
	}
}
