package wg

import (
	"bytes"
	"context"
	"errors"
	"fmt"
	"io"
	"net"
	"net/netip"
	"slices"
	"testing"
	"time"

	"gvisor.dev/gvisor/pkg/tcpip"
	"gvisor.dev/gvisor/pkg/tcpip/adapters/gonet"
	"gvisor.dev/gvisor/pkg/tcpip/network/ipv4"
	"gvisor.dev/gvisor/pkg/tcpip/network/ipv6"
)

func hopConfig(t testing.TB, private, address string, port int, public, endpoint, allowed string) Config {
	t.Helper()
	cfg, err := Parse(fmt.Sprintf(`[Interface]
PrivateKey=%s
Address=%s
ListenPort=%d
[Peer]
PublicKey=%s
Endpoint=%s
AllowedIPs=%s
`, private, address, port, public, endpoint, allowed))
	if err != nil {
		t.Fatal(err)
	}
	return cfg
}

func TestValidateHop(t *testing.T) {
	a, A := keyPair(t)
	b, B := keyPair(t)
	parent := hopConfig(t, a, "10.81.0.1", 0, B, "127.0.0.1:1", "10.81.0.0/24,fd00::/64")
	child := hopConfig(t, b, "10.82.0.1", 0, A, "10.81.0.2:1234", "0.0.0.0/0")
	if err := ValidateHop(parent, child); err != nil {
		t.Fatal(err)
	}
	duplicate := parent
	duplicate.private[0] ^= 7
	if parent.InterfaceID() == child.InterfaceID() || parent.InterfaceID() != duplicate.InterfaceID() {
		t.Fatal("interface identity must match the public key")
	}
	child.Peers = append(child.Peers, Peer{Endpoint: "[fd00::2]:1234"})
	if ValidateHop(parent, child) == nil {
		t.Fatal("accepted an IPv6 peer with no IPv6 address on the parent")
	}
	child.Peers[1].Endpoint = "peer.example:1234"
	parent.DNS = []string{"fd00::2", "10.90.0.1"}
	if !errors.Is(ValidateHop(parent, child), ErrHopDNS) {
		t.Fatal("accepted a peer hostname with no usable DNS route")
	}
	parent.DNS = append(parent.DNS, "10.81.0.53")
	if err := ValidateHop(parent, child); err != nil {
		t.Fatal(err)
	}
}

func TestHopEndpointIsolation(t *testing.T) {
	parent, _ := testPair(t)
	a, _ := keyPair(t)
	_, B := keyPair(t)
	child := hopConfig(t, a, "10.82.0.1", 0, B, "exit.example:41234", "0.0.0.0/0")
	lookup := func(context.Context, string) ([]netip.Addr, error) {
		return []netip.Addr{netip.MustParseAddr("10.81.0.3")}, nil
	}
	for _, resolve := range []endpointLookup{nil, lookup} {
		if tunnel, err := NewThrough(t.Context(), child, parent, resolve); err == nil {
			tunnel.Close()
			t.Fatal("used an unavailable resolver or an endpoint outside the previous hop")
		}
	}
	started := make(chan struct{})
	done := make(chan error, 1)
	go func() {
		_, err := NewThrough(t.Context(), child, parent, func(ctx context.Context, _ string) ([]netip.Addr, error) {
			close(started)
			<-ctx.Done()
			return nil, ctx.Err()
		})
		done <- err
	}()
	select {
	case <-started:
	case err := <-done:
		t.Fatal("skipped the supplied resolver", err)
	case <-time.After(3 * time.Second):
		t.Fatal("endpoint resolver never started")
	}
	parent.Close()
	select {
	case err := <-done:
		if !errors.Is(err, context.Canceled) {
			t.Fatal(err)
		}
	case <-time.After(3 * time.Second):
		t.Fatal("lost parent left endpoint resolution running")
	}
}

