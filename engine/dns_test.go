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
	"time"

	"golang.org/x/net/dns/dnsmessage"
	"lunanet/tailnet"
	"lunanet/wg"
)

func dnsQuery(t *testing.T, name string, kind dnsmessage.Type) ([]byte, dnsmessage.Message) {
	t.Helper()
	q := dnsmessage.Message{
		Header:    dnsmessage.Header{ID: 1234, RecursionDesired: true},
		Questions: []dnsmessage.Question{{Name: dnsmessage.MustNewName(name + "."), Type: kind, Class: dnsmessage.ClassINET}},
	}
	b, err := q.Pack()
	if err != nil {
		t.Fatal(err)
	}
	return b, q
}

func parseDNS(t *testing.T, b []byte) dnsmessage.Message {
	t.Helper()
	var msg dnsmessage.Message
	if err := msg.Unpack(b); err != nil {
		t.Fatal(err)
	}
	return msg
}

func (s dnsSession) resolve(p packet, src uint16, query []byte) []byte {
	return s.resolveCaptured(p, src, query, nil)
}

func testDNS(t *testing.T, pr profile) dnsSession {
	t.Helper()
	if err := pr.compile(); err != nil {
		t.Fatal(err)
	}
	a := connection{Kind: "wg", ID: "a", Name: "A"}
	b := connection{Kind: "wg", ID: "b", Name: "B"}
	r := &router{
		links: map[string]*link{
			"a": {cfg: a, conf: wg.Config{DNS: []string{"10.1.0.1"}}},
			"b": {cfg: b, conf: wg.Config{DNS: []string{"10.2.0.1"}}},
		},
		conf: settings{
			Profile:     pr,
			Connections: []connection{a, b, {Kind: "tail", ID: "home"}, {Kind: "tail", ID: "work"}},
			Env:         network{Servers: []string{"192.168.1.1"}},
		},
	}
	return dnsSession{ctx: t.Context(), r: r, open: func(context.Context, uint64, string, string, netip.AddrPort) (net.Conn, error) {
		t.Error("unexpected upstream query")
		return nil, errors.New("no server")
	}}
}

func dnsPeer(proto string, reply func([]byte) []byte) net.Conn {
	app, peer := net.Pipe()
	go func() {
		defer peer.Close()
		stream := proto == "tcp"
		query, err := readFrame(peer, stream)
		if err == nil {
			_ = writeFrame(peer, stream, reply(query))
		}
	}()
	return app
}

func TestScreenSamplePerQuestionOnSharedDNSSocket(t *testing.T) {
	wire, _ := dnsQuery(t, "sample.example", dnsmessage.TypeA)
	for _, proto := range []string{"tcp", "udp"} {
		t.Run(proto, func(t *testing.T) {
			r := testDNS(t, profile{Route: "block"}).r
			index := 0
			r.host = func(message, dst any) error {
				if message.(map[string]any)["op"] != "deviceState" {
					return errors.New("unexpected callback")
				}
				index++
				if index == 3 {
					return errors.New("unavailable")
				}
				on := index == 1
				dst.(*deviceState).ScreenOn = &on
				return nil
			}
			p := packet{owner: owner{App: "reader"}, IP: dnsV4, Port: 53, Protocol: proto}
			socket := r.dnsSocket(p, 40000, nil)
			defer socket.Close()
			socket.SetDeadline(time.Now().Add(2 * time.Second))
			for _, want := range []any{true, false, nil} {
				if err := writeFrame(socket, proto == "tcp", wire); err != nil {
					t.Fatal(err)
				}
				if _, err := readFrame(socket, proto == "tcp"); err != nil {
					t.Fatal(err)
				}
				rows := r.stats.poll()
				if len(rows) != 1 || rows[0]["screenOn"] != want || rows[0]["app"] != "reader" || rows[0]["status"] != "blocked" {
					t.Fatalf("want screenOn=%v on a blocked lookup, got %v", want, rows)
				}
			}
		})
	}
}

