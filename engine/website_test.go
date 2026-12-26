package main

import (
	"bytes"
	"context"
	"net"
	"net/netip"
	"reflect"
	"slices"
	"testing"
	"time"

	"golang.org/x/net/dns/dnsmessage"
	"lunanet/flow"
)

// The app supplies a destination and a first message independently of DNS.
// No upstream is reachable except the instrumented paths below.
type websiteInput struct {
	previewWire
}

func (w *websiteInput) SetReadDeadline(time.Time) error { return nil }

func websiteClient(data []byte) *flow.Client {
	wire := new(websiteInput)
	wire.input.Reset(data)
	return &flow.Client{Accept: func() net.Conn { return wire }}
}

func instrumentWebRoutes(r *router, attempts *[]string) {
	if r.claims == nil {
		r.claims = map[string]*tailClaims{}
	}
	r.host = func(_ any, out any) error {
		switch o := out.(type) {
		case *owner:
			*o = owner{App: "browser"}
		case **string:
			country := "CA"
			*o = &country
		}
		return nil
	}
	for _, id := range []string{"defaultVPN", "selected", "direct", "offline", "home"} {
		kind := "wg"
		if id == "home" {
			kind = "tail"
		}
		addTestLink(r, connection{ID: id, Kind: kind, Provider: id + "-provider"}, &testPath{
			ready: true, dial: func(context.Context) (net.Conn, error) {
				*attempts = append(*attempts, id)
				if id == "offline" {
					return nil, errOffline
				}
				return new(previewWire), nil
			},
		})
	}
}

func TestWebsiteBlockedDNSAndCachedAddress(t *testing.T) {
	const host = "private.example"
	for _, action := range []string{"block", "selected"} {
		t.Run(action, func(t *testing.T) {
			// Refuse the DNS question even in the routing case.
			s := testDNS(t, profile{Route: "defaultVPN", Rules: []rule{
				{Enabled: true, Name: "DNS only", Domains: host, DNS: "block"},
				{Enabled: true, Name: "Website", Domains: host, Route: action},
			}})
			var attempts []string
			instrumentWebRoutes(s.r, &attempts)
			q, _ := dnsQuery(t, host, dnsmessage.TypeA)
			msg := parseDNS(t, s.resolve(packet{Protocol: "udp", Port: 53, IP: dnsV4}, 1234, q))
			if msg.RCode != dnsmessage.RCodeRefused || s.r.stats.poll()[0]["status"] != "blocked" {
				t.Fatal("DNS wasn't refused")
			}
			hello := logTestHello(host, []byte{0xfe, 0x0d, 0, 2, 0, 0})
			client := websiteClient(hello)
			c, err := s.r.dialCaptured(t.Context(), "tcp", source, target, nil, client)
			if action == "block" {
				if err == nil || c != nil || len(attempts) != 0 {
					t.Fatal("website reached an upstream", attempts)
				}
			} else {
				if err != nil || !slices.Equal(attempts, []string{action}) || !bytes.Equal(client.Initial[0], hello) {
					t.Fatal("wrong route or changed request", attempts, err)
				}
				c.Close()
			}
			row := s.r.stats.poll()[0]
			info := row["details"].(map[string]any)
			if row["route"] != action || row["rule"] != "Website" || row["domain"] != host || row["visibility"] != "outer" ||
				row["applicationProtocol"] != "TLS" || info["websiteSource"] != "outer" || info["dnsHint"] != nil {
				t.Fatal("lost website evidence", row)
			}
		})
	}
}

