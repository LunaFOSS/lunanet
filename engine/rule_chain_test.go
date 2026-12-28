package main

import (
	"context"
	"net"
	"net/netip"
	"reflect"
	"slices"
	"strconv"
	"strings"
	"testing"
	"time"

	"golang.org/x/net/dns/dnsmessage"
)

func TestRuleBackupFollowsCurrentDefaultOnce(t *testing.T) {
	r := selectionRouter(t, "app")
	pr := &r.conf.Profile
	pr.Rules = []rule{{Name: "Reader", Enabled: true, Apps: "example.reader", Route: guardOne, Fallback: "default"}}
	pr.Fallback = "direct"
	if err := pr.compile(); err != nil {
		t.Fatal(err)
	}
	addTestLink(r, connection{ID: "direct"}, &testPath{})
	var tried []string
	for id, l := range r.links {
		l.wire.(*testPath).dial = func(context.Context) (net.Conn, error) {
			tried = append(tried, id)
			if id == guardOne {
				return nil, errOffline
			}
			return new(previewWire), nil
		}
	}
	for _, route := range []string{guardTwo, travelPool, "provider:Example", guardOne, "block"} {
		pr.Route, tried = route, nil
		c, err := r.dial(t.Context(), "tcp", source, target)
		if c != nil {
			c.Close()
		}
		row := r.stats.poll()[0]
		info := row["details"].(map[string]any)
		if route == guardOne || route == "block" {
			if err == nil || !slices.Equal(tried, []string{guardOne}) || info["fallbackRoute"] != nil {
				t.Fatal("repeated the primary or inherited an extra backup", route, tried, row)
			}
		} else if err != nil || !slices.Equal(tried, []string{guardOne, guardTwo}) || row["route"] != guardTwo ||
			info["backupUsed"] != true || info["fallbackRoute"] != route || info["defaultBackup"] != true {
			t.Fatal("did not retry through the current default", route, tried, row, err)
		}
	}
}

func TestRuleDefaultBackupChecksPrivateRoutesAgainBeforeRetry(t *testing.T) {
	r, path := directFirstRouter(t)
	r.conf.Profile.Rules = []rule{{Name: "First VPN", Enabled: true, Route: "vpn", Fallback: "default"}}
	r.conf.Profile.Route = "direct"
	if err := r.conf.Profile.compile(); err != nil {
		t.Fatal(err)
	}
	p := packet{IP: netip.MustParseAddr("192.168.42.5"), Protocol: "tcp", Port: 443}
	d := r.choose(p)
	if d.Route != "vpn" || d.Fallback != "home" {
		t.Fatal("ignored private destination", d)
	}
	addTestLink(r, connection{ID: "work", Kind: "tail"}, &testPath{status: path.status})
	if r.routeChange(p, d, attempt{id: "home", alternate: true}) == "" || r.choose(p).Fallback != "" {
		t.Fatal("overlapping private routes must cancel the retry")
	}
}

func TestRuleDefaultBackupDoesNotRepeatLocalSocket(t *testing.T) {
	r, _ := directFirstRouter(t)
	r.conf.Profile.Route = "direct"
	r.conf.Profile.Rules[0].Route, r.conf.Profile.Rules[0].Fallback = "lan", "default"
	if err := r.conf.Profile.compile(); err != nil {
		t.Fatal(err)
	}
	p := packet{IP: netip.MustParseAddr("192.168.99.5"), Protocol: "tcp", Port: 445}
	if got := r.attempts(p, r.choose(p)); !slices.Equal(got, []attempt{{id: "lan"}}) {
		t.Fatal("repeated the same LAN path", got)
	}
	p.IP = netip.MustParseAddr("192.168.42.5")
	if got := r.attempts(p, r.choose(p)); !slices.Equal(got, []attempt{{id: "lan"}, {id: "home", alternate: true}}) {
		t.Fatal("lost automatic Tailscale backup", got)
	}
}

