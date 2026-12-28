package main

import (
	"context"
	"errors"
	"io"
	"net"
	"net/netip"
	"slices"
	"strings"
	"sync/atomic"
	"testing"
	"time"

	"golang.org/x/net/dns/dnsmessage"
	"golang.org/x/sys/unix"
	"lunanet/tailnet"
)

type testPath struct {
	status tailnet.Status
	ready  bool
	last   time.Time
	dial   func(context.Context) (net.Conn, error)
	closed atomic.Bool
}

func (p *testPath) Status() tailnet.Status      { return p.status }
func (p *testPath) Endpoints() []string         { return nil }
func (p *testPath) NetworkChanged()             {}
func (p *testPath) Close()                      { p.closed.Store(true) }
func (p *testPath) Allows(netip.Addr) bool      { return true }
func (p *testPath) RequestHandshake(netip.Addr) {}
func (p *testPath) PeerHandshake(netip.Addr) (time.Time, netip.Addr) {
	if p.ready {
		return time.Now(), target.Addr()
	}
	return time.Time{}, netip.Addr{}
}
func (p *testPath) LastHandshake() time.Time { return p.last }
func (p *testPath) Dial(ctx context.Context, _, _ string) (net.Conn, error) {
	if p.dial == nil {
		return nil, errOffline
	}
	return p.dial(ctx)
}

func (r *router) configure(s settings, fd int) error {
	return r.configureWithPreview(s, fd, previewOptions{})
}

func (pr *profile) decide(p packet, at time.Time, privateRoute string) decision {
	return pr.decideFor(p, at, privateRoute, newFlow, platform)
}

func (r *router) choose(p packet) decision {
	d, _, _ := r.routeDecision(p, time.Now(), newFlow)
	return d
}

func (r *router) dial(ctx context.Context, proto string, src, dst netip.AddrPort) (net.Conn, error) {
	return r.dialCaptured(ctx, proto, src, dst, nil, nil)
}

func testRouter(t *testing.T, pr profile) *router {
	t.Helper()
	r := new(router)
	if err := r.configure(settings{Profile: pr}, -1); err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { r.stop() })
	return r
}

func addTestLink(r *router, c connection, p *testPath) *link {
	ctx, cancel := context.WithCancel(context.Background())
	l := &link{cfg: c, ctx: ctx, cancel: cancel, done: make(chan struct{})}
	close(l.done)
	if c.Kind == "tail" {
		r.claims[c.ID] = new(tailClaims)
		l.node = p
	} else {
		l.wire = p
	}
	r.links[c.ID] = l
	r.conf.Connections = append(r.conf.Connections, c)
	return l
}

var source = netip.MustParseAddrPort("10.111.0.1:41000")
var target = netip.MustParseAddrPort("192.0.2.1:443")

func TestIsolatedTailnetClaims(t *testing.T) {
	r := testRouter(t, profile{Route: "direct", Fallback: "direct", TailRoutes: true})
	net1 := &testPath{status: tailnet.Status{State: "Running", Suffix: "home.ts.net", Peers: []tailnet.Peer{{
		Name: "nas.home.ts.net", IPs: []string{"100.64.0.11"}, Routes: []string{"10.0.0.0/8", "fd01::/64", "0.0.0.0/0"},
	}}}}
	addTestLink(r, connection{ID: "home", Kind: "tail"}, net1)
	test := func(dst, want string) {
		t.Helper()
		ip, err := netip.ParseAddr(dst)
		p := packet{IP: ip}
		if err != nil {
			p.Query = true
			p.Domain = dst
			p.IP = netip.MustParseAddr("10.111.0.2")
		}
		d := r.choose(p)
		if d.Route != want || want != "direct" && d.Fallback != "" {
			t.Fatalf("%s selected %+v, want %s", dst, d, want)
		}
	}
	test("100.64.0.11", "home")
	test("100.64.0.13", "block")
	test("fd01::22", "home")
	test("10.3.0.1", "home")
	test("203.0.113.2", "direct")
	test("nas", "home")
	test("new.home.ts.net", "home")
	test("nas.unknown.ts.net", "block")
	test("example.com", "direct")
	net2 := &testPath{status: tailnet.Status{State: "Running", Peers: []tailnet.Peer{{
		Name: "nas.work.ts.net", IPs: []string{"100.64.0.11"}, Routes: []string{"10.3.0.0/24"},
	}}}}
	addTestLink(r, connection{ID: "work", Kind: "tail"}, net2)
	test("nas", "home")
	test("nas.work.ts.net", "block")
	net2.status.Suffix = "work.ts.net"
	test("nas", "block")
	test("100.64.0.11", "block")
	test("10.3.0.1", "block")
	test("10.4.0.1", "home")
	r.conf.Profile.Rules = []rule{{Enabled: true, Domains: "nas", Name: "pick account", Route: "work"}}
	if err := r.conf.Profile.compile(); err != nil {
		t.Fatal(err)
	}
	test("nas", "work")
	r.conf.Profile.Rules = nil
	net1.status = tailnet.Status{State: "Unavailable"}
	test("nas", "block")
	test("10.4.0.1", "block")
	test("10.3.0.1", "block")
	if err := r.configure(settings{Profile: r.conf.Profile}, -1); err != nil {
		t.Fatal(err)
	}
	test("10.3.0.1", "block")
	test("nas", "block")
	test("fd01::22", "block")
	test("example.com", "direct")
}