func TestWebsiteUsesFullPolicy(t *testing.T) {
	site := rule{Name: "website", Enabled: true, Domains: "*.example", Apps: "browser", IPs: "8.8.8.0/24", Ports: "443", Protocol: "tcp", Countries: "CA", Route: "selected"}
	deny := rule{Name: "deny", Enabled: true, Apps: "browser", Route: "block"}
	modify := func(f func(*rule)) rule { r := site; f(&r); return r }
	list := filterList{Name: "web", Enabled: true, Text: "reader.example"}
	for _, tc := range []struct {
		label    string
		rules    []rule
		lists    []filterList
		attempts []string
	}{
		{"app, IP, country and port", []rule{site}, nil, []string{"selected"}},
		{"later deny", []rule{site, deny}, nil, nil},
		{"earlier stop", []rule{modify(func(r *rule) { r.Stop = "match" }), deny}, nil, []string{"selected"}},
		{"stop on miss", []rule{modify(func(r *rule) { r.Stop = "miss"; r.Network = "mobile" }), deny}, nil, []string{"defaultVPN"}},
		{"direct", []rule{modify(func(r *rule) { r.Route = "direct" })}, nil, []string{"direct"}},
		{"tailnet", []rule{modify(func(r *rule) { r.Route = "home" })}, nil, []string{"home"}},
		{"explicit backup", []rule{modify(func(r *rule) { r.Route = "offline"; r.Fallback = "selected" })}, nil, []string{"offline", "selected"}},
		{"no fallback", []rule{modify(func(r *rule) { r.Route = "offline" })}, nil, []string{"offline"}},
		{"list", nil, []filterList{list}, nil},
		{"allowlist", nil, []filterList{list, {Name: "allow", Text: "reader.example", Enabled: true, Allow: true}}, []string{"defaultVPN"}},
		{"skip lists", []rule{modify(func(r *rule) { r.Bypass = true })}, []filterList{list}, []string{"selected"}},
		{"other app OR domain", []rule{modify(func(r *rule) { r.Apps = "media"; r.IPs = ""; r.MatchAnyTarget = true })}, nil, []string{"selected"}},
	} {
		t.Run(tc.label, func(t *testing.T) {
			r := testRouter(t, profile{Route: "defaultVPN", Rules: tc.rules, Lists: tc.lists})
			var attempts []string
			instrumentWebRoutes(r, &attempts)
			client := websiteClient([]byte("GET / HTTP/1.1\r\nHost: Reader.Example:443\r\n\r\nbody"))
			c, _ := r.dialCaptured(t.Context(), "tcp", source, netip.MustParseAddrPort("8.8.8.8:443"), nil, client)
			if c != nil {
				c.Close()
			}
			row := r.stats.poll()[0]
			if !slices.Equal(attempts, tc.attempts) || row["visibility"] != "http" || row["domain"] != "reader.example" ||
				(len(tc.attempts) == 0) != (row["status"] == "blocked") {
				t.Fatalf("opened %v, expected %v, row=%v", attempts, tc.attempts, row)
			}
		})
	}
}

func TestWebsiteOuterAndDNSShareOneChain(t *testing.T) {
	const dnsName = "sample.fcm.googleapis.com"
	for _, count := range []int{0, 8} {
		pr := profile{Route: "defaultVPN", Rules: []rule{
			{Enabled: true, Name: "combined", Domains: "cover.example", Company: "google", Route: "block"},
			{Enabled: true, Name: "private", Company: "google", Category: "mobile_analytics", Route: "selected"},
			{Enabled: true, Name: "both", Domains: "cover.example,googleapis.com", Route: "default"},
		}}
		pr.Rules = append(pr.Rules, make([]rule, count)...)
		r := testRouter(t, pr)
		var attempts []string
		instrumentWebRoutes(r, &attempts)
		k := cacheKey{ip: target.Addr(), app: "browser"}
		expires := time.Now().Add(time.Minute)
		r.cache.table = map[cacheKey]association{k: {domain: dnsName, expires: expires}}
		open := func() map[string]any {
			client := websiteClient(logTestHello("cover.example", []byte{0xfe, 0x0d, 0, 2, 0, 0}))
			c, err := r.dialCaptured(t.Context(), "tcp", source, target, nil, client)
			if err != nil {
				t.Fatal(err)
			}
			c.Close()
			return r.stats.poll()[0]
		}
		row := open()
		info := row["details"].(map[string]any)
		if row["route"] != "selected" || info["websiteDNS"] != dnsName ||
			!slices.Equal(info["matches"].([]string), []string{"private", "both"}) {
			t.Fatal("lost DNS rule or merged unrelated conditions", row)
		}
		r.cache.table[k] = association{hint: dnsName, hintExpires: expires, expires: expires}
		row = open()
		if row["route"] != "defaultVPN" || row["details"].(map[string]any)["websiteDNS"] != nil {
			t.Fatal("ambiguous DNS affected the connection", row)
		}
	}
}

