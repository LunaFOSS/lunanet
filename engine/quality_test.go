package main

import (
	"context"
	"errors"
	"io"
	"net"
	"net/netip"
	"syscall"
	"testing"
	"testing/synctest"
	"time"
)

type v4Wire struct{ *testPath }

func (v4Wire) Allows(ip netip.Addr) bool { return ip.Is4() }

func TestWireQualityExcludesCanceledDialsRefusalsAndMissingRoutes(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		path := &testPath{}
		l := &link{wire: v4Wire{path}}
		for _, cause := range []error{
			syscall.ECONNREFUSED,
			&net.OpError{Op: "connect", Net: "tcp", Err: errors.New("connection was refused")},
			context.Canceled, net.ErrClosed,
		} {
			path.dial = func(context.Context) (net.Conn, error) { return nil, cause }
			_, _ = l.dial(t.Context(), "tcp", target.String())
		}
		path.dial = func(context.Context) (net.Conn, error) { return nil, errOffline }
		_, _ = l.dial(t.Context(), "tcp", "[2001:db8::1]:443")
		_, _ = l.dial(t.Context(), "udp", target.String())
		ctx, cancel := context.WithCancel(t.Context())
		path.dial = func(context.Context) (net.Conn, error) { cancel(); return nil, errOffline }
		_, _ = l.dial(ctx, "tcp", target.String())
		if q := l.status().Quality; q != nil {
			t.Fatalf("recorded non-representative dials: %+v", q)
		}
		path.dial = func(ctx context.Context) (net.Conn, error) {
			<-ctx.Done()
			return nil, ctx.Err()
		}
		for range 2 {
			ctx, cancel := context.WithTimeout(t.Context(), time.Second)
			_, _ = l.dial(ctx, "tcp", target.String())
			cancel()
			time.Sleep(10 * time.Second)
		}
		q := l.status().Quality
		if !q.degraded() || q.Attempts != 2 || q.Successes != 0 {
			t.Fatalf("expected consecutive dial timeouts: %+v", q)
		}
		for _, delay := range []time.Duration{20, 60} {
			path.dial = func(context.Context) (net.Conn, error) {
				time.Sleep(delay * time.Millisecond)
				a, b := net.Pipe()
				b.Close()
				return a, nil
			}
			c, err := l.dial(t.Context(), "tcp", target.String())
			if err != nil {
				t.Fatal(err)
			}
			c.Close()
		}
		q = l.status().Quality
		if q.degraded() || q.Attempts != 4 || q.Successes != 2 || q.LatencyMs != 40 || q.JitterMs != 20 {
			t.Fatalf("unexpected recovery: %+v", q)
		}
		time.Sleep(280 * time.Second)
		q = l.status().Quality
		if q == nil || q.Attempts != 3 || q.Successes != 2 {
			t.Fatalf("old failure didn't age out independently: %+v", q)
		}
		time.Sleep(time.Minute)
		if l.status().Quality != nil {
			t.Fatal("inactive link kept expired measurements")
		}
	})
}

func TestWireQualityUsesForwardedBytesAcrossBusySeconds(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		r := testRouter(t, profile{Route: "vpn"})
		conn, peer := net.Pipe()
		defer peer.Close()
		l := addTestLink(r, connection{ID: "vpn", Kind: "wg"}, &testPath{
			dial: func(context.Context) (net.Conn, error) { return conn, nil },
		})
		c, err := r.dial(t.Context(), "udp", source, target)
		if err != nil {
			t.Fatal(err)
		}
		defer c.Close()
		transfer := func(from, to net.Conn, size int) {
			t.Helper()
			data := make([]byte, size)
			go from.Write(data)
			if _, err := io.ReadFull(to, make([]byte, size)); err != nil {
				t.Fatal(err)
			}
			synctest.Wait()
		}
		transfer(peer, c, 64<<10)
		time.Sleep(time.Second)
		transfer(peer, c, 256)
		transfer(c, peer, 48<<10)
		if q := l.status().Quality; q != nil {
			t.Fatalf("isolated bursts influenced selection: %+v", q)
		}
		time.Sleep(20 * time.Second)
		transfer(c, peer, 80<<10)
		transfer(peer, c, 16<<10)
		transfer(peer, c, 16<<10)
		q := l.status().Quality
		if q == nil || q.Attempts != 0 || q.DownBps != 48<<10 || q.UpBps != 64<<10 {
			t.Fatalf("transport, direction or idle time distorted rates: %+v", q)
		}
	})
}

func TestWireQualityTradesSpeedAgainstStableConnectTimes(t *testing.T) {
	fast := &tunnelQuality{Attempts: 10, Successes: 9, LatencyMs: 15, JitterMs: 6, DownBps: 1 << 20}
	bulk := &tunnelQuality{Attempts: 10, Successes: 9, LatencyMs: 120, JitterMs: 70, DownBps: 20 << 20}
	stable := &tunnelQuality{Attempts: 10, Successes: 10, LatencyMs: 90, JitterMs: 5, DownBps: 1 << 20}
	failing := &tunnelQuality{Attempts: 30, Successes: 28, Streak: 2, LatencyMs: 5, DownBps: 100 << 20}
	for mode, want := range map[string]*tunnelQuality{"latency": fast, "speed": bulk, "reliability": stable} {
		for _, alternative := range []*tunnelQuality{fast, bulk, stable, nil, failing} {
			if alternative != want && qualityCost(want, mode) >= qualityCost(alternative, mode) {
				t.Errorf("%s did not prefer %+v over %+v", mode, want, alternative)
			}
		}
	}
	if qualityCost(stable, "balanced") >= qualityCost(bulk, "balanced") || qualityCost(nil, "balanced") >= qualityCost(failing, "balanced") {
		t.Error("balanced route ignored unstable or failing links")
	}
}
