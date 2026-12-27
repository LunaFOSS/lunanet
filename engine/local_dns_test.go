package main

import (
	"context"
	"encoding/json"
	"net"
	"net/netip"
	"slices"
	"testing"
	"time"

	"golang.org/x/net/dns/dnsmessage"
	"lunanet/tailnet"
)

func TestLocalAnswersUseNetworkAndFeedConnectionPolicy(t *testing.T) {
	pr := profile{Route: "a", DNS: "a", DNSFallback: "direct", Rules: []rule{
		{Enabled: true, Name: "App resolver", Apps: "player", DNS: "a"},
		{Enabled: true, Name: "Home", Domains: "=media.home", Network: "wifi", SSID: "Family", DNS: localAnswer, Answer: "192.168.1.12, fd00::12", Route: "lan"},
		{Enabled: true, Name: "Away", Domains: "=media.home", DNS: localAnswer, Answer: "100.64.1.12", Route: "home"},
		{Enabled: true, Name: "No SSH", IPs: "100.64.1.12", Ports: "22", Route: "block"},
	}}
	for _, tc := range []struct {
		ssid, protocol, route, rule, ip string
		kind                            dnsmessage.Type
	}{
		{"Family", "udp", "lan", "Home", "192.168.1.12", dnsmessage.TypeA},
		{"Family", "tcp", "lan", "Home", "fd00::12", dnsmessage.TypeAAAA},
		{"Hotel", "udp", "home", "Away", "100.64.1.12", dnsmessage.TypeA},
		{"", "tcp", "block", "Home", "", dnsmessage.TypeA},
		{"Hotel", "udp", "home", "Away", "", dnsmessage.TypeAAAA},
		{"Family", "tcp", "lan", "Home", "", 65},
	} {
		s := testDNS(t, pr) // Any upstream DNS, including a backup, fails this test.
		s.r.conf.Env.Network, s.r.conf.Env.SSID = "wifi", tc.ssid
		p := packet{owner: owner{App: "player"}, IP: dnsV6, Port: 53, Protocol: tc.protocol}
		wire, q := dnsQuery(t, "Media.Home", tc.kind)
		reply := parseDNS(t, s.resolve(p, 2345, wire))
		ev := s.r.stats.poll()[0]
		info := ev["details"].(map[string]any)
		if tc.route == "block" {
			if reply.RCode != dnsmessage.RCodeRefused || ev["reason"] != "Wi-Fi name unavailable" {
				t.Fatalf("assumed an unidentified Wi-Fi network: %v", ev)
			}
			continue
		}
		if reply.ID != q.ID || !reply.Response || reply.RCode != dnsmessage.RCodeSuccess ||
			ev["route"] != localAnswer || info["dnsLocalReply"] != true || info["dnsSource"] != localAnswer ||
			info["dnsRule"] != tc.rule || info["fallbackRoute"] != nil || info["dnsResolver"] != nil {
			t.Fatalf("%+v: %+v, %+v", tc, reply, ev)
		}
		if tc.ip == "" {
			if len(reply.Answers) != 0 || ev["dnsResult"] != "NODATA" {
				t.Fatal("missing family or HTTPS should stay local", ev)
			}
			continue
		}
		if !slices.Equal(ev["dnsAnswers"].([]string), []string{tc.ip}) {
			t.Fatal("incorrect answer", ev)
		}
		p.IP, p.Port, p.network = netip.MustParseAddr(tc.ip), 443, s.r.conf.Env
		p.Domain = s.r.cache.lookup(p).domain
		if p.Domain != "media.home" || s.r.choose(p).Route != tc.route {
			t.Fatal("connection lost the local name or its route", tc)
		}
		if tc.route == "home" {
			p.Port = 22
			if s.r.choose(p).Route != "block" {
				t.Fatal("local DNS answer bypassed the IP firewall")
			}
		}
	}
}