func TestWebsitePendingPolicyChange(t *testing.T) {
	r := testRouter(t, profile{Route: "defaultVPN", Rules: []rule{{Enabled: true, Domains: "example", Route: "block"}}})
	var attempts []string
	instrumentWebRoutes(r, &attempts)
	local, app := net.Pipe()
	defer app.Close()
	defer local.Close()
	done := make(chan error, 1)
	go func() {
		_, err := r.dialCaptured(t.Context(), "tcp", source, target, nil, &flow.Client{Accept: func() net.Conn { return local }})
		done <- err
	}()
	app.SetDeadline(time.Now().Add(time.Second))
	if _, err := app.Write([]byte{22, 3, 3}); err != nil {
		t.Fatal(err)
	}
	if err := r.configure(settings{Profile: profile{Route: "block"}}, -1); err != nil {
		t.Fatal(err)
	}
	select {
	case err := <-done:
		if err == nil || len(attempts) != 0 {
			t.Fatal("stale route used", attempts)
		}
	case <-time.After(time.Second):
		t.Fatal("profile change did not cancel inspection")
	}
}

func TestWebsiteAppScopeAndGreeting(t *testing.T) {
	r := testRouter(t, profile{Route: "defaultVPN", Rules: []rule{{Enabled: true, Apps: "other", Domains: "example", Route: "block"}}})
	var attempts []string
	instrumentWebRoutes(r, &attempts)
	client := &flow.Client{Accept: func() net.Conn { t.Fatal("unrelated app waited for a name"); return nil }}
	c, err := r.dialCaptured(t.Context(), "tcp", source, target, nil, client)
	if err != nil {
		t.Fatal(err)
	}
	defer c.Close()
	r.conf.Profile.Rules[0].Apps = "browser"
	if err := r.conf.Profile.compile(); err != nil {
		t.Fatal(err)
	}
	r.stats.recheck(r, false)
	if r.stats.poll()[0]["status"] != "closed" {
		t.Fatal("uninspected connection survived new website policy")
	}
	local, app := net.Pipe()
	defer app.Close()
	defer local.Close()
	client.Accept = func() net.Conn { return local }
	c, err = r.dialCaptured(t.Context(), "tcp", source, netip.AddrPortFrom(target.Addr(), 25), nil, client)
	if err != nil || len(client.Initial) != 0 {
		t.Fatal("server greeting blocked", err)
	}
	c.Close()
	info := r.stats.poll()[0]["details"].(map[string]any)
	if info["appSilent"] != true || info["websiteCheckMs"].(int64) > info["openMs"].(int64) {
		t.Fatal("missing wait before the server greeting", info)
	}
}

func TestWebsiteScopeSkipsUnrelatedTraffic(t *testing.T) {
	pr := profile{Route: "selected", Rules: []rule{
		{Enabled: true, Domains: "site.example", DNS: "block"},
		{Enabled: true, Apps: "browser", Domains: "web.example", Route: "selected", Ports: "80,443,8000-8090", Protocol: "tcp"},
		{Enabled: true, Apps: "?", Domains: "news.example", Route: "block", Ports: "443", Stop: "miss"},
	}}
	if err := pr.compile(); err != nil {
		t.Fatal(err)
	}
	for _, tt := range []struct {
		app, proto string
		port       int
		want       bool
	}{
		{"browser", "tcp", 80, true},
		{"browser", "tcp", 8080, true},
		{"browser", "tcp", 22, false},
		{"browser", "udp", 443, false},
		{"other", "tcp", 443, false},
		{"", "udp", 123, true},
	} {
		p := packet{owner: owner{App: tt.app}, Protocol: tt.proto, Port: tt.port}
		if pr.needsWebsite(&p, time.Now()) != tt.want {
			t.Errorf("incorrect inspection scope %+v", tt)
		}
	}
}

