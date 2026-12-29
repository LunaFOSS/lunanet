package main

import (
	"context"
	"net"
	"net/netip"
	"slices"
	"strings"
	"sync/atomic"
	"testing"

	"golang.org/x/net/dns/dnsmessage"
	"lunanet/tailnet"
)

func lookupMapFixture(t *testing.T) (*router, *testPath, *testPath) {
	t.Helper()
	const id = "11111111-2222-3333-4444-555555555555"
	r := testRouter(t, profile{Route: id, Enabled: []string{id, "home"}, NoDirect: true})
	home := &testPath{status: tailnet.Status{State: "Running", Suffix: "home.ts.net"}}
	provider := &testPath{}
	addTestLink(r, connection{ID: "home", Kind: "tail"}, home)
	addTestLink(r, connection{ID: id, Kind: "wg"}, provider).conf.DNS = []string{"192.0.2.53"}
	return r, home, provider
}

func TestLookupMapChange(t *testing.T) {
	for _, tc := range []struct {
		stage, value, record string
		dials, sends         int32
	}{
		{"at dial", "nas", "addresses", 1, 0},
		{"reverse IPv4", "192.168.27.3", "PTR", 1, 0},
		{"reverse IPv6", "fd27::3", "PTR", 1, 0},
		{"last reply", "nas", "A", 1, 1},
		{"before AAAA", "nas", "addresses", 1, 1},
		{"before TCP", "nas", "A", 1, 1},
		{"unrelated", "example.org", "addresses", 2, 2},
	} {
		t.Run(tc.stage, func(t *testing.T) {
			r, home, provider := lookupMapFixture(t)
			var dials, sends atomic.Int32
			provider.dial = func(context.Context) (net.Conn, error) {
				if dials.Add(1) > tc.dials {
					return nil, errOffline
				}
				if tc.sends == 0 {
					home.status = isolationMap("home")
				}
				return dnsPeer("udp", func(wire []byte) []byte {
					sends.Add(1)
					home.status = isolationMap("home")
					var m dnsmessage.Message
					if m.Unpack(wire) != nil {
						t.Error("invalid question")
						return nil
					}
					m.Response, m.Truncated = true, tc.stage == "before TCP"
					reply, _ := m.Pack()
					return reply
				}), nil
			}
			got, err := r.lookupDNS(r.conf.Profile.Route, tc.value, tc.record, "192.0.2.53", r.epoch, false, "")
			if tc.stage == "unrelated" {
				if err != nil || got == nil {
					t.Fatal("interrupted an unrelated public lookup")
				}
			} else if err != errLookupChanged || got != nil {
				t.Fatalf("lookup continued on a stale route: %v, %v", got, err)
			}
			if dials.Load() != tc.dials || sends.Load() != tc.sends {
				t.Fatalf("got %d dials and %d queries, want %d and %d", dials.Load(), sends.Load(), tc.dials, tc.sends)
			}
		})
	}
}

func TestRegistrationMapChange(t *testing.T) {
	r, home, provider := lookupMapFixture(t)
	provider.dial = func(context.Context) (net.Conn, error) {
		t.Error("started a registry lookup after the target became private")
		return nil, errOffline
	}
	const target = "8.8.8.8"
	menu := r.lookupOptions(target, false)
	if menu.Registration != target {
		t.Fatal("public target was unavailable")
	}
	home.status = isolationMap("home")
	home.status.Peers[0].Routes = []string{"8.8.8.0/24"}
	if got, err := r.registration(menu.Default, target, menu.Epoch); got != nil || err != errRegistrationRoute {
		t.Fatalf("stale registration choice: %v, %v", got, err)
	}
}

