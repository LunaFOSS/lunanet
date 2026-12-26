package main

import (
	"bytes"
	"context"
	"errors"
	"net"
	"net/http/httptest"
	"net/netip"
	"sync"
	"testing"
	"time"

	"golang.org/x/net/dns/dnsmessage"
	"tailscale.com/derp/derpserver"
	"tailscale.com/feature/buildfeatures"
	"tailscale.com/ipn/store/mem"
	"tailscale.com/net/netns"
	"tailscale.com/net/stun/stuntest"
	"tailscale.com/tailcfg"
	"tailscale.com/tsnet"
	"tailscale.com/tstest/integration/testcontrol"
	"tailscale.com/types/key"
	"tailscale.com/types/logger"
)

// Each control server assigns addresses in registration order. Registering
// the NAS first on both creates a real address collision between accounts.
type privateNetwork struct {
	control  *testcontrol.Server
	service  netip.AddrPort
	identity connection
}

func newPrivateNetwork(t *testing.T, id, suffix string, marker byte) privateNetwork {
	t.Helper()
	relay := derpserver.New(key.NewNode(), logger.Discard)
	t.Cleanup(func() { relay.Close() })
	derp := httptest.NewTLSServer(derpserver.Handler(relay))
	t.Cleanup(derp.Close)
	stun, stop := stuntest.Serve(t)
	t.Cleanup(stop)
	ctrl := &testcontrol.Server{
		AllOnline: true, MagicDNSDomain: suffix, Logf: logger.Discard,
		DNSConfig: &tailcfg.DNSConfig{Proxied: true},
		DERPMap: &tailcfg.DERPMap{Regions: map[tailcfg.DERPRegionID]*tailcfg.DERPRegion{
			1: {RegionID: 1, RegionCode: "local", Nodes: []*tailcfg.DERPNode{{
				Name: "r1", RegionID: 1, HostName: "127.0.0.1", IPv4: "127.0.0.1", IPv6: "none",
				STUNPort: stun.Port, STUNTestIP: "127.0.0.1", DERPPort: derp.Listener.Addr().(*net.TCPAddr).Port, InsecureForTests: true,
			}}},
		}},
	}
	ctrl.HTTPTestServer = httptest.NewUnstartedServer(ctrl)
	ctrl.HTTPTestServer.Start()
	t.Cleanup(ctrl.HTTPTestServer.Close)
	peer := &tsnet.Server{
		ControlURL: ctrl.HTTPTestServer.URL, Hostname: "nas", Dir: t.TempDir(),
		Store: new(mem.Store), Ephemeral: true, Logf: logger.Discard, UserLogf: logger.Discard,
	}
	t.Cleanup(func() { peer.Close() })
	ctx, cancel := context.WithTimeout(t.Context(), 15*time.Second)
	defer cancel()
	if _, err := peer.Up(ctx); err != nil {
		t.Fatalf("test tailnet peer startup: %v", err)
	}
	ip, _ := peer.TailscaleIPs()
	service := netip.AddrPortFrom(ip, 9443)
	tcp, err := peer.Listen("tcp", service.String())
	if err != nil {
		t.Fatal(err)
	}
	serveMarkers(t, tcp, marker)
	return privateNetwork{ctrl, service, connection{ID: id, Kind: "tail", Host: "phone"}}
}

