package flow

import (
	"bytes"
	"context"
	"errors"
	"io"
	"net"
	"net/netip"
	"os"
	"sync/atomic"
	"testing"
	"time"

	"golang.org/x/sys/unix"
	"gvisor.dev/gvisor/pkg/tcpip"
	"gvisor.dev/gvisor/pkg/tcpip/adapters/gonet"
	"gvisor.dev/gvisor/pkg/tcpip/header"
	"gvisor.dev/gvisor/pkg/tcpip/link/channel"
	"gvisor.dev/gvisor/pkg/tcpip/network/ipv4"
	"gvisor.dev/gvisor/pkg/tcpip/network/ipv6"
	"gvisor.dev/gvisor/pkg/tcpip/stack"
	"gvisor.dev/gvisor/pkg/tcpip/transport/tcp"
	"gvisor.dev/gvisor/pkg/tcpip/transport/udp"
)

// The opposite end of a datagram socket pair acts like an Android TUN, preserving IP packet boundaries.
func fixture(t *testing.T, dial DialFunc) (*Stack, *stack.Stack) {
	t.Helper()
	fds, err := unix.Socketpair(unix.AF_UNIX, unix.SOCK_DGRAM|unix.SOCK_NONBLOCK, 0)
	if err != nil {
		t.Fatal(err)
	}
	vpn, err := Start(fds[0], 1280, dial, nil)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(vpn.Close)
	app := &Stack{
		tun:  os.NewFile(uintptr(fds[1]), "application"),
		link: channel.New(128, 1280, ""),
		ip: stack.New(stack.Options{
			NetworkProtocols:   []stack.NetworkProtocolFactory{ipv4.NewProtocol, ipv6.NewProtocol},
			TransportProtocols: []stack.TransportProtocolFactory{tcp.NewProtocol, udp.NewProtocol},
		}),
	}
	app.ctx, app.stop = context.WithCancel(context.Background())
	t.Cleanup(app.Close)
	if err := app.ip.CreateNIC(1, app.link); err != nil {
		t.Fatal(err)
	}
	for _, addr := range []string{"10.22.0.10", "fd02::10"} {
		ip := netip.MustParseAddr(addr)
		proto := tcpip.NetworkProtocolNumber(ipv4.ProtocolNumber)
		if ip.Is6() {
			proto = ipv6.ProtocolNumber
		}
		if err := app.ip.AddProtocolAddress(1, tcpip.ProtocolAddress{Protocol: proto, AddressWithPrefix: tcpip.AddrFromSlice(ip.AsSlice()).WithPrefix()}, stack.AddressProperties{}); err != nil {
			t.Fatal(err)
		}
	}
	app.ip.SetRouteTable([]tcpip.Route{{Destination: header.IPv4EmptySubnet, NIC: 1}, {Destination: header.IPv6EmptySubnet, NIC: 1}})
	app.packets.Go(app.read)
	app.packets.Go(app.write)
	return vpn, app.ip
}