func TestUDPFailoverRespectsPolicy(t *testing.T) {
	r := testRouter(t, profile{Route: "first", Fallback: "second"})
	first := &testPath{last: time.Now(), dial: func(context.Context) (net.Conn, error) {
		t.Error("unconfirmed peer used")
		return nil, errOffline
	}}
	second := &testPath{ready: true, last: time.Now(), dial: func(context.Context) (net.Conn, error) {
		c, peer := net.Pipe()
		t.Cleanup(func() { peer.Close() })
		return c, nil
	}}
	addTestLink(r, connection{ID: "first", Kind: "wg", Group: "VPN"}, first)
	addTestLink(r, connection{ID: "second", Kind: "wg", Group: "VPN"}, second)
	p := packet{IP: target.Addr(), Protocol: "udp"}
	group := r.attempts(p, decision{Route: "group:VPN"})
	if len(group) != 2 || group[0].id != "second" {
		t.Fatalf("group selection %+v", group)
	}
	c, err := r.dial(t.Context(), "udp", source, target)
	if err != nil {
		t.Fatal(err)
	}
	c.Close()
	rows := r.stats.poll()
	if len(rows) != 1 || rows[0]["route"] != "second" || !strings.Contains(rows[0]["reason"].(string), "Failover") {
		t.Fatal("missing failover record")
	}
	if len(r.attempts(p, decision{Route: "missing"})) != 0 {
		t.Fatal("implicit bypass")
	}
	if len(r.attempts(p, decision{Route: "block", Fallback: "direct"})) != 0 {
		t.Fatal("block bypassed")
	}
	if len(r.attempts(p, decision{Route: "missing", Fallback: "lan"})) != 0 {
		t.Fatal("public destination routed to LAN")
	}
	if !slices.Equal(r.attempts(p, decision{Route: "missing", Fallback: "direct"}), []attempt{{id: "direct", alternate: true}}) {
		t.Fatal("explicit bypass unavailable")
	}
	r.conf.Profile.NoDirect = true
	if len(r.attempts(p, decision{Route: "missing", Fallback: "direct"})) != 0 {
		t.Fatal("kill switch bypassed")
	}
	if _, err := r.openAt(t.Context(), r.epoch, "direct", "udp", target); !errors.Is(err, errOffline) {
		t.Fatal("kill switch did not apply at dial")
	}
}

func TestPolicyChangeCancelsPendingDial(t *testing.T) {
	r := testRouter(t, profile{Route: "vpn", Fallback: "another"})
	entered := make(chan struct{})
	addTestLink(r, connection{ID: "vpn", Kind: "wg"}, &testPath{dial: func(ctx context.Context) (net.Conn, error) {
		close(entered)
		<-ctx.Done()
		return nil, ctx.Err()
	}})
	old := r.epoch
	result := make(chan error, 1)
	go func() {
		_, err := r.dial(t.Context(), "tcp", source, target)
		result <- err
	}()
	select {
	case <-entered:
	case <-time.After(time.Second):
		t.Fatal("dial did not start")
	}
	if err := r.configure(settings{Profile: profile{Route: "block"}}, -1); err != nil {
		t.Fatal(err)
	}
	select {
	case err := <-result:
		if err == nil {
			t.Fatal("old connection accepted")
		}
	case <-time.After(time.Second):
		t.Fatal("pending dial was not canceled")
	}
	if _, err := r.openAt(t.Context(), old, "direct", "udp", target); !errors.Is(err, errOffline) {
		t.Fatal("stale fallback was attempted", err)
	}
}

