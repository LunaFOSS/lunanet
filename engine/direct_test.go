package main

import (
	"context"
	"encoding/json"
	"errors"
	"net"
	"net/netip"
	"strings"
	"testing"
	"time"

	"golang.org/x/net/dns/dnsmessage"
	"golang.org/x/sys/unix"
)

func TestFirewallOnlyLAN(t *testing.T) {
	r := testRouter(t, profile{Route: "direct"})
	if err := json.Unmarshal([]byte(`{"network":"wifi","localAccessDenied":true}`), &r.conf.Env); err != nil {
		t.Fatal(err)
	}
	// Stub the direct dial so this test never contacts a machine on the LAN.
	attempts := 0
	addTestLink(r, connection{ID: "direct"}, &testPath{dial: func(context.Context) (net.Conn, error) {
		attempts++
		return nil, &net.OpError{Op: "dial", Net: "tcp", Err: context.DeadlineExceeded}
	}})
	host := netip.MustParseAddrPort("192.168.1.24:8123")
	if _, err := r.dial(t.Context(), "tcp", source, host); err == nil {
		t.Fatal("unexpected success")
	}
	row := r.stats.poll()[0]
	if attempts != 1 || row["status"] != "failed" || row["route"] != "direct" ||
		row["reason"] != "Default" || !strings.Contains(row["failure"].(string), "Nearby devices") {
		t.Fatalf("missing direct dial diagnostic: %v", row)
	}
	r.conf.Profile.Rules = []rule{{Enabled: true, Name: "Keep private", IPs: "local", Route: "block"}}
	if err := r.conf.Profile.compile(); err != nil {
		t.Fatal(err)
	}
	_, _ = r.dial(t.Context(), "tcp", source, host)
	row = r.stats.poll()[0]
	if attempts != 1 || row["status"] != "blocked" || row["rule"] != "Keep private" || row["reason"] != "Rule" || row["failure"] != nil {
		t.Fatalf("firewall block misclassified: %v", row)
	}
}

func TestDirectFailureScope(t *testing.T) {
	denied := network{LocalAccessDenied: true}
	lan := netip.MustParseAddr("fd03::1")
	for _, tc := range []struct {
		route string
		ip    netip.Addr
		err   error
		want  string
		hint  bool
	}{
		{"lan", lan, unix.EPERM, "denied", true},
		{"direct", lan, unix.ECONNREFUSED, "refused", false},
		{"vpn", lan, unix.EPERM, "", false},
		{"direct", target.Addr(), unix.ENETUNREACH, "unreachable", false},
		{"direct", target.Addr(), unix.EACCES, "denied", false},
		{"direct", target.Addr(), context.DeadlineExceeded, "timed out", false},
		{"direct", lan, context.Canceled, "", false},
		{"direct", lan, errors.New("internal details"), "", false},
	} {
		got := denied.directFailure(tc.route, tc.ip, tc.err)
		if (tc.want == "") != (got == "") || !strings.Contains(got, tc.want) || strings.Contains(got, "Nearby devices") != tc.hint {
			t.Errorf("%s %s %v: %q", tc.route, tc.ip, tc.err, got)
		}
	}
	if got := (network{}).directFailure("direct", lan, unix.EPERM); strings.Contains(got, "Nearby devices") {
		t.Fatal("permission warning without a missing permission")
	}
}

type deniedWrite struct{ net.Conn }

func (deniedWrite) Write([]byte) (int, error) { return 0, unix.EPERM }

func TestLocalUDPWriteDenial(t *testing.T) {
	r := testRouter(t, profile{Route: "direct"})
	p := packet{IP: netip.MustParseAddr("192.168.1.1"), Protocol: "udp", network: network{LocalAccessDenied: true}}
	conn, peer := net.Pipe()
	defer peer.Close()
	tr := r.stats.start(p, source.Port(), r.choose(p)).track(deniedWrite{conn})
	if _, err := tr.Write([]byte("a")); !errors.Is(err, unix.EPERM) {
		t.Fatal(err)
	}
	tr.Close()
	row := r.stats.poll()[0]
	if row["status"] != "failed" || row["reason"] != "Default" || !strings.Contains(row["failure"].(string), "Nearby devices") {
		t.Fatalf("lost denial after UDP dial: %v", row)
	}
}

func TestIdleUDPClosesNormally(t *testing.T) {
	r := testRouter(t, profile{Route: "direct"})
	p := packet{IP: netip.MustParseAddr("192.168.1.1"), Protocol: "udp", network: network{LocalAccessDenied: true}}
	conn, peer := net.Pipe()
	defer peer.Close()
	tr := r.stats.start(p, source.Port(), r.choose(p)).track(conn)
	if err := tr.SetReadDeadline(time.Now()); err != nil {
		t.Fatal(err)
	}
	if _, err := tr.Read(make([]byte, 1)); err == nil {
		t.Fatal("expected UDP idle timeout")
	}
	tr.Close()
	row := r.stats.poll()[0]
	if row["status"] != "closed" || row["failure"] != nil || row["reason"] != "Default" {
		t.Fatalf("mistook UDP idle timeout for a failure: %v", row)
	}
}

func TestLocalDNSFailureUsesActualResolver(t *testing.T) {
	wire, question := dnsQuery(t, "nas.example.org", dnsmessage.TypeA)
	for _, tc := range []struct {
		route, resolver, backup, status string
		wantHint                        bool
	}{
		{"direct", "", "", "failed", true},
		{"direct", "192.0.2.53", "", "failed", false},
		{"a", "", "", "failed", false},
		{"direct", "", "b", "closed", false},
	} {
		s := testDNS(t, profile{Route: tc.route, Resolver: tc.resolver, DNSFallback: tc.backup})
		s.r.conf.Env.LocalAccessDenied = true
		s.open = func(_ context.Context, _ uint64, id, proto string, _ netip.AddrPort) (net.Conn, error) {
			if id == "b" {
				return dnsPeer(proto, func([]byte) []byte { return answer(question, nil, dnsmessage.RCodeSuccess) }), nil
			}
			conn, peer := net.Pipe()
			t.Cleanup(func() { peer.Close() })
			return deniedWrite{conn}, nil
		}
		s.resolve(packet{IP: dnsV4, Port: 53, Protocol: "udp"}, source.Port(), wire)
		row := s.r.stats.poll()[0]
		failure, _ := row["failure"].(string)
		if row["status"] != tc.status || strings.Contains(failure, "Nearby devices") != tc.wantHint ||
			tc.wantHint && !strings.Contains(failure, "192.168.1.1") ||
			tc.status == "failed" && row["reason"] != "Default" || tc.status == "closed" && row["failure"] != nil {
			t.Errorf("incorrect DNS diagnostic for %+v: %v", tc, row)
		}
	}
}