func TestSplitTunnelLaterBlockPreventsDial(t *testing.T) {
	r := testRouter(t, profile{Route: "vpn", DNS: "vpn", Rules: []rule{
		{Name: "Split", Enabled: true, Apps: "music, browser", Route: "direct", Fallback: "vpn", DNS: "direct"},
		{Name: "Blocked service", Enabled: true, Apps: "browser", IPs: target.Addr().String(), Route: "block"},
		{Name: "Exception list", Enabled: true, Bypass: true, Route: "default"},
	}})
	r.host = func(_ any, out any) error {
		*out.(*owner) = owner{App: "browser"}
		return nil
	}
	calls := 0
	addTestLink(r, connection{ID: "direct"}, &testPath{dial: func(context.Context) (net.Conn, error) {
		calls++
		return nil, errOffline
	}})
	for _, proto := range []string{"tcp", "udp"} {
		_, _ = r.dial(t.Context(), proto, source, target)
		row := r.stats.poll()[0]
		info := row["details"].(map[string]any)
		if calls != 0 || row["status"] != "blocked" || row["rule"] != "Blocked service" || row["route"] != "block" ||
			info["fallbackRoute"] != nil || info["bypassFilters"] != true ||
			!reflect.DeepEqual(info["matches"], []string{"Split", "Blocked service", "Exception list"}) {
			t.Fatalf("%s: %d attempts, event %v", proto, calls, row)
		}
	}
	_, _ = r.dial(t.Context(), "tcp", source, netip.AddrPortFrom(target.Addr().Next(), 443))
	if row := r.stats.poll()[0]; calls != 1 || row["route"] != "direct" || row["rule"] != "Split" {
		t.Fatalf("unrelated destination: %d attempts, event %v", calls, row)
	}
}

func TestLaterLANRestrictionAndProfileChanges(t *testing.T) {
	pr := profile{Route: "vpn", Rules: []rule{
		{Enabled: true, Name: "Split", Route: "direct", Apps: "media"},
		{Enabled: true, Name: "LAN only", Route: "lan", Apps: "media"},
	}}
	r := testRouter(t, pr)
	p := packet{owner: owner{App: "media"}, Port: 443, Protocol: "tcp", IP: netip.MustParseAddr("192.168.1.42")}
	if d := r.choose(p); d.Route != "direct" {
		t.Fatal(d)
	}
	p.IP = target.Addr()
	if d := r.choose(p); d.Route != "block" || d.Rule != "LAN only" {
		t.Fatal(d)
	}
	pr.Rules = []rule{{Name: "Split", Enabled: true, Route: "direct", Stop: "match"}, pr.Rules[1]}
	if err := r.configure(settings{Profile: pr}, -1); err != nil {
		t.Fatal(err)
	}
	client, peer := net.Pipe()
	defer peer.Close()
	active := r.stats.start(p, source.Port(), r.choose(p)).track(client)
	defer active.Close()
	pr.Rules = []rule{{Name: "Split", Enabled: true, Route: "direct"}, pr.Rules[1]}
	if err := r.configure(settings{Profile: pr}, -1); err != nil {
		t.Fatal(err)
	}
	if rows := r.stats.poll(); len(rows) != 1 || rows[0]["status"] != "closed" {
		t.Fatal("existing connection survived the removal of its exception")
	}
}

func TestLaterDNSBlockAndConnectionPriority(t *testing.T) {
	s := testDNS(t, profile{Route: "a", DNS: "a", DNSFallback: "direct", Rules: []rule{
		{Enabled: true, Name: "Route", Apps: "browser", Route: "b", Fallback: "a", DNS: "b"},
		{Enabled: true, Name: "Deny lookups", DNS: "block", Domains: "private.example"},
		{Enabled: true, Name: "Other", Route: "direct", DNS: "direct"},
	}})
	wire, _ := dnsQuery(t, "private.example", dnsmessage.TypeA)
	p := packet{owner: owner{App: "browser"}, Port: 53, IP: dnsV4, Protocol: "udp"}
	if reply := parseDNS(t, s.resolve(p, 1234, wire)); reply.RCode != dnsmessage.RCodeRefused {
		t.Fatal(reply.RCode)
	}
	row := s.r.stats.poll()[0]
	if row["rule"] != "Deny lookups" || row["status"] != "blocked" || row["route"] != "block" {
		t.Fatal(row)
	}
	p.Domain, p.Port, p.Protocol, p.IP = "private.example", 443, "tcp", target.Addr()
	d := s.r.choose(p)
	if d.Route != "b" || d.Fallback != "a" || d.Rule != "Route" || d.DNS != "block" {
		t.Fatal(d)
	}
	p.Domain = "other.example"
	if d = s.r.choose(p); d.DNS != "b" || d.DNSRule != "Route" {
		t.Fatal(d)
	}
}

