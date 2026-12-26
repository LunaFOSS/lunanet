package main

import (
	"bytes"
	"context"
	"net"
	"net/netip"
	"strings"
	"testing"
	"time"

	"golang.org/x/net/dns/dnsmessage"
)

func TestDNSResultsUseTheFullOriginalMessage(t *testing.T) {
	wire, q := dnsQuery(t, "service.example.org", dnsmessage.TypeTXT)
	resource := func(name string, body dnsmessage.ResourceBody) dnsmessage.Resource {
		return dnsmessage.Resource{
			Header: dnsmessage.ResourceHeader{Name: dnsmessage.MustNewName(name), Class: dnsmessage.ClassINET},
			Body:   body,
		}
	}
	ns := resource("example.org.", &dnsmessage.NSResource{NS: dnsmessage.MustNewName("ns.example.org.")})
	soa := resource("example.org.", &dnsmessage.SOAResource{
		NS: dnsmessage.MustNewName("ns.example.org."), MBox: dnsmessage.MustNewName("admin.example.org."),
	})
	alias := resource("service.example.org.", &dnsmessage.CNAMEResource{CNAME: dnsmessage.MustNewName("edge.example.org.")})
	start := resource("service.example.org.", &dnsmessage.CNAMEResource{CNAME: dnsmessage.MustNewName("Relay.example.org.")})
	middle := resource("relay.example.org.", &dnsmessage.CNAMEResource{CNAME: dnsmessage.MustNewName("edge.example.org.")})
	loop := resource("edge.example.org.", &dnsmessage.CNAMEResource{CNAME: dnsmessage.MustNewName("service.example.org.")})
	// Put the end of the TXT response beyond the capture limit.
	txt := resource("edge.example.org.", &dnsmessage.TXTResource{TXT: strings.Fields(strings.Repeat(strings.Repeat("x", 220)+" ", 8))})
	var opt dnsmessage.ResourceHeader
	if err := opt.SetEDNS0(1232, 23, false); err != nil {
		t.Fatal(err)
	}
	for _, tc := range []struct {
		name, code, result string
		modify             func(*dnsmessage.Message)
	}{
		{"empty", "NOERROR", "NODATA", func(*dnsmessage.Message) {}},
		{"delegation", "NOERROR", "REFERRAL", func(m *dnsmessage.Message) { m.Authorities = []dnsmessage.Resource{ns} }},
		{"negative authority", "NOERROR", "NODATA", func(m *dnsmessage.Message) {
			m.Answers = []dnsmessage.Resource{alias}
			m.Authorities = []dnsmessage.Resource{ns, soa}
		}},
		{"alias only", "NOERROR", "OTHER_RESPONSE", func(m *dnsmessage.Message) { m.Answers = []dnsmessage.Resource{alias} }},
		{"unrelated TXT", "NOERROR", "OTHER_RESPONSE", func(m *dnsmessage.Message) { m.Answers = []dnsmessage.Resource{txt} }},
		{"non-address answer", "NOERROR", "NOERROR", func(m *dnsmessage.Message) { m.Answers = []dnsmessage.Resource{alias, txt} }},
		{"reverse record order", "NOERROR", "NOERROR", func(m *dnsmessage.Message) {
			m.Answers = []dnsmessage.Resource{txt, middle, start}
		}},
		{"alias cycle", "NOERROR", "OTHER_RESPONSE", func(m *dnsmessage.Message) {
			m.Answers = []dnsmessage.Resource{start, middle, loop}
		}},
		{"truncated", "NOERROR", "TRUNCATED", func(m *dnsmessage.Message) { m.Truncated = true }},
		{"name error", "NXDOMAIN", "NXDOMAIN", func(m *dnsmessage.Message) {
			m.RCode = dnsmessage.RCodeNameError
			m.Authorities = []dnsmessage.Resource{ns}
		}},
		{"server failure", "SERVFAIL", "SERVFAIL", func(m *dnsmessage.Message) { m.RCode = dnsmessage.RCodeServerFailure }},
		{"refused", "REFUSED", "REFUSED", func(m *dnsmessage.Message) { m.RCode = dnsmessage.RCodeRefused }},
		{"format error", "FORMERR", "FORMERR", func(m *dnsmessage.Message) { m.RCode = dnsmessage.RCodeFormatError }},
		{"unsupported", "NOTIMP", "NOTIMP", func(m *dnsmessage.Message) { m.RCode = dnsmessage.RCodeNotImplemented }},
		{"not authorized", "NOTAUTH", "OTHER_ERROR", func(m *dnsmessage.Message) { m.RCode = 9 }},
		{"extended code", "BADCOOKIE", "OTHER_ERROR", func(m *dnsmessage.Message) {
			m.RCode = 7
			m.Additionals = []dnsmessage.Resource{{Header: opt, Body: &dnsmessage.OPTResource{}}}
		}},
	} {
		t.Run(tc.name, func(t *testing.T) {
			s := testDNS(t, profile{Route: "a", DNSFallback: "b"})
			s.r.stats.setPreview(previewOptions{LimitKiB: 1})
			m := responseFor(q, dnsmessage.RCodeSuccess)
			tc.modify(&m)
			response, err := m.Pack()
			if err != nil {
				t.Fatal(err)
			}
			count := 0
			s.open = func(_ context.Context, _ uint64, id, proto string, _ netip.AddrPort) (net.Conn, error) {
				count++
				return dnsPeer(proto, func([]byte) []byte { return response }), nil
			}
			got := s.resolve(packet{Protocol: "udp"}, 1234, wire)
			if count != 1 || !bytes.Equal(got, response) {
				t.Fatal("result classification changed the exchange")
			}
			row := s.r.stats.poll()[0]
			if row["dnsResult"] != tc.result || row["dnsCode"] != tc.code || row["status"] != "closed" {
				t.Fatalf("got result %v, code %v and status %v", row["dnsResult"], row["dnsCode"], row["status"])
			}
			if row["dnsAnswers"] != nil || row["details"].(map[string]any)["dnsLocalReply"] != nil {
				t.Fatal("incorrectly attributed resolver response")
			}
		})
	}
}

