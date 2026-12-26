package main

import (
	"context"
	"encoding/json"
	"net"
	"net/netip"
	"slices"
	"sync/atomic"
	"testing"
	"time"

	"golang.org/x/net/dns/dnsmessage"
	"lunanet/flow"
	"lunanet/tailnet"
)

func approvalSnapshot(r *router) []approvalRequest {
	return r.approvals.requests()["requests"].([]approvalRequest)
}

func awaitRequests(t *testing.T, r *router, distinct, total int) []approvalRequest {
	t.Helper()
	end := time.Now().Add(2 * time.Second)
	for time.Now().Before(end) {
		items := approvalSnapshot(r)
		count := 0
		for _, req := range items {
			count += req.Count
		}
		if len(items) == distinct && count == total {
			return items
		}
		time.Sleep(time.Millisecond)
	}
	t.Fatalf("expected %d prompts and %d waiters, got %+v", distinct, total, approvalSnapshot(r))
	return nil
}

func openPrompt(t *testing.T, r *router, name string) <-chan net.Conn {
	t.Helper()
	out := make(chan net.Conn, 1)
	data := logTestHello(name, nil)
	go func() {
		c, _ := r.dialCaptured(t.Context(), "tcp", source, target, nil, websiteClient(data))
		out <- c
	}()
	return out
}

func takeResult(t *testing.T, result <-chan net.Conn) net.Conn {
	t.Helper()
	select {
	case c := <-result:
		return c
	case <-time.After(2 * time.Second):
		t.Fatal("request did not finish")
	}
	return nil
}

func TestApprovalHoldsAndRechecksTLS(t *testing.T) {
	pr := profile{ID: "p", Route: "defaultVPN", Rules: []rule{
		{Enabled: true, Apps: "browser", Name: "split", Route: "selected"},
		{Enabled: true, Domains: "forbidden.example", Name: "deny", Route: "block"},
	}, Interactive: interactiveConfig{Mode: "ask", Apps: []string{"browser"}}}
	r := testRouter(t, pr)
	var attempts []string
	instrumentWebRoutes(r, &attempts)
	if c := takeResult(t, openPrompt(t, r, "forbidden.example")); c != nil || len(approvalSnapshot(r)) != 0 {
		t.Fatal("an explicit block was overridden")
	}
	before := r.stats.poll()[0]
	if before["rule"] != "deny" || before["reason"] != "Rule" {
		t.Fatal(before)
	}
	a := openPrompt(t, r, "reader.example")
	b := openPrompt(t, r, "reader.example")
	item := awaitRequests(t, r, 1, 2)[0]
	if item.App != "browser" || item.Domain != "reader.example" || item.IP != target.Addr().String() ||
		item.Route != "selected" || item.Provider != "selected-provider" || item.Profile != "p" || item.DNS ||
		item.Protocol != "tcp" || item.Port != 443 || len(item.ID) != 32 || item.Expires <= time.Now().UnixMilli() || len(attempts) != 0 {
		t.Fatal(item, attempts)
	}
	if r.respond(item.ID, "allow", 10, &accessScope{Domain: "other.example"}) == nil ||
		r.respond(item.ID, "allow", 0, &accessScope{}) == nil || r.respond(item.ID, "allow", -1, nil) == nil ||
		r.respond("stale", "allow", 0, nil) == nil {
		t.Fatal("accepted invalid or stale permission")
	}
	if err := r.respond(item.ID, "block", 0, nil); err != nil {
		t.Fatal(err)
	}
	if takeResult(t, a) != nil || takeResult(t, b) != nil || len(attempts) != 0 || r.respond(item.ID, "allow", 0, nil) == nil {
		t.Fatal("denied flow escaped")
	}
	for _, row := range r.stats.poll() {
		if row["route"] != "block" || row["status"] != "blocked" || row["rule"] != "split" || row["details"].(map[string]any)["interactive"] != "once" {
			t.Fatal(row)
		}
	}
	c := openPrompt(t, r, "reader.example")
	next := awaitRequests(t, r, 1, 1)[0]
	if next.ID == item.ID {
		t.Fatal("reused approval token")
	}
	if err := r.respond(next.ID, "allow", 0, &accessScope{App: "browser", Domain: "reader.example"}); err != nil {
		t.Fatal(err)
	}
	conn := takeResult(t, c)
	if conn == nil || !slices.Equal(attempts, []string{"selected"}) {
		t.Fatal(attempts)
	}
	defer conn.Close()
	r.stats.recheck(r, false)
	if row := r.stats.poll()[0]; row["status"] != "active" {
		t.Fatal("refresh cancelled an active one-shot permission", row)
	}
	// A session change invalidates outstanding prompts and one-shot decisions.
	d := openPrompt(t, r, "reader.example")
	pending := awaitRequests(t, r, 1, 1)[0]
	r.mu.Lock()
	r.renewSessionLocked()
	r.mu.Unlock()
	r.stats.recheck(r, false)
	if takeResult(t, d) != nil || r.respond(pending.ID, "allow", 0, nil) == nil || len(attempts) != 1 {
		t.Fatal("stale session opened")
	}
	for _, row := range r.stats.poll() {
		if row["status"] == "active" {
			t.Fatal("active one-shot survived session change")
		}
	}
}