func TestStopCancelsPendingDNSAndReturnsHistory(t *testing.T) {
	r := testRouter(t, profile{Route: "vpn"})
	query, server := net.Pipe()
	defer server.Close()
	l := addTestLink(r, connection{ID: "vpn", Kind: "wg"}, &testPath{dial: func(context.Context) (net.Conn, error) { return query, nil }})
	l.conf.DNS = []string{"10.1.0.1"}
	c, err := r.dial(t.Context(), "udp", source, netip.MustParseAddrPort("10.111.0.2:53"))
	if err != nil {
		t.Fatal(err)
	}
	defer c.Close()
	server.SetDeadline(time.Now().Add(time.Second))
	wire, _ := dnsQuery(t, "pending.example.org", dnsmessage.TypeA)
	if _, err := c.Write(wire); err != nil {
		t.Fatal(err)
	}
	if _, err := io.ReadFull(server, make([]byte, len(wire))); err != nil {
		t.Fatal(err)
	}
	start := time.Now()
	events := r.stop()
	if time.Since(start) > time.Second {
		t.Fatal("waited for resolver timeout")
	}
	if len(events) != 1 || events[0]["dns"] != true || events[0]["status"] != "failed" || events[0]["domain"] != "pending.example.org" || !events[0]["hasPayload"].(bool) {
		t.Fatal("missing final DNS record")
	}
	if len(r.stats.poll()) != 0 {
		t.Fatal("activity leaked to next session")
	}
}

func TestRefreshRechecksBackgroundAndTime(t *testing.T) {
	r := testRouter(t, profile{Route: "vpn", Rules: []rule{{Enabled: true, Phase: "background", Route: "block", Name: "foreground only"}}})
	bg := false
	var phase *bool
	r.host = func(_ any, out any) error {
		*out.(*owner) = owner{App: "org.example", Background: phase}
		return nil
	}
	addTestLink(r, connection{ID: "vpn", Kind: "wg"}, &testPath{dial: func(context.Context) (net.Conn, error) {
		app, peer := net.Pipe()
		t.Cleanup(func() { peer.Close() })
		return app, nil
	}})
	phase = &bg
	c, err := r.dial(t.Context(), "tcp", source, target)
	if err != nil {
		t.Fatal(err)
	}
	defer c.Close()
	phase = nil
	r.stats.recheck(r, false)
	if r.stats.poll()[0]["status"] != "active" {
		t.Fatal("unobservable phase terminated flow")
	}
	background := true
	phase = &background
	r.stats.recheck(r, false)
	if r.stats.poll()[0]["status"] != "closed" {
		t.Fatal("background policy ignored")
	}
	r.conf.Profile = profile{Route: "block", Rules: []rule{{Enabled: true, Name: "temporary", Route: "vpn", Expires: time.Now().Add(time.Hour).UnixMilli()}}}
	conn, err := r.dial(t.Context(), "udp", source, target)
	if err != nil {
		t.Fatal(err)
	}
	defer conn.Close()
	r.conf.Profile.Rules[0].Expires = time.Now().Add(-time.Second).UnixMilli()
	r.stats.recheck(r, false)
	if r.stats.poll()[0]["status"] != "closed" {
		t.Fatal("expired exception still active")
	}
}

func TestLinkCloseWaitsForInitializer(t *testing.T) {
	ctx, cancel := context.WithCancel(t.Context())
	l := &link{ctx: ctx, cancel: cancel, done: make(chan struct{})}
	finished := make(chan struct{})
	go func() { l.close(); close(finished) }()
	<-ctx.Done()
	select {
	case <-finished:
		t.Fatal("closed while startup still in progress")
	default:
	}
	active := new(testPath)
	l.mu.Lock()
	l.node = active
	l.mu.Unlock()
	close(l.done)
	select {
	case <-finished:
	case <-time.After(time.Second):
		t.Fatal("close stuck")
	}
	if !active.closed.Load() {
		t.Fatal("late node remained active")
	}
}

