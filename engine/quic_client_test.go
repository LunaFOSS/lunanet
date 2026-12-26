package main

import (
	"context"
	"crypto/tls"
	"net"
	"net/netip"
	"testing"
	"time"

	"github.com/wzshiming/sni/quicsni"
	"golang.org/x/net/quic"
	"lunanet/flow"
)

// Capture a real client's first flight on loopback. The synthetic hostname
// goes only in the TLS configuration, never to a resolver.
func quicClientPackets(t *testing.T, hostname string) [][]byte {
	t.Helper()
	receiver, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1)})
	if err != nil {
		t.Fatal(err)
	}
	defer receiver.Close()
	if err := receiver.SetReadDeadline(time.Now().Add(3 * time.Second)); err != nil {
		t.Fatal(err)
	}
	client, err := quic.Listen("udp4", "127.0.0.1:0", nil)
	if err != nil {
		t.Fatal(err)
	}
	ctx, cancel := context.WithCancel(t.Context())
	done := make(chan struct{})
	go func() {
		defer close(done)
		// The receiver never replies, so Dial ends when we cancel it.
		client.Dial(ctx, "udp4", receiver.LocalAddr().String(), &quic.Config{
			TLSConfig: &tls.Config{ServerName: hostname, NextProtos: []string{"h3"}},
		})
	}()
	defer func() {
		cancel()
		<-done
		client.Close(ctx)
	}()
	got, packets, err := quicsni.PeekHost(receiver)
	if err != nil || got != hostname || len(packets) == 0 {
		t.Fatalf("QUIC client sent %d datagrams, got host %q, want %q, err %v", len(packets), got, hostname, err)
	}
	return packets
}

func TestWebsiteQUICBlockWithoutDNS(t *testing.T) {
	const name = "test.example"
	packets := quicClientPackets(t, name)
	r := testRouter(t, profile{Route: "defaultVPN", Rules: []rule{
		{Enabled: true, Name: "Browser", Apps: "browser", Route: "direct"},
		{Enabled: true, Name: "Website", Domains: name, Protocol: "udp", Route: "block"},
	}})
	var attempts []string
	instrumentWebRoutes(r, &attempts)
	local, app := net.Pipe()
	defer local.Close()
	defer app.Close()
	go func() {
		defer app.Close()
		for _, packet := range packets {
			if _, err := app.Write(packet); err != nil {
				return
			}
		}
	}()
	dst := netip.MustParseAddrPort("[2001:db8::17]:443")
	client := &flow.Client{Accept: func() net.Conn { return local }}
	src := netip.MustParseAddrPort("[fd91:7573:1::1]:41000")
	c, err := r.dialCaptured(t.Context(), "udp", src, dst, nil, client)
	if c != nil || err == nil || len(attempts) != 0 {
		t.Fatal("blocked datagram left the device", attempts)
	}
	row := r.stats.poll()[0]
	if row["status"] != "blocked" || row["visibility"] != "quic" || row["domain"] != name || row["rule"] != "Website" {
		t.Fatal(row)
	}
}
