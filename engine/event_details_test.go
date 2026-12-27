package main

import (
	"bytes"
	"context"
	"encoding/json"
	"io"
	"net"
	"net/netip"
	"slices"
	"strings"
	"testing"
	"time"

	"golang.org/x/net/dns/dnsmessage"
	"lunanet/tailnet"
)

func TestBlockedEventsKeepServiceReasonAfterProfileLoads(t *testing.T) {
	s := testDNS(t, profile{Route: "block", DNS: "block", NoDirect: true})
	r := s.r
	r.conf.Env = network{}
	wire, _ := dnsQuery(t, "service.example", dnsmessage.TypeA)
	dst := netip.MustParseAddrPort("192.0.2.1:853")
	for _, reason := range []string{"Startup protection", "VPN recovery", "Service error", ""} {
		r.conf.Protection = reason
		want := reason
		if reason == "" {
			want = "Default"
		}
		if _, err := r.dial(t.Context(), "tcp", source, dst); err == nil {
			t.Fatal("connection bypassed protection")
		}
		reply := s.resolve(packet{Protocol: "udp", Port: 53, IP: dnsV4}, 1234, wire)
		if parseDNS(t, reply).RCode != dnsmessage.RCodeRefused {
			t.Fatal("DNS request was not refused locally")
		}
		r.conf.Protection = ""
		r.conf.Profile.Name = "Work"
		rows := r.stats.poll()
		if len(rows) != 2 || rows[0]["dns"] != false || rows[1]["dns"] != true {
			t.Fatal("missing connection or lookup")
		}
		for _, row := range rows {
			info := row["details"].(map[string]any)
			if row["status"] != "blocked" || row["reason"] != want || info["profile"] != nil || info["attempts"] != nil {
				t.Fatalf("incorrect blocked event: %v", row)
			}
		}
		r.conf.Profile.Name = ""
	}
}

func TestHistoryDistinguishesSplitTunnelingFromKeepingDirectDefault(t *testing.T) {
	p := packet{Protocol: "tcp", App: "reader", IP: target.Addr(), Port: 443}
	for _, tc := range []struct {
		base, action string
		pinned       bool
	}{
		{"vpn", "direct", true},
		{"direct", "direct", true},
		{"direct", "default", false},
	} {
		r := testRouter(t, profile{Route: tc.base, Rules: []rule{
			{Enabled: true, Name: "Split Tunneling", Apps: "reader", Route: tc.action},
		}})
		d := r.choose(p)
		r.startEvent(p, source.Port(), d, d.Route, d.Fallback).end("closed")
		row := r.stats.poll()[0]
		if row["route"] != "direct" || row["rule"] != "Split Tunneling" ||
			row["details"].(map[string]any)["routePinned"] != tc.pinned {
			t.Fatalf("profile %s, action %s: wrong source of direct route: %v", tc.base, tc.action, row)
		}
	}
}

