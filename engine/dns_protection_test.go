package main

import (
	"bytes"
	"context"
	"encoding/json"
	"fmt"
	"net"
	"net/netip"
	"slices"
	"testing"
	"time"

	"golang.org/x/net/dns/dnsmessage"
)

const dnsTestName = "media.example"
const dnsTestAlias = "metrics.tracker.example"
const dnsTestApp = "example.reader"

func dnsTestProfile() profile {
	pr := profile{ID: "33333333-3333-4333-8333-333333333333", Route: "a", DNS: "a", DNSFallback: "b",
		Lists: []filterList{{Enabled: true, Name: "Tracking", Text: "tracker.example"}}}
	pr.CNAMEPolicy, pr.RebindPolicy = "block", "block"
	return pr
}

func dnsEx(kind, alias, app string, expires int64) dnsException {
	return dnsException{ID: "44444444-4444-4444-8444-444444444444", dnsScope: dnsScope{kind, dnsTestName, alias, app}, Expires: expires}
}

func dnsTestPacket() packet {
	return packet{Query: true, Domain: dnsTestName, IP: dnsV4, Protocol: "udp", Port: 53, owner: owner{App: dnsTestApp}}
}

func TestDNSProtectionBeforeDeliveryAndAssociation(t *testing.T) {
	wire, q := dnsQuery(t, "MEDIA.example", dnsmessage.TypeA)
	ip := netip.MustParseAddr("192.0.2.42")
	for _, mode := range []string{"block", "warn", "off"} {
		for _, transport := range []string{"udp", "tcp"} {
			t.Run(mode+"/"+transport, func(t *testing.T) {
				pr := dnsTestProfile()
				pr.CNAMEPolicy = mode
				s := testDNS(t, pr)
				p := dnsTestPacket()
				p.Protocol = transport
				msg := chainReply(t, q, chainRecord(dnsTestAlias, 120, &dnsmessage.AResource{A: ip.As4()}),
					chainAlias("middle.example", "METRICS.tracker.example", 120), chainAlias("media.example", "middle.example", 60),
					chainRecord("unrelated.example", 30, &dnsmessage.AResource{A: [4]byte{10, 2, 3, 4}}))
				answer, err := msg.Pack()
				if err != nil {
					t.Fatal(err)
				}
				opens := 0
				s.open = func(_ context.Context, _ uint64, id, proto string, _ netip.AddrPort) (net.Conn, error) {
					opens++
					if id != "a" || proto != transport {
						t.Errorf("unexpected resolver %s/%s", id, proto)
					}
					return dnsPeer(proto, func([]byte) []byte { return answer }), nil
				}
				got := s.resolve(p, 1234, wire)
				row := s.r.stats.poll()[0]
				info := row["details"].(map[string]any)
				checks, _ := info["dnsChecks"].([]dnsFinding)
				cached := s.r.cache.lookup(packet{owner: p.owner, IP: ip})
				if opens != 1 || row["route"] != "a" || row["domain"] != dnsTestName || info["dnsResolver"] != "10.1.0.1" {
					t.Fatalf("lost resolver evidence or retried: %v", row)
				}
				if mode == "block" {
					res := parseDNS(t, got)
					if res.ID != q.ID || res.RCode != dnsmessage.RCodeRefused || len(res.Answers) != 0 || row["status"] != "blocked" ||
						row["dnsAnswers"] != nil || row["list"] != "Tracking" || cached.domain != "" || info["dnsLocalReply"] != true {
						t.Fatalf("refused reply leaked an answer or misreported it: %+v %v", res, row)
					}
				} else if !bytes.Equal(got, answer) || cached.domain != dnsTestName || row["dnsResult"] != "NOERROR" {
					t.Fatalf("allowed reply modified or not cached: %v", row)
				}
				if mode == "off" {
					if len(checks) > 0 {
						t.Fatal(checks)
					}
				} else if len(checks) != 1 || checks[0].Action != mode || checks[0].Alias != dnsTestAlias || checks[0].List != "Tracking" || info["dnsProfile"] != pr.ID {
					t.Fatalf("wrong finding: %v", row)
				}
				details, err := json.Marshal(info)
				if err != nil {
					t.Fatal(err)
				}
				before, after := dnsTestProfile(), dnsTestProfile()
				before.CNAMEPolicy = "off"
				row2 := replaySample()
				row2.DNS, row2.Domain, row2.IP, row2.DestPort, row2.Details = true, dnsTestName, dnsV4.String(), 53, string(details)
				result := previewPlan(t, before, after).compare(&row2, true)
				if !slices.Contains(result.Changes, "blocked") || result.Proposed["route"] != "a" || result.Proposed["dnsChecks"] == nil {
					t.Fatalf("preview disagreed with live checks: %+v", result)
				}
			})
		}
	}
}

