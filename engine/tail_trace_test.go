package main

import (
	"encoding/json"
	"net/netip"
	"testing"

	"lunanet/tailnet"
)

func TestTraceTailSystemRule(t *testing.T) {
	r := testRouter(t, profile{Route: "vpn", DNS: "vpn", TailRoutes: true})
	previous := runtimeRouter
	runtimeRouter = r
	t.Cleanup(func() { runtimeRouter = previous })
	home := &testPath{status: tailnet.Status{State: "Running", Suffix: "home.ts.net", Peers: []tailnet.Peer{{
		Name: "nas.home.ts.net", IPs: []string{"100.64.0.11", "fd7a:115c:a1e0::b"},
		Routes: []string{"192.168.0.0/16", "192.168.1.0/24", "fd01::/64", "0.0.0.0/0"},
	}}}}
	addTestLink(r, connection{ID: "home", Kind: "tail"}, home)
	r.conf.Profile.Enabled = []string{"home"}
	down := ""
	check := func(target, route, tail, detail, dns string, magic bool) {
		t.Helper()
		ip, err := netip.ParseAddr(target)
		p := packet{IP: ip, Port: 443, Protocol: "tcp"}
		if err != nil {
			p = packet{Domain: target, Query: true, IP: dnsV4, Port: 53, Protocol: "udp"}
		}
		data, err := json.Marshal(map[string]any{"op": "trace", "settings": r.conf, "packet": p, "simulation": failureScenario{Down: []string{down}}})
		if err != nil {
			t.Fatal(err)
		}
		resp, err := call(data, -1)
		if err != nil {
			t.Fatal(err)
		}
		out := resp.(map[string]any)
		d := out["decision"].(decision)
		if d.Route != route {
			t.Fatalf("%s chose %s, expected %s", target, d.Route, route)
		}
		expected := map[string]any{}
		if tail != "" {
			expected["tailRoute"] = tail
			if tail == "block" {
				expected["tailBlock"] = detail
			} else {
				expected["tailMatch"] = detail
			}
		}
		if p.Query {
			expected["dnsRoute"], expected["magicDNS"] = dns, magic
		}
		for _, key := range []string{"tailRoute", "tailMatch", "tailBlock", "dnsRoute", "magicDNS"} {
			if out[key] != expected[key] {
				t.Fatalf("%s: %s = %v, want %v", target, key, out[key], expected[key])
			}
		}
	}
	check("100.64.0.11", "home", "home", "100.64.0.11", "", false)
	check("fd7a:115c:a1e0::b", "home", "home", "fd7a:115c:a1e0::b", "", false)
	check("192.168.1.1", "home", "home", "192.168.1.0/24", "", false)
	check("fd01::b", "home", "home", "fd01::/64", "", false)
	check("NAS.Home.ts.net.", "home", "home", "nas.home.ts.net", "home", true)
	check("nas", "home", "home", "nas", "home", true)
	check("other.home.ts.net", "home", "home", "home.ts.net", "home", true)
	check("other.ts.net", "block", "block", "unknown", "block", false)
	check("100.64.0.12", "block", "block", "unknown", "", false)
	check("203.0.113.1", "vpn", "", "", "", false)
	check("example.org", "vpn", "", "", "vpn", false)

	r.conf.Profile.Rules = []rule{
		{Enabled: true, Name: "LAN", IPs: "local", Route: "direct"},
		{Enabled: true, Name: "Block storage", Domains: "nas", Route: "block"},
	}
	check("192.168.1.1", "direct", "home", "192.168.1.0/24", "", false)
	check("nas", "block", "home", "nas", "block", false)
	r.conf.Profile.Rules = nil
	down = "home"
	check("192.168.1.1", "block", "block", "unavailable", "", false)
	check("nas", "block", "block", "unavailable", "block", false)
	down = ""

	work := &testPath{status: tailnet.Status{State: "Running", Suffix: "work.ts.net", Peers: []tailnet.Peer{{
		Name: "nas.work.ts.net", IPs: []string{"100.64.0.11"}, Routes: []string{"192.168.1.0/28"},
	}}}}
	addTestLink(r, connection{ID: "work", Kind: "tail"}, work)
	r.conf.Profile.Enabled = []string{"home", "work"}
	check("192.168.1.1", "block", "block", "overlap", "", false)
	check("nas", "block", "block", "overlap", "block", false)
	r.conf.Profile.Rules = []rule{{Enabled: true, Name: "Choose work", Domains: "nas", Route: "work"}}
	check("nas", "work", "block", "overlap", "work", true)
	r.conf.Profile.Rules = nil
	home.status = tailnet.Status{State: "Unavailable"}
	check("nas", "block", "block", "unavailable", "block", false)
	r.conf.Profile.TailRoutes = false
	check("100.64.0.11", "vpn", "", "", "", false)
	check("nas", "vpn", "", "", "vpn", false)
}
