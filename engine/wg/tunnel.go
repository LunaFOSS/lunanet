package wg

import (
	"bytes"
	"context"
	"encoding/hex"
	"errors"
	"fmt"
	"net"
	"net/netip"
	"strconv"
	"sync"
	"time"

	"golang.zx2c4.com/wireguard/conn"
	"golang.zx2c4.com/wireguard/device"
	"gvisor.dev/gvisor/pkg/tcpip"
	"gvisor.dev/gvisor/pkg/tcpip/adapters/gonet"
	"gvisor.dev/gvisor/pkg/tcpip/header"
	"gvisor.dev/gvisor/pkg/tcpip/network/ipv4"
	"gvisor.dev/gvisor/pkg/tcpip/network/ipv6"
	"gvisor.dev/gvisor/pkg/tcpip/stack"
	"gvisor.dev/gvisor/pkg/tcpip/transport/tcp"
	"gvisor.dev/gvisor/pkg/tcpip/transport/udp"
)

type Tunnel struct {
	device    *device.Device
	ip        *stack.Stack
	allowed   []route
	endpoints []string
	mtu       int
	v4, v6    bool
	ctx       context.Context
	stop      context.CancelFunc
	dials     sync.RWMutex
	once      sync.Once
}

type route struct {
	netip.Prefix
	key string
}

func New(ctx context.Context, c Config) (*Tunnel, error) {
	return newTunnel(ctx, c, nil, func(ctx context.Context, host string) ([]netip.Addr, error) {
		return net.DefaultResolver.LookupNetIP(ctx, "ip", host)
	})
}

type endpointLookup func(context.Context, string) ([]netip.Addr, error)

func newTunnel(ctx context.Context, c Config, parent *Tunnel, lookup endpointLookup) (*Tunnel, error) {
	if len(c.Addresses) == 0 || len(c.Peers) == 0 || c.private == [32]byte{} || c.MTU < 576 || c.MTU > 9000 {
		return nil, errors.New("invalid WireGuard configuration")
	}
	t := &Tunnel{mtu: c.MTU}
	var setup bytes.Buffer
	defer func() { clear(setup.Bytes()) }()
	fmt.Fprintf(&setup, "private_key=%x\nlisten_port=%d\n", c.private, c.port)
	for _, peer := range c.Peers {
		endpoint, err := resolveEndpoint(ctx, peer.Endpoint, parent, lookup)
		if err != nil {
			return nil, err
		}
		address := endpoint.String()
		t.endpoints = append(t.endpoints, address)
		fmt.Fprintf(&setup, "public_key=%x\nendpoint=%s\npersistent_keepalive_interval=%d\n", peer.public, address, peer.keepalive)
		if peer.preshared != [32]byte{} {
			fmt.Fprintf(&setup, "preshared_key=%x\n", peer.preshared)
		}
		key := hex.EncodeToString(peer.public[:])
		for _, raw := range peer.AllowedIPs {
			prefix, err := netip.ParsePrefix(raw)
			if err != nil {
				return nil, errors.New("invalid WireGuard route")
			}
			t.allowed = append(t.allowed, route{prefix, key})
			fmt.Fprintf(&setup, "allowed_ip=%s\n", prefix)
		}
	}
	if err := ctx.Err(); err != nil {
		return nil, err
	}
	var bind conn.Bind
	if parent == nil {
		bind = conn.NewDefaultBind()
		t.ctx, t.stop = context.WithCancel(context.Background())
	} else {
		bind = &tunnelBind{parent: parent}
		t.mtu = nestedMTU(parent, c)
		t.ctx, t.stop = context.WithCancel(parent.ctx)
	}
	link := newLink(t.mtu)
	t.ip = stack.New(stack.Options{
		NetworkProtocols:   []stack.NetworkProtocolFactory{ipv4.NewProtocol, ipv6.NewProtocol},
		TransportProtocols: []stack.TransportProtocolFactory{tcp.NewProtocol, udp.NewProtocol},
	})
	if err := t.configure(link, c.Addresses); err != nil {
		t.Close()
		return nil, err
	}
	t.device = device.NewDevice(link, bind, device.NewLogger(device.LogLevelSilent, ""))
	if t.device.IpcSetOperation(bytes.NewReader(setup.Bytes())) != nil || t.device.Up() != nil {
		t.Close()
		return nil, errors.New("WireGuard device setup failed")
	}
	for _, peer := range c.Peers {
		p := t.device.LookupPeer(peer.public)
		if p == nil {
			t.Close()
			return nil, errors.New("invalid WireGuard peer")
		}
		if peer.keepalive == 0 {
			p.SendKeepalive()
		}
	}
	return t, nil
}