// Two separate exit peers share the entrance tunnel. Their WireGuard UDP
// endpoints exist only on the far end of the first tunnel.
func TestWireGuardThroughWireGuard(t *testing.T) {
	entrance, farEnd := testPair(t)
	ctx, cancel := context.WithTimeout(t.Context(), 10*time.Second)
	defer cancel()
	deadline, _ := ctx.Deadline()
	a, A := keyPair(t)
	b, B := keyPair(t)
	c, C := keyPair(t)
	v4 := startHop(t, farEnd, hopConfig(t, b, "10.82.0.2", 41002, A, "10.81.0.1:41001", "10.82.0.1"), nil)
	v6 := startHop(t, farEnd, hopConfig(t, c, "fd42::2", 41003, A, "[fd00::1]:41001", "fd42::1"), nil)
	cfg := hopConfig(t, a, "10.82.0.1,fd42::1", 41001, B, "exit.example:41002", "10.82.0.2")
	other := hopConfig(t, a, "fd42::1", 41001, C, "[fd00::2]:41003", "fd42::2")
	cfg.Peers = append(cfg.Peers, other.Peers...)
	client := startHop(t, entrance, cfg, func(_ context.Context, name string) ([]netip.Addr, error) {
		if name != "exit.example" {
			t.Fatalf("unexpected lookup %q", name)
		}
		return []netip.Addr{netip.MustParseAddr("10.81.0.3"), netip.MustParseAddr("10.81.0.2")}, nil
	})
	if !slices.Equal(client.Endpoints(), []string{"10.81.0.2:41002", "[fd00::2]:41003"}) {
		t.Fatal("wrong endpoint route or peer order")
	}
	for _, test := range []struct {
		exit  *Tunnel
		ip    string
		proto tcpip.NetworkProtocolNumber
		size  int
	}{
		{v4, "10.82.0.2", ipv4.ProtocolNumber, 512},
		{v6, "fd42::2", ipv6.ProtocolNumber, 1232}, // Full-size IPv6 through a 1280-byte parent.
	} {
		dst := netip.MustParseAddr(test.ip)
		addr := tcpip.FullAddress{NIC: 1, Addr: tcpip.AddrFromSlice(dst.AsSlice()), Port: 53}
		server, err := gonet.DialUDP(test.exit.ip, &addr, nil, test.proto)
		if err != nil {
			t.Fatal(err)
		}
		defer server.Close()
		server.SetDeadline(deadline)
		client.RequestHandshake(dst)
		socket, err := client.Dial(ctx, "udp", netip.AddrPortFrom(dst, 53).String())
		if err != nil {
			t.Fatal(err)
		}
		defer socket.Close()
		socket.SetDeadline(deadline)
		data := bytes.Repeat([]byte{0x5a}, test.size)
		if _, err := socket.Write(data); err != nil {
			t.Fatal(err)
		}
		buf := make([]byte, 1500)
		n, src, err := server.ReadFrom(buf)
		if err != nil || !bytes.Equal(data, buf[:n]) {
			t.Fatal("nested UDP request", test.ip, err)
		}
		if _, err := server.WriteTo(data, src); err != nil {
			t.Fatal(err)
		}
		n, err = socket.Read(buf)
		last, endpoint := client.PeerHandshake(dst)
		if err != nil || !bytes.Equal(data, buf[:n]) || last.IsZero() || !entrance.Allows(endpoint) {
			t.Fatal("nested UDP reply", test.ip, err)
		}
	}
	entrance.Close()
	if _, err := client.Dial(ctx, "udp", "10.82.0.2:53"); !errors.Is(err, net.ErrClosed) {
		t.Fatal("inner dial after parent closed", err)
	}
	select {
	case <-client.device.Wait():
	case <-ctx.Done():
		t.Fatal("inner device survived parent shutdown")
	}
}

func startHop(t testing.TB, parent *Tunnel, cfg Config, lookup endpointLookup) *Tunnel {
	t.Helper()
	setup, stop := context.WithTimeout(t.Context(), 8*time.Second)
	defer stop()
	tunnel, err := NewThrough(setup, cfg, parent, lookup)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(tunnel.Close)
	return tunnel
}

