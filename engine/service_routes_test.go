package main

import (
	"net/netip"
	"slices"
	"testing"
)

func TestServiceMenuKeepsOverlappingDevicesSeparate(t *testing.T) {
	devices := labDevices()
	retired := netip.MustParseAddr("198.18.0.9")
	r := testRouter(t, profile{Route: "direct", Devices: devices, RetiredVirtual: []netip.Addr{retired}})
	const subnet = "192.168.1.0/24"
	r.conf.Env.LANRoutes = []netip.Prefix{netip.MustParsePrefix(subnet)}
	for _, d := range devices {
		addLabNetwork(r, d, subnet)
	}
	r.conf.Profile.Enabled = []string{guardOne, guardTwo}
	for _, d := range devices {
		for _, host := range []string{d.Hostname, d.Virtual.String()} {
			m := r.serviceOptions(serviceRequest{Host: host})
			if m.Issue != "" || m.DeviceID != d.ID || len(m.Routes) != 1 {
				t.Fatalf("%s did not identify just its own device: %+v", host, m)
			}
			route := m.Routes[0]
			if route.ID != d.Route || route.IP != d.IP.String() || route.Issue != "" || len(route.Servers) != 0 {
				t.Fatalf("%s should use its saved endpoint without DNS: %+v", host, route)
			}
		}
	}
	for _, req := range []serviceRequest{
		{Host: devices[0].Virtual.String(), DeviceID: devices[1].ID},
		{Host: retired.String()},
	} {
		if m := r.serviceOptions(req); m.Issue == "" || len(m.Routes) != 0 {
			t.Fatalf("stale device reference %+v offered routes: %+v", req, m)
		}
	}
	m := r.serviceOptions(serviceRequest{Host: devices[0].IP.String()})
	for _, route := range m.Routes {
		if route.Issue == "" {
			t.Fatalf("ambiguous address offered a route: %+v", route)
		}
	}
}

func TestServiceMenuShowsEachDevicePathAndItsOwnAvailability(t *testing.T) {
	v := twoPathDevice()
	r, lan, tail := pathRouter(t, profile{Route: "direct"})
	check := func(localOK, tailOK bool) {
		t.Helper()
		m := r.serviceOptions(serviceRequest{Host: v.Virtual.String(), DeviceID: v.ID, Port: 8096})
		if m.Issue != "" || len(m.Routes) != 2 {
			t.Fatalf("missing saved paths: %+v", m)
		}
		local, backup := m.Routes[0], m.Routes[1]
		if local.ID != v.Route || local.IP != v.IP.String() || (local.Issue == "") != localOK ||
			backup.ID != v.Paths[0].Route || backup.IP != v.Paths[0].IP.String() || (backup.Issue == "") != tailOK {
			t.Fatalf("wanted LAN available=%t, Tailscale available=%t, got %+v", localOK, tailOK, m.Routes)
		}
	}
	check(true, true)
	r.conf.Env.SSID = "Other network"
	check(false, true)
	tail.status.Peers = nil
	check(false, false)
	if len(lan.destinations)+len(tail.destinations) != 0 {
		t.Fatal("preview opened a socket")
	}
}

func TestServiceMenuEnforcesProfileAndDeviceProtections(t *testing.T) {
	v := twoPathDevice()
	block := func(ip string) profile {
		return profile{Route: "direct", Protections: []protection{{
			ID: guardOne, Name: "Private", Requirement: "block", Enabled: true, Apps: "com.lunanet.app", IPs: ip,
		}}}
	}
	for _, tc := range []struct {
		name    string
		pr      profile
		allowed string
	}{
		{"VPN required", profile{Route: guardTwo, NoDirect: true}, guardTwo},
		{"block device", block(v.Virtual.String()), ""},
		{"block local endpoint", block(v.IP.String()), guardTwo},
		{"block remote endpoint", block(v.Paths[0].IP.String()), "lan"},
	} {
		t.Run(tc.name, func(t *testing.T) {
			r, _, _ := pathRouter(t, tc.pr)
			m := r.serviceOptions(serviceRequest{Host: v.Hostname})
			if len(m.Routes) != 2 {
				t.Fatalf("missing path status: %+v", m)
			}
			for _, route := range m.Routes {
				if (route.Issue == "") != (route.ID == tc.allowed) {
					t.Fatalf("unexpected availability: %+v", route)
				}
			}
		})
	}
}

func TestServiceLANRequiresSpecificRouteAndPermission(t *testing.T) {
	r := testRouter(t, profile{Route: "direct"})
	ip := netip.MustParseAddr("10.23.0.45")
	for _, tc := range []struct {
		prefix          string
		denied, wantLAN bool
	}{
		{"0.0.0.0/0", false, false},
		{"0.0.0.0/1", false, false},
		{"10.24.0.0/24", false, false},
		{"10.23.0.0/24", true, false},
		{"10.23.0.0/24", false, true},
	} {
		r.conf.Env.LANRoutes = []netip.Prefix{netip.MustParsePrefix(tc.prefix)}
		r.conf.Env.LocalAccessDenied = tc.denied
		r.mu.RLock()
		lan := r.serviceIssue("lan", ip, "", nil)
		direct := r.serviceIssue("direct", ip, "", nil)
		r.mu.RUnlock()
		if (lan == "") != tc.wantLAN || direct == "" {
			t.Fatalf("scope %+v got LAN issue %q and direct issue %q", tc, lan, direct)
		}
	}
}

func TestServiceMenuKeepsPrivateClaimsOnOwningTailnet(t *testing.T) {
	r, home, _ := lookupMapFixture(t)
	home.status = isolationMap("home")
	for _, host := range []string{"nas", "nas.home.ts.net"} {
		m := r.serviceOptions(serviceRequest{Host: host})
		if len(m.Routes) != 1 || m.Routes[0].ID != "home" || !slices.Equal(m.Routes[0].Servers, []string{peerDirectory}) {
			t.Fatalf("%s should only use its peer directory: %+v", host, m)
		}
	}
	req := serviceRequest{Host: "192.168.27.3"}
	check := func(available bool) {
		t.Helper()
		found := false
		for _, route := range r.serviceOptions(req).Routes {
			if route.Issue == "" {
				if route.ID != "home" {
					t.Fatalf("private address escaped to %+v", route)
				}
				found = true
			}
		}
		if found != available {
			t.Fatalf("got availability %t for claimed subnet, want %t", found, available)
		}
	}
	check(true)
	home.status.Peers = nil
	check(false)
}
