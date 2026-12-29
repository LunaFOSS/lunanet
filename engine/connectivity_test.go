package main

import (
	"context"
	"errors"
	"net"
	"net/netip"
	"sync/atomic"
	"testing"
	"time"

	"golang.org/x/net/dns/dnsmessage"
	"lunanet/tailnet"
	"tailscale.com/net/stun"
)

func TestConnectivityProbesKeepTransportFamiliesAndResolverSeparate(t *testing.T) {
	const server = "10.0.0.2"
	f := downloadRoute{dnsSession: testDNS(t, profile{Route: "a", Fallback: "direct"}), id: "a", servers: []string{server}}
	var web, stunCalls, dns atomic.Int32
	f.open = func(ctx context.Context, epoch uint64, id, proto string, dst netip.AddrPort) (net.Conn, error) {
		if epoch != f.epoch || id != "a" {
			t.Error("a check changed routes")
			return nil, errOffline
		}
		switch {
		case proto == "tcp" && (dst.String() == "1.1.1.1:443" || dst.String() == "[2606:4700:4700::1111]:443"):
			web.Add(1)
			return nil, errOffline
		case proto == "udp" && dst.String() == server+":53":
			dns.Add(1)
			return dnsPeer(proto, func(query []byte) []byte {
				var q dnsmessage.Message
				if err := q.Unpack(query); err != nil {
					return nil
				}
				name := q.Questions[0].Name.String()
				if name == stunHost+"." {
					return answer(q, []tailnet.Peer{{Name: stunHost, IPs: []string{"1.0.0.1", "2606:4700:4700::1001"}}}, dnsmessage.RCodeSuccess)
				}
				if name != dnsIdentity+"." || q.Questions[0].Type != dnsmessage.TypeTXT {
					t.Error("unexpected question")
					return nil
				}
				msg := responseFor(q, dnsmessage.RCodeSuccess)
				add := func(host dnsmessage.Name, label, value string) {
					msg.Answers = append(msg.Answers, dnsmessage.Resource{
						Header: dnsmessage.ResourceHeader{Name: host, Class: dnsmessage.ClassINET},
						Body:   &dnsmessage.TXTResource{TXT: []string{label, value}},
					})
				}
				add(dnsmessage.MustNewName("other.example."), "ns", "8.8.8.8")
				add(q.Questions[0].Name, "ip", "1.1.1.1")
				add(q.Questions[0].Name, "ecs", "192.0.2.1/24/0")
				add(q.Questions[0].Name, "ns", "2606:4700:4700::1111")
				wire, _ := msg.Pack()
				return wire
			}), nil
		case proto == "udp" && (dst.String() == "1.0.0.1:3478" || dst.String() == "[2606:4700:4700::1001]:3478"):
			stunCalls.Add(1)
			return dnsPeer(proto, func(query []byte) []byte {
				if len(query) != 20 {
					t.Error("STUN request included unexpected data")
					return nil
				}
				id := stun.TxID(query[8:])
				if dst.Addr().Is6() {
					id[0] ^= 1
				}
				return stun.Response(id, netip.MustParseAddrPort("8.8.4.4:16160"))
			}), nil
		}
		t.Error("unexpected address or protocol")
		return nil, errOffline
	}

	rows := f.probe(connectivityRequest{HTTPS: true, UDP: true, DNS: true, Server: server})
	if len(rows) != 5 || web.Load() != 2 || stunCalls.Load() != 2 || dns.Load() != 3 {
		t.Fatalf("probe counts %d %d %d", web.Load(), stunCalls.Load(), dns.Load())
	}
	if rows[0].Issue == "" || rows[1].Issue == "" || rows[2].IP != "8.8.4.4" ||
		rows[3].IP != "" || rows[3].Issue == "" || rows[4].IP != "2606:4700:4700::1111" ||
		rows[4].Subnet != "192.0.2.0/24" || rows[4].Transport != "UDP" {
		t.Fatalf("wrong evidence: %+v", rows)
	}
}

func TestConnectivityChecksRejectAmbiguousTrace(t *testing.T) {
	if got := traceAddress("fl=123\nip=2606:4700:4700::1111\r\nloc=US\n"); got != "2606:4700:4700::1111" {
		t.Fatal("missing public address")
	}
	for _, body := range []string{"ip=1.0.0.1\nip=1.1.1.1", "ip=192.168.1.1", "ip=fd00::2", "fake_ip=1.0.0.1", "ip=1.0.0.1 cookies"} {
		if traceAddress(body) != "" {
			t.Fatal("accepted a non-public or ambiguous address")
		}
	}
}

func TestConnectivityProbesEnforceGlobalProtectionBeforeOpeningSockets(t *testing.T) {
	g := protection{ID: "11111111-2222-3333-4444-555555555555", Name: "No direct", Requirement: "vpn", Enabled: true}
	f := downloadRoute{dnsSession: testDNS(t, profile{Protections: []protection{g}}), id: "direct", servers: []string{"10.0.0.2"}}
	for _, row := range f.probe(connectivityRequest{Server: f.servers[0], HTTPS: true, UDP: true, DNS: true}) {
		if row.Issue != "blocked" || row.IP != "" {
			t.Fatalf("lost protection status for %s", row.Kind)
		}
	}
}

func TestConnectivityChecksRejectStaleChoicesAndStopInFlight(t *testing.T) {
	const id = "11111111-2222-3333-4444-555555555555"
	const token = "22222222-3333-4444-5555-666666666666"
	for _, stop := range []bool{false, true} {
		started := make(chan struct{}, 1)
		r := testRouter(t, profile{Route: id, NoDirect: true})
		l := addTestLink(r, connection{Kind: "wg", ID: id}, &testPath{dial: func(ctx context.Context) (net.Conn, error) {
			started <- struct{}{}
			<-ctx.Done()
			return nil, ctx.Err()
		}})
		l.conf.DNS = []string{"10.0.0.2"}
		for _, check := range []connectivityRequest{
			{ID: id, Token: token, Epoch: r.epoch + 1, HTTPS: true},
			{ID: id, Token: token, Epoch: r.epoch, DNS: true, Server: "10.0.0.3"},
			{ID: id, Token: token, Epoch: r.epoch, HTTPS: true, UDP: true, Server: l.conf.DNS[0], URL: "https://example.org/"},
			{ID: "direct", Token: token, Epoch: r.epoch, HTTPS: true},
		} {
			if _, err := r.checkConnectivity(check); err == nil {
				t.Fatal("accepted stale, mixed or unavailable check")
			}
		}
		done := make(chan error, 1)
		go func() {
			_, err := r.checkConnectivity(connectivityRequest{ID: id, Token: token, Epoch: r.epoch, DNS: true, Server: l.conf.DNS[0]})
			done <- err
		}()
		select {
		case <-started:
		case <-time.After(2 * time.Second):
			t.Fatal("check did not start")
		}
		if stop {
			r.stop()
		} else {
			connectivityChecks.cancel(token)
		}
		select {
		case err := <-done:
			if !errors.Is(err, errLookupChanged) {
				t.Fatal("returned evidence for a cancelled run")
			}
		case <-time.After(2 * time.Second):
			t.Fatal("stalled check ignored cancellation")
		}
	}
}
