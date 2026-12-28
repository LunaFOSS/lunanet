package main

import (
	"context"
	"io"
	"math/rand/v2"
	"net"
	"net/netip"
	"slices"
	"strings"
	"testing"
	"time"

	"golang.org/x/net/dns/dnsmessage"
	"lunanet/tailnet"
)

// Both accounts advertise the same subnets and printer addresses. The two
// devices named nas have distinct addresses so the DNS answer identifies the account.
func isolationMap(account string) tailnet.Status {
	host := "1"
	if account == "work" {
		host = "2"
	}
	suffix := account + ".ts.net"
	return tailnet.Status{State: "Running", Suffix: suffix, Peers: []tailnet.Peer{
		{Name: "nas." + suffix, IPs: []string{"100.64.7." + host, "fd7a:115c:a1e0::" + host}, Routes: []string{"192.168.27.0/24", "fd27::/64"}},
		{Name: "printer." + suffix, IPs: []string{"100.64.7.7", "fd7a:115c:a1e0::7"}},
	}}
}

func pinPrivateDevices(account string) rule {
	return rule{
		Enabled: true, Name: "Private devices", MatchAnyTarget: true,
		Domains: "nas, nas.home.ts.net", IPs: "192.168.27.0/24, fd27::/64, 100.64.7.7, fd7a:115c:a1e0::7",
		Route: account, DNS: account,
	}
}

func checkIsolationAnswer(t *testing.T, msg dnsmessage.Message, kind dnsmessage.Type, account string) {
	t.Helper()
	if account == "" {
		if msg.RCode == dnsmessage.RCodeSuccess || len(msg.Answers) != 0 {
			t.Fatal("unavailable or ambiguous private lookup returned an answer")
		}
		return
	}
	if msg.RCode != dnsmessage.RCodeSuccess || len(msg.Answers) != 1 || msg.Answers[0].Header.Type != kind {
		t.Fatalf("expected one %v answer from %s, got %v", kind, account, msg.RCode)
	}
	ips := isolationMap(account).Peers[0].IPs
	var ok bool
	switch body := msg.Answers[0].Body.(type) {
	case *dnsmessage.AResource:
		ok = netip.AddrFrom4(body.A).String() == ips[0]
	case *dnsmessage.AAAAResource:
		ok = netip.AddrFrom16(body.AAAA).String() == ips[1]
	}
	if !ok {
		t.Fatalf("answer came from the wrong account, expected %s", account)
	}
}