func TestWebsiteDecisionBeforeAppData(t *testing.T) {
	at := time.Date(2026, 1, 1, 12, 30, 0, 0, time.UTC)
	bg := false
	p := packet{owner: owner{App: "browser", Background: &bg}, IP: netip.MustParseAddr("10.0.0.2"),
		network: network{Network: "wifi", SSID: "Home"}, Port: 22, Protocol: "tcp"}
	site := rule{Domains: "site.example", Route: "block"}
	stop := rule{Apps: "browser", IPs: "local", Route: "home", Stop: "match"}
	bypass := rule{Apps: "browser", Bypass: true}
	for _, tt := range []struct {
		name          string
		rules         []rule
		list, inspect bool
	}{
		{"unrelated network", []rule{{Domains: "site.example", Network: "mobile", Route: "selected"}}, false, false},
		{"unrelated wifi", []rule{{Company: "google", SSID: "Work", Route: "selected"}}, false, false},
		{"inactive hours", []rule{{Domains: "site.example", Hours: "13:00-03:00", Route: "block"}}, false, false},
		{"inactive phase", []rule{{Category: "mobile_analytics", Phase: "background", Route: "block"}}, false, false},
		{"expired", []rule{{Domains: "site.example", Expires: at.UnixMilli(), Route: "block"}}, false, false},
		{"unrelated subnet", []rule{{Domains: "site.example", IPs: "10.0.1.0/24", Route: "block"}}, false, false},
		{"country excludes private", []rule{{Domains: "site.example", Countries: "CA", Route: "block"}}, false, false},
		{"OR hit on IP", []rule{{Domains: "site.example", IPs: "local", MatchAnyTarget: true, Route: "home"}}, false, false},
		{"OR hit on app", []rule{{Domains: "site.example", Apps: "browser", MatchAnyTarget: true, Route: "home"}}, false, false},
		{"company still required", []rule{{Apps: "browser", Company: "google", MatchAnyTarget: true, Route: "home"}}, false, true},
		{"OR misses all", []rule{{Apps: "reader", IPs: "public", Company: "google", MatchAnyTarget: true, Route: "block"}}, false, false},
		{"earlier stop", []rule{stop, site}, false, false},
		{"later stop", []rule{site, stop}, false, true},
		{"earlier shared stop", []rule{{Ports: "22", Stop: "match", Route: "home"}, {Apps: "browser", Domains: "site.example", Route: "block"}}, false, false},
		{"earlier miss stop", []rule{{Apps: "browser", Network: "mobile", Stop: "miss", Route: "home"}, site}, false, false},
		{"miss inside website", []rule{{Network: "mobile", Stop: "miss", Domains: "site.example", Route: "home"}, {Route: "block"}}, false, true},
		{"unrelated negative stop", []rule{{IPs: "public", Network: "mobile", Stop: "miss", Route: "home"}, site}, false, true},
		{"early route only", []rule{{Route: "home"}, site}, false, true},
		{"list after stop", []rule{stop, site}, true, true},
		{"bypass before stop", []rule{bypass, stop, site}, true, false},
		{"bypass after stop", []rule{stop, bypass}, true, true},
		{"bypass with later block", []rule{bypass, site}, true, true},
	} {
		t.Run(tt.name, func(t *testing.T) {
			pr := profile{Route: "defaultVPN", Rules: tt.rules}
			for i := range pr.Rules {
				pr.Rules[i].Enabled = true
			}
			if tt.list {
				pr.Lists = []filterList{{Name: "Filter", Enabled: true, Text: "site.example"}}
			}
			if err := pr.compile(); err != nil {
				t.Fatal(err)
			}
			if got := pr.needsWebsite(&p, at); got != tt.inspect {
				t.Fatalf("inspection %t, want %t", got, tt.inspect)
			}
			if tt.inspect {
				return
			}
			// An early decision must survive any of these opening names.
			before := pr.decide(p, at, "")
			for _, name := range []string{"site.example", "fcm.googleapis.com", "other.example"} {
				after := p
				after.Domain = name
				if d := pr.decide(after, at, ""); !reflect.DeepEqual(before, d) {
					t.Fatalf("changed after seeing %q: %+v vs %+v", name, before, d)
				}
			}
		})
	}
}

