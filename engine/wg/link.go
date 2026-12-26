package wg

import (
	"context"
	"os"

	"golang.zx2c4.com/wireguard/tun"
	"gvisor.dev/gvisor/pkg/buffer"
	"gvisor.dev/gvisor/pkg/tcpip"
	"gvisor.dev/gvisor/pkg/tcpip/header"
	"gvisor.dev/gvisor/pkg/tcpip/link/channel"
	"gvisor.dev/gvisor/pkg/tcpip/stack"
)

// Each WireGuard device has its own bounded queue and IP stack, even for identical private addresses.
type link struct {
	ep     *channel.Endpoint
	events chan tun.Event
}

func newLink(mtu int) *link {
	return &link{ep: channel.New(256, uint32(mtu), ""), events: make(chan tun.Event)}
}

func (l *link) Name() (string, error)    { return "luna", nil }
func (l *link) File() *os.File           { return nil }
func (l *link) MTU() (int, error)        { return int(l.ep.MTU()), nil }
func (l *link) Events() <-chan tun.Event { return l.events }
func (l *link) BatchSize() int           { return 1 }

func (l *link) Read(bufs [][]byte, sizes []int, offset int) (int, error) {
	pkt := l.ep.ReadContext(context.Background())
	if pkt == nil {
		return 0, os.ErrClosed
	}
	defer pkt.DecRef()
	n := 0
	for _, part := range pkt.AsSlices() {
		n += copy(bufs[0][offset+n:], part)
	}
	sizes[0] = n
	return 1, nil
}

func (l *link) Write(bufs [][]byte, offset int) (int, error) {
	for _, buf := range bufs {
		if len(buf) <= offset {
			continue
		}
		var proto tcpip.NetworkProtocolNumber
		switch buf[offset] >> 4 {
		case 4:
			proto = header.IPv4ProtocolNumber
		case 6:
			proto = header.IPv6ProtocolNumber
		default:
			continue
		}
		pkt := stack.NewPacketBuffer(stack.PacketBufferOptions{Payload: buffer.MakeWithData(buf[offset:])})
		l.ep.InjectInbound(proto, pkt)
		pkt.DecRef()
	}
	return len(bufs), nil
}

func (l *link) Close() error {
	l.ep.Close()
	close(l.events)
	return nil
}