func TestForwarding(t *testing.T) {
	for _, test := range []struct{ proto, src, dst string }{
		{"tcp", "10.22.0.10", "203.0.113.13:443"},
		{"udp", "10.22.0.10", "203.0.113.14:53"},
		{"tcp", "fd02::10", "[2001:db8::23]:443"},
		{"udp", "fd02::10", "[2001:db8::24]:53"},
	} {
		t.Run(test.proto+"-"+test.src, func(t *testing.T) {
			ctx, cancel := context.WithTimeout(t.Context(), 4*time.Second)
			defer cancel()
			var calls atomic.Int32
			vpn, app := fixture(t, func(ctx context.Context, proto string, src, dst netip.AddrPort, _ *Client) (net.Conn, error) {
				calls.Add(1)
				if proto != test.proto || src.Addr().String() != test.src || src.Port() == 0 || dst.String() != test.dst {
					t.Errorf("unexpected tuple %s %s %s", proto, src, dst)
					return nil, errors.New("tuple")
				}
				client, echo := net.Pipe()
				go func() {
					defer echo.Close()
					buf := make([]byte, 65535)
					for {
						n, err := echo.Read(buf)
						if err != nil {
							return
						}
						if _, err := echo.Write(buf[:n]); err != nil {
							return
						}
					}
				}()
				return client, nil
			})
			to := netip.MustParseAddrPort(test.dst)
			remote := tcpip.FullAddress{NIC: 1, Addr: tcpip.AddrFromSlice(to.Addr().AsSlice()), Port: to.Port()}
			proto := tcpip.NetworkProtocolNumber(ipv4.ProtocolNumber)
			if to.Addr().Is6() {
				proto = ipv6.ProtocolNumber
			}
			var c net.Conn
			var err error
			if test.proto == "tcp" {
				c, err = gonet.DialContextTCP(ctx, app, remote, proto)
			} else {
				c, err = gonet.DialUDP(app, nil, &remote, proto)
			}
			if err != nil {
				t.Fatal(err)
			}
			defer c.Close()
			deadline, _ := ctx.Deadline()
			c.SetDeadline(deadline)
			for _, size := range []int{8, 4096, 300} {
				data := bytes.Repeat([]byte{byte(size + 7)}, size)
				if _, err := c.Write(data); err != nil {
					t.Fatal(err)
				}
				got := make([]byte, size)
				var n int
				if test.proto == "tcp" {
					n, err = io.ReadFull(c, got)
				} else {
					n, err = c.Read(got)
				}
				if err != nil || n != size || !bytes.Equal(data, got) {
					t.Fatalf("echo size %d got %d, %v", size, n, err)
				}
			}
			vpn.Close()
			if calls.Load() != 1 {
				t.Fatalf("expected one policy decision, got %d", calls.Load())
			}
		})
	}
}

func TestPolicyRejectionBeforeHandshake(t *testing.T) {
	allowDecision := make(chan struct{})
	started := make(chan struct{}, 1)
	ctx, cancel := context.WithTimeout(t.Context(), time.Second)
	defer cancel()
	_, app := fixture(t, func(ctx context.Context, _ string, _, _ netip.AddrPort, _ *Client) (net.Conn, error) {
		started <- struct{}{}
		select {
		case <-ctx.Done():
			return nil, ctx.Err()
		case <-allowDecision:
			return nil, errors.New("blocked")
		}
	})
	result := make(chan error, 1)
	go func() {
		addr := tcpip.FullAddress{NIC: 1, Addr: tcpip.AddrFrom4([4]byte{203, 0, 113, 1}), Port: 443}
		c, err := gonet.DialContextTCP(ctx, app, addr, ipv4.ProtocolNumber)
		if err == nil {
			c.Close()
		}
		result <- err
	}()
	select {
	case <-ctx.Done():
		t.Fatal("policy did not run")
	case <-started:
	}
	close(allowDecision)
	select {
	case <-ctx.Done():
		t.Fatal("SYN was not rejected")
	case err := <-result:
		if err == nil {
			t.Fatal("connection accepted despite a deny decision")
		}
	}
}

func TestPendingDialCancellation(t *testing.T) {
	started := make(chan struct{})
	vpn, app := fixture(t, func(ctx context.Context, _ string, _, _ netip.AddrPort, _ *Client) (net.Conn, error) {
		close(started)
		<-ctx.Done()
		return nil, ctx.Err()
	})
	addr := tcpip.FullAddress{NIC: 1, Addr: tcpip.AddrFrom4([4]byte{203, 0, 113, 1}), Port: 443}
	c, err := gonet.DialUDP(app, nil, &addr, ipv4.ProtocolNumber)
	if err != nil {
		t.Fatal(err)
	}
	defer c.Close()
	if _, err := c.Write([]byte("payload")); err != nil {
		t.Fatal(err)
	}
	select {
	case <-started:
	case <-time.After(time.Second):
		t.Fatal("dial did not start")
	}
	stopped := make(chan struct{})
	go func() { vpn.Close(); close(stopped) }()
	select {
	case <-stopped:
	case <-time.After(time.Second):
		t.Fatal("pending dial kept VPN open")
	}
}

