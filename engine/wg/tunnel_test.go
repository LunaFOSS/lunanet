package wg

import (
	"bytes"
	"context"
	"crypto/ecdh"
	"crypto/rand"
	"encoding/base64"
	"errors"
	"fmt"
	"io"
	"net"
	"net/netip"
	"os"
	"slices"
	"strings"
	"testing"
	"time"

	"lunanet/flow"

	"golang.org/x/sys/unix"
	"gvisor.dev/gvisor/pkg/tcpip"
	"gvisor.dev/gvisor/pkg/tcpip/adapters/gonet"
	"gvisor.dev/gvisor/pkg/tcpip/header"
	"gvisor.dev/gvisor/pkg/tcpip/network/ipv4"
	"gvisor.dev/gvisor/pkg/tcpip/network/ipv6"
)

func keyPair(t testing.TB) (string, string) {
	t.Helper()
	k, err := ecdh.X25519().GenerateKey(rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	return base64.StdEncoding.EncodeToString(k.Bytes()), base64.StdEncoding.EncodeToString(k.PublicKey().Bytes())
}

func TestImport(t *testing.T) {
	private, _ := keyPair(t)
	_, peer1 := keyPair(t)
	_, peer2 := keyPair(t)
	raw := fmt.Sprintf("\ufeff[Interface]\r\nPrivateKey=%s\r\n", private) + fmt.Sprintf(`Address=10.10.0.2/24, fd00::2/64
DNS=10.10.0.1, corp.example # search domain
DNS=fd00::1
MTU=1400
[Peer]
PublicKey=%s
Endpoint=server.example:123
AllowedIPs=10.10.0.0/24
AllowedIPs=fd00::/64
PersistentKeepalive=off
[Peer]
PublicKey=%s
Endpoint=[2001:db8::9]:23
AllowedIPs=0.0.0.0/0,::/0
`, peer1, peer2)
	c, err := Parse(raw)
	if err != nil {
		t.Fatal(err)
	}
	if !slices.Equal(c.Addresses, []string{"10.10.0.2/24", "fd00::2/64"}) ||
		!slices.Equal(c.DNS, []string{"10.10.0.1", "fd00::1"}) {
		t.Fatal("address or DNS mismatch")
	}
	if c.MTU != 1400 || len(c.Peers) != 2 || c.Peers[0].keepalive != 0 || c.Peers[1].keepalive != 25 ||
		!slices.Equal(c.Peers[0].AllowedIPs, []string{"10.10.0.0/24", "fd00::/64"}) {
		t.Fatal("peer settings mismatch")
	}
	for _, tc := range []struct{ name, from, to string }{
		{"invalid key", private, "bogus-" + private},
		{"zero key", private, base64.StdEncoding.EncodeToString(make([]byte, 32))},
		{"duplicate peer", peer2, peer1},
		{"shell hook", "[Peer]", "PostUp=echo unexpected\n[Peer]"},
		{"duplicate MTU", "MTU=1400", "MTU=1400\nMTU=1300"},
		{"invalid prefix", "fd00::/64", "fd00::/129"},
		{"conflicting routes", "0.0.0.0/0", "10.10.0.0/24"},
		{"extra line", "server.example", "server.example\nextra"},
		{"unspecified endpoint", "server.example", "0.0.0.0"},
		{"scoped endpoint", "2001:db8::9", "fe80::1%wlan0"},
		{"multicast endpoint", "2001:db8::9", "ff02::1"},
		{"invalid hostname", "server.example", "-server.example"},
		{"missing port", ":123", ""},
		{"zero port", ":123", ":0"},
		{"overflow port", ":123", ":65536"},
		{"invalid resolver", "10.10.0.1,", "999.333.221.1,"},
		{"invalid search domain", "corp.example", "corp..example"},
		{"missing interface", "[Interface]", ""},
	} {
		_, err := Parse(strings.Replace(raw, tc.from, tc.to, 1))
		if err == nil {
			t.Errorf("accepted %s", tc.name)
		} else if strings.Contains(err.Error(), private) {
			t.Errorf("included private key in error for %s", tc.name)
		}
	}
}

func testDevice(t testing.TB, raw string) *Tunnel {
	t.Helper()
	config, err := Parse(raw)
	if err != nil {
		t.Fatal(err)
	}
	tunnel, err := New(t.Context(), config)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(tunnel.Close)
	return tunnel
}

func testPair(t testing.TB) (client, server *Tunnel) {
	t.Helper()
	a, A := keyPair(t)
	b, B := keyPair(t)
	psk, _ := keyPair(t)
	config := `[Interface]
PrivateKey=%s
Address=10.81.0.%[2]d,fd00::%[2]d
[Peer]
PublicKey=%s
PresharedKey=%s
AllowedIPs=10.81.0.%[5]d/32,fd00::%[5]d/128
Endpoint=127.0.0.1:%s
`
	server = testDevice(t, fmt.Sprintf(config, b, 2, A, psk, 1, "1")+"PersistentKeepalive=off\n")
	var buf bytes.Buffer
	if err := server.device.IpcGetOperation(&buf); err != nil {
		t.Fatal("cannot read test socket")
	}
	_, rest, ok := bytes.Cut(buf.Bytes(), []byte("listen_port="))
	if !ok {
		t.Fatal("missing test port")
	}
	port, _, _ := bytes.Cut(rest, []byte("\n"))
	_, offline := keyPair(t)
	client = testDevice(t, fmt.Sprintf(config, a, 1, B, psk, 2, string(port))+
		"AllowedIPs=10.90.0.0/16\n[Peer]\nPublicKey="+offline+
		"\nEndpoint=[0:0:0:0:0:0:0:1]:1\nAllowedIPs=10.90.1.0/24\n")
	if !slices.Equal(client.Endpoints(), []string{"127.0.0.1:" + string(port), "[::1]:1"}) {
		t.Fatal("startup endpoints must use resolved numeric addresses in peer order")
	}
	return client, server
}

func testTCP(t testing.TB, ctx context.Context, a, b *Tunnel) (net.Conn, net.Conn) {
	t.Helper()
	addr := tcpip.FullAddress{NIC: 1, Port: 80, Addr: tcpip.AddrFrom4([4]byte{10, 81, 0, 2})}
	socket, err := gonet.ListenTCP(b.ip, addr, ipv4.ProtocolNumber)
	if err != nil {
		t.Fatal(err)
	}
	defer socket.Close()
	out, err := a.Dial(ctx, "tcp", "10.81.0.2:80")
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { out.Close() })
	in, err := socket.Accept()
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { in.Close() })
	deadline, _ := ctx.Deadline()
	in.SetDeadline(deadline)
	out.SetDeadline(deadline)
	return out, in
}

