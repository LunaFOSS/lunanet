package main

import (
	"bytes"
	"context"
	"errors"
	"net"
	"net/netip"
	"slices"
	"strings"
	"testing"

	"lunanet/tailnet"
)

func TestRememberedDestinations(t *testing.T) {
	id := strings.Repeat("a", 36)
	other := strings.Repeat("b", 36)
	cfg := settings{
		Dir: t.TempDir(), Connections: []connection{{ID: id, Kind: "tail"}, {ID: other, Kind: "tail"}},
		Profile: profile{TailRoutes: true, Route: "provider", Fallback: "direct"},
	}
	var disk []byte
	var failWrite bool
	writes := 0
	write := func(key string, b []byte) error {
		if key != reservationKey || failWrite {
			return errOffline
		}
		writes++
		disk = bytes.Clone(b)
		return nil
	}
	r := &router{host: func(in, out any) error {
		req := in.(map[string]any)
		if req["key"] != reservationKey {
			return errOffline
		}
		switch req["op"] {
		case "read":
			if req["id"] == id {
				*out.(*[]byte) = bytes.Clone(disk)
			}
			return nil
		case "write":
			if req["id"] == id {
				return write(req["key"].(string), req["data"].([]byte))
			}
		}
		return errOffline
	}}
	defer r.stop()
	restart := func() {
		t.Helper()
		r.stop()
		if err := r.configure(cfg, -1); err != nil {
			t.Fatal(err)
		}
	}
	restart()
	c := r.claims[id]
	live := isolationMap("home")
	live.URL = "sensitive"
	live.Peers[0].ID = "sensitive"
	live.Peers[0].Routes = append(live.Peers[0].Routes, "0.0.0.0/0", "::/0")
	nas := packet{Query: true, Domain: "nas"}
	lan := packet{IP: netip.MustParseAddr("192.168.27.6")}
	failWrite = true
	if c.protect(live, write) == nil || !c.claimed(lan) || writes != 0 {
		t.Fatal("failed storage must keep the in-memory block and reject the new map")
	}
	failWrite = false
	if err := c.protect(live, write); err != nil {
		t.Fatal(err)
	}
	if err := c.protect(isolationMap("home"), write); err != nil || writes != 1 || bytes.Contains(disk, []byte("sensitive")) {
		t.Fatal("unchanged destinations should only be saved once, without peer IDs or sign-in data")
	}
	restart()
	c = r.claims[id]
	if r.claims[other].claimed(nas) {
		t.Fatal("copied a reservation into a different account")
	}
	for _, p := range []packet{nas, lan, {IP: netip.MustParseAddr("fd27::40")}, {Query: true, Domain: "new.home.ts.net"}} {
		if d := r.choose(p); d.Route != "block" || d.Fallback != "" || d.tailBlock != "unavailable" {
			t.Fatalf("disabled account lost protection on restart: %+v", d)
		}
	}
	if r.choose(packet{IP: target.Addr()}).Route != "provider" {
		t.Fatal("a default exit route was saved as a private subnet")
	}
	old := oldDestination{"address", "192.168.27.0/24"}
	if _, err := r.oldDestinations(id, &old); err == nil {
		t.Fatal("forgot a destination without an active account")
	}
	path := &testPath{status: live}
	addTestLink(r, cfg.Connections[0], path)
	r.claims[id] = c
	if _, err := r.oldDestinations(id, &old); err == nil {
		t.Fatal("forgot a live subnet")
	}
	empty := tailnet.Status{State: "Running", Suffix: live.Suffix}
	if err := c.protect(empty, write); err != nil {
		t.Fatal(err)
	}
	path.status = empty
	items, err := r.oldDestinations(id, nil)
	if err != nil || !slices.Contains(items, old) || !slices.Contains(items, oldDestination{"name", "nas"}) {
		t.Fatalf("missing retired destinations: %v %v", items, err)
	}
	if err := c.protect(live, write); err != nil {
		t.Fatal(err)
	}
	if _, err := r.oldDestinations(id, &old); err == nil {
		t.Fatal("forgot a subnet being restored by a pending map")
	}
	if err := c.protect(empty, write); err != nil {
		t.Fatal(err)
	}
	failWrite = true
	if _, err := r.oldDestinations(id, &old); err == nil || r.choose(lan).Route != "block" {
		t.Fatal("a failed removal lost protection")
	}
	failWrite = false
	if remaining, err := r.oldDestinations(id, &old); err != nil || len(remaining) != len(items)-1 || slices.Contains(remaining, old) {
		t.Fatalf("failed to remove the confirmed subnet: %v %v", remaining, err)
	}
	restart()
	if r.choose(lan).Route != "provider" || r.choose(nas).Route != "block" {
		t.Fatal("removing the subnet affected unrelated claims or was not persisted")
	}
	cfg.Connections = cfg.Connections[1:]
	if err := r.configure(cfg, -1); err != nil || r.claims[id] != nil || r.choose(nas).Route != "provider" {
		t.Fatal("retired account left stale claims")
	}
}

