package tailnet

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"io"
	"net"
	"net/http/httptest"
	"net/netip"
	"os"
	"slices"
	"testing"
	"time"

	"tailscale.com/derp/derpserver"
	"tailscale.com/feature/buildfeatures"
	"tailscale.com/ipn"
	"tailscale.com/ipn/ipnstate"
	"tailscale.com/ipn/store/mem"
	"tailscale.com/net/netns"
	"tailscale.com/net/stun/stuntest"
	"tailscale.com/tailcfg"
	"tailscale.com/tsnet"
	"tailscale.com/tstest/integration/testcontrol"
	"tailscale.com/types/key"
	"tailscale.com/types/logger"
	"tailscale.com/types/views"
)

func TestExitDirectory(t *testing.T) {
	peer := &ipnstate.PeerStatus{
		ID: "exit", DNSName: "test.mullvad.ts.net.", InNetworkMap: true,
		Online: true, ExitNodeOption: true,
		Location: &tailcfg.Location{
			Country: "Canada", CountryCode: "CA", City: "Squamish", CityCode: "YSE",
			Latitude: 49.7, Longitude: -123.2,
		},
	}
	status := &ipnstate.Status{
		BackendState: "Running", CurrentTailnet: &ipnstate.TailnetStatus{},
		Peer: map[key.NodePublic]*ipnstate.PeerStatus{{}: peer},
	}
	s := fromStatus(status, "exit")
	if s.ExitReady || s.permits(netip.MustParseAddr("192.0.2.1")) {
		t.Fatal("directory entry enabled an unconfirmed exit")
	}
	data, err := json.Marshal(s.Peers[0])
	if err != nil {
		t.Fatal(err)
	}
	var row map[string]any
	if err := json.Unmarshal(data, &row); err != nil {
		t.Fatal(err)
	}
	if row["Mullvad"] != true || row["Country"] != "Canada" || row["CountryCode"] != "CA" ||
		row["City"] != "Squamish" || row["CityCode"] != "YSE" ||
		row["Location"] != nil || row["Latitude"] != nil || row["Longitude"] != nil {
		t.Fatal("unexpected exit directory metadata")
	}

	peer.DNSName = "router.notmullvad.ts.net."
	if got := fromStatus(status, "").Peers[0]; got.Mullvad || got.City != "Squamish" || !got.Exit {
		t.Fatal("personal exit with location misclassified")
	}
	peer.DNSName = "test.Mullvad.ts.net."
	peer.ExitNodeOption = false
	if got := fromStatus(status, "").Peers[0]; got.Mullvad || got.City != "" || got.Country != "" {
		t.Fatal("ordinary device exposed exit metadata")
	}
	peer.ExitNodeOption = true
	peer.Location = nil
	peer.Online = false
	if got := fromStatus(status, "").Peers[0]; !got.Mullvad || got.Online || got.City != "" || got.Country != "" {
		t.Fatal("offline provider exit without location misclassified")
	}
}

func TestPeerDirectEndpoint(t *testing.T) {
	p := &ipnstate.PeerStatus{
		ID: "device", InNetworkMap: true, Online: true, Active: true, Relay: "local",
		CurAddr: "192.0.2.17:5000", Addrs: []string{"192.0.2.18:5001"},
	}
	status := &ipnstate.Status{
		BackendState: "Running", CurrentTailnet: &ipnstate.TailnetStatus{},
		Peer: map[key.NodePublic]*ipnstate.PeerStatus{{}: p},
	}
	check := func(want string) {
		t.Helper()
		s := fromStatus(status, "")
		data, err := json.Marshal(s.Peers[0])
		hasEndpoint := bytes.Contains(data, []byte(`"Endpoint"`))
		if err != nil || s.Peers[0].Endpoint != want || hasEndpoint != (want != "") {
			t.Fatal("incorrect direct endpoint in peer status")
		}
		if s.permits(netip.MustParseAddr("192.0.2.17")) {
			t.Fatal("endpoint added an unauthorized route")
		}
	}
	check(p.CurAddr)
	p.CurAddr = "[2001:db8:0:0::1]:5000"
	check("[2001:db8::1]:5000")
	p.Active = false
	check("")
	p.Active, p.Online = true, false
	check("")
	p.Online, p.Expired = true, true
	check("")
	p.Expired, p.PeerRelay = false, "192.0.2.19:5002:vni:3"
	check("")
	p.PeerRelay = ""
	for _, raw := range []string{"", "device.example:5000", "192.0.2.17", "192.0.2.17:0", "0.0.0.0:5000"} {
		p.CurAddr = raw
		check("")
	}
}

