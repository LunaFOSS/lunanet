package main

import (
	"fmt"
	"net/netip"
	"slices"
	"testing"

	"golang.org/x/net/dns/dnsmessage"
)

func chainRecord(name string, ttl uint32, body dnsmessage.ResourceBody) dnsmessage.Resource {
	return dnsmessage.Resource{
		Header: dnsmessage.ResourceHeader{Name: dnsmessage.MustNewName(name + "."), Class: dnsmessage.ClassINET, TTL: ttl},
		Body:   body,
	}
}

func chainAlias(name, target string, ttl uint32) dnsmessage.Resource {
	return chainRecord(name, ttl, &dnsmessage.CNAMEResource{CNAME: dnsmessage.MustNewName(target + ".")})
}

func chainReply(t *testing.T, query dnsmessage.Message, records ...dnsmessage.Resource) dnsmessage.Message {
	t.Helper()
	msg := responseFor(query, dnsmessage.RCodeSuccess)
	msg.Answers = records
	wire, err := msg.Pack()
	if err != nil {
		t.Fatal(err)
	}
	return parseDNS(t, wire)
}

func TestDNSChainFollowsOnlyReachableInternetAnswers(t *testing.T) {
	_, query := dnsQuery(t, "Site.example", dnsmessage.TypeA)
	q := query.Questions[0]
	unrelated := netip.MustParseAddr("192.0.2.7")
	ip := netip.MustParseAddr("192.0.2.8")
	otherClass := chainAlias("site.example", "other.example", 1)
	otherClass.Header.Class = dnsmessage.ClassCHAOS
	msg := chainReply(t, query,
		chainRecord("edge.example", 3600, &dnsmessage.AResource{A: ip.As4()}),
		chainAlias("relay.example", "EDGE.example", 50),
		chainAlias("other.example", "other.example", 1),
		chainRecord("other.example", 30, &dnsmessage.AResource{A: unrelated.As4()}),
		otherClass,
		chainAlias("SITE.example", "Relay.example", 7),
		chainAlias("site.example", "relay.EXAMPLE", 180),
	)
	msg.Questions[0].Name = dnsmessage.MustNewName("SITE.EXAMPLE.")
	for range 2 {
		slices.Reverse(msg.Answers)
		chain := answerChain(&msg, q)
		if !chain.answered || chain.invalid || !slices.Equal(chain.aliases, []string{"relay.example", "edge.example"}) ||
			!slices.Equal(chain.addresses, []netip.Addr{ip}) {
			t.Fatalf("unexpected answer evidence: %+v", chain)
		}
		var cache associations
		e := &event{p: packet{Domain: "site.example"}}
		rows := cache.save(e, &msg, q)
		got := cache.lookup(packet{IP: ip})
		if got.domain != e.p.Domain || got.expires.UnixMilli()-got.replyMs != 7000 ||
			!slices.Equal(rows.records, []string{"192.0.2.8 · TTL 3600 s"}) {
			t.Fatalf("lost name, CNAME lifetime or advertised TTL: %+v %+v", got, rows)
		}
		if cache.lookup(packet{IP: unrelated}).domain != "" {
			t.Fatal("an unrelated address became routing evidence")
		}
	}
}

func TestDNSChainChecksRecordsBeyondActivityLimits(t *testing.T) {
	_, query := dnsQuery(t, "hop0.example", dnsmessage.TypeAAAA)
	var records []dnsmessage.Resource
	for i := range 12 {
		records = append(records, chainAlias(fmt.Sprintf("hop%d.example", i), fmt.Sprintf("hop%d.example", i+1), 600))
	}
	for i := range 17 {
		records = append(records, chainRecord("hop12.example", 600, &dnsmessage.AResource{A: [4]byte{192, 0, 2, byte(i + 1)}}))
	}
	v6 := netip.MustParseAddr("2001:db8::1")
	mapped := netip.MustParseAddr("::ffff:10.61.0.9")
	records = append(records,
		chainRecord("hop12.example", 600, &dnsmessage.AAAAResource{AAAA: v6.As16()}),
		chainRecord("hop12.example", 3, &dnsmessage.AAAAResource{AAAA: mapped.As16()}),
		chainRecord("hop12.example", 60, &dnsmessage.AAAAResource{AAAA: mapped.As16()}),
	)
	msg := chainReply(t, query, records...)
	chain := answerChain(&msg, query.Questions[0])
	if !chain.answered || len(chain.aliases) != 12 || len(chain.addresses) != 19 || !slices.Contains(chain.addresses, mapped) {
		t.Fatalf("incomplete policy evidence: %+v", chain)
	}
	var cache associations
	e := &event{p: packet{Domain: "hop0.example"}}
	rows := cache.saveChain(e, chain)
	if len(rows.aliases) != 8 || len(rows.answers) != 16 || len(rows.records) != 16 {
		t.Fatalf("unexpected activity metadata: %+v", rows)
	}
	for ip, seconds := range map[netip.Addr]int64{mapped: 3, mapped.Unmap(): 3, v6: 300} {
		got := cache.lookup(packet{IP: ip})
		if got.domain != e.p.Domain || got.expires.UnixMilli()-got.replyMs != seconds*1000 {
			t.Fatalf("incorrect association for %s: %+v", ip, got)
		}
	}
}