func TestLookupQuestions(t *testing.T) {
	for _, tc := range []struct{ value, kind, want string }{
		{"Api.Golang.Org.", "addresses", "api.golang.org"},
		{"_https._tcp.service.example", "SRV", "_https._tcp.service.example"},
		{"192.168.0.5", "PTR", "5.0.168.192.in-addr.arpa"},
		{"2001:db8::abcd", "PTR", "d.c.b.a." + strings.Repeat("0.", 20) + "8.b.d.0.1.0.0.2.ip6.arpa"},
		{"192.168.0.5", "A", ""}, {"example.net", "PTR", ""}, {"", "AAAA", ""},
		{"::1%wlan0", "PTR", ""}, {"::ffff:192.0.2.1", "PTR", ""}, {"0.0.0.0", "PTR", ""},
		{"foo..bar", "A", ""}, {"https://foo.org/", "A", ""}, {"mail.example", "unknown", ""},
	} {
		got, err := lookupName(tc.value, tc.kind)
		if got != tc.want || (err != nil) != (tc.want == "") {
			t.Errorf("lookupName(%q, %q) = %q, %v", tc.value, tc.kind, got, err)
		}
	}
}

func TestLookupPreviewAndPinnedRoute(t *testing.T) {
	const id = "11111111-2222-3333-4444-555555555555"
	const other = "aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee"
	r := testRouter(t, profile{Route: id, NoDirect: true, DNSFallback: "direct"})
	r.conf.Profile.Enabled = []string{id}
	r.conf.Env.Servers = []string{"192.168.1.1"}
	never := &testPath{dial: func(context.Context) (net.Conn, error) {
		t.Error("lookup used a different route")
		return nil, errOffline
	}}
	addTestLink(r, connection{ID: "direct", Kind: "wg"}, never)
	addTestLink(r, connection{ID: other, Kind: "wg"}, never).conf.DNS = []string{"10.1.0.1"}
	dials := 0
	link := addTestLink(r, connection{ID: id, Kind: "wg", Name: "Home"}, &testPath{dial: func(context.Context) (net.Conn, error) {
		dials++
		return dnsPeer("udp", func(b []byte) []byte {
			var q dnsmessage.Message
			if q.Unpack(b) != nil || len(q.Questions) != 1 || q.Questions[0].Name.String() != "www.golang.org." {
				t.Error("sent the wrong question")
				return nil
			}
			return answer(q, []tailnet.Peer{{Name: "www.golang.org", IPs: []string{"192.0.2.7", "2001:db8::7"}}}, dnsmessage.RCodeSuccess)
		}), nil
	}})
	link.conf.DNS = []string{"10.0.0.1", "10.0.0.1", "bad", "10.0.0.2"}
	menu := r.lookupOptions("www.golang.org", false)
	if dials != 0 || menu.Epoch != r.epoch || menu.Default != id || menu.Registration != "golang.org" ||
		len(menu.Routes) != 1 || menu.Routes[0].ID != id || !menu.Routes[0].Registration ||
		!slices.Equal(menu.Routes[0].Servers, []string{"10.0.0.1", "10.0.0.2"}) {
		t.Fatalf("unexpected preview %+v, dials %d", menu, dials)
	}
	for _, tc := range []struct {
		id, server string
		epoch      uint64
	}{
		{id, "10.0.0.1", r.epoch + 1},
		{"direct", "192.168.1.1", r.epoch},
		{other, "10.1.0.1", r.epoch},
		{id, "10.1.0.1", r.epoch},
		{id, peerDirectory, r.epoch},
	} {
		if _, err := r.lookupDNS(tc.id, "www.golang.org", "A", tc.server, tc.epoch, false, ""); err == nil || dials != 0 {
			t.Fatalf("unexpected dial for %+v", tc)
		}
	}
	got, err := r.lookupDNS(id, "www.golang.org", "addresses", "10.0.0.2", menu.Epoch, false, "")
	if err != nil {
		t.Fatal(err)
	}
	out := got.(map[string]any)
	rows := out["answers"].([]lookupResponse)
	if dials != 2 || out["server"] != "10.0.0.2" || len(rows) != 2 {
		t.Fatalf("unexpected queries %d or results %v", dials, out)
	}
	for i, kind := range []string{"A", "AAAA"} {
		row := rows[i]
		if row.Type != kind || row.Code != "NOERROR" || row.Transport != "UDP" || len(row.Records) != 1 ||
			row.Records[0].Type != kind || row.Records[0].TTL != 30 || row.Records[0].Value != []string{"192.0.2.7", "2001:db8::7"}[i] {
			t.Fatalf("result %+v", row)
		}
	}
	if len(r.stats.poll()) != 0 || len(r.cache.table) != 0 {
		t.Fatal("independent lookup changed history or passive inference")
	}
	r.stop()
	if len(r.lookupOptions("www.golang.org", false).Routes) != 0 {
		t.Fatal("stopped router offered an active connection")
	}
}

