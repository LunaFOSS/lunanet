package main

import (
	"bytes"
	"context"
	"io"
	"net"
	"net/netip"
	"slices"
	"sync"
	"sync/atomic"
	"testing"
	"testing/synctest"
	"time"

	"golang.org/x/net/dns/dnsmessage"
)

func TestBandwidthSharedAcrossStreamsAndIndependentDirections(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		r := budgetRouter(t, profile{Rules: []rule{
			{Enabled: true, Name: "VPN", bandwidthAction: bandwidthAction{UploadRate: 1000, DownloadRate: 2000, BandwidthRoute: travelPool}},
			{Enabled: true, Name: "Reader", Apps: readerApp, bandwidthAction: bandwidthAction{TrafficPriority: "high", UploadRate: 2000}},
			{Enabled: true, Name: "Later", bandwidthAction: bandwidthAction{TrafficPriority: "low"}},
		}})
		var wires []*previewWire
		r.links[guardOne].wire.(*testPath).dial = func(context.Context) (net.Conn, error) {
			wire := new(previewWire)
			wires = append(wires, wire)
			return wire, nil
		}
		a, b := openPool(t, r), openPool(t, r)
		want := bytes.Repeat([]byte("test"), 125)
		wire := wires[0]
		wire.input.Reset(want)
		start := time.Now()
		for i, c := range []*tracked{a, b} {
			if n, err := c.Write(want); n != len(want) || err != nil || !bytes.Equal(wires[i].output.Bytes(), want) {
				t.Fatal("incomplete stream", n, err)
			}
		}
		if elapsed := time.Since(start); elapsed != 950*time.Millisecond {
			t.Fatalf("two connections did not share one upload allowance: %v", elapsed)
		}
		buf := make([]byte, len(want))
		if _, err := io.ReadFull(a, buf); err != nil || !bytes.Equal(buf, want) {
			t.Fatal("bad read", err)
		}
		if elapsed := time.Since(start); elapsed != 1150*time.Millisecond {
			t.Fatal("wrong download allowance", elapsed)
		}
		a.Close()
		b.Close()
		info := r.stats.poll()[0]["details"].(map[string]any)["bandwidth"].(rateReport)
		if info.UploadWait != 450 || info.DownloadWait != 200 || info.TrafficPriority != "high" || info.PriorityRule != "Reader" || info.UploadRule != "VPN" {
			t.Fatal(info)
		}
	})
}

func TestBandwidthRecheckAndCloseReleaseBlockedTransfers(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		for _, remove := range []bool{true, false} {
			r := budgetRouter(t, profile{Rules: []rule{{Name: "Pause", Enabled: true, bandwidthAction: bandwidthAction{UploadRate: 1}}}})
			wire := new(previewWire)
			r.links[guardOne].wire.(*testPath).dial = func(context.Context) (net.Conn, error) { return wire, nil }
			c := openPool(t, r)
			done := make(chan error, 1)
			go func() { _, err := c.Write([]byte("abcdef")); done <- err }()
			synctest.Wait()
			if info := r.stats.poll()[0]["details"].(map[string]any)["bandwidth"].(rateReport); !info.Waiting {
				t.Fatal("missing active wait", info)
			}
			if got := wire.output.String(); got != "a" {
				t.Fatal("first byte", got)
			}
			if remove {
				r.conf.Profile.Rules = nil
				if err := r.conf.Profile.compile(); err != nil {
					t.Fatal(err)
				}
				r.stats.recheck(r, false)
			} else {
				c.Close()
			}
			select {
			case err := <-done:
				if remove && (err != nil || wire.output.String() != "abcdef") || !remove && err != net.ErrClosed {
					t.Fatal(remove, err)
				}
			case <-time.After(time.Millisecond):
				t.Fatal("stuck after cancellation", remove)
			}
			c.Close()
		}
	})
}

func TestBandwidthPriorityPerAppUnderContention(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		var q rateQueue
		ctx, cancel := context.WithCancel(t.Context())
		defer cancel()
		caps := []rateCap{{"personal", "shared", 10000}}
		var totals [3]atomic.Int64
		var group sync.WaitGroup
		for i, priority := range []string{"high", "normal", "low"} {
			sockets := 1
			if priority == "low" {
				sockets = 8
			}
			for range sockets {
				group.Go(func() {
					var waited rateWait
					for q.acquire(ctx, nil, caps, priority, priority, 100, &waited) == nil {
						totals[i].Add(100)
					}
				})
			}
		}
		time.Sleep(7 * time.Second)
		cancel()
		group.Wait()
		for i, want := range []int64{40000, 20000, 10000} {
			if got := totals[i].Load(); got < want-1000 || got > want+1000 {
				t.Errorf("app %d received %d bytes, expected about %d", i, got, want)
			}
		}
	})
}