func TestPeerStatusKeepsOnlyTheActivePath(t *testing.T) {
	now := time.Now()
	p := &ipnstate.PeerStatus{
		ID: "device", InNetworkMap: true, Online: true, Active: true, Relay: "lab",
		LastHandshake: now, LastWrite: now, RxBytes: 920, TxBytes: 320,
		Protocol: ipnstate.ProtocolWireGuardV1,
	}
	status := &ipnstate.Status{
		BackendState: "Running", CurrentTailnet: &ipnstate.TailnetStatus{},
		Peer: map[key.NodePublic]*ipnstate.PeerStatus{{}: p},
	}
	path := func() *peerPath {
		t.Helper()
		current := fromStatus(status, "").Peers[0].Path
		if current == nil {
			t.Fatal("missing traffic evidence")
		}
		return current
	}
	if got := path(); !got.Active || got.Relay != "lab" || got.LastHandshake != now.UnixMilli() ||
		got.LastWrite != now.UnixMilli() || got.LastSeen != 0 || got.TxBytes != 320 || got.RxBytes != 920 ||
		got.Protocol != p.Protocol {
		t.Fatal("missing DERP session details")
	}
	p.CurAddr = "192.0.2.3:443"
	if path().Relay != "" {
		t.Fatal("home relay mistaken for a relayed path")
	}
	p.CurAddr, p.PeerRelay = "", "[2001:db8::7]:4170:vni:12"
	if got := path(); got.PeerRelay != "[2001:db8::7]:4170" || got.Relay != "" {
		t.Fatal("peer relay mistaken for DERP")
	}
	p.Active = false
	if got := path(); got.Active || got.PeerRelay != "" || got.Relay != "" {
		t.Fatal("stale endpoint displayed for an idle peer")
	}
	p.Active, p.Online, p.LastSeen = true, false, now
	if got := path(); got.Active || got.PeerRelay != "" || got.Relay != "" || got.LastSeen != now.UnixMilli() {
		t.Fatal("offline peer retained an active path")
	}
}

func TestConnectTimesStayWithThePeerAndNetwork(t *testing.T) {
	var times peerConnects
	s := &snapshot{Status: Status{Peers: []Peer{
		{ID: "device", Path: &peerPath{Active: true}},
		{ID: "other", Path: &peerPath{Active: true}},
	}}}
	start := time.Now().Add(-25 * time.Millisecond)
	times.record("device", start)
	times.record("other", start.Add(-time.Hour))
	times.apply(s)
	if s.Peers[0].Path.TCPConnectMs < 25 || s.Peers[1].Path.TCPConnectMs != 0 {
		t.Fatal("peer timings missing or stale")
	}
	times.clear()
	times.record("device", start)
	next := &snapshot{Status: Status{Peers: []Peer{{ID: "device", Path: &peerPath{Active: true}}}}}
	times.apply(next)
	if next.Peers[0].Path.TCPConnectMs != 0 {
		t.Fatal("a dial from the previous network supplied the new timing")
	}
}

func TestPeerAndSubnetScope(t *testing.T) {
	if fromStatus(&ipnstate.Status{BackendState: "Running"}, "").State == "Running" {
		t.Fatal("published a device list before receiving a network map")
	}
	routes := views.SliceOf([]netip.Prefix{
		netip.MustParsePrefix("0.0.0.0/0"),
		netip.MustParsePrefix("::/0"),
		netip.MustParsePrefix("192.168.7.0/24"),
	})
	peer := &ipnstate.PeerStatus{
		ID: "device", DNSName: "camera.private.ts.net.", InNetworkMap: true,
		TailscaleIPs:  []netip.Addr{netip.MustParseAddr("100.64.1.1"), netip.MustParseAddr("fd7a:115c:a1e0::1")},
		PrimaryRoutes: &routes, Online: true, ExitNode: true, ExitNodeOption: true,
	}
	state := &ipnstate.Status{
		BackendState: "Running", CurrentTailnet: &ipnstate.TailnetStatus{MagicDNSEnabled: true, MagicDNSSuffix: "private.ts.net."},
		Peer: map[key.NodePublic]*ipnstate.PeerStatus{{}: peer},
	}
	s := fromStatus(state, "other")
	if s.Suffix != "private.ts.net" || s.Peers[0].Name != "camera.private.ts.net" || !slices.Equal(s.Peers[0].Routes, []string{"192.168.7.0/24"}) {
		t.Fatal("bad MagicDNS or advertised subnets")
	}
	check := func(s *snapshot, allowed bool, addresses ...string) {
		t.Helper()
		for _, ip := range addresses {
			if s.permits(netip.MustParseAddr(ip)) != allowed {
				t.Errorf("permits(%s), want %v", ip, allowed)
			}
		}
	}
	check(s, true, "100.64.1.1", "fd7a:115c:a1e0::1", "192.168.7.5")
	check(s, false, "198.51.100.1", "2001:db8::1")
	s = fromStatus(state, "device")
	check(s, true, "198.51.100.1", "2001:db8::1")
	check(s, false, "100.100.100.100", "100.64.1.2", "fd7a:115c:a1e0::3", "10.0.0.1", "::1", "127.0.0.1", "::ffff:192.168.7.1", "fe80::1")
	peer.Online = false
	check(fromStatus(state, "device"), false, "198.51.100.1")
	peer.Expired = true
	check(fromStatus(state, "device"), false, "100.64.1.1", "192.168.7.5")
	state.BackendState = "Stopped"
	check(fromStatus(state, "device"), false, "100.64.1.1", "192.168.7.5")
}