func TestDNSRouteAndVisibility(t *testing.T) {
	wire, q := dnsQuery(t, "api.example.org", dnsmessage.TypeA)
	resp := answer(q, []tailnet.Peer{{Name: "api.example.org", IPs: []string{"203.0.113.1"}}}, dnsmessage.RCodeSuccess)
	for _, tc := range []struct {
		name, dns, proto, expected, server string
		explicit                           bool
	}{
		{"follow app route", "route", "tcp", "b", "10.2.0.1:53", false},
		{"preferred provider", "a", "udp", "a", "10.1.0.1:53", false},
		{"per-domain resolver", "a", "udp", "b", "10.2.0.5:53", true},
	} {
		t.Run(tc.name, func(t *testing.T) {
			pr := profile{Route: "a", DNS: tc.dns, Rules: []rule{
				{Enabled: true, Name: "browser", Apps: "browser", Route: "b"},
				{Enabled: tc.explicit, Name: "split", Domains: "*.example.org", DNS: "b", Resolver: "10.2.0.5"},
			}}
			s := testDNS(t, pr)
			s.open = func(ctx context.Context, epoch uint64, id, proto string, dst netip.AddrPort) (net.Conn, error) {
				if id != tc.expected || dst.String() != tc.server || proto != tc.proto {
					t.Errorf("got %s %s %s", id, dst, proto)
				}
				return dnsPeer(proto, func(got []byte) []byte {
					if !bytes.Equal(got, wire) {
						t.Error("query altered")
					}
					return resp
				}), nil
			}
			p := packet{owner: owner{App: "browser"}, IP: netip.MustParseAddr("10.111.0.2"), Port: 53, Protocol: tc.proto}
			got := s.resolve(p, 1234, wire)
			if !bytes.Equal(got, resp) {
				t.Fatal("response altered")
			}
			ev := s.r.stats.poll()[0]
			info := ev["details"].(map[string]any)
			if tc.explicit && info["dnsSource"] != "rule" || tc.dns == "route" && info["dnsSource"] != "route" ||
				tc.expected != "b" && (info["appRoute"] != "b" || info["dnsSource"] != "profile") {
				t.Errorf("wrong DNS choice: %v", info)
			}
			if info["dnsTransport"] != tc.proto || info["dnsResolver"] != netip.MustParseAddrPort(tc.server).Addr().String() {
				t.Errorf("recorded resolver differs from upstream: %v", info)
			}
			if ev["route"] != tc.expected || ev["dns"] != true || ev["status"] != "closed" {
				t.Errorf("record: %v", ev)
			}
			domain := "api.example.org"
			if ev["domain"] != domain {
				t.Fatalf("recorded domain: %v", ev["domain"])
			}
			p.IP = netip.MustParseAddr("203.0.113.1")
			if got := s.r.cache.lookup(p).domain; got != domain {
				t.Errorf("association: %q", got)
			}
			p.App = "other"
			if got := s.r.cache.lookup(p).domain; got != "" {
				t.Errorf("association shared with other application: %q", got)
			}
		})
	}
}

func TestDNSBlocked(t *testing.T) {
	wire, _ := dnsQuery(t, "tracker.example.org", dnsmessage.TypeA)
	for _, pr := range []profile{
		{Route: "a", Lists: []filterList{{Enabled: true, Name: "trackers", Text: "||example.org^"}}},
		{Route: "a", DNS: "block"},
		{Route: "block"},
		{Route: "a", Rules: []rule{{Enabled: true, Apps: "browser", Name: "blocked", Route: "block"}}},
	} {
		pr.DNSFallback = "direct"
		s := testDNS(t, pr)
		resp := s.resolve(packet{owner: owner{App: "browser"}, Protocol: "udp"}, 9999, wire)
		if got := parseDNS(t, resp); got.RCode != dnsmessage.RCodeRefused {
			t.Errorf("code: %v", got.RCode)
		}
		ev := s.r.stats.poll()[0]
		if ev["status"] != "blocked" || ev["route"] != "block" || ev["domain"] != "tracker.example.org" {
			t.Errorf("record: %v", ev)
		}
	}
}

func TestDNSOverlappingAccounts(t *testing.T) {
	r := testRouter(t, profile{Route: "direct", DNS: "direct", Resolver: "1.1.1.1", DNSFallback: "direct", TailRoutes: true})
	s := dnsSession{r: r, ctx: r.session, epoch: r.epoch, open: func(context.Context, uint64, string, string, netip.AddrPort) (net.Conn, error) {
		t.Error("private query escaped to a resolver")
		return nil, errOffline
	}}
	for id, ip := range map[string]string{"home": "100.64.0.1", "work": "100.64.0.2"} {
		addTestLink(r, connection{ID: id, Kind: "tail"}, &testPath{status: tailnet.Status{
			State: "Running", Suffix: id + ".ts.net", Peers: []tailnet.Peer{{Name: "nas." + id + ".ts.net", IPs: []string{ip}}},
		}})
	}
	check := func(name string, code dnsmessage.RCode, last byte) {
		t.Helper()
		wire, _ := dnsQuery(t, name, dnsmessage.TypeA)
		msg := parseDNS(t, s.resolve(packet{Protocol: "udp"}, 1234, wire))
		if msg.RCode != code {
			t.Fatalf("%s: code %v", name, msg.RCode)
		}
		if last != 0 && (len(msg.Answers) != 1 || msg.Answers[0].Body.(*dnsmessage.AResource).A[3] != last) {
			t.Fatalf("%s: wrong tailnet", name)
		}
	}
	check("nas", dnsmessage.RCodeRefused, 0)
	check("nas.home.ts.net", dnsmessage.RCodeSuccess, 1)
	check("missing.home.ts.net", dnsmessage.RCodeNameError, 0)
	r.conf.Profile.Rules = []rule{{Enabled: true, Domains: "nas", Name: "work", Route: "work"}}
	if err := r.conf.Profile.compile(); err != nil {
		t.Fatal(err)
	}
	check("nas", dnsmessage.RCodeSuccess, 2)
}

