package main

import (
	"context"
	"net"
	"net/netip"
	"testing"

	"golang.org/x/net/dns/dnsmessage"
)

func TestReversePrivateDNS(t *testing.T) {
	r, home, _ := isolatedHomeSubnet(t)
	r.conf.Profile.DNSFallback = "direct"
	r.conf.Env.Servers = []string{"192.0.2.9"}
	s := dnsSession{r: r, ctx: r.session, epoch: r.epoch,
		open: func(context.Context, uint64, string, string, netip.AddrPort) (net.Conn, error) {
			t.Fatal("private reverse lookup sent to an upstream")
			return nil, errOffline
		}}
	check := func(addr string, code dnsmessage.RCode, host string) {
		t.Helper()
		name, err := lookupName(addr, "PTR")
		if err != nil || reverseAddress(name) != netip.MustParseAddr(addr) {
			t.Fatalf("invalid reverse question for %s", addr)
		}
		wire, _ := dnsQuery(t, name, dnsmessage.TypePTR)
		msg := parseDNS(t, s.resolve(packet{IP: dnsV4, Port: 53, Protocol: "udp"}, source.Port(), wire))
		if msg.RCode != code || host == "" && len(msg.Answers) != 0 {
			t.Fatalf("unexpected answer for %s: %v", addr, msg)
		}
		if host != "" && (len(msg.Answers) != 1 || msg.Answers[0].Body.(*dnsmessage.PTRResource).PTR.String() != host+".") {
			t.Fatalf("wrong private name for %s", addr)
		}
		if r.cache.lookup(packet{IP: netip.MustParseAddr(addr)}).domain != "" {
			t.Fatal("reverse lookup incorrectly influenced forward routing")
		}
	}
	check("100.64.7.1", dnsmessage.RCodeSuccess, "nas.home.ts.net")
	check("fd7a:115c:a1e0::1", dnsmessage.RCodeSuccess, "nas.home.ts.net")
	check("192.168.27.9", dnsmessage.RCodeNameError, "")
	check("fd27::11", dnsmessage.RCodeNameError, "")
	home.status.Peers = nil
	check("192.168.27.9", dnsmessage.RCodeRefused, "")
	check("100.64.7.1", dnsmessage.RCodeRefused, "")
	for _, name := range []string{"1.2.3.4.in-addr.arpa", "0.0.10.in-addr.arpa", "1.in-addr.arpa.example", "a.b.ip6.arpa"} {
		if route, _ := r.matchTail(packet{Query: true, Domain: name}, false); route != "" {
			t.Fatalf("unrelated question %s matched a private address", name)
		}
	}
}
