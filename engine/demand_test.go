package main

import (
	"context"
	"net"
	"net/netip"
	"slices"
	"testing"
	"testing/synctest"
	"time"

	"lunanet/wg"
)

func demandLink(t *testing.T, idle time.Duration, start func(context.Context, wg.Config) (wirePath, error)) *link {
	t.Helper()
	ctx, cancel := context.WithCancel(t.Context())
	l := &link{ctx: ctx, cancel: cancel, done: make(chan struct{}), life: newWireLifecycle(idle), cfg: connection{ID: "spare", Kind: "wg", Group: "test"},
		deviceIPs: []netip.Addr{netip.MustParseAddr("10.5.0.2")}, deviceRoutes: []netip.Prefix{netip.MustParsePrefix("192.0.2.0/24")}}
	go l.runWire(start)
	t.Cleanup(l.close)
	return l
}

func pipePath(t *testing.T) *testPath {
	return &testPath{ready: true, last: time.Now(), dial: func(context.Context) (net.Conn, error) {
		c, peer := net.Pipe()
		t.Cleanup(func() { peer.Close() })
		return c, nil
	}}
}

func TestOnDemandSharedStartupAndIdle(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		var paths []*testPath
		gate := make(chan struct{})
		l := demandLink(t, time.Minute, func(ctx context.Context, _ wg.Config) (wirePath, error) {
			p := pipePath(t)
			paths = append(paths, p)
			select {
			case <-gate:
				return p, nil
			case <-ctx.Done():
				return nil, ctx.Err()
			}
		})
		open := func(ctx context.Context, reason string) <-chan net.Conn {
			result := make(chan net.Conn, 1)
			go func() {
				c, err := l.dialFor(ctx, "tcp", target, socketOrigin{reason: reason})
				if err != nil && ctx.Err() == nil {
					t.Error(err)
				}
				result <- c
			}()
			return result
		}
		time.Sleep(2 * time.Minute)
		if len(paths) != 0 || l.status().State != "Sleeping" {
			t.Fatal("started without a request")
		}
		app := open(t.Context(), "org.example.reader")
		synctest.Wait()
		ctx, cancel := context.WithCancel(t.Context())
		canceled := open(ctx, "org.example.player")
		dns := open(t.Context(), "dns:org.example.reader")
		synctest.Wait()
		if l.status().Demand.Users != 3 {
			t.Fatal("pending callers missing")
		}
		cancel()
		if <-canceled != nil {
			t.Fatal("canceled caller acquired a connection")
		}
		close(gate)
		a, b := <-app, <-dns
		d := l.status().Demand
		if len(paths) != 1 || d.Users != 2 || len(d.History) != 1 || d.History[0].Reason != "org.example.reader" {
			t.Fatalf("concurrent requests did not share one start: %+v", d)
		}
		a.Close()
		a.Close()
		time.Sleep(2 * time.Minute)
		d = l.status().Demand
		if paths[0].closed.Load() || d.IdleUntil != 0 || !slices.Equal(d.Reasons, []string{"dns:org.example.reader"}) {
			t.Fatalf("last DNS user lost: %+v", d)
		}
		b.Close()
		if l.status().Demand.IdleUntil != time.Now().Add(time.Minute).UnixMilli() {
			t.Fatal("idle timer did not begin on last close")
		}
		time.Sleep(55 * time.Second)
		c := <-open(t.Context(), "check")
		time.Sleep(10 * time.Second)
		if paths[0].closed.Load() {
			t.Fatal("old idle timer interrupted an active check")
		}
		c.Close()
		time.Sleep(time.Minute)
		synctest.Wait()
		h := l.status()
		if !paths[0].closed.Load() || h.State != "Sleeping" || h.Demand.History[0].Action != "sleep" {
			t.Fatalf("still running: %+v", h)
		}
		next := <-open(t.Context(), "download")
		defer next.Close()
		if len(paths) != 2 || l.status().Demand.History[0].Reason != "download" {
			t.Fatal("did not reopen for a download")
		}
	})
}

func TestOnDemandModeEditsKeepStreams(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		starts := 0
		l := demandLink(t, 0, func(context.Context, wg.Config) (wirePath, error) {
			starts++
			return pipePath(t), nil
		})
		synctest.Wait()
		c, err := l.dial(t.Context(), "tcp", target.String())
		if err != nil {
			t.Fatal(err)
		}
		l.updateWire(l.cfg, 2*time.Minute)
		time.Sleep(3 * time.Minute)
		if l.status().Demand.Users != 1 || starts != 1 {
			t.Fatal("existing stream lost when changing to on demand")
		}
		c.Close()
		time.Sleep(65 * time.Second)
		l.updateWire(l.cfg, time.Minute)
		synctest.Wait()
		if l.status().State != "Sleeping" {
			t.Fatal("shorter idle time did not take effect")
		}
		l.updateWire(l.cfg, 0)
		time.Sleep(time.Hour)
		if l.status().Demand != nil || starts != 2 {
			t.Fatal("fixed server was not restarted immediately")
		}
	})
}