// Endpoints shares the immutable startup addresses in peer order. A peer
// can roam after the tunnel starts.
func (t *Tunnel) Endpoints() []string {
	return t.endpoints
}

func resolveEndpoint(ctx context.Context, endpoint string, parent *Tunnel, lookup endpointLookup) (netip.AddrPort, error) {
	if err := ctx.Err(); err != nil {
		return netip.AddrPort{}, err
	}
	host, port, ok := splitEndpoint(endpoint)
	if !ok {
		return netip.AddrPort{}, errors.New("invalid WireGuard endpoint")
	}
	if ip, err := netip.ParseAddr(host); err == nil {
		if parent != nil && !parent.Allows(ip) {
			return netip.AddrPort{}, errHopRoute
		}
		return netip.AddrPortFrom(ip, port), nil
	}
	if lookup == nil {
		return netip.AddrPort{}, errors.New("missing WireGuard endpoint resolver")
	}
	addrs, err := lookup(ctx, host)
	if ctx.Err() != nil {
		return netip.AddrPort{}, ctx.Err()
	}
	if err == nil {
		for _, ip := range addrs {
			if ip = ip.Unmap(); usable(ip) && (parent == nil || parent.Allows(ip)) {
				return netip.AddrPortFrom(ip, port), nil
			}
		}
	}
	return netip.AddrPort{}, errors.New("cannot resolve WireGuard endpoint")
}

func (t *Tunnel) configure(link *link, addresses []string) error {
	sack := tcpip.TCPSACKEnabled(true)
	if t.ip.SetTransportProtocolOption(tcp.ProtocolNumber, &sack) != nil || t.ip.CreateNIC(1, link.ep) != nil {
		return errors.New("cannot create WireGuard interface")
	}
	for _, raw := range addresses {
		prefix, err := netip.ParsePrefix(raw)
		if err != nil || !usable(prefix.Addr()) {
			return errors.New("invalid WireGuard address")
		}
		ip := prefix.Addr()
		addr := tcpip.ProtocolAddress{AddressWithPrefix: tcpip.AddrFromSlice(ip.AsSlice()).WithPrefix()}
		if ip.Is4() {
			t.v4 = true
			addr.Protocol = ipv4.ProtocolNumber
		} else {
			t.v6 = true
			addr.Protocol = ipv6.ProtocolNumber
		}
		if t.ip.AddProtocolAddress(1, addr, stack.AddressProperties{}) != nil {
			return errors.New("cannot add WireGuard address")
		}
	}
	if t.v4 {
		t.ip.AddRoute(tcpip.Route{Destination: header.IPv4EmptySubnet, NIC: 1})
	}
	if t.v6 {
		t.ip.AddRoute(tcpip.Route{Destination: header.IPv6EmptySubnet, NIC: 1})
	}
	return nil
}

func (t *Tunnel) peerFor(addr netip.Addr) string {
	if !usable(addr) || addr.Is4() && !t.v4 || addr.Is6() && !t.v6 {
		return ""
	}
	var best route
	for _, prefix := range t.allowed {
		if prefix.Bits() > best.Bits() && prefix.Contains(addr) {
			best = prefix
		}
	}
	return best.key
}

func (t *Tunnel) Allows(addr netip.Addr) bool {
	return t.peerFor(addr) != ""
}