func TestLookupUsesTheSameCustomResolverShownInPreview(t *testing.T) {
	const resolver = "192.168.1.53#dns.home.example"
	r := testRouter(t, profile{Route: "direct", DNS: "route", Resolver: resolver})
	r.conf.Env.Servers = []string{"192.168.1.1"}
	menu := r.lookupOptions("data.iana.org", false)
	route, err := r.diagnosticRoute("direct")
	if err != nil || len(menu.Routes) != 1 || !slices.Equal(menu.Routes[0].Servers, []string{resolver}) ||
		!slices.Equal(route.servers, menu.Routes[0].Servers) {
		t.Fatalf("custom resolver wasn't pinned: %+v %v", menu, err)
	}
	if _, err := r.lookupDNS("direct", "data.iana.org", "A", "192.168.1.1", r.epoch, false, ""); err == nil {
		t.Fatal("substituted network DNS for the configured TLS resolver")
	}
}

func TestLookupReverseOnlyUsesSelectedResolver(t *testing.T) {
	for _, tc := range []struct{ mode, code, transport string }{
		{"success", "NOERROR", "UDP"}, {"truncated", "NOERROR", "TCP"},
		{"truncated twice", "No valid reply", "TCP"}, {"wrong retry ID", "No valid reply", "TCP"},
		{"wrong ID", "No valid reply", "UDP"}, {"wrong name", "No valid reply", "UDP"},
		{"refusal", "REFUSED", "UDP"}, {"missing", "NXDOMAIN", "UDP"},
		{"offline", "No valid reply", "UDP"}, {"encrypted offline", "No valid reply", "TLS"},
	} {
		t.Run(tc.mode, func(t *testing.T) {
			const name = "4.3.2.1.in-addr.arpa"
			server, dst, proto := "10.0.0.9", "10.0.0.9:53", "udp"
			if tc.transport == "TLS" {
				server, dst, proto = "10.0.0.9#dns.example.org", "10.0.0.9:853", "tcp"
			}
			s := testDNS(t, profile{Route: "a", DNSFallback: "direct"})
			s.epoch = 51
			s.r.epoch = s.epoch
			var attempts []string
			s.open = func(_ context.Context, epoch uint64, id, protocol string, addr netip.AddrPort) (net.Conn, error) {
				attempts = append(attempts, protocol)
				if epoch != s.epoch || id != "a" || addr.String() != dst {
					t.Fatalf("changed path %d %s %s", epoch, id, addr)
				}
				if strings.HasSuffix(tc.mode, "offline") {
					return nil, errOffline
				}
				return dnsPeer(protocol, func(b []byte) []byte {
					var m dnsmessage.Message
					if m.Unpack(b) != nil || len(m.Questions) != 1 || m.Questions[0].Type != dnsmessage.TypePTR ||
						m.Questions[0].Name.String() != name+"." {
						t.Error("unexpected PTR request")
						return nil
					}
					m.Response = true
					m.Answers = []dnsmessage.Resource{{
						Header: dnsmessage.ResourceHeader{Name: m.Questions[0].Name, Class: dnsmessage.ClassINET, TTL: 3400},
						Body:   &dnsmessage.PTRResource{PTR: dnsmessage.MustNewName("router.example.org.")},
					}}
					switch tc.mode {
					case "wrong ID":
						m.ID++
					case "wrong name":
						m.Questions[0].Name = dnsmessage.MustNewName("wrong.example.org.")
					case "refusal":
						m.RCode, m.Answers = dnsmessage.RCodeRefused, nil
					case "missing":
						m.RCode, m.Answers = dnsmessage.RCodeNameError, nil
					case "truncated":
						m.Truncated = protocol == "udp"
					case "truncated twice":
						m.Truncated = true
					case "wrong retry ID":
						if protocol == "udp" {
							m.Truncated = true
						} else {
							m.ID++
						}
					}
					reply, _ := m.Pack()
					return reply
				}), nil
			}
			f := downloadRoute{dnsSession: s, id: "a", servers: []string{"10.0.0.7", server}}
			out, err := f.manualDNS(name, "PTR", server, func() bool { return true })
			if err != nil {
				t.Fatal(err)
			}
			row := out.(map[string]any)["answers"].([]lookupResponse)[0]
			want := []string{proto}
			if tc.transport == "TCP" {
				want = append(want, "tcp")
			}
			if !slices.Equal(attempts, want) || row.Code != tc.code || row.Transport != tc.transport {
				t.Fatalf("attempts %v, result %+v", attempts, row)
			}
			if tc.code == "NOERROR" {
				if len(row.Records) != 1 || row.Records[0].Value != "router.example.org." || row.Records[0].TTL != 3400 {
					t.Fatalf("missing reverse record %+v", row)
				}
			} else if len(row.Records) != 0 {
				t.Fatalf("retained a bad response %+v", row)
			}
		})
	}
}

