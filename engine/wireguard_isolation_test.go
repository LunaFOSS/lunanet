package main

import (
	"bytes"
	"context"
	"crypto/ecdh"
	"crypto/rand"
	"encoding/base64"
	"fmt"
	"io"
	"net"
	"net/netip"
	"strings"
	"testing"
	"time"

	"golang.org/x/net/dns/dnsmessage"
	"golang.zx2c4.com/wireguard/conn"
	"golang.zx2c4.com/wireguard/device"
	"golang.zx2c4.com/wireguard/tun/netstack"
	"lunanet/tailnet"
)

var providerService = netip.MustParseAddrPort("[2001:db8:81::2]:443")

func serveMarkers(t *testing.T, tcp net.Listener, marker byte) {
	t.Cleanup(func() { tcp.Close() })
	go func() {
		for {
			c, err := tcp.Accept()
			if err != nil {
				return
			}
			go func() {
				defer c.Close()
				var b [1]byte
				for {
					if _, err := io.ReadFull(c, b[:]); err != nil {
						return
					}
					if _, err := c.Write([]byte{marker}); err != nil {
						return
					}
				}
			}()
		}
	}()
}

func markerStream(t *testing.T, r *router, src, dst netip.AddrPort) net.Conn {
	t.Helper()
	ctx, cancel := context.WithTimeout(t.Context(), 8*time.Second)
	defer cancel()
	c, err := r.dial(ctx, "tcp", src, dst)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { c.Close() })
	return c
}

func checkMarker(t *testing.T, c net.Conn, want byte) {
	t.Helper()
	c.SetDeadline(time.Now().Add(3 * time.Second))
	if _, err := c.Write([]byte{0}); err != nil {
		t.Fatal(err)
	}
	var buf [1]byte
	if _, err := io.ReadFull(c, buf[:]); err != nil || buf[0] != want {
		t.Fatalf("TCP marker %d, want %d, err %v", buf[0], want, err)
	}
}

func sendTestDNS(t *testing.T, r *router, src netip.AddrPort, name string) net.Conn {
	t.Helper()
	c, err := r.dial(t.Context(), "udp", src, netip.AddrPortFrom(dnsV4, 53))
	if err != nil {
		t.Fatal(err)
	}
	c.SetDeadline(time.Now().Add(5 * time.Second))
	buf, _ := dnsQuery(t, name, dnsmessage.TypeA)
	if _, err := c.Write(buf); err != nil {
		c.Close()
		t.Fatal(err)
	}
	return c
}

// Both providers use the same inner client, service and resolver addresses.
// Distinct response markers identify which peer handled each request.
func isolatedProvider(t *testing.T, id string, marker byte) (connection, *device.Device) {
	t.Helper()
	c, d, _ := providerNetwork(t, id, marker)
	return c, d
}

func providerNetwork(t *testing.T, id string, marker byte) (connection, *device.Device, *netstack.Net) {
	t.Helper()
	key := func() *ecdh.PrivateKey {
		k, err := ecdh.X25519().GenerateKey(rand.Reader)
		if err != nil {
			t.Fatal(err)
		}
		return k
	}
	server, client := key(), key()
	tun, stack, err := netstack.CreateNetTUN([]netip.Addr{
		netip.MustParseAddr("10.81.0.2"), providerService.Addr(),
	}, nil, 1280)
	if err != nil {
		t.Fatal(err)
	}
	dev := device.NewDevice(tun, conn.NewDefaultBind(), device.NewLogger(device.LogLevelSilent, ""))
	t.Cleanup(dev.Close)
	setup := fmt.Sprintf("private_key=%x\npublic_key=%x\nallowed_ip=10.81.0.1/32\nallowed_ip=fd81::1/128\n",
		server.Bytes(), client.PublicKey().Bytes())
	if dev.IpcSet(setup) != nil || dev.Up() != nil {
		t.Fatal("cannot start local WireGuard peer")
	}
	info, err := dev.IpcGet()
	_, rest, found := strings.Cut(info, "listen_port=")
	port, _, _ := strings.Cut(rest, "\n")
	if err != nil || !found || port == "0" {
		t.Fatal("missing peer port")
	}

	tcp, err := stack.ListenTCPAddrPort(providerService)
	if err != nil {
		t.Fatal(err)
	}
	serveMarkers(t, tcp, marker)
	udp, err := stack.ListenUDPAddrPort(netip.MustParseAddrPort("10.81.0.2:53"))
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { udp.Close() })
	wire, q := dnsQuery(t, "host.example.test", dnsmessage.TypeA)
	resp := answer(q, []tailnet.Peer{{Name: "host.example.test", IPs: []string{fmt.Sprintf("192.0.2.%d", marker)}}}, dnsmessage.RCodeSuccess)
	go func() {
		var b [512]byte
		for {
			n, src, err := udp.ReadFrom(b[:])
			if err != nil {
				return
			}
			if !bytes.Equal(b[:n], wire) {
				t.Error("unexpected DNS request reached the provider")
				continue
			}
			udp.WriteTo(resp, src)
		}
	}()
	cfg := fmt.Sprintf(`[Interface]
PrivateKey=%s
Address=10.81.0.1,fd81::1
DNS=10.81.0.2
[Peer]
PublicKey=%s
AllowedIPs=10.81.0.2/32,2001:db8:81::2/128
Endpoint=127.0.0.1:%s
`, base64.StdEncoding.EncodeToString(client.Bytes()), base64.StdEncoding.EncodeToString(server.PublicKey().Bytes()), port)
	return connection{ID: id, Kind: "wg", Config: cfg}, dev, stack
}