type datagramSink struct {
	previewWire
	writes int
}

func (c *datagramSink) Write(p []byte) (int, error) { c.writes++; return c.previewWire.Write(p) }

func TestBandwidthDatagramsDNSAndBudgets(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		r := budgetRouter(t, profile{Rules: []rule{{Enabled: true, Apps: readerApp, bandwidthAction: bandwidthAction{UploadRate: 500, DownloadRate: 500}}}})
		wire := new(datagramSink)
		r.links[guardOne].wire.(*testPath).dial = func(context.Context) (net.Conn, error) { return wire, nil }
		c, err := r.dial(t.Context(), "udp", source, target)
		if err != nil {
			t.Fatal(err)
		}
		start := time.Now()
		if n, err := c.Write(make([]byte, 100)); n != 100 || err != nil || wire.writes != 1 || time.Since(start) != 150*time.Millisecond {
			t.Fatal("UDP split or unpaced", n, err, wire.writes, time.Since(start))
		}
		c.Close()
		if via := rotationLookup(t, r, readerApp); via != guardOne {
			t.Fatal(via)
		}
		rows := r.stats.poll()
		f := rows[len(rows)-1]["details"].(map[string]any)["bandwidth"].(rateReport)
		if f.DownloadWait == 0 || f.UploadWait == 0 {
			t.Fatal("DNS bypass", f)
		}
		limited := budgetRouter(t, profile{Rules: r.conf.Profile.Rules, Budgets: []dataBudget{
			{ID: guardOne, Name: "Daily", Enabled: true, Period: "day", Limit: 13, Block: true},
		}})
		stream := openPool(t, limited)
		if n, err := stream.Write(make([]byte, 100)); n != 13 || err != errBudget {
			t.Fatal("limit bypass", n, err)
		}
		stream.Close()
	})
}

func TestBandwidthPathAndPreview(t *testing.T) {
	first := rule{Enabled: true, ID: "vpn", Name: "Primary", bandwidthAction: bandwidthAction{DownloadRate: 1, BandwidthRoute: guardOne}}
	second := rule{Enabled: true, ID: "fallback", Name: "Backup", bandwidthAction: bandwidthAction{DownloadRate: 200, BandwidthRoute: guardTwo}}
	r := budgetRouter(t, profile{Fallback: guardTwo, Rules: []rule{first, second}})
	delete(r.links, guardOne)
	c := openPool(t, r)
	if c.tunnel.ID != guardTwo || c.limiter.current.Load().report.DownloadRule != "Backup" {
		t.Fatal("wrong backup limit")
	}
	c.Close()
	p := packet{owner: owner{App: readerApp}, IP: target.Addr(), Protocol: "tcp", Port: 443}
	result := r.tracePacket(p, time.Now(), failureScenario{}, false)
	if b, ok := result["bandwidth"].(rateReport); !ok || b.DownloadRate != 200 {
		t.Fatal("trace missing actual path", result)
	}
	prev := profile{Route: guardOne, Rules: []rule{first}}
	first.DownloadRate = 450
	draft := profile{Route: guardOne, Rules: []rule{first}}
	row := replaySample()
	change := previewPlan(t, prev, draft).compare(&row, true)
	if !slices.Equal(change.Changes, []string{"rules"}) || change.Proposed["bandwidth"].(rateReport).DownloadRate != 450 {
		t.Fatalf("missing edited rate: %+v", change)
	}
}

func TestBandwidthValidationAndWebsiteInspection(t *testing.T) {
	for _, a := range []bandwidthAction{{DownloadRate: -1}, {UploadRate: 1_000_000_000_001}, {TrafficPriority: "fast"}, {BandwidthRoute: "direct"}, {UploadRate: 1, BandwidthRoute: "group:"}} {
		r := rule{bandwidthAction: a}
		if r.compile() == nil {
			t.Fatal("accepted", a)
		}
	}
	r := rule{Enabled: true, Name: "Site", Domains: "files.example.test", bandwidthAction: bandwidthAction{DownloadRate: 1000}}
	pr := profile{Route: guardOne, Rules: []rule{r}}
	p := packet{Protocol: "tcp", Port: 443, IP: target.Addr()}
	if err := pr.compile(); err != nil || !pr.needsWebsite(&p, time.Now()) {
		t.Fatal("website-only bandwidth did not request name evidence", err)
	}
	r.Route = "block"
	if r.compile() == nil {
		t.Fatal("accepted bandwidth on blocked traffic")
	}
}