func TestLocalAnswerSelectsOneOfTwoOverlappingTailnets(t *testing.T) {
	r := testRouter(t, profile{Route: "block", TailRoutes: true, Rules: []rule{
		{Enabled: true, Name: "Home server", Domains: "=files.home", DNS: localAnswer, Answer: "100.64.0.3", Route: "home"},
	}})
	r.host = func(_ any, out any) error {
		if o, ok := out.(*owner); ok {
			o.App = "player"
		}
		return nil
	}
	for _, id := range []string{"work", "home"} {
		path := &testPath{status: tailnet.Status{State: "Running", Peers: []tailnet.Peer{
			{Name: "files." + id + ".ts.net", IPs: []string{"100.64.0.3"}},
		}}}
		if id == "home" {
			client, server := net.Pipe()
			defer server.Close()
			path.dial = func(context.Context) (net.Conn, error) { return client, nil }
		}
		addTestLink(r, connection{ID: id, Kind: "tail"}, path)
	}
	dns, err := r.dial(t.Context(), "tcp", source, netip.AddrPortFrom(dnsV4, 53))
	if err != nil {
		t.Fatal(err)
	}
	defer dns.Close()
	dns.SetDeadline(time.Now().Add(2 * time.Second))
	query, _ := dnsQuery(t, "files.home", dnsmessage.TypeA)
	if err := writeFrame(dns, true, query); err != nil {
		t.Fatal(err)
	}
	wire, err := readFrame(dns, true)
	if err != nil {
		t.Fatal(err)
	}
	answer := parseDNS(t, wire)
	if len(answer.Answers) != 1 {
		t.Fatalf("missing local answer: %v", answer)
	}
	ip := netip.AddrFrom4(answer.Answers[0].Body.(*dnsmessage.AResource).A)
	conn, err := r.dial(t.Context(), "tcp", source, netip.AddrPortFrom(ip, 443))
	if err != nil {
		t.Fatal("the next connection did not use the selected tailnet", err)
	}
	conn.Close()
}

func TestLocalNameDoesNotEscapeWhenConditionsMiss(t *testing.T) {
	now := time.Now()
	home := rule{Enabled: true, Name: "Only Wi-Fi", Apps: "player", Network: "wifi", SSID: "Home",
		Domains: "=nas.home, *.private.home", DNS: localAnswer, Answer: "192.168.1.3", Expires: now.Add(time.Hour).UnixMilli()}
	pr := profile{Route: "a", DNSFallback: "direct", Rules: []rule{
		{Enabled: true, Apps: "browser", Route: "b", Stop: "match"}, home,
		{Enabled: true, Apps: "other", DNS: "b"},
	}}
	for range 12 {
		pr.Rules = append(pr.Rules, rule{Enabled: true, Apps: "unrelated", Route: "block"})
	}
	s := testDNS(t, pr)
	for _, name := range []string{"nas.home", "admin.private.home"} {
		wire, _ := dnsQuery(t, name, dnsmessage.TypeA)
		for _, app := range []string{"", "browser", "other", "player"} {
			req := packet{owner: owner{App: app}, Protocol: "udp", Port: 53, IP: dnsV4}
			reply := parseDNS(t, s.resolve(req, 2222, wire))
			row := s.r.stats.poll()[0]
			if reply.RCode != dnsmessage.RCodeRefused || row["reason"] != "Local DNS name" ||
				row["details"].(map[string]any)["dnsSource"] != "reserved" {
				t.Fatalf("miss was not protected: %v", row)
			}
		}
	}
	for _, name := range []string{"extra.nas.home", "private.home", "unrelated.home"} {
		if d := s.r.choose(packet{Query: true, Domain: name}); d.Route == "block" {
			t.Fatalf("wrong reservation for %s", name)
		}
	}
	if d := s.r.conf.Profile.decide(packet{Query: true, Domain: "nas.home"}, now.Add(2*time.Hour), ""); d.Route == "block" {
		t.Fatal("reservation outlived the rule")
	}
}