func TestLookupMagicDNSIsLocalAndAccountSpecific(t *testing.T) {
	r := testRouter(t, profile{Route: "direct", TailRoutes: true})
	r.conf.Env.Servers = []string{"192.168.1.1"}
	r.conf.Profile.Enabled = []string{"home", "work"}
	for id, ip := range map[string]string{"home": "100.64.0.1", "work": "100.64.0.2"} {
		addTestLink(r, connection{Kind: "tail", ID: id}, &testPath{
			status: tailnet.Status{State: "Running", Suffix: id + ".ts.net", Peers: []tailnet.Peer{{
				Name: "nas." + id + ".ts.net", IPs: []string{ip}, Routes: []string{"10.2.0.0/16"},
			}}},
			dial: func(context.Context) (net.Conn, error) {
				t.Fatal("peer lookup opened a socket")
				return nil, errOffline
			},
		})
	}
	for _, value := range []string{"nas", "nas.home.ts.net", "100.64.0.1", "10.2.0.5"} {
		menu := r.lookupOptions(value, false)
		if menu.Registration != "" || len(menu.Routes) != 2 {
			t.Fatalf("unexpected choices for %s: %+v", value, menu)
		}
		for _, route := range menu.Routes {
			if route.ID == "direct" || !slices.Equal(route.Servers, []string{peerDirectory}) || route.Registration {
				t.Fatalf("private DNS may leave the device: %+v", route)
			}
		}
	}
	for _, tc := range []struct{ id, value, kind, want string }{
		{"home", "nas", "addresses", "100.64.0.1"}, {"work", "nas", "A", "100.64.0.2"},
		{"work", "100.64.0.2", "PTR", "nas.work.ts.net"}, {"home", "100.64.0.2", "PTR", ""},
	} {
		got, err := r.lookupDNS(tc.id, tc.value, tc.kind, peerDirectory, r.epoch, false, "")
		if err != nil {
			t.Fatal(err)
		}
		rows := got.(map[string]any)["fields"].([]map[string]string)
		if tc.want == "" && len(rows) != 0 || tc.want != "" && (len(rows) != 1 || rows[0]["value"] != tc.want) {
			t.Errorf("wrong device for %+v: %v", tc, rows)
		}
	}
	if _, err := r.lookupDNS("home", "nas", "MX", peerDirectory, r.epoch, false, ""); err == nil {
		t.Fatal("unsupported peer query succeeded")
	}
	r.conf.Profile.TailRoutes = false
	if menu := r.lookupOptions("nas", false); len(menu.Routes) != 2 {
		t.Fatalf("exposed private name to regular DNS with automatic routes disabled: %+v", menu)
	}
	got, err := peerLookup(&tailnet.Status{State: "Running", Peers: []tailnet.Peer{{
		Name: "nas.home.ts.net", IPs: []string{"fd7a:115c:a1e0::1"},
	}}}, "FD7A:115C:A1E0:0:0:0:0:1", "PTR")
	if err != nil || len(got.(map[string]any)["fields"].([]map[string]string)) != 1 {
		t.Fatal("failed to match equivalent IPv6 notation")
	}
}