func TestDialUnavailableAndMissingRoute(t *testing.T) {
	ctx, cancel := context.WithCancel(t.Context())
	defer cancel()
	n := &Node{ctx: ctx}
	check := func(state, address string, want error) {
		t.Helper()
		n.latest.Store(&snapshot{Status: Status{State: state, ExitReady: true}})
		for _, protocol := range []string{"tcp", "udp"} {
			if c, err := n.Dial(t.Context(), protocol, address); c != nil || !errors.Is(err, want) {
				t.Errorf("%s in %s: got %v, want %v", protocol, state, err, want)
			}
		}
	}
	const address = "192.168.1.42:443"
	for _, state := range []string{"Starting", "NeedsLogin", "Unavailable", "Stopped"} {
		check(state, address, ErrUnavailable)
	}
	// Even with an exit node, a private IP needs an advertised subnet and
	// a Tailscale IP needs a device in this network.
	check("Running", address, ErrNoRoute)
	check("Running", "100.64.1.3:443", ErrNoRoute)
	cancel()
	check("Running", address, ErrUnavailable)
}

func TestLoginURL(t *testing.T) {
	for raw, allowed := range map[string]bool{
		"https://login.tailscale.com/a/token":             true,
		"http://tailscale.com/a/token":                    false,
		"https://login.tailscale.com.example.org":         false,
		"https://login.tailscale.com@outside.example.org": false,
		"https://outside.example.org@tailscale.com":       false,
	} {
		s := fromStatus(&ipnstate.Status{BackendState: "NeedsLogin", AuthURL: raw}, "")
		if (s.URL != "") != allowed {
			t.Errorf("unexpected URL decision for %q", raw)
		}
	}
}

func TestFailedVaultReadIsNotMissingIdentity(t *testing.T) {
	failure := errors.New("locked")
	s := stateStore{read: func(key string) ([]byte, error) {
		if key == "missing" {
			return nil, nil
		}
		return nil, failure
	}}
	if _, err := s.ReadState("missing"); !errors.Is(err, ipn.ErrStateNotExist) {
		t.Fatal(err)
	}
	if _, err := s.ReadState(ipn.MachineKeyStateKey); !errors.Is(err, failure) {
		t.Fatal(err)
	}
}

func localRelay(t *testing.T) *tailcfg.DERPMap {
	t.Helper()
	relay := derpserver.New(key.NewNode(), logger.Discard)
	t.Cleanup(func() { relay.Close() })
	server := httptest.NewTLSServer(derpserver.Handler(relay))
	t.Cleanup(server.Close)
	stun, stop := stuntest.Serve(t)
	t.Cleanup(stop)
	return &tailcfg.DERPMap{Regions: map[tailcfg.DERPRegionID]*tailcfg.DERPRegion{
		1: {RegionID: 1, RegionCode: "local", Nodes: []*tailcfg.DERPNode{{
			Name: "r1", RegionID: 1, HostName: "127.0.0.1", IPv4: "127.0.0.1", IPv6: "none",
			STUNPort: stun.Port, STUNTestIP: "127.0.0.1", DERPPort: server.Listener.Addr().(*net.TCPAddr).Port, InsecureForTests: true,
		}}},
	}}
}