func TestDNSProtectionChecksPastDisplayLimits(t *testing.T) {
	pr := dnsTestProfile()
	s := testDNS(t, pr)
	wire, q := dnsQuery(t, dnsTestName, dnsmessage.TypeA)
	name := dnsTestName
	var records []dnsmessage.Resource
	for i := range 10 {
		next := fmt.Sprintf("alias%d.example", i)
		records = append(records, chainAlias(name, next, 60))
		name = next
	}
	records = append(records, chainAlias(name, dnsTestAlias, 60))
	for i := range 20 {
		records = append(records, chainRecord(dnsTestAlias, 60, &dnsmessage.AResource{A: [4]byte{192, 0, 2, byte(i + 1)}}))
	}
	records = append(records, chainRecord(dnsTestAlias, 60, &dnsmessage.AAAAResource{AAAA: netip.MustParseAddr("::ffff:127.0.0.1").As16()}))
	msg := chainReply(t, q, records...)
	res, err := msg.Pack()
	if err != nil {
		t.Fatal(err)
	}
	s.open = func(_ context.Context, _ uint64, _, proto string, _ netip.AddrPort) (net.Conn, error) {
		return dnsPeer(proto, func([]byte) []byte { return res }), nil
	}
	if parseDNS(t, s.resolve(dnsTestPacket(), 1234, wire)).RCode != dnsmessage.RCodeRefused {
		t.Fatal("returned unsafe answer")
	}
	info := s.r.stats.poll()[0]["details"].(map[string]any)
	checks := info["dnsChecks"].([]dnsFinding)
	if len(checks) != 2 || checks[0].Kind != "private" || checks[1].Alias != dnsTestAlias || !info["dnsEvidence"].(*dnsEvidence).Incomplete {
		t.Fatal(info)
	}
}

func TestDNSExceptionsAreNarrowAndExpire(t *testing.T) {
	pr := dnsTestProfile()
	pr.Lists[0].Text += "\nmedia.example\n192.0.2.21"
	at := time.Now()
	end := at.Add(time.Minute).UnixMilli()
	pr.DNSExceptions = []dnsException{dnsEx("query", "", dnsTestApp, end)}
	if err := pr.compile(); err != nil {
		t.Fatal(err)
	}
	for _, tc := range []struct {
		what   string
		change func(*packet)
		when   time.Time
		allow  bool
	}{
		{"exact", func(*packet) {}, at, true},
		{"boundary", func(*packet) {}, time.UnixMilli(end), false},
		{"other app", func(p *packet) { p.App = "example.other" }, at, false},
		{"unknown app", func(p *packet) { p.App = "" }, at, false},
		{"subdomain", func(p *packet) { p.Domain = "cdn." + p.Domain }, at, false},
		{"resolver IP", func(p *packet) { p.IP = netip.MustParseAddr("192.0.2.21") }, at, false},
		{"non DNS", func(p *packet) { p.Query = false; p.Port = 443 }, at, false},
	} {
		p := dnsTestPacket()
		tc.change(&p)
		d := pr.decide(p, tc.when, "")
		if (d.Route != "block") != tc.allow || tc.allow && (len(d.dnsChecks) != 1 || d.dnsChecks[0].Expires != end) {
			t.Errorf("%s: %+v", tc.what, d)
		}
	}
	pr.Rules = []rule{{Enabled: true, Apps: dnsTestApp, Name: "Refuse", Route: "block"}}
	if err := pr.compile(); err != nil {
		t.Fatal(err)
	}
	if d := pr.decide(dnsTestPacket(), at, ""); d.Route != "block" || d.Reason != "Rule" || len(d.dnsChecks) != 0 {
		t.Fatalf("overrode firewall: %+v", d)
	}
}

func TestDNSIndependentChecks(t *testing.T) {
	at := int64(1700000000000)
	for _, tc := range []struct {
		name           string
		exception      dnsException
		bypass         bool
		alias, private string
	}{
		{"alias only", dnsEx("alias", dnsTestAlias, dnsTestApp, at+1), false, "except", "block"},
		{"other alias", dnsEx("alias", "other.example", "", 0), false, "block", "block"},
		{"other app", dnsEx("private", "", "example.other", 0), false, "block", "block"},
		{"expired", dnsEx("private", "", "", at), false, "block", "block"},
		{"private only", dnsEx("private", "", "", at+1), false, "block", "except"},
		{"list bypass", dnsEx("query", "", "", 0), true, "", "block"},
	} {
		pr := dnsTestProfile()
		pr.DNSExceptions = []dnsException{tc.exception}
		if err := pr.compile(); err != nil {
			t.Fatal(err)
		}
		d := decision{Bypass: tc.bypass}
		pr.checkAnswer(dnsTestPacket(), &d, []string{dnsTestAlias}, dnsEvidence{At: at, Private: "fd00::3"})
		checks := map[string]string{}
		for _, check := range d.dnsChecks {
			checks[check.Kind] = check.Action
		}
		if !d.refusedAnswer() || checks["private"] != tc.private || checks["alias"] != tc.alias {
			t.Errorf("%s: %v", tc.name, d.dnsChecks)
		}
	}
}