func TestBandwidthMixedSizesWithAnExtraPrivateCap(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		var q rateQueue
		shared := rateCap{"p", "shared", 10000}
		limits := []rateCap{shared, {"p", "private", 10000}}
		ctx, cancel := context.WithCancel(t.Context())
		defer cancel()
		var group sync.WaitGroup
		var large, small atomic.Int64
		transfer := func(caps []rateCap, app string, n int, total *atomic.Int64) {
			var wait rateWait
			for q.acquire(ctx, nil, caps, app, "normal", n, &wait) == nil {
				total.Add(int64(n))
			}
		}
		group.Go(func() { transfer(limits, "large", 200, &large) })
		synctest.Wait()
		group.Go(func() { transfer([]rateCap{shared}, "small", 10, &small) })
		time.Sleep(time.Second)
		cancel()
		group.Wait()
		if large.Load() < 4500 || small.Load() < 4500 || large.Load()+small.Load() > 10500 {
			t.Fatal("uneven service", large.Load(), small.Load())
		}
	})
}

func TestBandwidthDNSLocalWaitCannotTriggerBackup(t *testing.T) {
	for _, direction := range []string{"upload", "download"} {
		t.Run(direction, func(t *testing.T) {
			synctest.Test(t, func(t *testing.T) {
				a := bandwidthAction{BandwidthRoute: guardOne}
				if direction == "upload" {
					a.UploadRate = 1
				} else {
					a.DownloadRate = 1
				}
				r := budgetRouter(t, profile{DNS: guardOne, DNSFallback: "direct", Rules: []rule{{Enabled: true, bandwidthAction: a}}})
				r.conf.Env.Servers = []string{"192.0.2.53"}
				q, msg := dnsQuery(t, "files.example.test", dnsmessage.TypeA)
				var routes []string
				s := dnsSession{ctx: t.Context(), epoch: r.epoch, r: r, open: func(_ context.Context, _ uint64, id, proto string, _ netip.AddrPort) (net.Conn, error) {
					routes = append(routes, id)
					return dnsPeer(proto, func([]byte) []byte { return addressAnswer(msg, []netip.Addr{target.Addr()}) }), nil
				}}
				p := packet{owner: owner{App: readerApp}, IP: dnsV4, Protocol: "udp", Port: 53}
				if reply := parseDNS(t, s.resolve(p, source.Port(), q)); reply.RCode != dnsmessage.RCodeServerFailure {
					t.Fatal(reply.RCode, routes)
				}
				row := r.stats.poll()[0]
				if row["dnsResult"] != "TIMEOUT" || row["failure"] == nil || len(routes) > 1 || slices.Contains(routes, "direct") || direction == "upload" && len(routes) != 0 {
					t.Fatal("misreported timeout or backup", routes, row)
				}
			})
		})
	}
}

func TestBandwidthObservedAppChangeDuringDialAndTransfer(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		r := budgetRouter(t, profile{Rules: []rule{{
			Enabled: true, Apps: readerApp, Name: "While playing",
			stateCondition:  stateCondition{ObservedApp: "example.player", ObservedPhase: "foreground"},
			bandwidthAction: bandwidthAction{UploadRate: 10},
		}}})
		playing := false
		r.host = func(_ any, out any) error {
			reading := map[string]bool{"example.player": playing}
			switch v := out.(type) {
			case *owner:
				v.App = readerApp
				v.AppForeground = reading
			case *deviceState:
				v.AppForeground = reading
			}
			return nil
		}
		r.links[guardOne].wire.(*testPath).dial = func(context.Context) (net.Conn, error) {
			playing = true
			return new(previewWire), nil
		}
		if c, err := r.dial(t.Context(), "tcp", source, target); c != nil || err == nil {
			t.Fatal("opened with stale bandwidth after app switched during dial")
		}
		c := openPool(t, r)
		defer c.Close()
		r.poll()
		start := time.Now()
		if n, err := c.Write([]byte("abc")); n != 3 || err != nil || time.Since(start) != 200*time.Millisecond {
			t.Fatal("missing active limit", n, err, time.Since(start))
		}
		playing = false
		r.poll()
		start = time.Now()
		if n, err := c.Write([]byte("abc")); n != 3 || err != nil || time.Since(start) != 0 {
			t.Fatal("stale limit after app paused", n, err, time.Since(start))
		}
	})
}