func TestStopDuringTCPHandshake(t *testing.T) {
	started := make(chan struct{})
	proceed := make(chan struct{})
	client, peer := net.Pipe()
	defer peer.Close()
	vpn, app := fixture(t, func(ctx context.Context, _ string, _, _ netip.AddrPort, _ *Client) (net.Conn, error) {
		close(started)
		select {
		case <-proceed:
			return client, nil
		case <-ctx.Done():
			return nil, ctx.Err()
		}
	})
	ctx, cancel := context.WithCancel(t.Context())
	defer cancel()
	go func() {
		addr := tcpip.FullAddress{NIC: 1, Addr: tcpip.AddrFrom4([4]byte{203, 0, 113, 1}), Port: 443}
		if conn, err := gonet.DialContextTCP(ctx, app, addr, ipv4.ProtocolNumber); err == nil {
			conn.Close()
		}
	}()
	select {
	case <-started:
	case <-time.After(time.Second):
		t.Fatal("dial did not start")
	}
	// The app sent a SYN but disappeared before it could acknowledge the reply.
	if err := app.RemoveNIC(1); err != nil {
		t.Fatal(err)
	}
	close(proceed)
	until := time.Now().Add(time.Second)
	for len(vpn.ip.RegisteredEndpoints()) == 0 {
		if time.Now().After(until) {
			t.Fatal("handshake did not start")
		}
		time.Sleep(time.Millisecond)
	}
	stopped := make(chan struct{})
	go func() { vpn.Close(); close(stopped) }()
	select {
	case <-stopped:
	case <-time.After(time.Second):
		t.Fatal("stop waited for TCP handshake timeout")
	}
	peer.SetReadDeadline(time.Now().Add(time.Second))
	if _, err := peer.Read(make([]byte, 1)); !errors.Is(err, io.EOF) {
		t.Fatal("upstream connection did not close")
	}
}

type halfCloseProbe struct {
	net.Conn
	closed chan struct{}
}

func (c halfCloseProbe) CloseWrite() error {
	close(c.closed)
	return nil
}

func TestRelayInspectedPrefix(t *testing.T) {
	for _, network := range []string{"tcp", "udp"} {
		t.Run(network, func(t *testing.T) {
			ctx, cancel := context.WithTimeout(t.Context(), 4*time.Second)
			defer cancel()
			until, _ := ctx.Deadline()
			upstream, peer := net.Pipe()
			defer peer.Close()
			defer upstream.Close()
			peer.SetDeadline(until)
			closed := make(chan struct{})
			prefix := [][]byte{[]byte("first"), []byte("second")}
			if network == "udp" {
				prefix = [][]byte{prefix[0], nil, prefix[1]}
			}
			read := func(c net.Conn, want []byte) error {
				buf := make([]byte, len(want)+1)
				var n int
				var err error
				if network == "tcp" {
					n, err = io.ReadFull(c, buf[:len(want)])
				} else {
					n, err = c.Read(buf)
				}
				if err != nil {
					return err
				}
				if !bytes.Equal(buf[:n], want) {
					return errors.New("unexpected chunk or packet length")
				}
				return nil
			}
			_, app := fixture(t, func(_ context.Context, _ string, _, _ netip.AddrPort, client *Client) (net.Conn, error) {
				local := client.Accept()
				if local == nil || local != client.Accept() {
					return nil, errors.New("missing or duplicate endpoint")
				}
				local.SetDeadline(until)
				for _, data := range prefix {
					if err := read(local, data); err != nil {
						return nil, err
					}
					client.Initial = append(client.Initial, bytes.Clone(data))
				}
				// The relay has its own lifetime after the inspection.
				local.SetDeadline(time.Now().Add(-time.Second))
				return halfCloseProbe{upstream, closed}, nil
			})
			addr := tcpip.FullAddress{NIC: 1, Addr: tcpip.AddrFrom4([4]byte{203, 0, 113, 1}), Port: 443}
			var c net.Conn
			var err error
			if network == "tcp" {
				c, err = gonet.DialContextTCP(ctx, app, addr, ipv4.ProtocolNumber)
			} else {
				c, err = gonet.DialUDP(app, nil, &addr, ipv4.ProtocolNumber)
			}
			if err != nil {
				t.Fatal(err)
			}
			defer c.Close()
			c.SetDeadline(until)
			data := append(prefix, []byte("remaining"))
			for _, part := range data {
				if n, err := c.Write(part); n != len(part) || err != nil {
					t.Fatal("application write", err)
				}
			}
			if tcpConn, ok := c.(*gonet.TCPConn); ok {
				if err := tcpConn.CloseWrite(); err != nil {
					t.Fatal(err)
				}
			}
			for _, part := range data {
				if err := read(peer, part); err != nil {
					t.Fatal("upstream read", err)
				}
			}
			if network == "tcp" {
				select {
				case <-closed:
				case <-ctx.Done():
					t.Fatal("TCP half-close did not reach peer")
				}
			}
			if _, err := peer.Write([]byte("reply")); err != nil {
				t.Fatal(err)
			}
			if err := read(c, []byte("reply")); err != nil {
				t.Fatal("application read", err)
			}
		})
	}
}