// Two separate WireGuard pairs bind loopback UDP sockets but have identical inner addresses.
func TestSimultaneousWireGuard(t *testing.T) {
	a, b := testPair(t)
	c, d := testPair(t)
	ctx, cancel := context.WithTimeout(t.Context(), 8*time.Second)
	defer cancel()
	deadline, _ := ctx.Deadline()
	out, in := testTCP(t, ctx, a, b)
	if _, err := out.Write([]byte("hello")); err != nil {
		t.Fatal(err)
	}
	buf := make([]byte, 5)
	if _, err := io.ReadFull(in, buf); err != nil || string(buf) != "hello" {
		t.Fatal("TCP", err)
	}
	if last, endpoint := a.PeerHandshake(netip.MustParseAddr("10.90.0.1")); a.LastHandshake().IsZero() || last.IsZero() || !endpoint.IsLoopback() {
		t.Fatal("missing handshake")
	}
	for _, ip := range []string{"10.90.1.1", "10.91.0.1"} {
		if last, _ := a.PeerHandshake(netip.MustParseAddr(ip)); !last.IsZero() {
			t.Fatal("used another peer's handshake", ip)
		}
	}
	udpOut, err := c.Dial(ctx, "udp", "[fd00::2]:53")
	if err != nil {
		t.Fatal(err)
	}
	defer udpOut.Close()
	target := tcpip.FullAddress{NIC: 1, Port: 53, Addr: tcpip.AddrFrom16(netip.MustParseAddr("fd00::2").As16())}
	udpIn, err := gonet.DialUDP(d.ip, &target, nil, ipv6.ProtocolNumber)
	if err != nil {
		t.Fatal(err)
	}
	defer udpIn.Close()
	udpIn.SetDeadline(deadline)
	udpOut.SetDeadline(deadline)
	a.Close()
	if last, _ := a.PeerHandshake(netip.MustParseAddr("10.81.0.2")); !last.IsZero() {
		t.Fatal("closed tunnel is still ready")
	}
	if _, err := a.Dial(ctx, "udp", "10.81.0.2:53"); !errors.Is(err, net.ErrClosed) {
		t.Fatal("closed device", err)
	}
	if _, err := udpOut.Write([]byte("query")); err != nil {
		t.Fatal(err)
	}
	n, src, err := udpIn.ReadFrom(buf)
	if err != nil || n != 5 || string(buf) != "query" {
		t.Fatal("UDP", err)
	}
	if _, err := udpIn.WriteTo([]byte("reply"), src); err != nil {
		t.Fatal(err)
	}
	if n, err := udpOut.Read(buf); err != nil || n != 5 || string(buf) != "reply" {
		t.Fatal("UDP reply", err)
	}
	for _, forbidden := range []string{"10.81.0.3:80", "[fd00::3]:80", "[::ffff:10.81.0.2]:80", "example.com:53", "127.0.0.1:53"} {
		if _, err := c.Dial(ctx, "udp", forbidden); err == nil {
			t.Fatal("forbidden destination", forbidden)
		}
	}
}

