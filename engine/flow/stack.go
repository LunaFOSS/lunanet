package flow

import (
	"context"
	"errors"
	"net"
	"net/netip"
	"os"
	"sync"
	"time"

	"golang.org/x/sys/unix"
	"gvisor.dev/gvisor/pkg/buffer"
	"gvisor.dev/gvisor/pkg/tcpip"
	"gvisor.dev/gvisor/pkg/tcpip/adapters/gonet"
	"gvisor.dev/gvisor/pkg/tcpip/header"
	"gvisor.dev/gvisor/pkg/tcpip/link/channel"
	"gvisor.dev/gvisor/pkg/tcpip/network/ipv4"
	"gvisor.dev/gvisor/pkg/tcpip/network/ipv6"
	"gvisor.dev/gvisor/pkg/tcpip/stack"
	"gvisor.dev/gvisor/pkg/tcpip/transport/tcp"
	"gvisor.dev/gvisor/pkg/tcpip/transport/udp"
	"gvisor.dev/gvisor/pkg/waiter"
)

// Client lets a dialer read from the app before choosing a route. Accept
// returns the same connection on each call, or nil if the handshake fails.
// On success the relay takes ownership of Initial in order, one slice per
// datagram or stream chunk. The stack owns the app connection throughout.
type Client struct {
	Accept  func() net.Conn
	Initial [][]byte
	// Extend only the local dial budget while the user decides.
	WaitForApproval func(time.Duration)
}

type DialFunc func(ctx context.Context, network string, src, dst netip.AddrPort, client *Client) (net.Conn, error)

// ObserveFunc sees a complete IP packet on the app side of the VPN. The
// callback must copy any bytes it retains before the TUN buffer is reused.
type ObserveFunc func(packet []byte, fromApp bool)

type Stack struct {
	ip       *stack.Stack
	link     *channel.Endpoint
	tun      *os.File
	dial     DialFunc
	observe  ObserveFunc
	order    sync.Mutex
	ctx      context.Context
	stop     context.CancelFunc
	once     sync.Once
	packets  sync.WaitGroup
	mu       sync.Mutex
	sessions sync.WaitGroup
	count    int
}

// Start takes ownership of fd only on success. Every connection needs an affirmative dial decision.
func Start(fd, mtu int, dial DialFunc, observe ObserveFunc) (*Stack, error) {
	if dial == nil || mtu < 1280 || mtu > 65535 || fd < 0 {
		return nil, errors.New("invalid VPN setup")
	}
	if err := unix.SetNonblock(fd, true); err != nil {
		return nil, err
	}
	ip := stack.New(stack.Options{
		NetworkProtocols:   []stack.NetworkProtocolFactory{ipv4.NewProtocol, ipv6.NewProtocol},
		TransportProtocols: []stack.TransportProtocolFactory{tcp.NewProtocol, udp.NewProtocol},
	})
	link := channel.New(512, uint32(mtu), "")
	sack := tcpip.TCPSACKEnabled(true)
	if ip.SetTransportProtocolOption(tcp.ProtocolNumber, &sack) != nil || ip.CreateNIC(1, link) != nil ||
		ip.SetPromiscuousMode(1, true) != nil || ip.SetSpoofing(1, true) != nil {
		ip.Destroy()
		return nil, errors.New("cannot attach VPN interface")
	}
	ip.SetRouteTable([]tcpip.Route{
		{Destination: header.IPv4EmptySubnet, NIC: 1},
		{Destination: header.IPv6EmptySubnet, NIC: 1},
	})
	s := &Stack{tun: os.NewFile(uintptr(fd), "VPN"), ip: ip, link: link, dial: dial, observe: observe}
	s.ctx, s.stop = context.WithCancel(context.Background())
	ip.SetTransportProtocolHandler(tcp.ProtocolNumber, tcp.NewForwarder(ip, 0, 128, s.tcp).HandlePacket)
	ip.SetTransportProtocolHandler(udp.ProtocolNumber, udp.NewForwarder(ip, s.udp).HandlePacket)
	s.packets.Go(s.read)
	s.packets.Go(s.write)
	return s, nil
}

func (s *Stack) Done() <-chan struct{} { return s.ctx.Done() }

func (s *Stack) Close() {
	s.once.Do(func() {
		s.mu.Lock()
		s.stop()
		s.mu.Unlock()
		s.tun.Close()
		s.packets.Wait()
		s.ip.RemoveNIC(1)
		s.ip.Close()
		s.sessions.Wait()
		s.ip.Wait()
	})
}

func (s *Stack) read() {
	defer s.stop()
	frame := make([]byte, 65535)
	for s.ctx.Err() == nil {
		n, err := s.tun.Read(frame)
		if err != nil {
			return
		}
		if s.observe != nil {
			s.order.Lock()
			s.observe(frame[:n], true)
			s.order.Unlock()
		}
		protocol := packetProtocol(frame[:n])
		if protocol == 0 {
			continue
		}
		pkt := stack.NewPacketBuffer(stack.PacketBufferOptions{Payload: buffer.MakeWithData(frame[:n])})
		s.link.InjectInbound(protocol, pkt)
		pkt.DecRef()
	}
}

