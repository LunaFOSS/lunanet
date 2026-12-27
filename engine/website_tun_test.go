//go:build linux

package main

import (
	"bytes"
	"context"
	"io"
	"net"
	"testing"
	"time"

	"golang.org/x/sys/unix"
	"gvisor.dev/gvisor/pkg/tcpip"
	"gvisor.dev/gvisor/pkg/tcpip/adapters/gonet"
	"gvisor.dev/gvisor/pkg/tcpip/header"
	"gvisor.dev/gvisor/pkg/tcpip/link/fdbased"
	"gvisor.dev/gvisor/pkg/tcpip/network/ipv4"
	"gvisor.dev/gvisor/pkg/tcpip/stack"
	"gvisor.dev/gvisor/pkg/tcpip/transport/tcp"
	"gvisor.dev/gvisor/pkg/tcpip/transport/udp"
)

// The router owns one end of the simulated TUN. The app's independent
// network stack sends complete IP packets into the other end.
func websiteTUN(t *testing.T, r *router, pr profile) *stack.Stack {
	t.Helper()
	fds, err := unix.Socketpair(unix.AF_UNIX, unix.SOCK_DGRAM|unix.SOCK_NONBLOCK, 0)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { unix.Close(fds[1]) })
	if err := r.configure(settings{Profile: pr}, fds[0]); err != nil {
		unix.Close(fds[0])
		t.Fatal(err)
	}
	t.Cleanup(func() { r.stop() })
	nic, err := fdbased.New(&fdbased.Options{FDs: fds[1:], MTU: 1280, ProcessorsPerChannel: 1})
	if err != nil {
		t.Fatal(err)
	}
	app := stack.New(stack.Options{
		NetworkProtocols:   []stack.NetworkProtocolFactory{ipv4.NewProtocol},
		TransportProtocols: []stack.TransportProtocolFactory{tcp.NewProtocol, udp.NewProtocol},
	})
	t.Cleanup(app.Destroy)
	if err := app.CreateNIC(1, nic); err != nil {
		t.Fatal(err)
	}
	// Stop incoming packets before Destroy holds the stack lock and waits
	// for the dispatcher, which may still need that lock to answer a FIN.
	t.Cleanup(func() { nic.Attach(nil) })
	addr := tcpip.ProtocolAddress{Protocol: ipv4.ProtocolNumber, AddressWithPrefix: tcpip.AddrFromSlice(source.Addr().AsSlice()).WithPrefix()}
	if err := app.AddProtocolAddress(1, addr, stack.AddressProperties{}); err != nil {
		t.Fatal(err)
	}
	app.SetRouteTable([]tcpip.Route{{Destination: header.IPv4EmptySubnet, NIC: 1}})
	return app
}

func TestWebsiteRulesThroughTUN(t *testing.T) {
	const host = "service.example"
	// A second record with ECH and padding forces the hello across the MTU.
	hello := logTestHello(host, append([]byte{0xfe, 0x0d, 0, 2, 0, 0, 0, 21, 8, 0}, make([]byte, 2048)...))
	for _, test := range []struct {
		proto, route string
		global       bool
	}{
		{"tcp", "alternate", false},
		{"tcp", "block", false},
		{"udp", "alternate", false},
		{"tcp", "block", true},
		{"udp", "block", true},
	} {
		name := test.proto + "-" + test.route
		if test.global {
			name += "-global"
		}
		t.Run(name, func(t *testing.T) {
			r := new(router)
			pr := profile{Route: "primary", NoDirect: true, Rules: []rule{
				{Enabled: true, Name: "Website", Domains: host, Route: test.route},
			}}
			if test.global {
				pr.Rules = []rule{{Enabled: true, Name: "Skip", Route: "alternate", Bypass: true, Stop: "match"}}
				pr.Protections = []protection{{ID: guardOne, Enabled: true, Name: "Website", Domains: host, Requirement: "block"}}
			}
			app := websiteTUN(t, r, pr)
			client, server := net.Pipe()
			defer client.Close()
			defer server.Close()
			r.mu.Lock()
			addTestLink(r, connection{ID: "primary", Kind: "wg"}, &testPath{dial: func(context.Context) (net.Conn, error) {
				t.Error("default tunnel dialed before checking website")
				return nil, errOffline
			}})
			addTestLink(r, connection{ID: "alternate", Kind: "wg"}, &testPath{dial: func(context.Context) (net.Conn, error) {
				if test.route == "block" {
					t.Error("dialed a blocked website")
				}
				return client, nil
			}})
			r.mu.Unlock()

			ctx, cancel := context.WithTimeout(t.Context(), 4*time.Second)
			defer cancel()
			dst := tcpip.FullAddress{NIC: 1, Addr: tcpip.AddrFromSlice(target.Addr().AsSlice()), Port: target.Port()}
			var c net.Conn
			var err error
			packets := [][]byte{hello}
			if test.proto == "tcp" {
				c, err = gonet.DialContextTCP(ctx, app, dst, ipv4.ProtocolNumber)
			} else {
				packets = quicClientPackets(t, host)
				c, err = gonet.DialUDP(app, nil, &dst, ipv4.ProtocolNumber)
			}
			if err != nil {
				t.Fatal(err)
			}
			defer c.Close()
			deadline, _ := ctx.Deadline()
			c.SetDeadline(deadline)
			server.SetDeadline(deadline)
			for _, packet := range packets {
				if n, err := c.Write(packet); err != nil || n != len(packet) {
					t.Fatalf("app write returned %d, %v", n, err)
				}
			}
			if test.route == "block" {
				if test.proto == "tcp" {
					if _, err := c.Read(make([]byte, 1)); err == nil || ctx.Err() != nil {
						t.Fatalf("expected prompt close on blocked website, got %v", err)
					}
				}
				rows := r.stats.poll()
				for len(rows) == 0 && ctx.Err() == nil {
					time.Sleep(time.Millisecond)
					rows = r.stats.poll()
				}
				if len(rows) != 1 || rows[0]["status"] != "blocked" || rows[0]["domain"] != host {
					t.Fatal("missing website block in Activity")
				}
				if test.global {
					if rows[0]["rule"] != "Skip" || rows[0]["details"].(map[string]any)["protection"] != "Website" {
						t.Fatal("missing global protection or matched rule")
					}
				} else if rows[0]["rule"] != "Website" {
					t.Fatal("missing blocking rule")
				}
				return
			}
			// Follow the buffered first flight with another write to catch
			// duplication, dropped bytes and changes to datagram boundaries.
			next := []byte("after inspection")
			if _, err := c.Write(next); err != nil {
				t.Fatal(err)
			}
			for _, want := range append(packets, next) {
				got := make([]byte, len(want)+1)
				var n int
				if test.proto == "tcp" {
					n, err = io.ReadFull(server, got[:len(want)])
				} else {
					n, err = server.Read(got)
				}
				if err != nil || !bytes.Equal(got[:n], want) {
					t.Fatalf("alternate tunnel got %d bytes, want %d, err %v", n, len(want), err)
				}
			}
		})
	}
}