func TestLookupCancellationStopsSecondQuestion(t *testing.T) {
	s := testDNS(t, profile{Route: "a"})
	ctx, cancel := context.WithCancel(t.Context())
	defer cancel()
	s.ctx = ctx
	calls := 0
	s.open = func(context.Context, uint64, string, string, netip.AddrPort) (net.Conn, error) {
		calls++
		cancel()
		return nil, errOffline
	}
	f := downloadRoute{dnsSession: s, id: "a", servers: []string{"10.0.0.1"}}
	if result, err := f.manualDNS("router.example.org", "addresses", f.servers[0], func() bool { return true }); calls != 1 || result != nil || err == nil {
		t.Fatalf("request continued across a network change: %v, %v, dials %d", result, err, calls)
	}
}

func TestLookupRecordLimitAndAliases(t *testing.T) {
	s := testDNS(t, profile{Route: "a"})
	s.open = func(context.Context, uint64, string, string, netip.AddrPort) (net.Conn, error) {
		return dnsPeer("udp", func(query []byte) []byte {
			var m dnsmessage.Message
			if m.Unpack(query) != nil || len(m.Questions) != 1 {
				t.Error("invalid question")
				return nil
			}
			m.Response = true
			alias := dnsmessage.MustNewName("edge.example.org.")
			m.Answers = append(m.Answers, dnsmessage.Resource{
				Header: dnsmessage.ResourceHeader{Name: m.Questions[0].Name, Class: dnsmessage.ClassINET, TTL: 19},
				Body:   &dnsmessage.CNAMEResource{CNAME: alias},
			})
			for i := range 75 {
				m.Answers = append(m.Answers, dnsmessage.Resource{
					Header: dnsmessage.ResourceHeader{Name: alias, Class: dnsmessage.ClassINET, TTL: 11},
					Body:   &dnsmessage.AResource{A: [4]byte{192, 0, 2, byte(i)}},
				})
			}
			reply, _ := m.Pack()
			return reply
		}), nil
	}
	f := downloadRoute{dnsSession: s, id: "a", servers: []string{"10.0.0.1"}}
	result, err := f.manualDNS("cdn.example.org", "A", f.servers[0], func() bool { return true })
	if err != nil {
		t.Fatal(err)
	}
	row := result.(map[string]any)["answers"].([]lookupResponse)[0]
	if !row.Truncated || len(row.Records) != 64 || row.Records[0] != (lookupRecord{"cdn.example.org.", "CNAME", "edge.example.org.", 19}) ||
		row.Records[1] != (lookupRecord{"edge.example.org.", "A", "192.0.2.0", 11}) {
		t.Fatalf("lost aliases or failed record limit: %+v", row)
	}
}

func TestLookupComparisonOnlyUsesSelectedServer(t *testing.T) {
	r, _, wire := lookupMapFixture(t)
	pr := &r.conf.Profile
	pr.Resolver, pr.BackupResolver = "192.0.2.1#https://dns.test/dns-query", "192.0.2.2#quic://dns.test"
	pr.DNSFallback = pr.Route
	route := r.lookupChoice(pr.Route, "www.golang.org", r.epoch)
	if !route.Custom || !slices.Equal(route.Servers, []string{pr.Resolver, pr.BackupResolver}) ||
		!slices.Equal(route.PrimaryServers, []string{pr.Resolver}) || !slices.Equal(route.RegistryServers, []string{pr.Resolver}) || !slices.Equal(route.BackupServers, []string{pr.BackupResolver}) {
		t.Fatalf("missing role or unexpected defaults: %+v", route)
	}
	calls := 0
	wire.dial = func(context.Context) (net.Conn, error) {
		calls++
		return nil, errOffline
	}
	const manual = "192.0.2.3#quic://custom.test:8853"
	for _, tc := range []struct {
		server string
		custom bool
		epoch  uint64
	}{
		{manual, false, r.epoch}, {manual, true, r.epoch + 1}, {"192.0.2.3#https://dns.test/?q", true, r.epoch},
	} {
		if _, err := r.lookupDNS(pr.Route, "web.test", "A", tc.server, tc.epoch, tc.custom, ""); err == nil || calls != 0 {
			t.Fatal("unexpected manual server substitution or stale check")
		}
	}
	for i, tc := range []struct {
		server, transport string
		manual            bool
	}{
		{manual, "QUIC", true}, {pr.BackupResolver, "QUIC", false}, {pr.Resolver, "HTTPS", false},
	} {
		got, err := r.lookupDNS(pr.Route, "web.test", "A", tc.server, r.epoch, tc.manual, "")
		if err != nil || calls != i+1 {
			t.Fatalf("wanted one attempt and no backup, got %d total: %v", calls, err)
		}
		rows := got.(map[string]any)["answers"].([]lookupResponse)
		if len(rows) != 1 || rows[0].Code != "No valid reply" || rows[0].Transport != tc.transport {
			t.Fatalf("unexpected manual results %+v", rows)
		}
	}
}