func TestTailIsolationMapChanges(t *testing.T) {
	for _, mode := range []string{"automatic", "named route", "named route and DNS"} {
		t.Run(mode, func(t *testing.T) {
			pinned := mode != "automatic"
			pr := profile{Route: "provider", DNS: "provider", Fallback: "spare", DNSFallback: "spare",
				TailRoutes: true, Enabled: []string{"home", "work", "provider", "spare"}}
			if pinned {
				pr.Rules = []rule{pinPrivateDevices("home")}
				if mode == "named route" {
					pr.Rules[0].DNS = ""
				}
			}
			r := testRouter(t, pr)
			var calls []string
			// Fail every dial to exercise all possible fallback paths.
			add := func(id, kind string) *testPath {
				path := &testPath{status: tailnet.Status{State: "Starting"}, ready: true, dial: func(context.Context) (net.Conn, error) {
					calls = append(calls, id)
					return nil, errOffline
				}}
				l := addTestLink(r, connection{ID: id, Kind: kind}, path)
				if kind == "wg" {
					l.conf.DNS = []string{"192.0.2.53"}
				}
				return path
			}
			home, work := add("home", "tail"), add("work", "tail")
			add("provider", "wg")
			add("spare", "wg")
			add("direct", "")
			add("lan", "")
			s := dnsSession{r: r, ctx: r.session, epoch: r.epoch, open: r.openAt}
			check := func(stage, match string, homeAvailable bool) {
				t.Helper()
				if pinned {
					match = "home"
				}
				var want []string
				if match != "" {
					want = []string{match}
				}
				for _, proto := range []string{"tcp", "udp"} {
					for _, dst := range []string{"192.168.27.3", "fd27::3", "100.64.7.7", "fd7a:115c:a1e0::7"} {
						calls = nil
						_, _ = r.dial(t.Context(), proto, source, netip.AddrPortFrom(netip.MustParseAddr(dst), 443))
						if !slices.Equal(calls, want) {
							t.Fatalf("%s: %s %s tried %v, want %v", stage, proto, dst, calls, want)
						}
					}
					for _, name := range []string{"nas", "nas.home.ts.net"} {
						account := match
						if name != "nas" {
							account = "home"
						}
						if account == "home" && !homeAvailable {
							account = ""
						}
						for _, qtype := range []dnsmessage.Type{dnsmessage.TypeA, dnsmessage.TypeAAAA} {
							calls = nil
							q, _ := dnsQuery(t, name, qtype)
							msg := parseDNS(t, s.resolve(packet{IP: dnsV4, Protocol: proto, Port: 53}, source.Port(), q))
							if len(calls) != 0 {
								t.Fatalf("%s: %s %s reached an upstream resolver via %v", stage, proto, name, calls)
							}
							checkIsolationAnswer(t, msg, qtype, account)
						}
					}
				}
				// Ordinary traffic must still be able to use the selected backup.
				calls = nil
				_, _ = r.dial(t.Context(), "tcp", source, target)
				if !slices.Equal(calls, []string{"provider", "spare"}) {
					t.Fatalf("%s: public traffic tried %v", stage, calls)
				}
				calls = nil
				q, _ := dnsQuery(t, "example.org", dnsmessage.TypeA)
				s.resolve(packet{IP: dnsV6, Protocol: "udp", Port: 53}, source.Port(), q)
				if !slices.Equal(calls, []string{"provider", "spare"}) {
					t.Fatalf("%s: public DNS tried %v", stage, calls)
				}
			}
			check("no maps", "", false)
			work.status = isolationMap("work")
			if !pinned {
				// Selection takes effect before the new client has been constructed.
				client := r.links["home"]
				delete(r.links, "home")
				check("home selected but not started", "", false)
				r.links["home"] = client
			}
			check("work arrived first", "", false)
			home.status = tailnet.Status{State: "Running", Suffix: "home.ts.net"}
			check("only work claims the destinations", "work", false)
			home.status = isolationMap("home")
			check("overlap", "", true)
			home.status.Peers = nil
			check("home withdrew peers", "", false)
			home.status = tailnet.Status{State: "Unavailable"}
			check("home disconnected", "", false)
			home.status = isolationMap("home")
			check("home restored", "", true)
		})
	}
}

func TestTailIsolationPinnedResolver(t *testing.T) {
	// With automatic matching off and no map, the profile's DNS choice is
	// independent of the destination route. An explicit MagicDNS rule must
	// keep private lookups local even when the profile has a DNS backup.
	for _, dns := range []string{"", "home"} {
		pin := pinPrivateDevices("home")
		pin.DNS = dns
		s := testDNS(t, profile{Route: "a", DNS: "a", DNSFallback: "b", Rules: []rule{pin}})
		var calls []string
		s.open = func(_ context.Context, _ uint64, id, _ string, _ netip.AddrPort) (net.Conn, error) {
			calls = append(calls, id)
			return nil, errOffline
		}
		wire, _ := dnsQuery(t, "nas", dnsmessage.TypeA)
		msg := parseDNS(t, s.resolve(packet{IP: dnsV4, Port: 53, Protocol: "udp"}, source.Port(), wire))
		var want []string
		if dns == "" {
			want = []string{"a", "b"}
		}
		if msg.RCode != dnsmessage.RCodeServerFailure || !slices.Equal(calls, want) {
			t.Fatalf("DNS override %q: got %v via %v, want SERVFAIL via %v", dns, msg.RCode, calls, want)
		}
	}
}

func requireIsolationEOF(t *testing.T, peer net.Conn) {
	t.Helper()
	peer.SetReadDeadline(time.Now().Add(time.Second))
	if _, err := peer.Read(make([]byte, 1)); err != io.EOF {
		t.Fatalf("stale socket still open: %v", err)
	}
}