func TestDNSFailover(t *testing.T) {
	wire, q := dnsQuery(t, "service.example.org", dnsmessage.TypeA)
	for _, tc := range []struct {
		name, fallback    string
		noDirect, refused bool
		want              []string
		code              dnsmessage.RCode
	}{
		{"closed", "", false, false, []string{"a:10.1.0.5:53"}, dnsmessage.RCodeServerFailure},
		{"provider", "b", true, false, []string{"a:10.1.0.5:53", "b:10.2.0.1:53"}, dnsmessage.RCodeSuccess},
		{"authorized direct", "direct", false, false, []string{"a:10.1.0.5:53", "direct:192.168.1.1:53"}, dnsmessage.RCodeSuccess},
		{"no direct", "direct", true, false, []string{"a:10.1.0.5:53"}, dnsmessage.RCodeServerFailure},
		{"filter refusal", "direct", false, true, []string{"a:10.1.0.5:53"}, dnsmessage.RCodeRefused},
	} {
		t.Run(tc.name, func(t *testing.T) {
			s := testDNS(t, profile{Route: "a", Resolver: "10.1.0.5", DNSFallback: tc.fallback, NoDirect: tc.noDirect})
			var attempts []string
			s.open = func(ctx context.Context, epoch uint64, id, proto string, dst netip.AddrPort) (net.Conn, error) {
				attempts = append(attempts, id+":"+dst.String())
				if id == "a" && !tc.refused {
					return nil, errors.New("offline")
				}
				return dnsPeer(proto, func([]byte) []byte { return answer(q, nil, tc.code) }), nil
			}
			got := parseDNS(t, s.resolve(packet{Protocol: "udp"}, 1234, wire))
			if !slices.Equal(attempts, tc.want) || got.RCode != tc.code {
				t.Fatalf("attempts %v, reply %v", attempts, got.RCode)
			}
			if len(attempts) > 1 && !strings.Contains(s.r.stats.poll()[0]["reason"].(string), "Failover") {
				t.Fatal("failover missing from record")
			}
		})
	}
}

func TestDNSCancellationDropsPendingQueryAndFallback(t *testing.T) {
	s := testDNS(t, profile{Route: "a", DNSFallback: "direct"})
	ctx, stop := context.WithCancel(t.Context())
	defer stop()
	s.ctx = ctx
	query, _ := dnsQuery(t, "app.example.org", dnsmessage.TypeA)
	app, peer := net.Pipe()
	defer peer.Close()
	s.open = func(ctx context.Context, epoch uint64, id, proto string, dst netip.AddrPort) (net.Conn, error) {
		if id != "a" {
			t.Error("attempted stale fallback")
		}
		return app, nil
	}
	done := make(chan []byte, 1)
	go func() { done <- s.resolve(packet{Protocol: "udp"}, 1234, query) }()
	peer.SetDeadline(time.Now().Add(2 * time.Second))
	if _, err := readFrame(peer, false); err != nil {
		t.Fatal(err)
	}
	s.r.mu.Lock()
	stop()
	s.r.epoch++
	s.r.mu.Unlock()
	select {
	case b := <-done:
		if b != nil {
			t.Fatal("stale response delivered")
		}
	case <-time.After(time.Second):
		t.Fatal("exchange still blocked after settings change")
	}
}