func TestCountryStopCanPreventListBypass(t *testing.T) {
	for _, stop := range []rule{
		{Enabled: true, Countries: "CA", Stop: "match", Route: "default"},
		{Enabled: true, Countries: "CA", Stop: "miss", Ports: "22", Route: "default"},
	} {
		r := testRouter(t, profile{Route: "defaultVPN", Rules: []rule{stop, {Enabled: true, Bypass: true}},
			Lists: []filterList{{Enabled: true, Text: "site.example"}}})
		var attempts []string
		instrumentWebRoutes(r, &attempts)
		client := websiteClient(logTestHello("site.example", nil))
		dst := netip.MustParseAddrPort("8.8.8.8:443")
		c, err := r.dialCaptured(t.Context(), "tcp", source, dst, nil, client)
		if err == nil || c != nil || len(attempts) != 0 || r.stats.poll()[0]["reason"] != "Filter" {
			t.Fatal("country stop did not preserve website list", stop.Stop, attempts)
		}
	}
}

func TestWebsiteEarlyDialRechecksConditions(t *testing.T) {
	r := testRouter(t, profile{Route: "defaultVPN", Rules: []rule{
		{Enabled: true, Apps: "browser", SSID: "Home", Route: "default", Stop: "match"},
		{Enabled: true, Domains: "site.example", Route: "block"},
	}})
	r.conf.Env = network{Network: "wifi", SSID: "Home"}
	var attempts []string
	instrumentWebRoutes(r, &attempts)
	client := &flow.Client{Accept: func() net.Conn { t.Fatal("waited on an unrelated website policy"); return nil }}
	for _, port := range []uint16{22, 443} {
		c, err := r.dialCaptured(t.Context(), "tcp", source, netip.AddrPortFrom(target.Addr(), port), nil, client)
		if err != nil {
			t.Fatal(err)
		}
		defer c.Close()
	}
	r.stats.recheck(r, false)
	if rows := r.stats.poll(); len(rows) != 2 || rows[0]["status"] != "active" || rows[1]["status"] != "active" {
		t.Fatal("unnecessary reconnect", rows)
	}
	r.conf.Env.SSID = "Away"
	r.stats.recheck(r, false)
	if rows := r.stats.poll(); len(rows) != 2 || rows[0]["status"] != "closed" || rows[1]["status"] != "closed" {
		t.Fatal("connection kept its expired exception", rows)
	}
}

func TestWebsiteIncompleteHelloStaysLocal(t *testing.T) {
	r := testRouter(t, profile{Route: "defaultVPN", Rules: []rule{{Enabled: true, Domains: "secure.example", Route: "selected"}}})
	var attempts []string
	instrumentWebRoutes(r, &attempts)
	hello := logTestHello("secure.example", nil)
	_, err := r.dialCaptured(t.Context(), "tcp", source, target, nil, websiteClient(hello[:len(hello)-1]))
	row := r.stats.poll()[0]
	if err == nil || len(attempts) > 0 || row["status"] != "failed" || row["failure"] != incompleteRequest {
		t.Fatal("forwarded unverified partial handshake", attempts, row)
	}
}

func TestWebsiteRuleChangesRecheckObservedName(t *testing.T) {
	r := testRouter(t, profile{Route: "defaultVPN", Rules: []rule{{Enabled: true, Domains: "site.example", Route: "selected"}}})
	var attempts []string
	instrumentWebRoutes(r, &attempts)
	client := websiteClient(logTestHello("site.example", nil))
	c, err := r.dialCaptured(t.Context(), "tcp", source, target, nil, client)
	if err != nil {
		t.Fatal(err)
	}
	defer c.Close()
	r.stats.recheck(r, false)
	if row := r.stats.poll()[0]; row["status"] != "active" || row["route"] != "selected" || row["visibility"] != "tls" {
		t.Fatal(row)
	}
	r.conf.Profile.Rules[0].Route = "block"
	if err := r.conf.Profile.compile(); err != nil {
		t.Fatal(err)
	}
	r.stats.recheck(r, false)
	if row := r.stats.poll()[0]; row["status"] != "closed" || !slices.Equal(attempts, []string{"selected"}) {
		t.Fatal(row)
	}
}