func TestEventDetailsLinkedLookup(t *testing.T) {
	qb, q := dnsQuery(t, "www.example.org", dnsmessage.TypeA)
	alias := dnsmessage.MustNewName("cdn.example.org.")
	response := q
	response.Response, response.RecursionAvailable, response.AuthenticData = true, true, true
	response.Answers = []dnsmessage.Resource{
		{Header: dnsmessage.ResourceHeader{Name: q.Questions[0].Name, Class: dnsmessage.ClassINET, TTL: 60},
			Body: &dnsmessage.CNAMEResource{CNAME: alias}},
		{Header: dnsmessage.ResourceHeader{Name: alias, Class: dnsmessage.ClassINET, TTL: 7200},
			Body: &dnsmessage.AResource{A: target.Addr().As4()}},
	}
	rb, err := response.Pack()
	if err != nil {
		t.Fatal(err)
	}

	r := testRouter(t, profile{Name: "Personal", Route: "vpn"})
	r.conf.RuleRevision = 2
	const secret = "not-for-history"
	var opens int
	path := addTestLink(r, connection{ID: "vpn", Name: "Example", Kind: "wg", Config: secret},
		&testPath{dial: func(context.Context) (net.Conn, error) {
			opens++
			if opens == 1 {
				return dnsPeer("udp", func([]byte) []byte { return rb }), nil
			}
			app := new(previewWire)
			app.input.Reset([]byte("reply"))
			return app, nil
		}})
	path.conf.DNS = []string{"10.0.0.2"}
	r.host = func(in, out any) error {
		if in.(map[string]any)["op"] == "deviceState" {
			return json.Unmarshal([]byte(`{"screenOn":true}`), out)
		}
		return json.Unmarshal([]byte(`{"app":"example.browser","uid":10100,"screenOn":false}`), out)
	}
	c, err := r.dial(t.Context(), "udp", source, netip.AddrPortFrom(dnsV4, 53))
	if err != nil {
		t.Fatal(err)
	}
	defer c.Close()
	c.SetDeadline(time.Now().Add(2 * time.Second))
	if _, err := c.Write(qb); err != nil {
		t.Fatal(err)
	}
	got := make([]byte, len(rb))
	if _, err := io.ReadFull(c, got); err != nil || !bytes.Equal(got, rb) {
		t.Fatal("DNS reply changed", err)
	}
	lookup := r.stats.poll()[0]
	info := lookup["details"].(map[string]any)
	if info["ruleRevision"] != uint64(2) || info["dnsSource"] != "route" {
		t.Fatalf("missing policy snapshot: %v", info)
	}
	if info["sourceIp"] != source.Addr().String() || info["uid"] != 10100 || info["profile"] != "Personal" ||
		info["kind"] != "wg" || info["requestedName"] != "Example" || info["requestedRoute"] != "vpn" ||
		info["dnsPort"] != 53 || info["dnsTransport"] != "udp" || info["dnsResolver"] != "10.0.0.2" ||
		info["dnsId"] != q.ID || info["dnsCount"] != uint16(2) || info["dnsLocalReply"] != nil ||
		!slices.Equal(info["dnsAliases"].([]string), []string{"cdn.example.org"}) ||
		!slices.Equal(info["dnsFlags"].([]string), []string{"RD", "RA", "AD"}) ||
		!slices.Equal(info["dnsRecords"].([]string), []string{"192.0.2.1 · TTL 7200 s"}) {
		t.Fatalf("wrong DNS metadata: %v", info)
	}
	conn, err := r.dial(t.Context(), "tcp", source, target)
	if err != nil {
		t.Fatal(err)
	}
	defer conn.Close()
	active := r.stats.poll()[0]
	before := active["details"].(map[string]any)
	if active["domain"] != "www.example.org" || active["visibility"] != "inferred" ||
		before["lookupId"] != lookup["id"] || before["lookupScope"] != "app" || before["lookupTtl"] != uint32(7200) ||
		before["lookupExpires"].(int64)-before["lookupTime"].(int64) != 300000 ||
		before["lookupTime"].(int64) < lookup["time"].(int64) || before["lookupTime"].(int64) > active["time"].(int64) ||
		before["uid"] != 10100 || before["sourceIp"] != source.Addr().String() || before["openMs"] == nil {
		t.Fatalf("lost source lookup: %v", before)
	}
	r.stats.setPreview(previewOptions{LimitKiB: 16})
	r.cache.clear()
	if _, err := conn.Write([]byte("hello")); err != nil {
		t.Fatal(err)
	}
	if _, err := io.ReadAll(conn); err != nil {
		t.Fatal(err)
	}
	conn.Close()
	row := r.stats.poll()[0]
	after := row["details"].(map[string]any)
	if lookup["screenOn"] != true || active["screenOn"] != false || row["screenOn"] != false ||
		before["firstSentMs"] != nil || before["firstReceivedMs"] != nil ||
		after["firstSentMs"].(int64) < after["openMs"].(int64) || after["firstReceivedMs"].(int64) < after["firstSentMs"].(int64) ||
		after["firstReceivedMs"].(int64) > row["duration"].(int64) || after["lookupId"] != lookup["id"] ||
		after["limitKiB"] != 4 || opens != 2 {
		t.Fatalf("timing, snapshot or dial count incorrect: %v / %v / %v", before, after, opens)
	}
	msg, err := json.Marshal([]any{lookup, row, active})
	if err != nil || strings.Contains(string(msg), secret) {
		t.Fatal("invalid or unsafe metadata", err)
	}
}

func TestEventDetailsKeepMostRecentNameForDisplayOnly(t *testing.T) {
	s := testDNS(t, profile{Route: "a", Rules: []rule{{Name: "Block HTTPS", Enabled: true, Ports: "443", Route: "block"}}})
	s.r.host = func(_, out any) error {
		*out.(*owner) = owner{App: "browser"}
		return nil
	}
	resolve := func(app, name string) any {
		wire, q := dnsQuery(t, name, dnsmessage.TypeA)
		response := answer(q, []tailnet.Peer{{Name: name, IPs: []string{target.Addr().String()}}}, dnsmessage.RCodeSuccess)
		s.open = func(context.Context, uint64, string, string, netip.AddrPort) (net.Conn, error) {
			return dnsPeer("udp", func([]byte) []byte { return response }), nil
		}
		s.resolve(packet{owner: owner{App: app}, Protocol: "udp", Port: 53, IP: dnsV4}, 1234, wire)
		return s.r.stats.poll()[0]["id"]
	}
	expect := func(name string, id, scope any) {
		t.Helper()
		if _, err := s.r.dial(t.Context(), "tcp", source, target); err == nil {
			t.Fatal("block ignored")
		}
		row := s.r.stats.poll()[0]
		info := row["details"].(map[string]any)
		if row["status"] != "blocked" || row["domain"] != name || info["lookupId"] != id ||
			info["lookupScope"] != scope || info["openMs"] != nil || info["attempts"] != nil || info["uid"] != nil {
			t.Fatalf("misattributed blocked flow: %v", row)
		}
	}
	resolve("other", "other.example")
	expect("", nil, nil)
	shared := resolve("com.android.resolv", "system.example")
	expect("system.example", shared, "shared")
	own := resolve("browser", "one.example")
	expect("one.example", own, "app")
	recent := resolve("browser", "two.example")
	expect("two.example", recent, "app")
	if s.r.cache.lookup(packet{owner: owner{App: "browser"}, IP: target.Addr()}).domain != "" {
		t.Fatal("ambiguous display name leaked into policy matching")
	}
}

