package main

import (
	"context"
	"encoding/json"
	"errors"
	"net"
	"net/netip"
	"slices"
	"strings"
	"testing"
	"time"

	"golang.org/x/sys/unix"
	"lunanet/tailnet"
)

func directFirstRouter(t *testing.T) (*router, *testPath) {
	t.Helper()
	r := testRouter(t, profile{Route: "vpn", Fallback: "other", TailRoutes: true, Rules: []rule{
		{Name: "Direct first", Enabled: true, Route: "direct", Fallback: matchingTail, IPs: "local, 127.0.0.1, 100.64.0.12"},
	}})
	path := &testPath{status: tailnet.Status{State: "Running", Suffix: "home.ts.net", Peers: []tailnet.Peer{{
		Name: "nas.home.ts.net", IPs: []string{"100.64.0.12"}, Routes: []string{"192.168.42.0/24", "fd01::/64", "127.0.0.1/32", "0.0.0.0/0"},
	}}}}
	addTestLink(r, connection{ID: "home", Name: "Home", Kind: "tail"}, path)
	addTestLink(r, connection{ID: "vpn", Kind: "wg"}, &testPath{dial: func(context.Context) (net.Conn, error) {
		t.Fatal("tried the commercial VPN")
		return nil, errOffline
	}})
	r.conf.Profile.Enabled = []string{"home", "vpn"}
	return r, path
}