func TestTailIsolationProfileAndNetworkSwitches(t *testing.T) {
	r := testRouter(t, profile{Route: "block"})
	ids := []string{strings.Repeat("a", 36), strings.Repeat("b", 36)}
	var picked string
	var peer net.Conn
	for i, name := range []string{"home", "work"} {
		addTestLink(r, connection{ID: ids[i], Kind: "tail", Host: name}, &testPath{
			status: isolationMap(name), dial: func(context.Context) (net.Conn, error) {
				picked = ids[i]
				app, other := net.Pipe()
				peer = other
				return app, nil
			},
		})
	}
	wire, _ := dnsQuery(t, "nas", dnsmessage.TypeA)
	dns := packet{IP: dnsV4, Port: 53, Protocol: "udp"}
	var previous dnsSession
	for step := range 33 {
		// Alternate profile-only changes with network-only changes.
		i := (step / 2) % 2
		netType := []string{"wifi", "mobile"}[((step+1)/2)%2]
		next := r.conf
		next.Env = network{Network: netType, Handle: netType}
		next.Profile = profile{Route: "block", TailRoutes: true, Enabled: ids, Rules: []rule{pinPrivateDevices(ids[i])}}
		if err := r.configure(next, -1); err != nil {
			t.Fatal(err)
		}
		if peer != nil {
			requireIsolationEOF(t, peer)
			peer.Close()
			if previous.resolve(dns, source.Port(), wire) != nil {
				t.Fatalf("switch %d: old DNS session answered", step)
			}
		}
		previous = dnsSession{r: r, ctx: r.session, epoch: r.epoch, open: r.openAt}
		msg := parseDNS(t, previous.resolve(dns, source.Port(), wire))
		checkIsolationAnswer(t, msg, dnsmessage.TypeA, []string{"home", "work"}[i])
		picked = ""
		dst := []string{"192.168.27.9:443", "[fd27::9]:443"}[step%2]
		c, err := r.dial(t.Context(), "tcp", source, netip.MustParseAddrPort(dst))
		if err != nil || picked != ids[i] {
			t.Fatalf("switch %d: wrong subnet route: %q, %v", step, picked, err)
		}
		t.Cleanup(func() { c.Close() })
	}
	peer.Close()
}

func isolatedHomeSubnet(t *testing.T) (*router, *testPath, *testPath) {
	t.Helper()
	r := testRouter(t, profile{Route: "provider", TailRoutes: true, Enabled: []string{"home", "work"}})
	home := &testPath{status: isolationMap("home")}
	work := &testPath{status: tailnet.Status{State: "Running", Suffix: "work.ts.net"}}
	addTestLink(r, connection{ID: "home", Kind: "tail"}, home)
	addTestLink(r, connection{ID: "work", Kind: "tail"}, work)
	r.poll()
	return r, home, work
}

func TestTailIsolationRechecksOpenSubnets(t *testing.T) {
	for _, change := range []string{"overlap", "withdrawal"} {
		t.Run(change, func(t *testing.T) {
			r, home, work := isolatedHomeSubnet(t)
			app, peer := net.Pipe()
			defer peer.Close()
			home.dial = func(context.Context) (net.Conn, error) { return app, nil }
			s := dnsSession{r: r, ctx: r.session, epoch: r.epoch, open: r.openAt}
			wire, _ := dnsQuery(t, "nas", dnsmessage.TypeA)
			s.resolve(packet{IP: dnsV4, Port: 53, Protocol: "udp"}, source.Port(), wire)
			addr := packet{IP: netip.MustParseAddr("100.64.7.1")}
			c, err := r.dial(t.Context(), "tcp", source, netip.MustParseAddrPort("192.168.27.9:443"))
			if err != nil {
				t.Fatal(err)
			}
			defer c.Close()
			r.poll()
			if r.cache.lookup(addr).domain != "nas" || len(r.stats.poll()) != 1 {
				t.Fatal("unchanged map lost the DNS association or the connection")
			}
			if change == "overlap" {
				work.status = isolationMap("work")
			} else {
				home.status.Peers = nil
			}
			r.poll()
			if r.cache.lookup(addr).domain != "" {
				t.Fatal("a stale name can still affect routing")
			}
			requireIsolationEOF(t, peer)
		})
	}
}