func TestEventDetailsResolverFailoverAndLocalRefusal(t *testing.T) {
	wire, q := dnsQuery(t, "service.example.org", dnsmessage.TypeA)
	s := testDNS(t, profile{Route: "a", DNSFallback: "b", Resolver: "10.1.0.2#dns.example"})
	s.open = func(_ context.Context, _ uint64, id, proto string, _ netip.AddrPort) (net.Conn, error) {
		if id == "a" {
			return nil, errOffline
		}
		return dnsPeer(proto, func([]byte) []byte { return answer(q, nil, dnsmessage.RCodeSuccess) }), nil
	}
	run := func() map[string]any {
		s.resolve(packet{IP: dnsV4, Protocol: "udp", Port: 53}, source.Port(), wire)
		return s.r.stats.poll()[0]["details"].(map[string]any)
	}
	info := run()
	misses := info["dnsPrevious"].([]resolverMiss)
	if len(misses) != 1 || misses[0].Server != "10.1.0.2#dns.example" || misses[0].Route != "a" ||
		info["dnsBackupRoute"] != true || info["dnsSource"] != "profile" {
		t.Fatalf("missing resolver attempts: %v", info)
	}
	if info["attempts"] != 2 || info["requestedName"] != "A" || info["fallbackName"] != "B" ||
		info["backupUsed"] != true || info["dnsServerName"] != nil || info["dnsTransport"] != "udp" ||
		info["dnsResolver"] != "10.2.0.1" || info["dnsLocalReply"] != nil {
		t.Fatalf("stale resolver details: %v", info)
	}
	s.r.conf.Profile.DNSFallback = ""
	info = run()
	if info["dnsResolver"] != "10.1.0.2" || info["dnsPort"] != 853 || info["dnsServerName"] != "dns.example" ||
		info["dnsTransport"] != "tls" || info["dnsLocalReply"] != true {
		t.Fatalf("lost attempted resolver or synthetic reply: %v", info)
	}
	s.r.conf.Profile.Route = "block"
	info = run()
	if info["dnsResolver"] != nil || info["dnsTransport"] != "local" || info["attempts"] != nil || info["dnsLocalReply"] != true {
		t.Fatalf("local reply incorrectly attributed: %v", info)
	}
}

func TestEventDetailsTailnetLabels(t *testing.T) {
	r := testRouter(t, profile{Route: "direct", TailRoutes: true, Rules: []rule{{Enabled: true, Name: "Private", Route: "home"}}})
	for _, id := range []string{"home", "work"} {
		addTestLink(r, connection{ID: id, Kind: "tail"}, &testPath{
			status: tailnet.Status{State: "Running", Peers: []tailnet.Peer{
				{Name: "nas." + id, IPs: []string{"100.64.0.8"}, Routes: []string{"10.0.0.0/8"}},
				{Name: "router." + id, Routes: []string{"10.0.1.0/24"}},
			}},
			dial: func(context.Context) (net.Conn, error) { return new(previewWire), nil },
		})
	}
	test := func(ip, peer string, subnet any) {
		t.Helper()
		c, err := r.dial(t.Context(), "tcp", source, netip.MustParseAddrPort(ip+":443"))
		if err != nil {
			t.Fatal(err)
		}
		c.Close()
		info := r.stats.poll()[0]["details"].(map[string]any)
		if info["peer"] != peer || info["viaSubnet"] != subnet || info["kind"] != "tail" {
			t.Fatalf("incorrect peer snapshot: %v", info)
		}
	}
	test("100.64.0.8", "nas.home", nil)
	test("10.0.1.8", "router.home", "10.0.1.0/24")
	test("10.0.2.8", "nas.home", "10.0.0.0/8")
}

func TestResolverRetryWithinOneTunnel(t *testing.T) {
	wire, q := dnsQuery(t, "service.example.org", dnsmessage.TypeA)
	s := testDNS(t, profile{Route: "a", DNSFallback: "direct"})
	s.r.links["a"].conf.DNS = []string{"10.1.0.1", "10.1.0.2"}
	s.open = func(_ context.Context, _ uint64, id, proto string, dst netip.AddrPort) (net.Conn, error) {
		if id != "a" {
			t.Fatal("unexpected backup")
		}
		if dst.Addr().String() == "10.1.0.1" {
			return nil, errOffline
		}
		return dnsPeer(proto, func([]byte) []byte { return answer(q, nil, dnsmessage.RCodeSuccess) }), nil
	}
	s.resolve(packet{IP: dnsV4, Protocol: "udp", Port: 53}, source.Port(), wire)
	info := s.r.stats.poll()[0]["details"].(map[string]any)
	if info["attempts"] != 2 || info["dnsBackupRoute"] != false || info["backupUsed"] != nil || info["dnsResolver"] != "10.1.0.2" {
		t.Fatalf("resolver retry mistaken for direct backup: %v", info)
	}
}
