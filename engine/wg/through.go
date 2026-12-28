package wg

import (
	"context"
	"errors"
	"io"
	"net"
	"net/netip"
	"sync/atomic"

	"golang.zx2c4.com/wireguard/conn"
	"golang.zx2c4.com/wireguard/device"
	"gvisor.dev/gvisor/pkg/tcpip"
	"gvisor.dev/gvisor/pkg/tcpip/adapters/gonet"
	"gvisor.dev/gvisor/pkg/tcpip/header"
	"gvisor.dev/gvisor/pkg/tcpip/network/ipv4"
	"gvisor.dev/gvisor/pkg/tcpip/network/ipv6"
)

// NewThrough sends all WireGuard traffic through parent. The caller must supply
// a resolver that uses the parent tunnel for any peer hostnames. ctx governs
// setup only. Closing parent also closes its descendants.
func NewThrough(ctx context.Context, c Config, parent *Tunnel, lookup func(context.Context, string) ([]netip.Addr, error)) (*Tunnel, error) {
	if parent == nil || parent.ctx.Err() != nil {
		return nil, net.ErrClosed
	}
	ctx, cancel := context.WithCancel(ctx)
	defer cancel()
	defer context.AfterFunc(parent.ctx, cancel)()
	child, err := newTunnel(ctx, c, parent, lookup)
	if err != nil {
		return nil, err
	}
	if err := ctx.Err(); err != nil {
		child.Close()
		return nil, err
	}
	if child.ctx.Err() != nil {
		child.Close()
		return nil, net.ErrClosed
	}
	context.AfterFunc(child.ctx, child.Close)
	return child, nil
}

func nestedMTU(parent *Tunnel, c Config) int {
	ipHeader := header.IPv4MinimumSize
	if parent.v6 {
		ipHeader = header.IPv6MinimumSize
	}
	// Keep the inner packets small enough for the outer link. When IPv6
	// needs its minimum MTU, the parent stack can fragment the UDP envelope.
	minimum := 576
	if c.hasFamily(true) {
		minimum = header.IPv6MinimumMTU
	}
	return max(minimum, min(c.MTU, parent.mtu-ipHeader-header.UDPMinimumSize-device.MessageTransportSize))
}

// tunnelBind provides wireguard-go a UDP port in the previous hop's private
// stack. It has no OS socket. A handshake cookie reply can race with Close.
type tunnelBind struct {
	parent *Tunnel
	socket atomic.Pointer[gonet.UDPConn]
}

func (b *tunnelBind) BatchSize() int       { return 1 }
func (b *tunnelBind) SetMark(uint32) error { return nil }

func (b *tunnelBind) ParseEndpoint(raw string) (conn.Endpoint, error) {
	dst, err := netip.ParseAddrPort(raw)
	if err != nil || dst.Port() == 0 || !b.parent.Allows(dst.Addr()) {
		return nil, errHopRoute
	}
	return &conn.StdNetEndpoint{AddrPort: dst}, nil
}

func (b *tunnelBind) Open(port uint16) ([]conn.ReceiveFunc, uint16, error) {
	if b.socket.Load() != nil {
		return nil, 0, conn.ErrBindAlreadyOpen
	}
	b.parent.dials.RLock()
	defer b.parent.dials.RUnlock()
	if b.parent.ctx.Err() != nil {
		return nil, 0, net.ErrClosed
	}
	// A wildcard IPv6 endpoint in gVisor also accepts IPv4 on the same port.
	proto := tcpip.NetworkProtocolNumber(ipv4.ProtocolNumber)
	if b.parent.v6 {
		proto = ipv6.ProtocolNumber
	}
	socket, err := gonet.DialUDP(b.parent.ip, &tcpip.FullAddress{NIC: 1, Port: port}, nil, proto)
	if err != nil {
		return nil, 0, errors.New("cannot bind WireGuard port on the previous hop")
	}
	b.socket.Store(socket)
	receive := func(packets [][]byte, sizes []int, endpoints []conn.Endpoint) (int, error) {
		n, from, err := socket.ReadFrom(packets[0])
		if errors.Is(err, io.EOF) || b.parent.ctx.Err() != nil {
			return 0, net.ErrClosed
		}
		if err != nil {
			return 0, err
		}
		addr := from.(*net.UDPAddr).AddrPort()
		sizes[0] = n
		endpoints[0] = &conn.StdNetEndpoint{AddrPort: netip.AddrPortFrom(addr.Addr().Unmap(), addr.Port())}
		return 1, nil
	}
	return []conn.ReceiveFunc{receive}, uint16(socket.LocalAddr().(*net.UDPAddr).Port), nil
}

func (b *tunnelBind) Send(bufs [][]byte, ep conn.Endpoint) error {
	socket := b.socket.Load()
	if socket == nil || b.parent.ctx.Err() != nil {
		return net.ErrClosed
	}
	dst, ok := ep.(*conn.StdNetEndpoint)
	if !ok {
		return conn.ErrWrongEndpointType
	}
	// A peer may have roamed since ParseEndpoint.
	if !b.parent.Allows(dst.Addr()) || dst.Port() == 0 {
		return errHopRoute
	}
	addr := net.UDPAddrFromAddrPort(dst.AddrPort)
	for _, buf := range bufs {
		if _, err := socket.WriteTo(buf, addr); err != nil {
			return err
		}
	}
	return nil
}

func (b *tunnelBind) Close() error {
	if socket := b.socket.Swap(nil); socket != nil {
		return socket.Close()
	}
	return nil
}