func TestInvalidDNSChainsCannotSupplyRoutingEvidence(t *testing.T) {
	_, query := dnsQuery(t, "site.example", dnsmessage.TypeA)
	q := query.Questions[0]
	ip := netip.MustParseAddr("192.0.2.50")
	alias := chainAlias("site.example", "edge.example", 30)
	address := chainRecord("edge.example", 30, &dnsmessage.AResource{A: ip.As4()})
	for name, records := range map[string][]dnsmessage.Resource{
		"cycle":         {alias, chainAlias("edge.example", "SITE.example", 30)},
		"two targets":   {alias, address, chainAlias("site.example", "other.example", 30)},
		"address alias": {alias, address, chainAlias("edge.example", "other.example", 30)},
		"empty target":  {chainAlias("site.example", "", 30)},
	} {
		t.Run(name, func(t *testing.T) {
			msg := chainReply(t, query, records...)
			var cache associations
			chain := answerChain(&msg, q)
			cache.saveChain(&event{p: packet{Domain: "site.example"}}, chain)
			if !chain.invalid || chain.answered || cache.lookup(packet{IP: ip}).domain != "" {
				t.Fatalf("accepted invalid chain: %+v", chain)
			}
		})
	}
	msg := chainReply(t, query, alias, address)
	msg.Answers[0].Header.TTL = 0
	var cache associations
	rows := cache.save(&event{p: packet{Domain: "site.example"}}, &msg, q)
	if len(rows.answers) != 1 || cache.lookup(packet{IP: ip}).domain != "" {
		t.Fatal("an expired alias should be visible in Activity only")
	}
}

func TestDNSCacheRequiresCompleteSuccessfulReplyToQuestion(t *testing.T) {
	_, query := dnsQuery(t, "site.example", dnsmessage.TypeA)
	q := query.Questions[0]
	ip := netip.MustParseAddr("192.0.2.80")
	address := chainRecord("site.example", 30, &dnsmessage.AResource{A: ip.As4()})
	var opt dnsmessage.ResourceHeader
	if err := opt.SetEDNS0(1232, 16, false); err != nil {
		t.Fatal(err)
	}
	for name, change := range map[string]func(*dnsmessage.Message){
		"truncated":           func(m *dnsmessage.Message) { m.Truncated = true },
		"mismatched question": func(m *dnsmessage.Message) { m.Questions[0].Type = dnsmessage.TypeAAAA },
		"short address":       func(m *dnsmessage.Message) { m.Answers[0].Header.Length = 3 },
		"EDNS error": func(m *dnsmessage.Message) {
			m.Additionals = []dnsmessage.Resource{{Header: opt, Body: &dnsmessage.OPTResource{}}}
		},
	} {
		t.Run(name, func(t *testing.T) {
			msg := chainReply(t, query, address)
			change(&msg)
			var cache associations
			rows := cache.save(&event{p: packet{Domain: "site.example"}}, &msg, q)
			if len(rows.answers) != 0 || cache.lookup(packet{IP: ip}).domain != "" {
				t.Fatal("accepted an invalid reply as routing evidence")
			}
		})
	}
}

func TestDNSChainDisplaysAliasedReverseAnswers(t *testing.T) {
	_, query := dnsQuery(t, "80.2.0.192.in-addr.arpa", dnsmessage.TypePTR)
	msg := chainReply(t, query,
		chainRecord("ptr.example", 30, &dnsmessage.PTRResource{PTR: dnsmessage.MustNewName("Server.example.")}),
		chainAlias("80.2.0.192.in-addr.arpa", "PTR.example", 15),
	)
	chain := answerChain(&msg, query.Questions[0])
	var cache associations
	rows := cache.saveChain(&event{p: packet{Domain: "80.2.0.192.in-addr.arpa"}}, chain)
	if !chain.answered || len(chain.addresses) != 0 || !slices.Equal(rows.answers, []string{"server.example"}) {
		t.Fatalf("incorrect reverse lookup evidence: %+v", rows)
	}
}