func TestTailIsolationDialDuringMapChange(t *testing.T) {
	r, home, work := isolatedHomeSubnet(t)
	app, peer := net.Pipe()
	defer peer.Close()
	home.dial = func(context.Context) (net.Conn, error) {
		// A second account claims the subnet before the socket is ready.
		work.status = isolationMap("work")
		r.poll()
		return app, nil
	}
	c, err := r.dial(t.Context(), "tcp", source, netip.MustParseAddrPort("[fd27::9]:443"))
	if err == nil || c != nil {
		t.Fatal("published a connection after its subnet became ambiguous")
	}
	requireIsolationEOF(t, peer)
}

func TestTailIsolationRandomized(t *testing.T) {
	// Fixed seeds make every combination reproducible. After both maps
	// claim the same destinations, only a named rule can choose an account.
	rng := rand.New(rand.NewPCG(38, 91))
	coin := func() bool { return rng.IntN(2) == 0 }
	backup := func() string { return []string{"", "direct", "spare"}[rng.IntN(3)] }
	for round := range 64 {
		pr := profile{Route: "provider", DNS: "provider", Fallback: backup(), DNSFallback: backup(),
			NoDirect: coin(), RequireOwner: coin(), TailRoutes: true, Enabled: []string{"home", "work", "provider", "spare"}}
		for _, account := range []string{"home", "work"} {
			pr.Rules = append(pr.Rules,
				rule{Enabled: true, Name: account + " DNS", Apps: account, Domains: "nas", Route: account, DNS: account},
				rule{Enabled: true, Name: account + " subnet", Apps: account, IPs: "192.168.27.0/24, fd27::/64", Route: account})
		}
		pr.Rules = append(pr.Rules, rule{Enabled: true, Name: "Wi-Fi only", Apps: "home", Network: "mobile", Route: "block"})
		r := testRouter(t, pr)
		r.conf.Env.Servers = []string{"192.0.2.53"}
		for _, id := range []string{"provider", "spare"} {
			l := addTestLink(r, connection{ID: id, Kind: "wg"}, &testPath{ready: true})
			l.conf.DNS = []string{"192.0.2.53"}
		}
		for _, id := range []string{"home", "work"} {
			path := &testPath{status: isolationMap(id)}
			addTestLink(r, connection{ID: id, Kind: "tail"}, path)
			r.tailStatus(id)
			if coin() {
				path.status = tailnet.Status{State: "Unavailable"}
			}
		}

		for step := range 128 {
			private := coin()
			p := packet{Query: coin(), Port: 443, Protocol: []string{"tcp", "udp"}[rng.IntN(2)]}
			p.App = []string{"", "ordinary", "home", "work"}[rng.IntN(4)]
			p.Network = []string{"wifi", "mobile"}[rng.IntN(2)]
			if p.Query {
				p.IP, p.Port, p.Domain = []netip.Addr{dnsV4, dnsV6}[rng.IntN(2)], 53, "example.org"
				if private {
					p.Domain = "nas"
				}
			} else {
				p.IP = netip.MustParseAddr([]string{"192.0.2.10", "2001:db8::10"}[rng.IntN(2)])
				if private {
					p.IP = netip.MustParseAddr([]string{"192.168.27.10", "fd27::10"}[rng.IntN(2)])
				}
			}

			var want, got []string
			switch {
			case pr.RequireOwner && p.App == "", p.App == "home" && p.Network == "mobile":
				// An explicit block must also suppress all fallback attempts.
			case private:
				if p.App == "home" || p.App == "work" {
					want = []string{p.App}
				}
			default:
				want = []string{"provider"}
				next := pr.Fallback
				if p.Query {
					next = pr.DNSFallback
				}
				if next != "" && !(next == "direct" && pr.NoDirect) {
					want = append(want, next)
				}
			}

			d, tail, _ := r.routeDecision(p, time.Now(), newFlow)
			if p.Query {
				id, magic := r.dnsRoute(d, tail)
				if magic {
					got = []string{id}
				} else if id != "block" {
					for _, resolver := range r.dnsTargets(id, d, p.Protocol) {
						got = append(got, resolver.c.ID)
					}
				}
			} else {
				for _, a := range r.attempts(p, d) {
					got = append(got, a.id)
				}
			}
			if !slices.Equal(got, want) {
				t.Fatalf("round %d step %d: %+v selected %v, want %v", round, step, p, got, want)
			}
		}
	}
}