func TestInterruptedStack(t *testing.T) {
	fds, err := unix.Socketpair(unix.AF_UNIX, unix.SOCK_STREAM|unix.SOCK_NONBLOCK, 0)
	if err != nil {
		t.Fatal(err)
	}
	wake := make(chan struct{}, 1)
	r := &router{host: func(req, _ any) error {
		if req.(map[string]string)["op"] == "activity" {
			wake <- struct{}{}
		}
		return nil
	}}
	if err := r.configure(settings{Profile: profile{Route: "block"}}, fds[0]); err != nil {
		t.Fatal(err)
	}
	defer r.stop()
	previous := runtimeRouter
	runtimeRouter = r
	defer func() { runtimeRouter = previous }()
	unix.Close(fds[1])
	select {
	case <-r.session.Done():
	case <-time.After(time.Second):
		t.Fatal("interface failure not propagated")
	}
	select {
	case <-wake:
	case <-time.After(time.Second):
		t.Fatal("Android service was not woken after descriptor loss")
	}
	status, err := call([]byte(`{"op":"interfaceStatus"}`), -1)
	if err != nil || status.(map[string]any)["interrupted"] != true {
		t.Fatal("failed interface not detected while draining history")
	}
	result, err := call([]byte(`{"op":"poll"}`), -1)
	if err != nil || result.(map[string]any)["interrupted"] != true {
		t.Fatal("service poll did not signal a failed TUN")
	}
	next, err := unix.Socketpair(unix.AF_UNIX, unix.SOCK_STREAM|unix.SOCK_NONBLOCK, 0)
	if err != nil {
		t.Fatal(err)
	}
	defer unix.Close(next[1])
	if _, err := call([]byte(`{"op":"configure","settings":{"profile":{"route":"block"}}}`), next[0]); err != nil {
		t.Fatal(err)
	}
	if r.interrupted() || r.session.Err() != nil {
		t.Fatal("new interface inherited failed state")
	}
}

func TestRejectedConfigurationReleasesDetachedFD(t *testing.T) {
	for _, payload := range []string{"{", `{"op":"configure","settings":{"profile":{"resolver":"invalid"}}}`} {
		fds, err := unix.Socketpair(unix.AF_UNIX, unix.SOCK_STREAM|unix.SOCK_NONBLOCK, 0)
		if err != nil {
			t.Fatal(err)
		}
		defer unix.Close(fds[1])
		if _, err = call([]byte(payload), fds[0]); err == nil {
			t.Fatal("malformed request accepted")
		}
		if n, err := unix.Read(fds[1], make([]byte, 1)); err != nil || n != 0 {
			t.Fatal("unclaimed descriptor left open")
		}
	}
}

func TestInvalidReplacementKeepsLivePolicyAndLinks(t *testing.T) {
	a, b := strings.Repeat("a", 36), strings.Repeat("b", 36)
	r := testRouter(t, profile{Route: a, NoDirect: true})
	node := new(testPath)
	addTestLink(r, connection{ID: a, Kind: "tail", Host: "home"}, node)
	session := r.session
	next := settings{
		Profile:     profile{Route: "direct", Enabled: []string{b}},
		Connections: []connection{{ID: b, Kind: "wg", Config: "incomplete"}},
	}
	if err := r.configure(next, -1); err == nil {
		t.Fatal("accepted an invalid WireGuard replacement")
	}
	p := packet{Protocol: "tcp", IP: target.Addr()}
	got := r.attempts(p, r.choose(p))
	if node.closed.Load() || session.Err() != nil || !slices.Equal(got, []attempt{{id: a}}) {
		t.Fatalf("failed replacement disturbed the active route: %v", got)
	}
	if len(r.candidates("direct")) != 0 {
		t.Fatal("rejected profile enabled direct connections")
	}
}

func TestDisableOneAccountLeavesUnrelatedTrafficRunning(t *testing.T) {
	testRetireAccount(t, false)
}

func TestRemoveOneAccountLeavesUnrelatedTrafficRunning(t *testing.T) {
	testRetireAccount(t, true)
}