func TestDNSResultsDistinguishLocalResponses(t *testing.T) {
	wire, _ := dnsQuery(t, "service.example.org", dnsmessage.TypeAAAA)
	for _, tc := range []struct {
		route, status, code, result string
		err                         error
	}{
		{"block", "blocked", "REFUSED", "REFUSED", nil},
		{"a", "failed", "SERVFAIL", "TIMEOUT", &net.OpError{Op: "read", Err: context.DeadlineExceeded}},
		{"a", "failed", "SERVFAIL", "OTHER_ERROR", errOffline},
	} {
		t.Run(tc.result, func(t *testing.T) {
			s := testDNS(t, profile{Route: tc.route})
			if tc.err != nil {
				s.open = func(context.Context, uint64, string, string, netip.AddrPort) (net.Conn, error) { return nil, tc.err }
			}
			response := s.resolve(packet{Protocol: "udp"}, 1234, wire)
			row := s.r.stats.poll()[0]
			if row["status"] != tc.status || row["dnsCode"] != tc.code || row["dnsResult"] != tc.result ||
				row["details"].(map[string]any)["dnsLocalReply"] != true || dnsCode(parseDNS(t, response).RCode) != tc.code {
				t.Fatal("local result lost or confused with a resolver response")
			}
		})
	}
}

func TestMalformedDNSBodyCannotMasqueradeAsNoData(t *testing.T) {
	wire, q := dnsQuery(t, "incomplete.example.org", dnsmessage.TypeA)
	for _, truncated := range []bool{false, true} {
		response := answer(q, nil, dnsmessage.RCodeSuccess)
		response[7] = 1 // One answer declared, no encoded resource record.
		expected := "UNKNOWN"
		if truncated {
			response[2] |= 2
			expected = "TRUNCATED"
		}
		s := testDNS(t, profile{Route: "a"})
		s.open = func(_ context.Context, _ uint64, id, proto string, _ netip.AddrPort) (net.Conn, error) {
			return dnsPeer(proto, func([]byte) []byte { return response }), nil
		}
		if !bytes.Equal(s.resolve(packet{Protocol: "udp"}, 1234, wire), response) {
			t.Fatal("changed app-facing response")
		}
		if row := s.r.stats.poll()[0]; row["dnsResult"] != expected || row["dnsCode"] != "NOERROR" {
			t.Fatal("incorrect classification for incomplete response")
		}
	}
}