// Don't let a promiscuous local stack answer echo requests on behalf of arbitrary remote hosts.
func packetProtocol(b []byte) tcpip.NetworkProtocolNumber {
	if len(b) >= 20 && b[0]>>4 == 4 && (b[9] == unix.IPPROTO_TCP || b[9] == unix.IPPROTO_UDP) {
		return header.IPv4ProtocolNumber
	}
	if len(b) >= 40 && b[0]>>4 == 6 {
		next := b[6]
		if next == unix.IPPROTO_FRAGMENT && len(b) >= 48 {
			next = b[40]
		}
		if next == unix.IPPROTO_TCP || next == unix.IPPROTO_UDP {
			return header.IPv6ProtocolNumber
		}
	}
	return 0
}

func (s *Stack) write() {
	defer s.stop()
	raw, err := s.tun.SyscallConn()
	if err != nil {
		return
	}
	for s.ctx.Err() == nil {
		pkt := s.link.ReadContext(s.ctx)
		if pkt == nil {
			return
		}
		data := pkt.ToView()
		pkt.DecRef()
		frame := data.AsSlice()
		// An app may immediately send its next packet after reading this
		// one. Record the successful write first, releasing the lock while
		// waiting for a full nonblocking descriptor to become writable.
		var writeErr error
		err := raw.Write(func(fd uintptr) bool {
			s.order.Lock()
			defer s.order.Unlock()
			var n int
			for {
				n, writeErr = unix.Write(int(fd), frame)
				if writeErr != unix.EINTR {
					break
				}
			}
			if writeErr == nil && n == len(frame) && s.observe != nil {
				s.observe(frame, false)
			}
			return writeErr != unix.EAGAIN
		})
		data.Release()
		if err != nil || writeErr != nil && !errors.Is(writeErr, unix.ENOBUFS) {
			return
		}
	}
}

func (s *Stack) begin() bool {
	s.mu.Lock()
	defer s.mu.Unlock()
	if s.ctx.Err() != nil || s.count >= 512 {
		return false
	}
	s.count++
	s.sessions.Add(1)
	return true
}

func (s *Stack) end() {
	s.mu.Lock()
	s.count--
	s.mu.Unlock()
	s.sessions.Done()
}

func (s *Stack) open(network string, id stack.TransportEndpointID, accept func() net.Conn) (net.Conn, [][]byte) {
	// gVisor is the accepting side, so its "remote" address belongs to the Android application.
	src, _ := netip.AddrFromSlice(id.RemoteAddress.AsSlice())
	dst, _ := netip.AddrFromSlice(id.LocalAddress.AsSlice())
	if src.Is4In6() || dst.Is4In6() || dst.IsUnspecified() || dst.IsMulticast() || dst.IsLoopback() || id.LocalPort == 0 || s.ctx.Err() != nil {
		return nil, nil
	}
	ctx, cancel := context.WithCancel(s.ctx)
	defer cancel()
	const dialBudget = 20 * time.Second
	timer := time.AfterFunc(dialBudget, cancel)
	defer timer.Stop()
	var stop func() bool
	var local net.Conn
	client := &Client{Accept: sync.OnceValue(func() net.Conn {
		local = accept()
		if local != nil {
			// A pending inspection may be blocked reading from the app.
			stop = context.AfterFunc(ctx, func() { local.Close() })
		}
		return local
	})}
	client.WaitForApproval = func(wait time.Duration) {
		timer.Reset(dialBudget + max(wait, 0))
	}
	conn, err := s.dial(ctx, network, netip.AddrPortFrom(src, id.RemotePort), netip.AddrPortFrom(dst, id.LocalPort), client)
	if stop != nil {
		stop()
		if err == nil {
			// An inspection timeout must not affect the established relay.
			err = local.SetDeadline(time.Time{})
		}
	}
	if err != nil || ctx.Err() != nil {
		if conn != nil {
			conn.Close()
		}
		return nil, nil
	}
	return conn, client.Initial
}

func (s *Stack) tcp(req *tcp.ForwarderRequest) {
	if !s.begin() {
		req.Complete(s.ctx.Err() == nil)
		return
	}
	defer s.end()
	// Resolve the owner in SYN-SENT. Complete the handshake early only
	// if the decision needs bytes from the application.
	var local net.Conn
	accept := func() net.Conn {
		if req != nil {
			var wq waiter.Queue
			ep, err := req.CreateEndpoint(&wq)
			req.Complete(err != nil && s.ctx.Err() == nil)
			req = nil
			if err == nil {
				local = gonet.NewTCPConn(&wq, ep)
			}
		}
		return local
	}
	remote, initial := s.open("tcp", req.ID(), accept)
	if remote == nil {
		if req != nil {
			req.Complete(s.ctx.Err() == nil)
		} else if local != nil {
			local.Close()
		}
		return
	}
	if accept() == nil {
		remote.Close()
		return
	}
	relay(s.ctx, local, remote, true, initial)
}

func (s *Stack) udp(req *udp.ForwarderRequest) bool {
	if !s.begin() {
		return false
	}
	var wq waiter.Queue
	id := req.ID()
	// Register the tuple before the next datagram can arrive, then do policy and I/O off the packet loop.
	ep, err := req.CreateEndpoint(&wq)
	if err != nil {
		s.end()
		return false
	}
	go func() {
		defer s.end()
		local := gonet.NewUDPConn(&wq, ep)
		remote, initial := s.open("udp", id, func() net.Conn { return local })
		if remote == nil {
			local.Close()
			return
		}
		relay(s.ctx, local, remote, false, initial)
	}()
	return true
}