func TestApprovalScopedTemporaryRevoke(t *testing.T) {
	pr := profile{ID: "p", Route: "defaultVPN", Interactive: interactiveConfig{Mode: "ask"}}
	r := testRouter(t, pr)
	// A concurrent upstream counter also checks whether the shared
	// approval starts either request before the user confirms.
	var calls atomic.Int32
	r.host = func(_ any, out any) error {
		if o, ok := out.(*owner); ok {
			o.App = "browser"
		}
		return nil
	}
	addTestLink(r, connection{ID: "defaultVPN", Kind: "wg"}, &testPath{ready: true, dial: func(context.Context) (net.Conn, error) {
		calls.Add(1)
		return new(previewWire), nil
	}})
	a, b := openPrompt(t, r, "one.example"), openPrompt(t, r, "two.example")
	items := awaitRequests(t, r, 2, 2)
	if calls.Load() != 0 {
		t.Fatal("dialed before consent")
	}
	if err := r.respond(items[0].ID, "allow", 60, &accessScope{App: "browser", Port: 443}); err != nil {
		t.Fatal(err)
	}
	for _, out := range []<-chan net.Conn{a, b, openPrompt(t, r, "three.example")} {
		conn := takeResult(t, out)
		if conn == nil {
			t.Fatal("scoped permission did not match")
		}
		defer conn.Close()
	}
	grants := r.approvals.requests()["temporary"].([]*temporaryGrant)
	if len(grants) != 1 || len(approvalSnapshot(r)) != 0 || calls.Load() != 3 {
		t.Fatal(grants)
	}
	newConfig := r.conf
	newConfig.Profile.Interactive.Grants = []accessGrant{{ID: "other", Action: "allow", accessScope: accessScope{App: "other"}}}
	if !r.conf.keepTemporary(newConfig) {
		t.Fatal("an unrelated grant erased temporary choices")
	}
	newConfig.Env.Handle = "cell"
	if r.conf.keepTemporary(newConfig) {
		t.Fatal("temporary grant crossed networks")
	}
	if err := r.revoke(grants[0].ID); err != nil {
		t.Fatal(err)
	}
	if err := r.revoke(grants[0].ID); err == nil {
		t.Fatal("reused revoked token")
	}
	if rows := r.stats.poll(); len(rows) != 3 {
		t.Fatal(rows)
	} else {
		for _, row := range rows {
			if row["status"] != "closed" {
				t.Fatal(row)
			}
		}
	}
}