func TestTunThroughWireGuard(t *testing.T) {
	client, server := testPair(t)
	src := tcpip.AddrFrom4([4]byte{10, 10, 0, 2})
	dst := tcpip.AddrFrom4([4]byte{10, 81, 0, 2})
	resolver, err := gonet.DialUDP(server.ip, &tcpip.FullAddress{NIC: 1, Addr: dst, Port: 53}, nil, ipv4.ProtocolNumber)
	if err != nil {
		t.Fatal(err)
	}
	defer resolver.Close()
	fds, err := unix.Socketpair(unix.AF_UNIX, unix.SOCK_DGRAM|unix.SOCK_NONBLOCK, 0)
	if err != nil {
		t.Fatal(err)
	}
	app := os.NewFile(uintptr(fds[1]), "application")
	defer app.Close()
	router, err := flow.Start(fds[0], 1280, func(ctx context.Context, network string, from, to netip.AddrPort, _ *flow.Client) (net.Conn, error) {
		if from.String() != "10.10.0.2:49152" {
			return nil, errors.New("unexpected client")
		}
		return client.Dial(ctx, network, to.String())
	}, nil)
	if err != nil {
		t.Fatal(err)
	}
	defer router.Close()
	until := time.Now().Add(5 * time.Second)
	app.SetDeadline(until)
	resolver.SetDeadline(until)
	query := make([]byte, 33)
	ip := header.IPv4(query)
	ip.Encode(&header.IPv4Fields{TotalLength: uint16(len(query)), TTL: 64, Protocol: 17, SrcAddr: src, DstAddr: dst})
	ip.SetChecksum(^ip.CalculateChecksum())
	header.UDP(query[20:]).Encode(&header.UDPFields{SrcPort: 49152, DstPort: 53, Length: 13})
	copy(query[28:], "query")
	if _, err := app.Write(query); err != nil {
		t.Fatal(err)
	}
	buf := make([]byte, 1280)
	n, via, err := resolver.ReadFrom(buf)
	if err != nil || string(buf[:n]) != "query" || !via.(*net.UDPAddr).IP.Equal(net.IPv4(10, 81, 0, 1)) {
		t.Fatal("tunnel source", via, err)
	}
	if _, err := resolver.WriteTo([]byte("reply"), via); err != nil {
		t.Fatal(err)
	}
	n, err = app.Read(buf)
	if err != nil || n != 33 || string(buf[28:n]) != "reply" {
		t.Fatal("response", err)
	}
	reply := header.IPv4(buf[:n])
	udp := header.UDP(reply.Payload())
	if reply.SourceAddress() != dst || reply.DestinationAddress() != src || udp.SourcePort() != 53 || udp.DestinationPort() != 49152 {
		t.Fatal("wrong reply tuple")
	}
}