func (t *Tunnel) Dial(ctx context.Context, network, address string) (net.Conn, error) {
	t.dials.RLock()
	defer t.dials.RUnlock()
	if t.ctx.Err() != nil {
		return nil, net.ErrClosed
	}
	if ctx.Err() != nil {
		return nil, ctx.Err()
	}
	dst, err := netip.ParseAddrPort(address)
	if err != nil || dst.Port() == 0 || !t.Allows(dst.Addr()) {
		return nil, errors.New("outside WireGuard routes")
	}
	addr := tcpip.FullAddress{NIC: 1, Addr: tcpip.AddrFromSlice(dst.Addr().AsSlice()), Port: dst.Port()}
	proto := tcpip.NetworkProtocolNumber(ipv4.ProtocolNumber)
	if dst.Addr().Is6() {
		proto = ipv6.ProtocolNumber
	}
	switch network {
	case "tcp":
		dialCtx, cancel := context.WithCancel(ctx)
		defer cancel()
		defer context.AfterFunc(t.ctx, cancel)()
		c, err := gonet.DialContextTCP(dialCtx, t.ip, addr, proto)
		if err != nil {
			return nil, err
		}
		return c, nil
	case "udp":
		c, err := gonet.DialUDP(t.ip, nil, &addr, proto)
		if err != nil {
			return nil, err
		}
		return c, nil
	default:
		return nil, errors.New("unsupported WireGuard transport")
	}
}

func (t *Tunnel) Close() {
	t.once.Do(func() {
		t.stop()
		t.dials.Lock()
		defer t.dials.Unlock()
		if t.device != nil {
			t.device.Close()
		}
		t.ip.Destroy()
	})
}

// Read only timestamps and the selected peer endpoint from UAPI. The other fields include secret key material.
type handshake struct {
	key      string
	endpoint netip.Addr
	latest   time.Time
}

func (h *handshake) Write(b []byte) (int, error) {
	var sec int64
	var match bool
	for line := range bytes.SplitSeq(b, []byte{'\n'}) {
		key, value, ok := bytes.Cut(line, []byte{'='})
		if !ok {
			continue
		}
		switch string(key) {
		case "public_key":
			match = h.key == "" || string(value) == h.key
			sec = 0
		case "endpoint":
			if match && h.key != "" {
				endpoint, _ := netip.ParseAddrPort(string(value))
				h.endpoint = endpoint.Addr().Unmap()
			}
		case "last_handshake_time_sec":
			sec, _ = strconv.ParseInt(string(value), 10, 64)
		case "last_handshake_time_nsec":
			nsec, _ := strconv.ParseInt(string(value), 10, 64)
			if match && sec > 0 && time.Unix(sec, nsec).After(h.latest) {
				h.latest = time.Unix(sec, nsec)
			}
		}
	}
	return len(b), nil
}

// PeerHandshake follows AllowedIPs and reports the peer's current endpoint,
// which can change after roaming. It is the destination on the outer hop.
func (t *Tunnel) PeerHandshake(addr netip.Addr) (time.Time, netip.Addr) {
	h := handshake{key: t.peerFor(addr)}
	if h.key == "" || t.ctx.Err() != nil || t.device.IpcGetOperation(&h) != nil {
		return time.Time{}, netip.Addr{}
	}
	return h.latest, h.endpoint
}

func (t *Tunnel) LastHandshake() time.Time {
	var h handshake
	_ = t.device.IpcGetOperation(&h)
	return h.latest
}

// A tunnel can outlive its peer's session when persistent keepalives are
// disabled. Nudge only the peer selected for the pending datagram.
func (t *Tunnel) RequestHandshake(addr netip.Addr) {
	t.dials.RLock()
	defer t.dials.RUnlock()
	if t.ctx.Err() != nil {
		return
	}
	key, err := hex.DecodeString(t.peerFor(addr))
	if err != nil || len(key) != 32 {
		return
	}
	if peer := t.device.LookupPeer([32]byte(key)); peer != nil {
		peer.SendKeepalive()
	}
}