func TestWireGuardRouterIsolation(t *testing.T) {
	a, first := isolatedProvider(t, "aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa", 1)
	b, _ := isolatedProvider(t, "bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb", 2)
	appA, appB := source, netip.AddrPortFrom(source.Addr(), source.Port()+1)
	r := &router{host: func(in, out any) error {
		if in.(map[string]any)["op"] == "deviceState" {
			return nil
		}
		app := "browser"
		if in.(map[string]any)["sport"] == appB.Port() {
			app = "media"
		}
		*out.(*owner) = owner{App: app}
		return nil
	}}
	t.Cleanup(func() { r.stop() })
	configure := func(handle string, enabled ...string) {
		t.Helper()
		s := settings{
			Connections: []connection{a, b},
			Env:         network{Handle: handle, Servers: []string{"127.0.0.1"}},
			Profile: profile{Route: a.ID, DNS: "route", Enabled: enabled, Rules: []rule{
				{Enabled: true, Name: "Media", Apps: "media", Route: b.ID},
			}},
		}
		if err := r.configure(s, -1); err != nil {
			t.Fatal(err)
		}
		// Leave direct access permitted globally, but trap any implicit fallback
		// before a socket could reach the host network.
		for _, path := range []string{"direct", "lan"} {
			addTestLink(r, connection{ID: path, Kind: "wg"}, &testPath{dial: func(context.Context) (net.Conn, error) {
				t.Errorf("unexpected %s attempt", path)
				return nil, errOffline
			}})
		}
		for _, id := range enabled {
			l := r.links[id]
			l.mu.RLock()
			ready := l.life.ready
			l.mu.RUnlock()
			select {
			case <-ready:
			case <-time.After(5 * time.Second):
				t.Fatal("WireGuard client did not start")
			}
		}
	}
	connect := func(src netip.AddrPort) net.Conn { return markerStream(t, r, src, providerService) }
	denied := func() {
		t.Helper()
		ctx, cancel := context.WithTimeout(t.Context(), 500*time.Millisecond)
		defer cancel()
		if c, err := r.dial(ctx, "tcp", appA, providerService); err == nil {
			c.Close()
			t.Fatal("TCP escaped unavailable peer")
		}
	}
	query := func(src netip.AddrPort) net.Conn {
		return sendTestDNS(t, r, src, "host.example.test")
	}
	checkDNS := func(c net.Conn, want byte) {
		t.Helper()
		defer c.Close()
		buf, err := readFrame(c, false)
		if err != nil {
			t.Fatal(err)
		}
		m := parseDNS(t, buf)
		if want == 0 {
			if m.RCode != dnsmessage.RCodeServerFailure || len(m.Answers) != 0 {
				t.Fatal("DNS should fail closed")
			}
			return
		}
		if m.RCode != dnsmessage.RCodeSuccess || len(m.Answers) != 1 {
			t.Fatal("missing DNS answer")
		}
		if a, ok := m.Answers[0].Body.(*dnsmessage.AResource); !ok || a.A != [4]byte{192, 0, 2, want} {
			t.Fatalf("DNS did not use provider %d", want)
		}
	}
	closed := func(c net.Conn) {
		t.Helper()
		c.SetWriteDeadline(time.Now().Add(time.Second))
		if _, err := c.Write([]byte{0}); err == nil {
			t.Fatal("old TCP flow survived route removal")
		}
	}

	configure("wifi", a.ID, b.ID)
	pendingEndpoints := map[string]bool{a.ID: true, b.ID: true}
	for _, h := range r.poll()["links"].([]health) {
		if pendingEndpoints[h.ID] {
			if len(h.Endpoints) != 1 || h.Endpoints[0] != r.links[h.ID].conf.Peers[0].Endpoint {
				t.Fatal("polled endpoint does not belong to this tunnel")
			}
			delete(pendingEndpoints, h.ID)
		}
	}
	if len(pendingEndpoints) != 0 {
		t.Fatal("tunnel missing from poll")
	}
	one, two := connect(appA), connect(appB)
	checkMarker(t, one, 1)
	checkMarker(t, two, 2)
	checkDNS(query(appA), 1)
	checkDNS(query(appB), 2)

	if err := first.Down(); err != nil {
		t.Fatal(err)
	}
	pending := query(appA)
	denied()
	checkMarker(t, two, 2)
	checkDNS(query(appB), 2)
	checkDNS(pending, 0)

	configure("wifi", b.ID)
	closed(one)
	denied()
	checkDNS(query(appA), 0)
	checkMarker(t, two, 2)
	if err := first.Up(); err != nil {
		t.Fatal(err)
	}
	configure("wifi", a.ID, b.ID)
	one = connect(appA)
	checkMarker(t, one, 1)
	checkMarker(t, two, 2)
	checkDNS(query(appA), 1)

	configure("mobile", a.ID, b.ID)
	closed(one)
	closed(two)
	checkMarker(t, connect(appA), 1)
	checkMarker(t, connect(appB), 2)
	checkDNS(query(appA), 1)
	checkDNS(query(appB), 2)
}