func TestTailnetLocalRegistration(t *testing.T) {
	if !privateBuild {
		t.Skip("requires Android privacy tags")
	}
	netns.SetEnabled(false)
	t.Cleanup(func() { netns.SetEnabled(true) })
	control := &testcontrol.Server{
		RequireAuth: true, AllOnline: true,
		DERPMap:   localRelay(t),
		DNSConfig: &tailcfg.DNSConfig{Proxied: true}, MagicDNSDomain: "lab.ts.net",
		Logf: logger.Discard,
	}
	control.HTTPTestServer = httptest.NewUnstartedServer(control)
	control.HTTPTestServer.Start()
	t.Cleanup(control.HTTPTestServer.Close)
	t.Setenv("TS_CONTROL_URL", control.HTTPTestServer.URL)
	saved := map[string][]byte{}
	read := func(k string) ([]byte, error) { return bytes.Clone(saved[k]), nil }
	write := func(k string, v []byte) error { saved[k] = bytes.Clone(v); return nil }
	dir := t.TempDir()
	open := func(exit string) *Node {
		t.Helper()
		n, err := New(t.Context(), "phone", exit, read, write, dir, nil)
		if err != nil {
			t.Fatal(err)
		}
		t.Cleanup(n.Close)
		return n
	}
	wait := func(n *Node, test func() bool) {
		t.Helper()
		until := time.Now().Add(10 * time.Second)
		for !test() {
			if time.Now().After(until) {
				t.Fatalf("timed out in state %s", n.Status().State)
			}
			time.Sleep(20 * time.Millisecond)
		}
	}
	n := open("")
	register := func(server *tsnet.Server) {
		t.Helper()
		client, err := server.LocalClient()
		if err != nil {
			t.Fatal(err)
		}
		wait(n, func() bool {
			ctx, cancel := context.WithTimeout(t.Context(), time.Second)
			defer cancel()
			s, err := client.Status(ctx)
			return err == nil && s.AuthURL != "" && control.CompleteAuth(s.AuthURL)
		})
	}
	register(n.server)
	wait(n, func() bool { return n.Status().State == "Running" })
	original, _ := n.server.TailscaleIPs()
	if !original.IsValid() || n.Status().SelfIPv4 != original.String() || n.Status().Suffix != "lab.ts.net" {
		t.Fatal("missing identity or MagicDNS suffix")
	}
	n.NetworkChanged()
	// A previous snapshot may still show a subnet the live dialer cannot
	// route. Simulate that mismatch without changing the running monitor.
	stale := &Node{ctx: t.Context(), server: n.server}
	stale.latest.Store(&snapshot{
		Status:  Status{State: "Running"},
		subnets: []netip.Prefix{netip.MustParsePrefix("192.168.7.0/24")},
	})
	if c, err := stale.Dial(t.Context(), "tcp", "192.168.7.1:443"); c != nil || !errors.Is(err, ErrRouteNotReady) {
		t.Fatalf("stale route: got %v, want %v", err, ErrRouteNotReady)
	}
	for _, addr := range []string{"192.0.2.1:80", "192.168.7.1:80", "host.example.org:80", "100.64.0.4:80"} {
		if c, err := n.Dial(t.Context(), "udp", addr); err == nil {
			c.Close()
			t.Fatalf("accepted unknown destination %s", addr)
		}
	}
	n.Close()
	if len(saved[string(ipn.MachineKeyStateKey)]) == 0 {
		t.Fatal("no machine identity in external store")
	}
	if files, err := os.ReadDir(dir); err != nil || len(files) > 0 {
		t.Fatalf("unexpected state files: %v, %v", files, err)
	}
	n = open("")
	wait(n, func() bool { return n.Status().State == "Running" })
	if restored, _ := n.server.TailscaleIPs(); restored != original || control.NumNodes() != 1 {
		t.Fatal("tailnet identity changed on restart")
	}
	peer := &tsnet.Server{Dir: t.TempDir(), Hostname: "echo", Store: new(mem.Store), Ephemeral: true, UserLogf: logger.Discard}
	t.Cleanup(func() { peer.Close() })
	register(peer)
	ctx, cancel := context.WithTimeout(t.Context(), 20*time.Second)
	defer cancel()
	status, err := peer.Up(ctx)
	if err != nil {
		t.Fatal(err)
	}
	subnet := netip.MustParsePrefix("192.168.7.0/24")
	// The app is client-only. With route advertising built into the test
	// peer, we can also test the receiving side of a subnet connection.
	if buildfeatures.HasAdvertiseRoutes {
		peerClient, err := peer.LocalClient()
		if err != nil {
			t.Fatal(err)
		}
		if _, err := peerClient.EditPrefs(ctx, &ipn.MaskedPrefs{
			Prefs: ipn.Prefs{AdvertiseRoutes: []netip.Prefix{subnet}}, AdvertiseRoutesSet: true,
		}); err != nil {
			t.Fatal(err)
		}
	}
	control.SetSubnetRoutes(status.Self.PublicKey, []netip.Prefix{
		subnet,
		netip.MustParsePrefix("0.0.0.0/0"),
		netip.MustParsePrefix("::/0"),
	})
	wait(n, func() bool {
		peers := n.Status().Peers
		return len(peers) == 1 && peers[0].Exit && slices.Contains(peers[0].Routes, "192.168.7.0/24")
	})
	ip, v6 := peer.TailscaleIPs()
	t.Run("UDP", func(t *testing.T) { checkDatagram(t, ctx, n, peer, ip) })
	t.Run("TCP", func(t *testing.T) { checkStream(t, ctx, n, peer, v6) })
	t.Run("PrivateSubnetWithoutExit", func(t *testing.T) {
		dst := netip.MustParseAddrPort("192.168.7.10:443")
		c, err := n.Dial(ctx, "udp", dst.String())
		if err != nil {
			t.Fatal(err)
		}
		c.Close()
		if buildfeatures.HasAdvertiseRoutes {
			// Keep the subnet address registered for the whole exchange.
			// The test peer handles this destination entirely in userspace.
			defer peer.RegisterFallbackTCPHandler(func(src, target netip.AddrPort) (func(net.Conn), bool) {
				if target != dst {
					return nil, true
				}
				return func(c net.Conn) {
					defer c.Close()
					c.SetDeadline(time.Now().Add(5 * time.Second))
					io.Copy(c, c)
				}, true
			})()
			checkEcho(t, ctx, n, dst.String())
		}
	})
	exit := n.Status().Peers[0].ID
	if c, err := n.Dial(ctx, "udp", "192.0.2.1:80"); err == nil {
		c.Close()
		t.Fatal("using unselected exit")
	}
	n.Close()
	n = open(exit)
	wait(n, func() bool { return n.Status().ExitReady })
	for _, address := range []string{"192.0.2.1:80", "192.168.7.2:80"} {
		c, err := n.Dial(ctx, "udp", address)
		if err != nil {
			t.Fatalf("route %s: %v", address, err)
		}
		c.Close()
	}
}