func TestUnreadableReservationsKeepBlockingPolicy(t *testing.T) {
	r := testRouter(t, profile{Route: "block"})
	s := settings{Dir: t.TempDir(), Connections: []connection{{ID: strings.Repeat("a", 36), Kind: "tail"}}, Profile: profile{Route: "direct", TailRoutes: true}}
	for _, data := range []string{"unreadable", "", "{}", `{"Names":[],"Suffixes":[],"Routes":["0.0.0.0/0"]}`, `{"Names":[""],"Suffixes":[],"Routes":[]}`} {
		r.host = func(in, out any) error {
			if data == "unreadable" {
				return errOffline
			}
			*out.(*[]byte) = []byte(data)
			return nil
		}
		if err := r.configure(s, -1); !errors.Is(err, errReservations) || r.conf.Profile.Route != "block" {
			t.Fatal("could not restore private routes but replaced blocking policy")
		}
	}
}

func TestPinnedDeviceNames(t *testing.T) {
	for _, size := range []int{1, 10} {
		rules := make([]rule, size)
		rules[0] = rule{Name: "Device", Enabled: true, Domains: "=Nas., =nas.home.ts.net, *.example.org, =example.org", IPs: "100.64.7.1", MatchAnyTarget: true, Route: "home", DNS: "home"}
		r := testRouter(t, profile{Route: "provider", Rules: rules})
		for _, name := range []string{"nas", "nas.home.ts.net", "example.org", "cdn.example.org"} {
			if d := r.choose(packet{Domain: name, Query: true}); d.Route != "home" || d.DNS != "home" || d.log.count != 1 {
				t.Fatalf("failed exact name or wildcard union with %d rules: %s", size, name)
			}
		}
		for _, name := range []string{"other.nas", "other.nas.home.ts.net", "work.ts.net"} {
			if d := r.choose(packet{Domain: name, Query: true}); d.Route != "provider" {
				t.Fatalf("exact name overmatched: %s", name)
			}
		}
	}
	for _, invalid := range []string{"=", "=*.example.org", "=example..org", "==host"} {
		if validDomain(invalid) {
			t.Errorf("accepted malformed exact match %q", invalid)
		}
	}
}

func TestNoFallbackAfterNewClaim(t *testing.T) {
	for _, backup := range []string{"direct", "provider2"} {
		t.Run(backup, func(t *testing.T) {
			r := testRouter(t, profile{Route: "provider", Fallback: backup, TailRoutes: true})
			home := &testPath{status: tailnet.Status{State: "Running", Suffix: "home.ts.net"}}
			addTestLink(r, connection{ID: "home", Kind: "tail"}, home)
			addTestLink(r, connection{ID: "provider", Kind: "wg"}, &testPath{dial: func(context.Context) (net.Conn, error) {
				home.status = isolationMap("home")
				return nil, errOffline
			}})
			addTestLink(r, connection{ID: backup, Kind: "wg"}, &testPath{dial: func(context.Context) (net.Conn, error) {
				t.Fatal("tried the old backup after receiving a new private route")
				return nil, errOffline
			}})
			if _, err := r.dial(t.Context(), "tcp", source, netip.MustParseAddrPort("192.168.27.8:443")); err == nil {
				t.Fatal("stale connection succeeded")
			}
			row := r.stats.poll()[0]
			if row["details"].(map[string]any)["attempts"] != 1 || !strings.Contains(row["failure"].(string), "route changed") {
				t.Fatalf("route change not reported: %v", row)
			}
		})
	}
}

func TestPendingPrivateRoutes(t *testing.T) {
	r := testRouter(t, profile{Route: "provider", TailRoutes: true, Enabled: []string{"home", "work"}})
	r.conf.Env.Servers = []string{"192.0.2.9"}
	addTestLink(r, connection{ID: "home", Kind: "tail"}, &testPath{status: isolationMap("home")})
	work := &testPath{status: tailnet.Status{State: "Starting"}}
	addTestLink(r, connection{ID: "work", Kind: "tail"}, work)
	lan := packet{IP: netip.MustParseAddr("10.10.3.4")}
	for _, p := range []packet{lan, {Query: true, Domain: "printer"}, {Query: true, Domain: "unknown"}, {IP: netip.MustParseAddr("192.168.27.5")}} {
		if d := r.choose(p); d.Route != "block" || d.tailBlock != "pending" {
			t.Fatalf("private traffic before both maps arrived: %+v", d)
		}
	}
	for _, route := range r.lookupOptions("unknown", false).Routes {
		if route.ID != "home" || route.Registration {
			t.Fatal("an upstream lookup could disclose a short name during startup")
		}
	}
	if r.choose(packet{IP: target.Addr()}).Route != "provider" || r.choose(packet{Query: true, Domain: "public.example"}).Route != "provider" {
		t.Fatal("blocked ordinary public traffic while waiting for private routes")
	}
	work.status = tailnet.Status{State: "Running", Suffix: "work.ts.net"}
	if r.choose(lan).Route != "provider" || r.choose(packet{Query: true, Domain: "printer"}).Route != "home" {
		t.Fatal("did not resume normal routing after both device lists arrived")
	}
}