func TestDirectFirstTCP(t *testing.T) {
	r, path := directFirstRouter(t)
	listener, err := net.Listen("tcp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer listener.Close()
	dst := listener.Addr().(*net.TCPAddr).AddrPort()
	calls := 0
	path.dial = func(context.Context) (net.Conn, error) {
		calls++
		client, server := net.Pipe()
		t.Cleanup(func() { server.Close() })
		return client, nil
	}
	dial := func() map[string]any {
		t.Helper()
		c, err := r.dial(t.Context(), "tcp", source, dst)
		if err != nil {
			t.Fatal(err)
		}
		c.Close()
		return r.stats.poll()[0]
	}
	row := dial()
	if row["route"] != "direct" || calls != 0 {
		t.Fatal("successful direct connection must win", row)
	}
	listener.Close()
	row = dial()
	info := row["details"].(map[string]any)
	if row["route"] != "home" || calls != 1 || info["attempts"] != 2 || info["backupUsed"] != true ||
		info["directFailure"] == nil || info["fallbackName"] != "Home" || info["requestedRoute"] != "direct" {
		t.Fatal("failed direct connection must try the matching network", row)
	}
}

func TestDirectFirstScopeAndPriority(t *testing.T) {
	r, path := directFirstRouter(t)
	direct := attempt{id: "direct"}
	backup := attempt{id: "home", alternate: true}
	test := func(ip, proto string, expected ...attempt) {
		t.Helper()
		p := packet{IP: netip.MustParseAddr(ip), Protocol: proto}
		d := r.choose(p)
		if got := r.attempts(p, d); !slices.Equal(got, expected) {
			t.Fatalf("%s %s chose %+v (%+v), want %+v", ip, proto, got, d, expected)
		}
	}
	const home = "192.168.42.5"
	test(home, "tcp", direct, backup)
	test(home, "udp", direct, backup)
	test("192.168.99.10", "tcp", direct)
	test("100.64.0.12", "tcp", direct, backup)
	r.conf.Env.LANRoutes = []netip.Prefix{}
	test(home, "udp", backup)
	test("fd01::5", "udp", backup)
	test(home, "tcp", backup)
	test("fd01::5", "tcp", backup)
	test("100.64.0.12", "tcp", backup)
	test("192.168.99.10", "tcp", direct)
	r.conf.Env.LANRoutes = []netip.Prefix{netip.MustParsePrefix("192.168.42.0/24")}
	test(home, "udp", direct, backup)
	r.conf.Profile.TailRoutes = false
	test(home, "tcp", direct, backup)
	r.conf.Profile.NoDirect = true
	test(home, "tcp")
	r.conf.Profile.NoDirect = false
	r.conf.Profile.RequireOwner = true
	test(home, "tcp")
	r.conf.Profile.RequireOwner = false
	r.conf.Profile.Lists = []filterList{{Enabled: true, Text: home}}
	if err := r.conf.Profile.compile(); err != nil {
		t.Fatal(err)
	}
	test(home, "tcp")
	r.conf.Profile.Lists = nil
	work := &testPath{status: path.status}
	addTestLink(r, connection{ID: "work", Kind: "tail"}, work)
	test(home, "tcp", direct)
	work.status = tailnet.Status{State: "Unavailable"}
	test(home, "tcp", direct)
	path.status = tailnet.Status{State: "Unavailable"}
	test(home, "tcp", direct)
}

func TestTraceMatchingBackup(t *testing.T) {
	r, _ := directFirstRouter(t)
	previous := runtimeRouter
	runtimeRouter = r
	t.Cleanup(func() { runtimeRouter = previous })
	r.conf.Env.LANRoutes = []netip.Prefix{}
	trace := func(ip, proto, down string, env ...network) map[string]any {
		t.Helper()
		from := r.conf.Env
		if len(env) != 0 {
			from = env[0]
		}
		data, err := json.Marshal(map[string]any{"op": "trace", "settings": r.conf, "simulation": failureScenario{Down: []string{down}},
			"packet": packet{IP: netip.MustParseAddr(ip), Protocol: proto, Port: 443, network: from}})
		if err != nil {
			t.Fatal(err)
		}
		result, err := call(data, -1)
		if err != nil {
			t.Fatal(err)
		}
		return result.(map[string]any)
	}
	const home = "192.168.42.5"
	tcp := trace(home, "tcp", "")
	if tcp["tailBackup"] != "home" || tcp["backupMatch"] != "192.168.42.0/24" || tcp["directSkipped"] != true ||
		!slices.Equal(tcp["available"].([]string), []string{"home"}) {
		t.Fatal(tcp)
	}
	udp := trace(home, "udp", "")
	if udp["directSkipped"] != true || !slices.Equal(udp["available"].([]string), []string{"home"}) {
		t.Fatal(udp)
	}
	down := trace(home, "tcp", "home")
	if down["tailBackupReason"] != "unavailable" || !slices.Equal(down["available"].([]string), []string{"direct"}) {
		t.Fatal(down)
	}
	other := trace("192.168.1.1", "tcp", "")
	if other["tailBackupReason"] != "unknown" || other["tailBackup"] != "block" {
		t.Fatal(other)
	}
	r.conf.Env.Network = "mobile"
	r.conf.Profile.Rules[0].Fallback = "home"
	other = trace("192.168.1.1", "tcp", "")
	if other["tailBackupReason"] != "noRoute" || !slices.Equal(other["available"].([]string), []string{"direct"}) {
		t.Fatal(other)
	}
	down = trace(home, "tcp", "home")
	if down["tailBackupReason"] != "disconnected" || !slices.Equal(down["available"].([]string), []string{"direct"}) {
		t.Fatal(down)
	}
	if named := trace(home, "tcp", ""); named["directSkipped"] != true || named["backupMatch"] != "192.168.42.0/24" {
		t.Fatal(named)
	}
	if changed := trace(home, "tcp", "", network{Network: "wifi"}); changed["lanUnknown"] != true ||
		!slices.Equal(changed["available"].([]string), []string{"direct", "home"}) {
		t.Fatal(changed)
	}
	r.conf.Env = network{Network: "wifi", SSID: "Home", LANRoutes: []netip.Prefix{netip.MustParsePrefix("192.168.42.0/24")}}
	if changed := trace(home, "tcp", "", network{Network: "wifi", SSID: "Work"}); changed["lanUnknown"] != true {
		t.Fatal(changed)
	}
	if wifi := trace(home, "tcp", ""); wifi["lanMatch"] != "192.168.42.0/24" || wifi["directSkipped"] != false {
		t.Fatal(wifi)
	}
}

func TestNamedBackupIsScopedToSelectedNetwork(t *testing.T) {
	r, home := directFirstRouter(t)
	r.conf.Profile.Rules[0].Fallback = "home"
	r.conf.Env.LANRoutes = []netip.Prefix{netip.MustParsePrefix("192.168.1.0/24"), netip.MustParsePrefix("128.0.0.0/1")}
	work := &testPath{status: home.status}
	addTestLink(r, connection{ID: "work", Kind: "tail"}, work)
	p := packet{IP: netip.MustParseAddr("192.168.42.5"), Protocol: "tcp"}
	want := func(ids ...string) {
		t.Helper()
		d := r.choose(p)
		var got []string
		for _, a := range r.attempts(p, d) {
			got = append(got, a.id)
		}
		if !slices.Equal(got, ids) {
			t.Fatalf("got %v, want %v (%+v)", got, ids, d)
		}
	}
	want("home")
	r.conf.Profile.Rules[0].Fallback = matchingTail
	want("direct")
	r.conf.Profile.Rules[0].Fallback = "home"
	r.conf.Profile.TailRoutes = false
	r.conf.Profile.Rules[0].Route = "lan"
	want("home")
	r.conf.Profile.NoDirect = true
	want()
	r.conf.Profile.NoDirect = false
	r.conf.Profile.Rules = nil
	r.conf.Profile.Route, r.conf.Profile.Fallback = "direct", "home"
	want("home")
	home.status.Peers = nil
	want("direct")
	home.status.State = "Unavailable"
	want("direct")
	r.conf.Profile.Fallback = "vpn"
	want("direct", "vpn")
	r.conf.Profile.Fallback = "work"
	p.IP = netip.MustParseAddr("203.0.113.1")
	want("direct", "work")
}

func TestPrivateBackupDial(t *testing.T) {
	for _, backup := range []string{"home", matchingTail} {
		t.Run(backup, func(t *testing.T) {
			r, home := directFirstRouter(t)
			r.conf.Profile.Rules[0].Fallback = backup
			dst := netip.MustParseAddrPort("192.168.42.10:443")
			direct := addTestLink(r, connection{ID: "direct"}, &testPath{dial: func(context.Context) (net.Conn, error) {
				t.Fatal("attempted direct with no local route")
				return nil, errOffline
			}})
			r.conf.Env = network{Network: "mobile", LANRoutes: []netip.Prefix{}}
			pipe := func(ctx context.Context) (net.Conn, error) {
				until, ok := ctx.Deadline()
				if !ok || time.Until(until) < 5*time.Second {
					t.Error("Tailscale must receive the full dial budget")
				}
				client, server := net.Pipe()
				t.Cleanup(func() { server.Close() })
				return client, nil
			}
			home.dial = pipe
			for _, proto := range []string{"tcp", "udp"} {
				c, err := r.dial(t.Context(), proto, source, dst)
				if err != nil {
					t.Fatal(err)
				}
				c.Close()
				row := r.stats.poll()[0]
				info := row["details"].(map[string]any)
				if row["route"] != "home" || info["attempts"] != 1 || info["directSkipped"] != true ||
					info["directAttemptMs"] != nil || info["tailAttemptMs"] == nil || info["viaSubnet"] != "192.168.42.0/24" {
					t.Fatal(row)
				}
			}
			home.dial = func(context.Context) (net.Conn, error) { return nil, tailnet.ErrRouteNotReady }
			checkFailure := func() (map[string]any, map[string]any) {
				t.Helper()
				if _, err := r.dial(t.Context(), "tcp", source, dst); err == nil {
					t.Fatal("expected failed connection")
				}
				row := r.stats.poll()[0]
				info := row["details"].(map[string]any)
				if row["route"] != "home" || row["tunnel"] != "Home" || row["status"] != "failed" ||
					info["backupUsed"] != nil || info["tailAttemptMs"] == nil || info["requestedRoute"] != "direct" {
					t.Fatal(row)
				}
				return row, info
			}
			row, info := checkFailure()
			if info["directSkipped"] != true || info["attempts"] != 1 || !strings.Contains(row["failure"].(string), "isn’t ready") {
				t.Fatal(row)
			}
			r.conf.Env = network{Network: "wifi", LANRoutes: []netip.Prefix{netip.MustParsePrefix("192.168.0.0/16"), netip.MustParsePrefix("192.168.42.0/24")}}
			direct.wire = &testPath{dial: func(ctx context.Context) (net.Conn, error) {
				if until, ok := ctx.Deadline(); !ok || time.Until(until) > 2*time.Second {
					t.Fatal("incorrect local dial budget")
				}
				return nil, unix.ECONNREFUSED
			}}
			home.dial = func(context.Context) (net.Conn, error) { return nil, context.DeadlineExceeded }
			row, info = checkFailure()
			if info["attempts"] != 2 || info["directAttemptMs"] == nil || info["lanMatch"] != "192.168.42.0/24" ||
				!strings.Contains(info["directFailure"].(string), "refused") || !strings.Contains(row["failure"].(string), "timed out") {
				t.Fatal(row)
			}
			r.conf.Env.LANRoutes = nil
			home.dial = func(context.Context) (net.Conn, error) { return nil, errors.New("private config contents") }
			row, info = checkFailure()
			if info["lanUnknown"] != true || info["attempts"] != 2 || strings.Contains(row["failure"].(string), "private config") {
				t.Fatal(row)
			}
			r.conf.Env.LANRoutes = []netip.Prefix{netip.MustParsePrefix("192.168.42.0/24")}
			direct.wire = &testPath{dial: func(context.Context) (net.Conn, error) {
				client, server := net.Pipe()
				t.Cleanup(func() { server.Close() })
				return client, nil
			}}
			c, err := r.dial(t.Context(), "tcp", source, dst)
			if err != nil {
				t.Fatal(err)
			}
			defer c.Close()
			if row := r.stats.poll()[0]; row["route"] != "direct" || row["status"] != "active" {
				t.Fatal(row)
			}
			r.conf.Env.LANRoutes = []netip.Prefix{}
			r.stats.recheck(r, false)
			if row := r.stats.poll()[0]; row["status"] != "closed" {
				t.Fatal("direct connection survived loss of its LAN route", row)
			}
		})
	}
}