// Use identical private addresses at both levels and let the inner client
// choose a source port. Its peer has to learn that port from the handshake.
func nestedPair(t testing.TB, entrance, farEnd *Tunnel) (*Tunnel, *Tunnel) {
	t.Helper()
	a, A := keyPair(t)
	b, B := keyPair(t)
	server := startHop(t, farEnd, hopConfig(t, b, "10.81.0.2", 41002, A, "10.81.0.1:1", "10.81.0.1"), nil)
	client := startHop(t, entrance, hopConfig(t, a, "10.81.0.1", 0, B, "10.81.0.2:41002", "10.81.0.2"), nil)
	return client, server
}

func TestMiddleHopShutdownKeepsParentIndependent(t *testing.T) {
	entrance, farEnd := testPair(t)
	middle, relay := nestedPair(t, entrance, farEnd)
	client, server := nestedPair(t, middle, relay)
	ctx, cancel := context.WithTimeout(t.Context(), 8*time.Second)
	defer cancel()
	through, exit := testTCP(t, ctx, client, server)
	direct, remote := testTCP(t, ctx, entrance, farEnd)
	buf := make([]byte, 4)
	if _, err := through.Write([]byte("data")); err != nil {
		t.Fatal(err)
	}
	if _, err := io.ReadFull(exit, buf); err != nil || string(buf) != "data" {
		t.Fatal("nested TCP stream", err)
	}
	middle.Close()
	_, err := through.Read(buf)
	var transportErr net.Error
	if err == nil || errors.As(err, &transportErr) && transportErr.Timeout() {
		t.Fatal("inner connection survived middle hop shutdown")
	}
	if _, err := direct.Write([]byte("open")); err != nil {
		t.Fatal(err)
	}
	if _, err := io.ReadFull(remote, buf); err != nil || string(buf) != "open" {
		t.Fatal("parent TCP connection interrupted", err)
	}
}

func TestNestedBindCloseDuringSend(t *testing.T) {
	parent, _ := testPair(t)
	a, _ := keyPair(t)
	_, B := keyPair(t)
	child := startHop(t, parent, hopConfig(t, a, "10.82.0.1", 41001, B, "10.81.0.2:41002", "10.82.0.2"), nil)
	child.device.RemoveAllPeers()
	bind := child.device.Bind()
	ep, err := bind.ParseEndpoint("10.81.0.2:41002")
	if err != nil {
		t.Fatal(err)
	}
	// WireGuard can send a cookie reply outside its normal peer send lock.
	packet := [][]byte{{0}}
	started, done := make(chan struct{}), make(chan struct{})
	go func() {
		defer close(done)
		close(started)
		for range 32 {
			if bind.Send(packet, ep) != nil {
				return
			}
		}
	}()
	<-started
	if err := child.device.BindClose(); err != nil {
		t.Fatal(err)
	}
	<-done
	if err := bind.Send(packet, ep); !errors.Is(err, net.ErrClosed) {
		t.Fatal("send after closing the bind", err)
	}
	if err := child.device.BindUpdate(); err != nil {
		t.Fatal("failed to reclaim the same port", err)
	}
}

func BenchmarkWireGuardTCP(b *testing.B) {
	for hops := 1; hops <= 2; hops++ {
		b.Run(fmt.Sprintf("hops=%d", hops), func(b *testing.B) {
			client, server := testPair(b)
			if hops == 2 {
				client, server = nestedPair(b, client, server)
			}
			ctx, cancel := context.WithTimeout(b.Context(), time.Minute)
			defer cancel()
			tx, rx := testTCP(b, ctx, client, server)
			payload := make([]byte, 64<<10)
			b.SetBytes(int64(len(payload)))
			for b.Loop() {
				if _, err := tx.Write(payload); err != nil {
					b.Fatal(err)
				}
				if _, err := io.ReadFull(rx, payload); err != nil {
					b.Fatal(err)
				}
			}
		})
	}
}