func TestScopedStopsPreserveEarlierActionsAndProfileRestrictions(t *testing.T) {
	now := time.Now()
	p := packet{owner: owner{App: "browser"}, IP: target.Addr(), Port: 443, Protocol: "tcp"}
	pr := profile{Route: "vpn", DNS: "vpn", Rules: []rule{
		{Enabled: true, Name: "Route", Route: "direct", DNS: "vpn"},
		{Enabled: false, Name: "Disabled", Route: "block", Stop: "match"},
		{Enabled: true, Name: "Expired", Route: "block", Network: "wifi", Expires: now.UnixMilli(), Stop: "miss"},
		{Enabled: true, Name: "Other app", Apps: "media", Network: "wifi", Stop: "miss", Route: "block"},
		{Enabled: true, Name: "Other address", Apps: "browser", IPs: "198.51.100.1", Ports: "22", Stop: "miss", Route: "block"},
		{Enabled: true, Name: "Office", Apps: "browser", Network: "wifi", Route: "default", Stop: "miss", Bypass: true},
		{Enabled: true, Name: "Deny", Route: "block", DNS: "block", Stop: "match"},
		{Enabled: true, Name: "Too late", Route: "direct"},
	}, Lists: []filterList{{Enabled: true, Name: "List", Text: "ads.example"}}}
	if err := pr.compile(); err != nil {
		t.Fatal(err)
	}
	d := pr.decide(p, now, "")
	if d.Route != "direct" || d.Bypass || d.DNS != "vpn" || d.log.stop != "miss" ||
		d.log.stoppedBy != "Office" || d.log.multiple != nil {
		t.Fatal(d)
	}
	pr.NoDirect = true
	if d = pr.decide(p, now, ""); d.Route != "block" || d.Reason != "Restricted route" {
		t.Fatal(d)
	}
	pr.NoDirect = false
	p.Domain = "ads.example"
	if d = pr.decide(p, now, ""); d.Route != "block" || d.Reason != "Filter" {
		t.Fatal(d)
	}
	p.Network = "wifi"
	d = pr.decide(p, now, "")
	if d.Rule != "Deny" || d.Route != "block" || !d.Bypass || d.List != "" || d.DNS != "block" ||
		d.log.stop != "match" || !slices.Equal(d.log.multiple, []string{"Route", "Office", "Deny"}) {
		t.Fatal(d)
	}
	pr.Rules[5].Stop = "match"
	if err := pr.compile(); err != nil {
		t.Fatal(err)
	}
	if d = pr.decide(p, now, ""); d.Route != "direct" || !d.Bypass || d.log.stoppedBy != "Office" {
		t.Fatal(d)
	}
}