func TestReconfigurePreservesNamesOnQueuedAndActiveTraffic(t *testing.T) {
	enabled := profile{Route: "direct"}
	r := testRouter(t, enabled)
	app, peer := net.Pipe()
	defer peer.Close()
	p := packet{Domain: "service.example.org", IP: target.Addr(), Port: int(target.Port()), Protocol: "tcp"}
	d := r.choose(p)
	d.Rule = "Allow service.example.org"
	flow := r.stats.start(p, source.Port(), d).track(app)
	defer flow.Close()
	before := r.stats.poll()
	if len(before) != 1 || before[0]["domain"] != p.Domain || before[0]["visibility"] != "inferred" {
		t.Fatalf("missing association before switch: %v", before)
	}
	q := packet{Domain: "other.example.org", IP: dnsV4, Protocol: "udp", Query: true, Port: 53}
	d = r.choose(q)
	d.List = "EXAMPLE.org"
	d.Reason = "DNS rule other.example.org"
	r.stats.start(q, source.Port(), d).end("closed")
	if err := r.configure(settings{Profile: profile{Route: "direct"}}, -1); err != nil {
		t.Fatal(err)
	}
	off := r.stats.poll()
	if len(off) != 2 || off[0]["dns"] != true || off[1]["status"] != "active" || off[1]["id"] != before[0]["id"] {
		t.Fatalf("switch lost a lookup or interrupted a flow: %v", off)
	}
	if off[0]["domain"] != q.Domain || off[0]["visibility"] != "query" || off[1]["domain"] != p.Domain || off[1]["visibility"] != "inferred" {
		t.Fatal("reconfiguration erased event names")
	}
	if off[0]["reason"] != d.Reason || off[0]["list"] != d.List || off[1]["rule"] != "Allow service.example.org" {
		t.Fatal("reconfiguration erased rule details")
	}
	if before[0]["domain"] != p.Domain {
		t.Fatal("already delivered record was altered")
	}
	if err := r.configure(settings{Profile: enabled}, -1); err != nil {
		t.Fatal(err)
	}
	flow.Close()
	r.stats.start(q, source.Port(), r.choose(q)).end("closed")
	after := r.stats.poll()
	if len(after) != 2 || after[0]["domain"] != p.Domain || after[0]["visibility"] != "inferred" ||
		after[1]["domain"] != q.Domain || after[1]["visibility"] != "query" {
		t.Fatalf("reconfiguration lost existing names: %v", after)
	}
}

func TestReconfigureRetainsFailedLookupAfterCancellation(t *testing.T) {
	r := testRouter(t, profile{Route: "direct", Resolver: "192.0.2.53"})
	entered := make(chan struct{})
	session := dnsSession{r: r, ctx: r.session, epoch: r.epoch,
		open: func(ctx context.Context, _ uint64, _, _ string, _ netip.AddrPort) (net.Conn, error) {
			close(entered)
			<-ctx.Done()
			return nil, ctx.Err()
		}}
	wire, _ := dnsQuery(t, "pending.example.org", dnsmessage.TypeA)
	done := make(chan []byte, 1)
	go func() {
		done <- session.resolve(packet{IP: dnsV4, Protocol: "udp", Port: 53}, source.Port(), wire)
	}()
	select {
	case <-entered:
	case <-time.After(time.Second):
		t.Fatal("lookup never started")
	}
	if err := r.configure(settings{Profile: profile{Route: "direct"}}, -1); err != nil {
		t.Fatal(err)
	}
	select {
	case reply := <-done:
		if reply != nil {
			t.Fatal("returned stale answer")
		}
	case <-time.After(time.Second):
		t.Fatal("lookup was not cancelled")
	}
	rows := r.stats.poll()
	if len(rows) != 1 || rows[0]["status"] != "failed" || rows[0]["domain"] != "pending.example.org" || rows[0]["visibility"] != "query" || !bytes.Equal(rows[0]["sentPreview"].([]byte), wire) || rows[0]["receivedPreview"] != nil {
		t.Fatalf("pending lookup lost the original request: %v", rows)
	}
}

