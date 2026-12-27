package main

import (
	"context"
	"encoding/json"
	"net"
	"net/netip"
	"slices"
	"testing"
	"time"
)

func TestCountryValidation(t *testing.T) {
	for _, text := range []string{"US,", "US,,GB", "US, US", "us", "UK", "USA", "ZZ", "XX", "US,US", "?", "US,GB,?,XK"} {
		r := rule{Countries: text, Route: "block"}
		valid := text == "?" || text == "US,GB,?,XK"
		if err := r.compile(); (err == nil) != valid {
			t.Errorf("countries %q: %v", text, err)
		}
	}
	for _, r := range []rule{
		{Countries: "GB", DNS: "direct"},
		{Countries: "GB", Route: "vpn", DNS: "route"},
		{Countries: "GB", Route: "vpn", Resolver: "1.1.1.1"},
		{Countries: "GB", Route: "vpn", Stop: "miss"},
		{Countries: "GB", Route: "vpn", MatchAnyTarget: true},
	} {
		if r.compile() == nil {
			t.Errorf("invalid country rule accepted: %+v", r)
		}
	}
}

func TestCountryScopeAndStops(t *testing.T) {
	pr := profile{Route: "base", Rules: []rule{
		{Name: "First", Enabled: true, Countries: "FR", Route: "block", Stop: "match"},
		{Name: "Scope", Enabled: true, Countries: "US,GB", Category: "mobile_analytics", Company: "google",
			Apps: "browser", IPs: "8.8.8.8", MatchAnyTarget: true, ExceptDomains: "safe.fcm.googleapis.com",
			Network: "wifi", Route: "vpn", Stop: "miss"},
		{Name: "Unknown", Enabled: true, Countries: "?", Route: "block", Stop: "match"},
		{Name: "Later", Enabled: true, Route: "direct"},
	}}
	for _, extra := range []int{0, 8} {
		pr.Rules = append(pr.Rules, make([]rule, extra)...)
		r := testRouter(t, pr)
		for _, tc := range []struct {
			ip, app, network, country, route, stop string
			matches                                []string
		}{
			{"8.8.8.8", "other", "wifi", "US", "vpn", "", []string{"Scope", "Later"}},
			{"2606:4700:4700::1111", "browser", "wifi", "GB", "vpn", "", []string{"Scope", "Later"}},
			{"1.1.1.1", "browser", "wifi", "FR", "block", "match", []string{"First"}},
			{"8.8.8.8", "browser", "mobile", "GB", "base", "miss", nil},
			{"8.8.8.8", "browser", "mobile", "CA", "direct", "", []string{"Later"}},
			{"1.1.1.1", "other", "mobile", "US", "direct", "", []string{"Later"}},
			{"8.8.8.8", "browser", "mobile", "?", "block", "match", []string{"Unknown"}},
		} {
			calls := 0
			r.host = func(query, out any) error {
				q := query.(map[string]any)
				if q["op"] != "country" || q["ip"] != tc.ip || len(q) != 2 {
					t.Fatal("unexpected country query")
				}
				calls++
				code := tc.country
				if code == "?" {
					code = ""
				}
				return json.Unmarshal([]byte(`"`+code+`"`), out)
			}
			p := packet{owner: owner{App: tc.app}, network: network{Network: tc.network},
				IP: netip.MustParseAddr(tc.ip), Domain: "fcm.googleapis.com"}
			trace, err := r.trace(r.conf, p, failureScenario{})
			if err != nil || calls != 1 || trace["country"] != tc.country || trace["decision"].(decision).Route != tc.route ||
				trace["decision"].(decision).log.stop != tc.stop || !slices.Equal(trace["matches"].([]string), tc.matches) {
				t.Errorf("%+v: %v, calls %d, %v", tc, trace, calls, err)
			}
		}
	}
}