func TestPendingDNSCompletesOnceAfterFallback(t *testing.T) {
	wire, q := dnsQuery(t, "service.example.org", dnsmessage.TypeAAAA)
	response := answer(q, nil, dnsmessage.RCodeNameError)
	s := testDNS(t, profile{Route: "a", DNSFallback: "b"})
	app, peer := net.Pipe()
	defer peer.Close()
	s.open = func(_ context.Context, _ uint64, id, _ string, _ netip.AddrPort) (net.Conn, error) {
		if id == "a" {
			return nil, context.DeadlineExceeded
		}
		return app, nil
	}
	done := make(chan []byte, 1)
	go func() { done <- s.resolve(packet{Protocol: "udp"}, 1234, wire) }()
	peer.SetDeadline(time.Now().Add(2 * time.Second))
	if _, err := readFrame(peer, false); err != nil {
		t.Fatal(err)
	}
	b := &s.r.stats
	live := b.poll()
	if len(live) != 1 || live[0]["status"] != "active" || live[0]["dnsResult"] != "PENDING" ||
		live[0]["dnsCode"] != nil || live[0]["dnsType"] != "AAAA" || live[0]["route"] != "b" ||
		live[0]["up"] != int64(len(wire)) || live[0]["down"] != int64(0) || live[0]["sentPreview"] != nil {
		t.Fatal("expected one pending lookup with no reply")
	}
	id := live[0]["id"].(string)
	if !bytes.Equal(b.capture(id)["sentPreview"].([]byte), wire) {
		t.Fatal("pending query unavailable")
	}
	// Interrupt an oversized poll before it reaches the final active page.
	// A fresh poll must replace the queued pending row with its final result.
	snapshot := append([]map[string]any{{"status": "closed", "sentPreview": make([]byte, pageBytes)}}, b.poll()...)
	if s.r.beginEvents(snapshot)["moreEvents"] != true {
		t.Fatal("expected a second page with the active snapshot")
	}
	if err := writeFrame(peer, false, response); err != nil {
		t.Fatal(err)
	}
	if !bytes.Equal(<-done, response) {
		t.Fatal("reply altered")
	}
	final := s.r.beginEvents(b.poll())["events"].([]map[string]any)
	if len(final) != 1 || final[0]["id"] != id || final[0]["status"] != "closed" ||
		final[0]["dnsResult"] != "NXDOMAIN" || final[0]["route"] != "b" || len(b.poll()) != 0 ||
		final[0]["up"] != int64(len(wire)) || final[0]["down"] != int64(len(response)) {
		t.Fatal("pending entry leaked, duplicated or lost final outcome")
	}
	if live[0]["details"].(map[string]any)["dnsCount"] != nil {
		t.Fatal("lookup completion mutated an earlier poll")
	}
}

func TestPollingWhileDNSEventsFinish(t *testing.T) {
	wire, q := dnsQuery(t, "poll.example.org", dnsmessage.TypeA)
	response := answer(q, nil, dnsmessage.RCodeRefused)
	s := testDNS(t, profile{Route: "a", DNSFallback: "b"})
	s.open = func(_ context.Context, _ uint64, id, proto string, _ netip.AddrPort) (net.Conn, error) {
		if id == "a" {
			return nil, errOffline
		}
		return dnsPeer(proto, func([]byte) []byte { return response }), nil
	}
	const count = 32
	completed := make(chan struct{})
	go func() {
		defer close(completed)
		for range count {
			s.resolve(packet{Protocol: "udp"}, 1234, wire)
		}
	}()
	b := &s.r.stats
	final := map[string]bool{}
	poll := func() {
		for _, row := range b.poll() {
			id := row["id"].(string)
			if final[id] {
				t.Fatal("already finished event reappeared")
			}
			if row["status"] == "active" {
				b.capture(id)
				if row["details"].(map[string]any)["dnsCount"] != nil || row["dnsResult"] != "PENDING" {
					t.Fatal("active snapshot changed during completion")
				}
			} else {
				final[id] = true
			}
		}
	}
	for {
		select {
		case <-completed:
			poll()
			if len(final) != count {
				t.Fatal("lookup completion lost during concurrent polling")
			}
			return
		default:
			poll()
		}
	}
}