func TestDNSMagicPrivateScope(t *testing.T) {
	s := testDNS(t, profile{Route: "a", DNS: "direct", Resolver: "192.0.2.2", DNSFallback: "direct", TailRoutes: true})
	pr := s.r.conf.Profile
	p := packet{Query: true, Domain: "host.home.ts.net"}
	d := pr.decide(p, time.Now(), "home")
	if id, magic := s.r.dnsRoute(d, "home"); id != "home" || !magic {
		t.Fatal("profile resolver captured private query")
	}
	d.Rule = "browser"
	d.Route = "b"
	if id, magic := s.r.dnsRoute(d, "home"); id != "home" || !magic {
		t.Fatal("app route captured private query")
	}
	d.DNSRule = "prefer office"
	d.DNS = "work"
	if id, magic := s.r.dnsRoute(d, "block"); id != "work" || !magic {
		t.Fatal("explicit tailnet choice ignored")
	}
	status := tailnet.Status{State: "Running", Peers: []tailnet.Peer{{Name: "host.home.ts.net", IPs: []string{"100.64.0.1", "fd7a:115c:a1e0::1"}}}}
	wire, q := dnsQuery(t, p.Domain, dnsmessage.TypeAAAA)
	if magicAnswer(q, &status) != nil {
		t.Fatal("MagicDNS answered while disabled")
	}
	status.Suffix = "home.ts.net"
	got := parseDNS(t, magicAnswer(q, &status))
	if len(got.Answers) != 1 || got.Answers[0].Header.Type != dnsmessage.TypeAAAA {
		t.Fatal("wrong MagicDNS address family")
	}
	_, short := dnsQuery(t, "host", dnsmessage.TypeA)
	if !validReply(short, magicAnswer(short, &status)) {
		t.Fatal("short name unavailable")
	}
	if validReply(q, magicAnswer(short, &status)) {
		t.Fatal("mismatched DNS question accepted")
	}
	if resp := s.resolve(packet{Protocol: "udp"}, 1234, wire); parseDNS(t, resp).RCode != dnsmessage.RCodeRefused {
		t.Fatal("unclaimed tailnet query was not blocked")
	}
}

func TestDNSTLSRequiresHostAndNeverDowngrades(t *testing.T) {
	for _, bad := range []string{"192.0.2.1#", "192.0.2.1#*.example.org", "192.0.2.1#bad..name", "::ffff:192.0.2.1", "0.0.0.0", "dns.example.org"} {
		if validResolver(bad) {
			t.Errorf("accepted invalid resolver %q", bad)
		}
	}
	s := testDNS(t, profile{Route: "a", Resolver: "2001:db8::1#dns.example.org"})
	query, _ := dnsQuery(t, "app.example.org", dnsmessage.TypeA)
	calls := 0
	s.open = func(ctx context.Context, epoch uint64, id, proto string, dst netip.AddrPort) (net.Conn, error) {
		calls++
		if id != "a" || proto != "tcp" || dst.String() != "[2001:db8::1]:853" {
			t.Fatal("failed to use encrypted DNS")
		}
		return dnsPeer("udp", func(b []byte) []byte {
			if bytes.Contains(b, query) {
				t.Error("query sent before TLS handshake")
			}
			return []byte("not TLS")
		}), nil
	}
	got := parseDNS(t, s.resolve(packet{Protocol: "udp"}, 1, query))
	if got.RCode != dnsmessage.RCodeServerFailure || calls != 1 {
		t.Fatalf("unexpected DNS fallback after failed handshake: %v", got)
	}
}

func TestReadingDNSNeverResendsAnsweredQueries(t *testing.T) {
	wire, q := dnsQuery(t, "api.example.org", dnsmessage.TypeA)
	serverError := answer(q, nil, dnsmessage.RCodeServerFailure)
	headerOnly := bytes.Clone(serverError[:12])
	headerOnly[5] = 0
	wrong := bytes.Clone(serverError)
	wrong[0]++
	for _, tc := range []struct {
		name       string
		resp, want []byte
	}{
		{"servfail", serverError, serverError},
		{"header only", headerOnly, headerOnly},
		{"mismatched id", wrong, serverError},
		{"short frame", serverError[:8], serverError},
	} {
		t.Run(tc.name, func(t *testing.T) {
			s := testDNS(t, profile{Route: "a", DNSFallback: "b"})
			calls := 0
			s.open = func(_ context.Context, _ uint64, route, proto string, _ netip.AddrPort) (net.Conn, error) {
				calls++
				if route != "a" {
					t.Error("contacted another resolver after an answer")
				}
				return dnsPeer(proto, func(got []byte) []byte {
					if !bytes.Equal(got, wire) {
						t.Error("altered the original request")
					}
					return tc.resp
				}), nil
			}
			got := s.resolve(packet{Protocol: "udp", Port: 53}, 1234, wire)
			if calls != 1 || !bytes.Equal(got, tc.want) {
				t.Fatal("extra lookup or changed DNS answer")
			}
		})
	}
}

func TestUndecodableDNSRemainsVisibleWithoutSendingIt(t *testing.T) {
	s := testDNS(t, profile{Route: "a"})
	message := make([]byte, 12)
	if got := s.resolve(packet{Protocol: "udp", Port: 53}, 1234, message); got != nil {
		t.Fatal("invalid query answered")
	}
	events := s.r.stats.poll()
	if len(events) != 1 || events[0]["status"] != "failed" || !bytes.Equal(events[0]["sentPreview"].([]byte), message) {
		t.Fatal("invalid message lost")
	}
}