func TestApprovalDNSAndOneFollowingFlow(t *testing.T) {
	for _, proto := range []string{"tcp", "udp"} {
		t.Run(proto, func(t *testing.T) {
			const name = "reader.example"
			s := testDNS(t, profile{Route: "selected", DNS: "a", Rules: []rule{{Enabled: true, Name: "dns route", Domains: name, DNS: "b"}}, Interactive: interactiveConfig{Mode: "ask"}})
			var attempts []string
			instrumentWebRoutes(s.r, &attempts)
			var lookups atomic.Int32
			query, q := dnsQuery(t, name, dnsmessage.TypeA)
			reply := answer(q, []tailnet.Peer{{Name: name, IPs: []string{target.Addr().String()}}}, dnsmessage.RCodeSuccess)
			s.open = func(_ context.Context, _ uint64, id, network string, dst netip.AddrPort) (net.Conn, error) {
				lookups.Add(1)
				if id != "b" || dst.String() != "10.2.0.1:53" || network != proto {
					t.Error("changed DNS route")
				}
				return dnsPeer(network, func([]byte) []byte { return reply }), nil
			}
			p := packet{IP: dnsV4, Port: 53, Protocol: proto, owner: owner{App: "browser"}}
			for _, action := range []string{"block", "allow"} {
				done := make(chan []byte, 1)
				go func() { done <- s.resolve(p, 41000, query) }()
				prompt := awaitRequests(t, s.r, 1, 1)[0]
				if !prompt.DNS || prompt.Domain != name || prompt.IP != "" || prompt.Route != "b" || lookups.Load() != 0 {
					t.Fatal(prompt)
				}
				if err := s.r.respond(prompt.ID, action, 0, nil); err != nil {
					t.Fatal(err)
				}
				select {
				case b := <-done:
					code := parseDNS(t, b).RCode
					if action == "block" && (code != dnsmessage.RCodeRefused || lookups.Load() != 0) ||
						action == "allow" && (code != dnsmessage.RCodeSuccess || lookups.Load() != 1) {
						t.Fatal(code, lookups.Load())
					}
				case <-time.After(2 * time.Second):
					t.Fatal("DNS stalled")
				}
			}
			// The DNS response can admit just one flow for this exact name,
			// app and address. An unrelated site sharing the IP still asks.
			wrong := openPrompt(t, s.r, "other.example")
			item := awaitRequests(t, s.r, 1, 1)[0]
			if err := s.r.respond(item.ID, "block", 0, nil); err != nil || takeResult(t, wrong) != nil {
				t.Fatal(err)
			}
			conn := takeResult(t, openPrompt(t, s.r, name))
			if conn == nil {
				t.Fatal("DNS approval did not carry to the first connection")
			}
			conn.Close()
			again := openPrompt(t, s.r, name)
			item = awaitRequests(t, s.r, 1, 1)[0]
			if err := s.r.respond(item.ID, "block", 0, nil); err != nil || takeResult(t, again) != nil || len(attempts) != 1 {
				t.Fatal(err, attempts)
			}
		})
	}
}

func TestApprovalInteractiveOnlyQUICAndUDP(t *testing.T) {
	for _, name := range []string{"", "quic.example"} {
		r := testRouter(t, profile{Route: "defaultVPN", Interactive: interactiveConfig{Mode: "ask"}})
		var attempts []string
		instrumentWebRoutes(r, &attempts)
		packets := [][]byte{[]byte("datagram")}
		if name != "" {
			packets = quicClientPackets(t, name)
		}
		local, app := net.Pipe()
		defer local.Close()
		go func() {
			defer app.Close()
			for _, buf := range packets {
				if _, err := app.Write(buf); err != nil {
					return
				}
			}
		}()
		done := make(chan net.Conn, 1)
		go func() {
			c, _ := r.dialCaptured(t.Context(), "udp", source, target, nil, &flow.Client{Accept: func() net.Conn { return local }})
			done <- c
		}()
		item := awaitRequests(t, r, 1, 1)[0]
		if item.Domain != name || item.Protocol != "udp" || len(attempts) != 0 {
			t.Fatal(item)
		}
		if err := r.respond(item.ID, "block", 0, nil); err != nil || takeResult(t, done) != nil || len(attempts) != 0 {
			t.Fatal(err, attempts)
		}
	}
}

func TestApprovalQueueBoundaries(t *testing.T) {
	var q approvalQueue
	pr := &profile{Interactive: interactiveConfig{Mode: "ask", Expiry: "allow", Timeout: 5}}
	for i := range maxPrompts {
		_, p := q.begin(pr, accessTarget{accessScope: accessScope{Port: i + 1}}, func() connection { return connection{} }, association{})
		if p == nil {
			t.Fatal(i)
		}
	}
	if got, p := q.begin(pr, accessTarget{}, func() connection { return connection{} }, association{}); p != nil || got.allow || got.source != "busy" {
		t.Fatal("full queue did not fail closed")
	}
	q.cancel(false)
	for _, expire := range []string{"block", "allow"} {
		pr.Interactive.Expiry = expire
		_, pending := q.begin(pr, accessTarget{}, func() connection { return connection{} }, association{})
		pending.deadline = time.Now().Add(-time.Second)
		if got := q.await(t.Context(), pending); got.allow != (expire == "allow") || got.source != "timeout" {
			t.Fatal(got)
		}
	}
	ctx, cancel := context.WithCancel(t.Context())
	_, p := q.begin(pr, accessTarget{}, func() connection { return connection{} }, association{})
	cancel()
	if got := q.await(ctx, p); got.allow || q.waiting != 0 || len(q.pending) != 0 {
		t.Fatal(got)
	}
}