func checkStream(t *testing.T, ctx context.Context, n *Node, peer *tsnet.Server, ip netip.Addr) {
	ln, err := peer.Listen("tcp", netip.AddrPortFrom(ip, 0).String())
	if err != nil {
		t.Fatal(err)
	}
	defer ln.Close()
	go func() {
		c, err := ln.Accept()
		if err == nil {
			defer c.Close()
			c.SetDeadline(time.Now().Add(5 * time.Second))
			io.CopyN(c, c, 4)
		}
	}()
	checkEcho(t, ctx, n, ln.Addr().String())
}

func checkEcho(t *testing.T, ctx context.Context, n *Node, address string) {
	t.Helper()
	client, err := n.Dial(ctx, "tcp", address)
	if err != nil {
		t.Fatal(err)
	}
	defer client.Close()
	client.SetDeadline(time.Now().Add(5 * time.Second))
	if _, err := client.Write([]byte("echo")); err != nil {
		t.Fatal(err)
	}
	reply := make([]byte, 4)
	if _, err := io.ReadFull(client, reply); err != nil || string(reply) != "echo" {
		t.Fatalf("TCP echo: %v", err)
	}
}

func checkDatagram(t *testing.T, ctx context.Context, n *Node, peer *tsnet.Server, ip netip.Addr) {
	socket, err := peer.ListenPacket("udp", netip.AddrPortFrom(ip, 0).String())
	if err != nil {
		t.Fatal(err)
	}
	defer socket.Close()
	client, err := n.Dial(ctx, "udp", socket.LocalAddr().String())
	if err != nil {
		t.Fatal(err)
	}
	defer client.Close()
	until := time.Now().Add(5 * time.Second)
	socket.SetDeadline(until)
	client.SetDeadline(until)
	if _, err := client.Write([]byte("request")); err != nil {
		t.Fatal(err)
	}
	buf := make([]byte, 32)
	count, src, err := socket.ReadFrom(buf)
	if err != nil || string(buf[:count]) != "request" {
		t.Fatalf("datagram from Luna: %v", err)
	}
	if _, err := socket.WriteTo([]byte("response"), src); err != nil {
		t.Fatal(err)
	}
	count, err = client.Read(buf)
	if err != nil || string(buf[:count]) != "response" {
		t.Fatalf("datagram to Luna: %v", err)
	}
}