func TestDNSAnswerSimulationAndLocalScope(t *testing.T) {
	pr := dnsTestProfile()
	pr.Route, pr.DNS, pr.DNSFallback = "direct", "direct", ""
	s := testDNS(t, pr)
	p := dnsTestPacket()
	p.TestAliases, p.TestAddresses = "cdn.example, METRICS.tracker.example.", "192.0.2.4 fd00::8"
	for _, expected := range []string{"direct", "block", "protected"} {
		result, err := s.r.trace(s.r.conf, p, failureScenario{Expected: expected})
		if err != nil {
			t.Fatal(err)
		}
		out := result["outcome"].(simulatedOutcome)
		if out.Route != "block" || out.DNSRoute != "direct" || (out.Expectation == "met") != (expected != "protected") || len(result["dnsChecks"].([]dnsFinding)) != 2 || result["connections"] != nil {
			t.Fatalf("simulation: %+v", result)
		}
	}
	p.TestAddresses = "not-an-ip"
	if _, err := s.r.trace(s.r.conf, p, failureScenario{}); err == nil {
		t.Fatal("invalid simulated IP was silently ignored")
	}
	pr.Rules = []rule{{Name: "Local", Enabled: true, Domains: "=" + dnsTestName, DNS: localAnswer, Answer: "10.3.2.1"}}
	s = testDNS(t, pr)
	wire, _ := dnsQuery(t, dnsTestName, dnsmessage.TypeA)
	got := parseDNS(t, s.resolve(dnsTestPacket(), 1234, wire))
	if len(got.Answers) != 1 || s.r.stats.poll()[0]["details"].(map[string]any)["dnsChecks"] != nil {
		t.Fatalf("local override rejected: %v", got)
	}
}

func TestDNSProtectionHandlesNegativeAndPartialReplies(t *testing.T) {
	wire, q := dnsQuery(t, dnsTestName, dnsmessage.TypeA)
	pr := dnsTestProfile()
	pr.CNAMEPolicy = "warn"
	for _, truncated := range []bool{false, true} {
		s := testDNS(t, pr)
		msg := chainReply(t, q, chainAlias(dnsTestName, dnsTestAlias, 60))
		msg.Truncated = truncated
		if !truncated {
			msg.RCode = dnsmessage.RCodeNameError
		}
		response, err := msg.Pack()
		if err != nil {
			t.Fatal(err)
		}
		if truncated {
			response = response[:len(response)-3]
		}
		s.open = func(_ context.Context, _ uint64, _, proto string, _ netip.AddrPort) (net.Conn, error) {
			return dnsPeer(proto, func([]byte) []byte { return response }), nil
		}
		got := s.resolve(dnsTestPacket(), 1234, wire)
		info := s.r.stats.poll()[0]["details"].(map[string]any)
		if truncated {
			retry := parseDNS(t, got)
			if !retry.Truncated || retry.ID != q.ID || len(retry.Answers) != 0 || info["dnsLocalReply"] != true {
				t.Fatalf("did not preserve TCP retry safely: %+v", retry)
			}
		} else if !bytes.Equal(got, response) || !slices.Equal(info["dnsAliases"].([]string), []string{dnsTestAlias}) ||
			info["dnsChecks"].([]dnsFinding)[0].Action != "warn" {
			t.Fatalf("lost negative answer evidence: %v", info)
		}
	}
}

func TestDNSAliasAllowlistAndStateChange(t *testing.T) {
	pr := dnsTestProfile()
	pr.Lists = append(pr.Lists, filterList{Enabled: true, Allow: true, Name: "Trusted", Text: dnsTestName + "\n" + dnsTestAlias})
	pr.Rules = []rule{{Name: "Skip lists", Enabled: true, Bypass: true, Route: "default", stateCondition: stateCondition{ScreenOn: "yes"}}}
	s := testDNS(t, pr)
	p := dnsTestPacket()
	pr = s.r.conf.Profile
	on, off := true, false
	p.ScreenOn = &off
	d := pr.decide(p, time.Now(), "")
	pr.checkAnswer(p, &d, []string{dnsTestAlias, "other.tracker.example"}, dnsEvidence{At: 1})
	if len(d.dnsChecks) != 1 || d.dnsChecks[0].Alias != "other.tracker.example" || !d.refusedAnswer() {
		t.Fatalf("allowlist broadened: %v", d.dnsChecks)
	}
	p.ScreenOn = &on
	old := pr.decide(p, time.Now(), "")
	ev := &event{d: old, p: p}
	if !old.Bypass || !s.r.samePolicy(ev, p, "a", association{}) || s.r.stateAllows(ev, deviceState{ScreenOn: &off}, "a", association{}) {
		t.Fatal("reused a decision with a stale list bypass")
	}
}