func TestCountrySkipsInapplicableLookups(t *testing.T) {
	r := testRouter(t, profile{Route: "vpn", Rules: []rule{
		{Countries: "?", Route: "block"},
		{Enabled: true, Countries: "?", Route: "block", Expires: 1},
		{Enabled: true, Countries: "?", Route: "block", Apps: "other"},
		{Enabled: true, Countries: "?", Route: "block", Ports: "80"},
		{Enabled: true, Countries: "?", Route: "block", IPs: "8.8.8.8"},
		{Enabled: true, Countries: "?", Route: "block", Company: "google", ExceptDomains: "safe.fcm.googleapis.com"},
		{Enabled: true, Route: "vpn", Apps: "music", Stop: "match"},
		{Enabled: true, Countries: "?", Route: "block", Stop: "match"},
	}})
	r.host = func(any, any) error { t.Fatal("unneeded lookup"); return nil }
	for _, address := range []string{"127.0.0.1", "10.0.0.1", "100.64.0.1", "fd7a:115c:a1e0::1", "169.254.0.1",
		"2001:db8::1", "192.0.2.17", "::ffff:8.8.8.8", "fe80::1", "ff02::1"} {
		if d := r.choose(packet{IP: netip.MustParseAddr(address)}); d.Route != "vpn" {
			t.Errorf("country rule matched %s", address)
		}
	}
	for _, p := range []packet{
		{Domain: "site.example", Query: true}, {Domain: "site.example", IP: dnsV4, Query: true},
		{Domain: "site.example", IP: netip.MustParseAddr("8.8.8.8"), Query: true},
		{Domain: "safe.fcm.googleapis.com", IP: netip.MustParseAddr("1.1.1.1"), owner: owner{App: "music"}},
	} {
		if d := r.choose(p); d.Route != "vpn" || d.log.country != "" {
			t.Errorf("unexpected country decision: %+v", d)
		}
	}
}

func TestCountryFailureBlocksBeforeDial(t *testing.T) {
	r := testRouter(t, profile{Route: "direct", Rules: []rule{
		{Name: "Split", Enabled: true, Route: "vpn", Fallback: "direct"},
		{Name: "Exception", Enabled: true, Countries: "US,?", Route: "direct", Stop: "match"},
	}})
	for _, id := range []string{"direct", "vpn"} {
		addTestLink(r, connection{ID: id}, &testPath{dial: func(context.Context) (net.Conn, error) {
			t.Fatal("country lookup failure allowed a dial")
			return nil, errOffline
		}})
	}
	for _, response := range []string{"null", "{}", `"ZZ"`, `"us"`} {
		r.host = func(q, out any) error {
			if q.(map[string]any)["op"] == "owner" {
				return nil
			}
			return json.Unmarshal([]byte(response), out)
		}
		_, _ = r.dial(t.Context(), "tcp", source, netip.MustParseAddrPort("8.8.8.8:443"))
		row := r.stats.poll()[0]
		if row["status"] != "blocked" || row["reason"] != "Country data unavailable" || row["rule"] != "Exception" ||
			row["details"].(map[string]any)["fallbackRoute"] != nil {
			t.Fatalf("failed lookup %q: %v", response, row)
		}
	}
}

func TestCountryReplacementRechecksOpenAndPendingFlows(t *testing.T) {
	r := testRouter(t, profile{Route: "vpn", Rules: []rule{
		{Name: "Deny", Enabled: true, Countries: "US", Route: "block"},
	}})
	calls, code := 0, "GB"
	r.host = func(q, out any) error {
		if q.(map[string]any)["op"] == "country" {
			calls++
			return json.Unmarshal([]byte(`"`+code+`"`), out)
		}
		return nil
	}
	client, peer := net.Pipe()
	defer peer.Close()
	entered := make(chan struct{})
	addTestLink(r, connection{ID: "vpn", Kind: "wg"}, &testPath{dial: func(ctx context.Context) (net.Conn, error) {
		if client != nil {
			c := client
			client = nil
			return c, nil
		}
		close(entered)
		<-ctx.Done()
		return nil, ctx.Err()
	}})
	dst := netip.MustParseAddrPort("8.8.8.8:443")
	conn, err := r.dial(t.Context(), "tcp", source, dst)
	if err != nil {
		t.Fatal(err)
	}
	defer conn.Close()
	r.stats.recheck(r, false)
	if row := r.stats.poll()[0]; calls != 1 || row["status"] != "active" || row["details"].(map[string]any)["country"] != "GB" {
		t.Fatal("routine refresh did not reuse the original country")
	}
	done := make(chan error, 1)
	go func() {
		_, err := r.dial(t.Context(), "udp", source, dst)
		done <- err
	}()
	select {
	case <-entered:
	case <-time.After(time.Second):
		t.Fatal("pending flow didn't start")
	}
	code = "US"
	r.countryChanged()
	select {
	case err := <-done:
		if err == nil {
			t.Fatal("pending flow escaped recheck")
		}
	case <-time.After(time.Second):
		t.Fatal("pending dial wasn't canceled")
	}
	if rows := r.stats.poll(); calls != 3 || len(rows) != 2 || rows[0]["status"] == "active" || rows[1]["status"] == "active" {
		t.Fatal("open connection survived country replacement")
	}
}