func TestApprovalControlJSON(t *testing.T) {
	old := runtimeRouter
	r := testRouter(t, profile{ID: "p", Route: "selected", Interactive: interactiveConfig{Mode: "ask"}})
	runtimeRouter = r
	defer func() { runtimeRouter = old }()
	var attempts []string
	instrumentWebRoutes(r, &attempts)
	result := openPrompt(t, r, "reader.example")
	item := awaitRequests(t, r, 1, 1)[0]
	var state struct {
		Requests []map[string]any `json:"requests"`
	}
	if json.Unmarshal(request([]byte(`{"op":"requests"}`), -1), &state) != nil || len(state.Requests) != 1 ||
		state.Requests[0]["domain"] != "reader.example" || state.Requests[0]["id"] != item.ID || state.Requests[0]["profile"] != "p" {
		t.Fatal(state)
	}
	for _, domain := range []string{"other.example", "reader.example"} {
		response := string(request([]byte(`{"op":"respond","action":"block","id":"`+item.ID+`","scope":{"domain":"`+domain+`"}}`), -1))
		if (response == `{"ok":true}`) != (domain == "reader.example") {
			t.Fatal(response)
		}
	}
	if takeResult(t, result) != nil || len(attempts) != 0 {
		t.Fatal("control block ignored")
	}
}

func TestApprovalPermanentAdditionPreservesUnrelatedRequests(t *testing.T) {
	pr := profile{ID: "p", Route: "defaultVPN", Interactive: interactiveConfig{Mode: "ask"},
		DestinationGroups: []destinationGroup{{ID: sharedTargetID, Name: "Home", IPs: "local, fd00::/8"}},
		Rules: []rule{
			{Name: "home", Enabled: true, DestinationGroup: sharedTargetID, Route: "home"},
			{Name: "split", Enabled: true, Apps: "browser", IPs: "192.0.2.0-192.0.2.15", Route: "selected"},
		},
		Lists: []filterList{{Name: "blocked", Enabled: true, Text: "denied.example"}}}
	r := testRouter(t, pr)
	var attempts []string
	instrumentWebRoutes(r, &attempts)
	epoch := r.epoch
	a := openPrompt(t, r, "first.example")
	first := awaitRequests(t, r, 1, 1)[0]
	b := openPrompt(t, r, "second.example")
	second := awaitRequests(t, r, 2, 2)[1]
	wire, err := json.Marshal(r.conf)
	if err != nil {
		t.Fatal(err)
	}
	var next settings
	if err := json.Unmarshal(wire, &next); err != nil {
		t.Fatal(err)
	}
	grant := accessGrant{ID: "a", Action: "allow", accessScope: accessScope{App: "browser", Domain: "first.example"}}
	next.Profile.Interactive.Grants = []accessGrant{grant}
	if err := r.respond(first.ID, "allow", 0, &grant.accessScope); err != nil {
		t.Fatal(err)
	}
	if err := r.configure(next, -1); err != nil {
		t.Fatal(err)
	}
	conn := takeResult(t, a)
	if conn == nil || r.epoch != epoch || !slices.Equal(attempts, []string{"selected"}) {
		t.Fatal("grant interrupted in-flight approval")
	}
	defer conn.Close()
	if items := approvalSnapshot(r); len(items) != 1 || items[0].ID != second.ID {
		t.Fatal("lost an unrelated prompt", items)
	}
	// A new DNS policy in the same edit must renew the session.
	raw, err := json.Marshal(next)
	if err != nil {
		t.Fatal(err)
	}
	var changed settings
	if err := json.Unmarshal(raw, &changed); err != nil {
		t.Fatal(err)
	}
	grant.ID, grant.Domain = "b", "second.example"
	changed.Profile.Interactive.Grants = append(changed.Profile.Interactive.Grants, grant)
	changed.Profile.DNS = "block"
	if err := r.configure(changed, -1); err != nil {
		t.Fatal(err)
	}
	if takeResult(t, b) != nil || r.epoch == epoch || r.respond(second.ID, "allow", 0, nil) == nil || len(attempts) != 1 {
		t.Fatal("DNS policy change did not invalidate request")
	}
}