func TestLookupComparisonProtectsPrivateNamesAndResolvers(t *testing.T) {
	r, home, wire := lookupMapFixture(t)
	pr := &r.conf.Profile
	home.status = isolationMap("home")
	pr.Rules = []rule{{Enabled: true, Name: "Local", Domains: "=app.lan", DNS: localAnswer, Answer: "192.168.2.3"}}
	pr.Protections = []protection{{ID: guardOne, Name: "Private DNS", Enabled: true, Domains: "protected.example", Requirement: "privateDns"}}
	if err := pr.compile(); err != nil {
		t.Fatal(err)
	}
	wire.dial = func(context.Context) (net.Conn, error) {
		t.Error("private comparison opened a socket")
		return nil, errOffline
	}
	const server = "192.0.2.2#https://public.test/dns-query"
	for _, name := range []string{"nas", "app.lan", "protected.example"} {
		if _, err := r.lookupDNS(pr.Route, name, "A", server, r.epoch, true, ""); err == nil {
			t.Fatalf("comparison exposed %s", name)
		}
	}
}

func TestLookupPoolResolverAndPrivateRoutes(t *testing.T) {
	const id = "11111111-2222-3333-4444-555555555555"
	const encrypted = "192.0.2.53#https://dns.example/dns-query"
	r := testRouter(t, profile{Route: "group:Selected", Enabled: []string{id, "home"}, Resolver: encrypted,
		DNSFallback: "lan", BackupResolver: "192.168.2.53#dns.home.example"})
	addTestLink(r, connection{ID: id, Kind: "wg", Group: "Selected"}, &testPath{}).conf.DNS = []string{"10.0.0.1"}
	options := r.lookupChoice(id, "site.test", r.epoch)
	f, err := r.diagnosticRoute(id)
	if err != nil || !slices.Equal(options.Servers, []string{encrypted}) || !slices.Equal(options.PrimaryServers, f.servers) {
		t.Fatalf("lost folder's resolver: %+v / %v / %v", options, f.servers, err)
	}
	lan := r.lookupChoice("lan", "site.test", r.epoch)
	if !slices.Equal(lan.BackupServers, []string{r.conf.Profile.BackupResolver}) || lan.Registration {
		t.Fatalf("wrong LAN options: %+v", lan)
	}
	if _, err := r.lookupDNS("lan", "site.test", "A", encrypted, r.epoch, true, ""); err == nil {
		t.Fatal("LAN check accepted a public resolver")
	}
	const peer = "100.64.0.7"
	r.conf.Profile.DNSFallback, r.conf.Profile.BackupResolver = "home", peer
	dials := 0
	addTestLink(r, connection{ID: "home", Kind: "tail"}, &testPath{
		status: tailnet.Status{State: "Running", Suffix: "home.ts.net", Peers: []tailnet.Peer{{Name: "dns.home.ts.net", IPs: []string{peer}}}},
		dial:   func(context.Context) (net.Conn, error) { dials++; return nil, errOffline },
	})
	home := r.lookupChoice("home", "web.test", r.epoch)
	if !slices.Equal(home.BackupServers, []string{peer}) || home.Registration || !home.PeerOnly {
		t.Fatalf("wrong Tailscale options: %+v", home)
	}
	if _, err := r.lookupDNS("home", "web.test", "A", encrypted, r.epoch, true, ""); err == nil || dials != 0 {
		t.Fatal("accepted an external resolver without an exit")
	}
	if _, err := r.lookupDNS("home", "web.test", "A", peer, r.epoch, false, ""); err != nil || dials != 1 {
		t.Fatalf("peer check needs no exit: %v, dials %d", err, dials)
	}
}