func TestLocalAnswerHonorsOtherDenials(t *testing.T) {
	localRule := rule{Enabled: true, Name: "Alias", Domains: "=nas.home", DNS: localAnswer, Answer: "192.168.1.9"}
	for _, pr := range []profile{
		{Route: "a", Rules: []rule{localRule, {Enabled: true, Name: "No DNS", DNS: "block"}}},
		{Route: "a", Rules: []rule{localRule, {Enabled: true, Name: "Deny", Route: "block"}}},
		{Route: "a", Rules: []rule{localRule}, Lists: []filterList{{Enabled: true, Name: "Deny", Text: "nas.home"}}},
		{Route: "a", Rules: []rule{localRule}, Protections: []protection{{Enabled: true, ID: guardOne, Name: "No NAS", Domains: "nas.home", Requirement: "block"}}},
		{Route: "a", Rules: []rule{localRule}, Interactive: interactiveConfig{Mode: "block"}},
	} {
		s := testDNS(t, pr)
		wire, _ := dnsQuery(t, "nas.home", dnsmessage.TypeA)
		reply := parseDNS(t, s.resolve(packet{IP: dnsV4, Port: 53, Protocol: "udp"}, 1234, wire))
		if reply.RCode != dnsmessage.RCodeRefused || len(reply.Answers) != 0 || s.r.stats.poll()[0]["status"] != "blocked" {
			t.Fatal("a denial was ignored", pr)
		}
	}
}

func TestExplicitPrivateResolverCanExcludeProfileBackup(t *testing.T) {
	for _, strict := range []bool{true, false} {
		pr := profile{Route: "a", Enabled: []string{"a", "b"}, DNSFallback: "b", Rules: []rule{
			{Enabled: true, Name: "On site", Domains: "work.test", Network: "wifi", DNS: localAnswer, Answer: "192.168.3.4"},
			{Enabled: true, Name: "Elsewhere", Domains: "work.test", DNS: "a", Resolver: "10.1.0.6", DNSNoFallback: strict},
		}}
		s := testDNS(t, pr)
		s.r.conf.Env.Network = "mobile"
		var tries []string
		s.open = func(_ context.Context, _ uint64, id, proto string, addr netip.AddrPort) (net.Conn, error) {
			tries = append(tries, id+"/"+addr.String())
			return nil, errOffline
		}
		wire, _ := dnsQuery(t, "report.work.test", dnsmessage.TypeA)
		reply := parseDNS(t, s.resolve(packet{IP: dnsV4, Port: 53, Protocol: "tcp"}, 4567, wire))
		want := []string{"a/10.1.0.6:53"}
		if !strict {
			want = append(want, "b/10.2.0.1:53")
		}
		row := s.r.stats.poll()[0]
		info := row["details"].(map[string]any)
		if !slices.Equal(tries, want) || reply.RCode != dnsmessage.RCodeServerFailure ||
			strict && (info["fallbackRoute"] != nil || info["dnsNoFallback"] != true) {
			t.Fatalf("unexpected failure policy: %v, %v", tries, row)
		}
		res, err := s.r.trace(s.r.conf, packet{Query: true, Domain: "report.work.test", Port: 53, Protocol: "udp"}, failureScenario{DNS: "primary"},
			simulationLink{ID: "a", Kind: "wg", DNS: []string{"10.1.0.1"}}, simulationLink{ID: "b", Kind: "wg", DNS: []string{"10.2.0.1"}})
		if err != nil || strict && res["outcome"].(simulatedOutcome).Route != "" || !strict && res["outcome"].(simulatedOutcome).Route != "b" {
			t.Fatal("simulation diverged", res, err)
		}
	}
}