func TestRejectAfterTCPInspection(t *testing.T) {
	ctx, cancel := context.WithTimeout(t.Context(), 3*time.Second)
	defer cancel()
	upstream, peer := net.Pipe()
	defer peer.Close()
	defer upstream.Close()
	_, app := fixture(t, func(_ context.Context, _ string, _, _ netip.AddrPort, client *Client) (net.Conn, error) {
		local := client.Accept()
		if local == nil {
			return nil, errors.New("handshake failed")
		}
		client.Initial = [][]byte{make([]byte, 1)}
		if _, err := local.Read(client.Initial[0]); err != nil {
			return nil, err
		}
		return upstream, errors.New("blocked")
	})
	addr := tcpip.FullAddress{NIC: 1, Addr: tcpip.AddrFrom4([4]byte{203, 0, 113, 1}), Port: 443}
	c, err := gonet.DialContextTCP(ctx, app, addr, ipv4.ProtocolNumber)
	if err != nil {
		t.Fatal(err)
	}
	defer c.Close()
	until, _ := ctx.Deadline()
	c.SetDeadline(until)
	peer.SetDeadline(until)
	if _, err := c.Write([]byte{1}); err != nil {
		t.Fatal(err)
	}
	for _, end := range []net.Conn{peer, c} {
		if n, err := end.Read(make([]byte, 1)); n != 0 || !errors.Is(err, io.EOF) {
			t.Fatal("rejected endpoint stayed open or forwarded data", err)
		}
	}
}

func TestCancelPendingInspection(t *testing.T) {
	started := make(chan struct{})
	vpn, app := fixture(t, func(_ context.Context, _ string, _, _ netip.AddrPort, client *Client) (net.Conn, error) {
		local := client.Accept()
		if local == nil {
			return nil, errors.New("handshake failed")
		}
		close(started)
		_, err := local.Read(make([]byte, 1))
		return nil, err
	})
	ctx, cancel := context.WithTimeout(t.Context(), 3*time.Second)
	defer cancel()
	addr := tcpip.FullAddress{NIC: 1, Addr: tcpip.AddrFrom4([4]byte{203, 0, 113, 1}), Port: 443}
	c, err := gonet.DialContextTCP(ctx, app, addr, ipv4.ProtocolNumber)
	if err != nil {
		t.Fatal(err)
	}
	defer c.Close()
	select {
	case <-started:
	case <-ctx.Done():
		t.Fatal("inspection did not start")
	}
	stopped := make(chan struct{})
	go func() { vpn.Close(); close(stopped) }()
	select {
	case <-stopped:
	case <-ctx.Done():
		t.Fatal("inspection kept VPN open")
	}
}