func testRetireAccount(t *testing.T, remove bool) {
	a, b := strings.Repeat("a", 36), strings.Repeat("b", 36)
	r := testRouter(t, profile{Route: b, TailRoutes: true})
	old := new(testPath)
	keep := &testPath{dial: func(context.Context) (net.Conn, error) {
		c, peer := net.Pipe()
		t.Cleanup(func() { peer.Close() })
		return c, nil
	}}
	addTestLink(r, connection{ID: a, Kind: "tail", Host: "one"}, old)
	path := addTestLink(r, connection{ID: b, Kind: "tail", Host: "two"}, keep)
	c, err := r.dial(t.Context(), "tcp", source, target)
	if err != nil {
		t.Fatal(err)
	}
	defer c.Close()
	next := r.conf
	next.Profile.Enabled = []string{b}
	if remove {
		next.Connections = []connection{path.cfg}
	}
	if err := r.configure(next, -1); err != nil {
		t.Fatal(err)
	}
	if !old.closed.Load() || keep.closed.Load() || r.links[b] != path {
		t.Fatal("wrong account retired")
	}
	if records := r.stats.poll(); len(records) != 1 || records[0]["status"] != "active" {
		t.Fatal("unrelated connection interrupted")
	}
	if records := r.stop(); len(records) != 1 || records[0]["status"] != "closed" {
		t.Fatal("final connection missing")
	}
}

type slowConnection struct {
	net.Conn
	closing chan struct{}
	resume  chan struct{}
}

func (c *slowConnection) Close() error {
	close(c.closing)
	<-c.resume
	return c.Conn.Close()
}

func TestStopReleasesVPNBeforeWaitingForConnections(t *testing.T) {
	fds, err := unix.Socketpair(unix.AF_UNIX, unix.SOCK_STREAM|unix.SOCK_NONBLOCK, 0)
	if err != nil {
		t.Fatal(err)
	}
	defer unix.Close(fds[1])
	r := new(router)
	if err := r.configure(settings{Profile: profile{Route: "vpn"}}, fds[0]); err != nil {
		t.Fatal(err)
	}
	client, peer := net.Pipe()
	defer peer.Close()
	slow := &slowConnection{client, make(chan struct{}), make(chan struct{})}
	addTestLink(r, connection{ID: "vpn", Kind: "wg"}, &testPath{
		dial: func(context.Context) (net.Conn, error) { return slow, nil },
	})
	if _, err := r.dial(t.Context(), "tcp", source, target); err != nil {
		t.Fatal(err)
	}
	stopped := make(chan []map[string]any, 1)
	go func() { stopped <- r.stop() }()
	select {
	case <-slow.closing:
		if n, err := unix.Read(fds[1], make([]byte, 1)); err != nil || n != 0 {
			t.Errorf("VPN still open during connection cleanup: n=%d err=%v", n, err)
		}
	case <-time.After(time.Second):
		t.Error("connection shutdown did not start")
	}
	close(slow.resume)
	select {
	case records := <-stopped:
		if len(records) != 1 || records[0]["status"] != "closed" {
			t.Fatal("missed final connection record")
		}
	case <-time.After(time.Second):
		t.Fatal("stop did not finish")
	}
}

type slowNode struct {
	*testPath
	closing chan struct{}
	resume  chan struct{}
}

func (n *slowNode) Close() {
	n.closing <- struct{}{}
	<-n.resume
	n.testPath.Close()
}

func TestStopShutsDownIndependentAccountsConcurrently(t *testing.T) {
	r := testRouter(t, profile{Route: "block"})
	closing := make(chan struct{}, 2)
	resume := make(chan struct{})
	for _, id := range []string{"home", "work"} {
		node := &slowNode{new(testPath), closing, resume}
		l := addTestLink(r, connection{ID: id, Kind: "tail"}, node.testPath)
		l.node = node
	}
	stopped := make(chan struct{})
	go func() { r.stop(); close(stopped) }()
	for range 2 {
		select {
		case <-closing:
		case <-stopped:
			t.Error("stop returned before client state was flushed")
		case <-time.After(time.Second):
			t.Error("one account delayed another account's shutdown")
		}
	}
	close(resume)
	select {
	case <-stopped:
	case <-time.After(time.Second):
		t.Fatal("stop did not finish")
	}
}

func (r *router) openAt(ctx context.Context, epoch uint64, id, proto string, dst netip.AddrPort) (net.Conn, error) {
	return r.openSocket(ctx, epoch, id, proto, dst, nil, socketOrigin{})
}

func (l *link) dial(ctx context.Context, proto, addr string) (net.Conn, error) {
	return l.dialFor(ctx, proto, netip.MustParseAddrPort(addr), socketOrigin{})
}