func TestTraceDNSAndFollowUpConnections(t *testing.T) {
	r := testRouter(t, profile{Route: "block", TailRoutes: true, Rules: []rule{
		{Enabled: true, Name: "Storage", Domains: "=files.home", DNS: localAnswer, Answer: "100.64.0.3,fd7a:115c:a1e0::3", Route: "work"},
		{Enabled: true, Name: "Block IPv6 service", IPs: "fd7a:115c:a1e0::3", Ports: "8443", Protocol: "udp", Route: "block"},
	}})
	addTestLink(r, connection{ID: "work", Kind: "tail"}, &testPath{status: tailnet.Status{State: "Running", Suffix: "work.ts.net",
		Peers: []tailnet.Peer{{Name: "storage.work.ts.net", IPs: []string{"100.64.0.3", "fd7a:115c:a1e0::3"}}}}})
	r.conf.Profile.Enabled = []string{"work"}
	for _, tc := range []struct {
		name, source string
		down         bool
	}{
		{"files.home", localAnswer, false}, {"storage.work.ts.net", "work", false}, {"files.home", localAnswer, true},
	} {
		scenario := failureScenario{DNS: "all", Expected: "vpn"}
		if tc.down {
			scenario.Down = []string{"work"}
		}
		result, err := r.trace(r.conf, packet{Protocol: "udp", Port: 53, Query: true, Domain: tc.name, FollowProtocol: "udp", FollowPort: 8443}, scenario)
		if err != nil {
			t.Fatal(err)
		}
		raw, _ := json.Marshal(result)
		var parsed struct {
			DNSRoute    string
			Answers     []string
			Outcome     simulatedOutcome
			Connections []struct {
				IP     string
				Result struct{ Outcome simulatedOutcome }
			}
		}
		if err = json.Unmarshal(raw, &parsed); err != nil || parsed.DNSRoute != tc.source || len(parsed.Connections) != 2 ||
			!slices.Equal(parsed.Answers, []string{"100.64.0.3", "fd7a:115c:a1e0::3"}) {
			t.Fatal("missing addresses or connections", err, string(raw))
		}
		want := "work"
		if tc.down {
			want = ""
		}
		if parsed.Connections[0].Result.Outcome.Route != want || parsed.Connections[1].Result.Outcome.Route != "block" ||
			tc.source == localAnswer && parsed.Outcome.Expectation != "miss" {
			t.Fatal("incorrect connection prediction", string(raw))
		}
	}
	if len(r.stats.poll()) != 0 {
		t.Fatal("test wrote live activity")
	}
}

func TestLocalDNSReplayAndValidation(t *testing.T) {
	row := replaySample()
	row.DNS, row.IP, row.DestPort, row.Domain = true, dnsV4.String(), 53, "files.test"
	alias := rule{ID: "files", Name: "Files", DNS: localAnswer, Answer: "10.0.0.4", Enabled: true, DestinationGroup: guardOne}
	policy := func(r rule) profile {
		return profile{Route: "vpn", DNSFallback: "direct", Rules: []rule{r}, DestinationGroups: []destinationGroup{{ID: guardOne, Name: "Services", Domains: "=files.test"}}}
	}
	before := policy(alias)
	alias.Answer = "fd00::4"
	res := previewPlan(t, before, policy(alias)).compare(&row, true)
	if !slices.Equal(res.Changes, []string{"dns"}) || res.Proposed["fallback"] != "" || res.Proposed["route"] != localAnswer {
		t.Fatalf("an address edit did not change the predicted answer: %+v", res)
	}
	alias.Network = "mobile"
	res = previewPlan(t, before, policy(alias)).compare(&row, true)
	if res.Proposed["reason"] != "Local DNS name" || res.Proposed["answers"] != nil {
		t.Fatal("inactive answer still visible", res)
	}
	for _, invalid := range []string{"", "::", "127.0.0.1", "::ffff:10.1.2.3", "fd00::7, fd00:0::7", "10.111.0.2", "fd91:7573:1::1", "fe80::3%wlan2", "10.1.2.3/24", "host.test", "224.1.2.3", "255.255.255.255"} {
		alias.Answer = invalid
		bad := policy(alias)
		if bad.compile() == nil {
			t.Fatalf("accepted invalid answer %q", invalid)
		}
	}
	alias.Answer, alias.Apps, alias.MatchAnyTarget = "10.0.0.4", "player", true
	bad := policy(alias)
	if bad.compile() == nil {
		t.Fatal("accepted an answer for every name an app looks up")
	}
}