func TestIndexedAndSequentialDecisionsAgree(t *testing.T) {
	now := time.Now()
	pr := profile{Route: "vpn", Rules: []rule{
		{Apps: "web, ?", Route: "vpn"},
		{IPs: "192.0.2.1, 2001:db8::1", Route: "direct"},
		{Domains: "example, *.internal", DNS: "a"},
		{Domains: "news.example, example", IPs: "192.0.2.1, 2001:db8::1", Apps: "web", MatchAnyTarget: true, Route: "b"},
		{Domains: "*.news.example", IPs: "local", Route: "lan"},
		{Apps: "other", IPs: "2001:db8::/32", MatchAnyTarget: true, Network: "wifi", Route: "b", Stop: "miss"},
		{IPs: "192.0.2.0/24, 2001:db8::1", Route: "c"},
		{Apps: "?", Route: "block", Stop: "match"},
		{Domains: "a.b.c.d.e.f.example,b.c.d.e.f.example,c.d.e.f.example,d.e.f.example,e.f.example,f.example", Route: "b"},
		{Apps: "web", IPs: "local", Route: "default", Bypass: true},
		{Route: "block"},
	}}
	for i := range pr.Rules {
		pr.Rules[i].Enabled, pr.Rules[i].Name = true, strconv.Itoa(i)
	}
	if err := pr.compile(); err != nil {
		t.Fatal(err)
	}
	linear := pr
	linear.index = nil
	for _, app := range []string{"", "web", "other", "unrelated"} {
		for _, ip := range []string{"192.0.2.1", "192.0.2.7", "2001:db8::1", "10.0.0.2", "10.111.0.2"} {
			for _, host := range []string{"", "news.example", "www.news.example", "internal", "nas.internal", "a.b.c.d.e.f.example"} {
				for _, networkType := range []string{"wifi", "mobile"} {
					p := packet{owner: owner{App: app}, IP: netip.MustParseAddr(ip), Domain: host, Query: ip == "10.111.0.2", network: network{Network: networkType}}
					got, want := pr.decide(p, now, ""), linear.decide(p, now, "")
					if !reflect.DeepEqual(got, want) {
						t.Fatalf("%+v: indexed %+v, sequential %+v", p, got, want)
					}
				}
			}
		}
	}
}

func TestLongMatchHistoryKeepsDecisionAndCompleteTrace(t *testing.T) {
	pr := profile{Route: "vpn", Rules: make([]rule, 1000)}
	for i := range pr.Rules {
		pr.Rules[i] = rule{Name: strings.Repeat("x", 128), Enabled: true, Route: "direct"}
	}
	pr.Rules[999] = rule{Name: "Deny", Enabled: true, Route: "block", Stop: "match"}
	r := testRouter(t, pr)
	p := packet{IP: target.Addr(), Protocol: "udp", Port: 443}
	d := r.choose(p)
	ev := r.startEvent(p, 1234, d, d.Route, d.Fallback)
	ev.end("blocked")
	row := r.stats.poll()[0]
	info := row["details"].(map[string]any)
	if row["rule"] != "Deny" || info["stoppedBy"] != "Deny" || info["matchCount"] != 1000 ||
		len(info["matches"].([]string)) >= 1000 || eventEstimate(row) < matchLabelBudget {
		t.Fatal("history lost the decision or failed to account for long match lists")
	}
	trace, err := r.trace(r.conf, p, failureScenario{})
	if err != nil || len(trace["matches"].([]string)) != 1000 || trace["stoppedBy"] != "Deny" {
		t.Fatal("simulator missed rules", err)
	}
	check, _, _ := r.routeDecision(p, time.Now(), recheckFlow)
	if check.Route != "block" || check.Rule != "Deny" || check.log.multiple != nil {
		t.Fatal("recheck should enforce the same chain without rebuilding history")
	}
}

func BenchmarkRuleDecision(b *testing.B) {
	for _, size := range []int{100, 1000, 10000} {
		pr := profile{Route: "vpn", Rules: make([]rule, size)}
		for i := range pr.Rules {
			pr.Rules[i] = rule{Enabled: true, Name: "Split", Apps: "app." + strconv.Itoa(i), Route: "direct"}
		}
		p := packet{owner: owner{App: pr.Rules[size-1].Apps}, IP: target.Addr(), Port: 443, Protocol: "tcp"}
		if err := pr.compile(); err != nil {
			b.Fatal(err)
		}
		at := time.Now()
		for _, mode := range []string{"indexed", "sequential"} {
			b.Run(strconv.Itoa(size)+"/"+mode, func(b *testing.B) {
				config := pr
				if mode == "sequential" {
					config.index = nil
				}
				b.ReportAllocs()
				for b.Loop() {
					if d := config.decide(p, at, ""); d.Route != "direct" {
						b.Fatal(d)
					}
				}
			})
		}
	}
}