func TestOnDemandFailureDoesNotLoopOrWakeForUnroutableTraffic(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		starts := 0
		l := demandLink(t, time.Minute, func(context.Context, wg.Config) (wirePath, error) {
			starts++
			if starts == 1 {
				return nil, errOffline
			}
			return pipePath(t), nil
		})
		if _, err := l.dial(t.Context(), "tcp", "[2001:db8::3]:443"); err == nil || starts != 0 {
			t.Fatal("started for ineligible peer")
		}
		if _, err := l.dial(t.Context(), "tcp", target.String()); err == nil || l.status().State != "StartFailed" {
			t.Fatal("missing startup failure")
		}
		time.Sleep(time.Minute)
		if starts != 1 || l.status().State != "Sleeping" {
			t.Fatal("retry loop without demand")
		}
		c, err := l.dial(t.Context(), "tcp", target.String())
		if err != nil {
			t.Fatal("next request could not retry")
		}
		c.Close()
	})
}

func TestOnDemandUDPWaitsBeforeFallback(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		p := pipePath(t)
		p.ready = false
		l := demandLink(t, time.Minute, func(context.Context, wg.Config) (wirePath, error) { return p, nil })
		r := &router{links: map[string]*link{"spare": l}, conf: settings{Connections: []connection{l.cfg}}}
		for _, route := range []string{"spare", "group:test"} {
			got := r.attempts(packet{Protocol: "udp", IP: target.Addr()}, decision{Route: route, Fallback: "direct"})
			if len(got) != 2 || got[0].id != "spare" || got[1].id != "direct" || l.status().State != "Sleeping" {
				t.Fatalf("standby route skipped or started while planning: %+v", got)
			}
		}
		ctx, cancel := context.WithTimeout(t.Context(), time.Second)
		defer cancel()
		if c, err := l.dial(ctx, "udp", target.String()); err == nil || c != nil || l.status().Demand.Users != 0 {
			t.Fatal("unconfirmed datagram released")
		}
		p.ready = true
		c, err := l.dial(t.Context(), "udp", target.String())
		if err != nil {
			t.Fatal(err)
		}
		c.Close()
	})
}

func TestOnDemandLastCancellationAllowsANewCaller(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		started, canceled, unwind := make(chan struct{}), make(chan struct{}), make(chan struct{})
		starts := 0
		l := demandLink(t, time.Minute, func(ctx context.Context, _ wg.Config) (wirePath, error) {
			starts++
			if starts == 1 {
				close(started)
				<-ctx.Done()
				close(canceled)
				<-unwind
				return nil, ctx.Err()
			}
			return pipePath(t), nil
		})
		ctx, cancel := context.WithCancel(t.Context())
		go func() {
			if _, err := l.dial(ctx, "tcp", target.String()); err == nil {
				t.Error("canceled dial succeeded")
			}
		}()
		<-started
		cancel()
		<-canceled
		result := make(chan net.Conn, 1)
		go func() {
			c, _ := l.dial(t.Context(), "tcp", target.String())
			result <- c
		}()
		synctest.Wait()
		close(unwind)
		c := <-result
		if c == nil || starts != 2 || l.status().Demand.Users != 1 {
			t.Fatal("new caller inherited canceled startup")
		}
		c.Close()
	})
}

func TestOnDemandSleepsWithoutLosingAssignment(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		l := demandLink(t, time.Minute, func(context.Context, wg.Config) (wirePath, error) {
			return pipePath(t), nil
		})
		r := &router{assignments: new(serverAssignments), links: map[string]*link{"spare": l}, conf: settings{
			Profile:     profile{ServerSelection: selectionPreferences{Stick: "app", Minutes: 5}},
			Connections: []connection{l.cfg}}}
		path := pipePath(t)
		other := addTestLink(r, connection{ID: "other", Kind: "wg", Group: "test"}, path)
		defer other.close()
		p := packet{owner: owner{App: "example.reader"}, IP: target.Addr(), Protocol: "udp"}
		d := decision{Route: "group:test"}
		options := r.attempts(p, d)
		if len(options) != 2 || options[0].id != "other" {
			t.Fatal("fresh selection ignored confirmed active peer")
		}
		r.assignments.record(p, l.cfg.ID, options[1].choice, time.Now())
		if a := r.attempts(p, d)[0]; a.id != "spare" || a.choice.Reason != "stable" {
			t.Fatal("sleep displaced a valid assignment")
		}
		p.IP = netip.MustParseAddr("2001:db8::2")
		if a := r.attempts(p, d); len(a) != 1 || a[0].id != "other" {
			t.Fatal("ineligible standby server offered for IPv6")
		}
		named := decision{Route: "spare", Fallback: "other"}
		if a := r.attempts(p, named); len(a) != 1 || a[0].id != "other" || !a[0].alternate {
			t.Fatal("named IPv4-only VPN offered for IPv6")
		}
		if got := r.dnsTargets("spare", decision{Resolver: "203.0.113.3"}, "udp"); len(got) != 0 {
			t.Fatal("resolver outside the VPN's routes was offered")
		}
		time.Sleep(6 * time.Minute)
		p.IP = target.Addr()
		if a := r.attempts(p, d)[0]; a.id != "other" || l.status().State != "Sleeping" {
			t.Fatal("expired reuse or preview woke the server")
		}
		path.ready = false
		p.Protocol = "tcp"
		if a := r.attempts(p, d)[0]; a.id != "other" || a.choice.Reason != "running" {
			t.Fatal("fresh TCP selection should reuse the running VPN without waking the spare")
		}
		observeTCP(r, "other", 0)
		observeTCP(r, "other", 0)
		if a := r.attempts(p, d)[0]; a.id != "spare" {
			t.Fatal("repeated failures kept a degraded tunnel ahead of an eligible standby")
		}
	})
}