func TestApprovalNewWatchClosesExistingFlow(t *testing.T) {
	pr := profile{ID: "p", Route: "direct", Interactive: interactiveConfig{Mode: "ask", Watches: []appWatch{{App: "browser", Mode: "off"}}}}
	r := testRouter(t, pr)
	var attempts []string
	instrumentWebRoutes(r, &attempts)
	conn := takeResult(t, openPrompt(t, r, "reader.example"))
	if conn == nil || len(approvalSnapshot(r)) != 0 || len(attempts) != 1 {
		t.Fatal("app exemption did not apply")
	}
	defer conn.Close()
	pr.Interactive.Watches = []appWatch{{App: "browser", Mode: "block"}}
	if err := r.configure(settings{Profile: pr}, -1); err != nil {
		t.Fatal(err)
	}
	if row := r.stats.poll()[0]; row["status"] != "closed" {
		t.Fatal("new watch left an unapproved connection open", row)
	}
}

func TestApprovalWakeupAndExpiration(t *testing.T) {
	r := testRouter(t, profile{Route: "selected", Interactive: interactiveConfig{Mode: "ask"}})
	var attempts []string
	instrumentWebRoutes(r, &attempts)
	var notices atomic.Int32
	normal := r.host
	r.host = func(query, out any) error {
		if message, ok := query.(map[string]string); ok && message["op"] == "firewall" {
			notices.Add(1)
			// Reading the queue and answering from the callback requires both
			// locks to have been released before signaling Android.
			items := approvalSnapshot(r)
			if len(items) != 1 {
				t.Error("request wasn't visible at wakeup")
				return nil
			}
			if err := r.respond(items[0].ID, "allow", 1, nil); err != nil {
				t.Error(err)
			}
		}
		return normal(query, out)
	}
	conn := takeResult(t, openPrompt(t, r, "reader.example"))
	if conn == nil || notices.Load() != 1 || len(attempts) != 1 {
		t.Fatal("wakeup or immediate decision failed")
	}
	defer conn.Close()
	until := time.Now().Add(3 * time.Second)
	for time.Now().Before(until) {
		if rows := r.stats.poll(); len(rows) > 0 && rows[0]["status"] == "closed" {
			return
		}
		time.Sleep(10 * time.Millisecond)
	}
	t.Fatal("temporary approval left an active flow after expiry")
}

func TestApprovalDNSCancellationDoesNotUseFallback(t *testing.T) {
	s := testDNS(t, profile{Route: "a", DNSFallback: "b", Interactive: interactiveConfig{Mode: "ask", Expiry: "allow"}})
	ctx, cancel := context.WithCancel(s.ctx)
	s.ctx = ctx
	defer cancel()
	query, _ := dnsQuery(t, "service.example", dnsmessage.TypeA)
	done := make(chan []byte, 1)
	go func() {
		done <- s.resolve(packet{owner: owner{App: "browser"}, Protocol: "udp", IP: dnsV4, Port: 53}, 4141, query)
	}()
	prompt := awaitRequests(t, s.r, 1, 1)[0]
	cancel()
	select {
	case reply := <-done:
		if len(reply) != 0 || s.r.respond(prompt.ID, "allow", 0, nil) == nil {
			t.Fatal("cancelled lookup accepted an answer")
		}
	case <-time.After(2 * time.Second):
		t.Fatal("pending DNS request didn't cancel")
	}
}

func TestApprovalDualNamePermissions(t *testing.T) {
	pr := &profile{Interactive: interactiveConfig{Mode: "ask", Grants: []accessGrant{
		{ID: "1", Action: "allow", accessScope: accessScope{Domain: "first.example"}},
	}}}
	if err := pr.compile(); err != nil {
		t.Fatal(err)
	}
	target := accessTarget{accessScope: accessScope{App: "browser", Domain: "first.example"}, OtherName: "second.example"}
	now := time.Now()
	q := approvalQueue{temporary: []*temporaryGrant{
		{ID: "2", Action: "allow", Scope: accessScope{Domain: "second.example"}, deadline: now.Add(time.Minute)},
		{ID: "3", Action: "block", Scope: accessScope{Domain: "second.example"}, deadline: now.Add(time.Second)},
	}}
	for _, tc := range []struct {
		elapsed time.Duration
		want    string
	}{{0, "block"}, {2 * time.Second, "allow"}, {time.Minute, ""}} {
		if got := q.active(pr, target, now.Add(tc.elapsed), ""); got != tc.want {
			t.Fatalf("wanted %q, got %q", tc.want, got)
		}
	}
}
