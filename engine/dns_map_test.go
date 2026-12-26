package main

import (
	"context"
	"net"
	"net/netip"
	"slices"
	"sync/atomic"
	"testing"

	"golang.org/x/net/dns/dnsmessage"
	"lunanet/tailnet"
)

func TestDNSMapChangeDuringExchange(t *testing.T) {
	for _, tc := range []struct {
		stage string
		open  []string
		sends int32
	}{
		{"dial", []string{"provider"}, 0},
		{"before backup", []string{"provider"}, 0},
		{"backup dial", []string{"provider", "direct"}, 0},
		{"reply", []string{"provider"}, 1},
		{"unrelated change", []string{"provider"}, 1},
	} {
		t.Run(tc.stage, func(t *testing.T) {
			r := testRouter(t, profile{Route: "provider", DNS: "provider", DNSFallback: "direct",
				TailRoutes: true, Enabled: []string{"provider", "home"}})
			r.conf.Env.Servers = []string{"192.0.2.53"}
			addTestLink(r, connection{ID: "provider", Kind: "wg"}, &testPath{}).conf.DNS = []string{"192.0.2.54"}
			home := &testPath{status: tailnet.Status{State: "Running", Suffix: "home.ts.net"}}
			addTestLink(r, connection{ID: "home", Kind: "tail"}, home)
			name := "nas"
			if tc.stage == "unrelated change" {
				name = "example.org"
			}
			wire, q := dnsQuery(t, name, dnsmessage.TypeA)
			ip := netip.MustParseAddr("192.0.2.17")
			reply := answer(q, []tailnet.Peer{{Name: name, IPs: []string{ip.String()}}}, dnsmessage.RCodeSuccess)
			p := packet{IP: dnsV4, Protocol: "udp", Port: 53}
			var opened []string
			var sends atomic.Int32
			s := dnsSession{r: r, ctx: r.session, epoch: r.epoch}
			s.open = func(_ context.Context, _ uint64, id, proto string, _ netip.AddrPort) (net.Conn, error) {
				opened = append(opened, id)
				switch tc.stage {
				case "before backup":
					home.status = isolationMap("home")
					return nil, errOffline
				case "backup dial":
					if id == "provider" {
						return nil, errOffline
					}
					fallthrough
				case "dial":
					home.status = isolationMap("home")
				}
				return dnsPeer(proto, func([]byte) []byte {
					sends.Add(1)
					if tc.stage == "reply" || tc.stage == "unrelated change" {
						home.status = isolationMap("home")
					}
					return reply
				}), nil
			}
			msg := parseDNS(t, s.resolve(p, source.Port(), wire))
			cached := r.cache.lookup(packet{IP: ip}).domain
			if tc.stage == "unrelated change" {
				if msg.RCode != dnsmessage.RCodeSuccess || cached != name {
					t.Fatal("unrelated map change interrupted public DNS")
				}
			} else {
				if msg.RCode != dnsmessage.RCodeServerFailure || len(msg.Answers) != 0 || cached != "" {
					t.Fatal("accepted or cached an answer from the previous route")
				}
				// Only the next request may use the new local answer.
				checkIsolationAnswer(t, parseDNS(t, s.resolve(p, source.Port(), wire)), dnsmessage.TypeA, "home")
			}
			if !slices.Equal(opened, tc.open) || sends.Load() != tc.sends {
				t.Fatalf("opened %v and sent %d queries, want %v and %d", opened, sends.Load(), tc.open, tc.sends)
			}
		})
	}
}

type changingDirectory struct {
	*testPath
	next tailnet.Status
}

func (d changingDirectory) Status() tailnet.Status {
	// The initial decision reads the old map. Every subsequent read sees the update.
	current := d.status
	d.status = d.next
	return current
}

func TestDNSMapChangeRefreshesPeerAddress(t *testing.T) {
	r, home, _ := isolatedHomeSubnet(t)
	next := isolationMap("home")
	next.Peers[0].IPs = []string{"100.64.7.15"}
	r.links["home"].node = changingDirectory{home, next}
	wire, _ := dnsQuery(t, "nas", dnsmessage.TypeA)
	s := dnsSession{r: r, ctx: r.session, epoch: r.epoch, open: r.openAt}
	msg := parseDNS(t, s.resolve(packet{IP: dnsV4, Port: 53, Protocol: "udp"}, source.Port(), wire))
	if len(msg.Answers) != 1 || msg.Answers[0].Body.(*dnsmessage.AResource).A[3] != 15 {
		t.Fatal("returned the device's previous address")
	}
}

func TestDNSMapChangeDuringMagicAnswer(t *testing.T) {
	for _, pinned := range []bool{false, true} {
		r, _, work := isolatedHomeSubnet(t)
		if pinned {
			r.conf.Profile.Rules = []rule{pinPrivateDevices("home")}
			if err := r.conf.Profile.compile(); err != nil {
				t.Fatal(err)
			}
		}
		r.links["work"].node = changingDirectory{work, isolationMap("work")}
		wire, _ := dnsQuery(t, "nas", dnsmessage.TypeAAAA)
		s := dnsSession{r: r, ctx: r.session, epoch: r.epoch, open: r.openAt}
		msg := parseDNS(t, s.resolve(packet{IP: dnsV6, Port: 53, Protocol: "tcp"}, source.Port(), wire))
		expected := ""
		if pinned {
			expected = "home"
		}
		checkIsolationAnswer(t, msg, dnsmessage.TypeAAAA, expected)
	}
}