func TestTailnetRouterIsolation(t *testing.T) {
	if buildfeatures.HasLogTail || buildfeatures.HasNetLog || buildfeatures.HasCacheNetMap || buildfeatures.HasTaildrop || !buildfeatures.HasTailnetLock {
		t.Skip("requires Android privacy tags")
	}
	netns.SetEnabled(false)
	t.Cleanup(func() { netns.SetEnabled(true) })
	t.Setenv("TS_AUTHKEY", "local-test")
	t.Setenv("TS_NO_LOGS_NO_SUPPORT", "true")
	home := newPrivateNetwork(t, "aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa", "home.ts.net", 1)
	work := newPrivateNetwork(t, "bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb", "work.ts.net", 2)
	if home.service != work.service {
		t.Fatal("local control servers did not assign overlapping IPs")
	}
	vpn, _ := isolatedProvider(t, "cccccccc-cccc-cccc-cccc-cccccccccccc", 3)
	dir := t.TempDir()
	homeApp := netip.AddrPortFrom(source.Addr(), source.Port()+1)
	workApp := netip.AddrPortFrom(source.Addr(), source.Port()+2)
	var mu sync.Mutex
	state := make(map[[2]string][]byte)
	r := &router{host: func(in, out any) error {
		m := in.(map[string]any)
		if m["op"] == "deviceState" {
			return nil
		}
		if m["op"] == "owner" {
			app := "browser"
			switch m["sport"] {
			case homeApp.Port():
				app = "personal"
			case workApp.Port():
				app = "office"
			}
			*out.(*owner) = owner{App: app}
			return nil
		}
		mu.Lock()
		defer mu.Unlock()
		k := [2]string{m["id"].(string), m["key"].(string)}
		switch m["op"] {
		case "read":
			*out.(*[]byte) = bytes.Clone(state[k])
		case "write":
			state[k] = bytes.Clone(m["data"].([]byte))
		default:
			return errors.New("unexpected host operation")
		}
		return nil
	}}
	t.Cleanup(func() { r.stop() })

	configure := func(active ...privateNetwork) {
		t.Helper()
		s := settings{
			Dir: dir, Connections: []connection{vpn, home.identity, work.identity},
			Profile: profile{
				Route: vpn.ID, DNS: vpn.ID, Enabled: []string{vpn.ID}, TailRoutes: true, NoDirect: true,
				Rules: []rule{
					{Enabled: true, Name: "Home", Apps: "personal", Route: home.identity.ID},
					{Enabled: true, Name: "Work", Apps: "office", Route: work.identity.ID},
				},
			},
		}
		// tsnet reads TS_CONTROL_URL once during startup. Start one identity
		// at a time and wait for its first map before changing the variable.
		for _, n := range active {
			s.Profile.Enabled = append(s.Profile.Enabled, n.identity.ID)
			if r.links[n.identity.ID] == nil {
				t.Setenv("TS_CONTROL_URL", n.control.HTTPTestServer.URL)
			}
		}
		if err := r.configure(s, -1); err != nil {
			t.Fatal(err)
		}
		until := time.Now().Add(15 * time.Second)
		for _, n := range active {
			for {
				status := r.links[n.identity.ID].status().Tail
				if status != nil && status.State == "Running" && status.Suffix == n.control.MagicDNSDomain &&
					len(status.Peers) == 1 && status.Peers[0].Name == "nas."+status.Suffix {
					break
				}
				if time.Now().After(until) {
					t.Fatal("missing independent Tailscale peer map")
				}
				time.Sleep(25 * time.Millisecond)
			}
			if n.control.NumNodes() != 2 {
				t.Fatal("tailnet identities changed or crossed accounts")
			}
		}
		r.poll()
	}
	configure(home)
	configure(home, work)

	denied := func(app netip.AddrPort) {
		t.Helper()
		ctx, cancel := context.WithTimeout(t.Context(), time.Second)
		defer cancel()
		if c, err := r.dial(ctx, "tcp", app, home.service); err == nil {
			c.Close()
			t.Fatal("private destination reached without a unique available route")
		}
		// A failed dial through the wrong provider is still a leak.
		want, status := "block", "blocked"
		if app == homeApp {
			want, status = home.identity.ID, "failed"
		}
		for _, row := range r.stats.poll() {
			if row["sourcePort"] == app.Port() && row["destPort"] == int(home.service.Port()) &&
				row["status"] == status && row["route"] == want {
				return
			}
		}
		t.Fatal("connection did not stop on the expected route")
	}
	dns := func(app netip.AddrPort, name, route string, code dnsmessage.RCode) {
		t.Helper()
		c := sendTestDNS(t, r, app, name)
		defer c.Close()
		b, err := readFrame(c, false)
		if err != nil {
			t.Fatal(err)
		}
		m := parseDNS(t, b)
		if m.RCode != code {
			t.Fatalf("query %s: got %v, want %v", name, m.RCode, code)
		}
		if code == dnsmessage.RCodeSuccess {
			ip := home.service.Addr()
			if route == vpn.ID {
				ip = netip.MustParseAddr("192.0.2.3")
			}
			if len(m.Answers) != 1 {
				t.Fatal("missing resolver answer")
			}
			if address, ok := m.Answers[0].Body.(*dnsmessage.AResource); !ok || address.A != ip.As4() {
				t.Fatal("wrong resolver response")
			}
		} else if len(m.Answers) != 0 {
			t.Fatal("unexpected private DNS answer")
		}
		for _, row := range r.stats.poll() {
			if row["dns"] == true && row["domain"] == name && row["route"] == route {
				return
			}
		}
		t.Fatalf("query %s used the wrong route", name)
	}

	public := markerStream(t, r, source, providerService)
	personal := markerStream(t, r, homeApp, home.service)
	office := markerStream(t, r, workApp, work.service)
	checkMarker(t, public, 3)
	checkMarker(t, personal, 1)
	checkMarker(t, office, 2)
	denied(source)
	dns(source, "nas", "block", dnsmessage.RCodeRefused)
	dns(source, "nas.home.ts.net", home.identity.ID, dnsmessage.RCodeSuccess)
	dns(source, "nas.work.ts.net", work.identity.ID, dnsmessage.RCodeSuccess)
	dns(homeApp, "nas", home.identity.ID, dnsmessage.RCodeSuccess)
	dns(workApp, "nas", work.identity.ID, dnsmessage.RCodeSuccess)
	dns(homeApp, "nas.work.ts.net", home.identity.ID, dnsmessage.RCodeNameError)
	dns(source, "host.example.test", vpn.ID, dnsmessage.RCodeSuccess)

	// Losing an account must not silently hand its addresses to the other.
	r.links[home.identity.ID].node.Close()
	r.poll()
	denied(homeApp)
	denied(source)
	dns(source, "nas.home.ts.net", "block", dnsmessage.RCodeRefused)
	dns(source, "nas", "block", dnsmessage.RCodeRefused)
	checkMarker(t, office, 2)
	checkMarker(t, public, 3)

	configure(work)
	denied(homeApp)
	denied(source)
	dns(source, "nas", "block", dnsmessage.RCodeRefused)
	dns(workApp, "nas", work.identity.ID, dnsmessage.RCodeSuccess)
	dns(source, "host.example.test", vpn.ID, dnsmessage.RCodeSuccess)
	checkMarker(t, office, 2)
	checkMarker(t, public, 3)

	configure(work, home)
	checkMarker(t, markerStream(t, r, homeApp, home.service), 1)
	checkMarker(t, office, 2)
	checkMarker(t, public, 3)
	denied(source)
	dns(source, "nas.home.ts.net", home.identity.ID, dnsmessage.RCodeSuccess)

	// The work network alone must still respect the old home claims after
	// a full restart. The in-memory router has lost both live maps.
	r.stop()
	configure(work)
	denied(source)
	dns(source, "nas", "block", dnsmessage.RCodeRefused)
	checkMarker(t, markerStream(t, r, workApp, work.service), 2)
	checkMarker(t, markerStream(t, r, source, providerService), 3)
}
