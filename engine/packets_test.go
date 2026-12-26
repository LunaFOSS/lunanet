package main

import (
	"bytes"
	"encoding/binary"
	"net/netip"
	"os"
	"testing"
	"time"

	"golang.org/x/net/dns/dnsmessage"
	"golang.org/x/sys/unix"
	"gvisor.dev/gvisor/pkg/tcpip/header"
)

func checkPackets(t *testing.T, row map[string]any, packets ...[]byte) {
	t.Helper()
	b, _ := row["pcap"].([]byte)
	le := binary.LittleEndian
	if row["hasPackets"] != true || len(b) < 24 || le.Uint32(b) != 0xa1b2c3d4 ||
		le.Uint16(b[4:]) != 2 || le.Uint16(b[6:]) != 4 || le.Uint32(b[16:]) != 65535 || le.Uint32(b[20:]) != 101 {
		t.Fatal("expected classic PCAP with RAW linktype")
	}
	b = b[24:]
	for i, p := range packets {
		if len(b) < 16+len(p) || le.Uint32(b) == 0 || le.Uint32(b[4:]) >= 1_000_000 ||
			int(le.Uint32(b[8:])) != len(p) || int(le.Uint32(b[12:])) != len(p) ||
			!bytes.Equal(b[16:16+len(p)], p) {
			t.Fatalf("packet %d not preserved", i)
		}
		b = b[16+len(p):]
	}
	if len(b) > 0 {
		t.Fatal("unexpected extra packet bytes")
	}
}

func ipv4Frame(from, to netip.AddrPort, protocol string, flags byte, payload []byte) []byte {
	size := 28
	if protocol == "tcp" {
		size = 40
	}
	b := make([]byte, size+len(payload))
	b[0], b[8], b[9] = 0x45, 64, unix.IPPROTO_UDP
	be := binary.BigEndian
	be.PutUint16(b[2:], uint16(len(b)))
	copy(b[12:], from.Addr().AsSlice())
	copy(b[16:], to.Addr().AsSlice())
	be.PutUint16(b[20:], from.Port())
	be.PutUint16(b[22:], to.Port())
	if protocol == "tcp" {
		b[9], b[32], b[33] = unix.IPPROTO_TCP, 0x50, flags
	} else {
		be.PutUint16(b[24:], uint16(len(b)-20))
	}
	copy(b[size:], payload)
	ip := header.IPv4(b)
	ip.SetChecksum(^ip.CalculateChecksum())
	return b
}

func TestPacketTraceHandshakeAndRetirement(t *testing.T) {
	var b ledger
	j := newPacketJournal(&b)
	syn := ipv4Frame(source, target, "tcp", 2, nil)
	buf := bytes.Clone(syn)
	j.observe(buf, true)
	clear(buf)
	e := b.start(packet{source: source.Addr(), IP: target.Addr(), Protocol: "tcp", Port: 443}, source.Port(), decision{})
	j.attach(e, nil)
	c := e.track(new(previewWire))
	reply := ipv4Frame(target, source, "tcp", 0x12, nil)
	j.observe(reply, false)
	live := b.poll()[0]
	if live["hasPackets"] != true || live["pcap"] != nil || live["hasPayload"] != nil {
		t.Fatal("handshake-only active row should advertise packets without duplicate bytes")
	}
	first := b.capture(e.id)
	ack := ipv4Frame(source, target, "tcp", 0x10, nil)
	j.observe(ack, true)
	checkPackets(t, first, syn, reply)
	checkPackets(t, b.capture(e.id), syn, reply, ack)
	c.Close()
	rst := ipv4Frame(target, source, "tcp", 4, nil)
	j.observe(rst, false)
	// A different event can reuse the same tuple before delivery.
	j.observe(syn, true)
	next := b.start(e.p, e.src, decision{Route: "block"})
	j.attach(next, nil)
	next.end("blocked")
	rows := b.poll()
	checkPackets(t, rows[0], syn, reply, ack, rst)
	checkPackets(t, rows[1], syn)
	d := rows[0]["details"].(map[string]any)
	if d["packetsSent"] != int64(2) || d["packetsReceived"] != int64(2) ||
		d["packetBytesSent"] != int64(80) || d["packetBytesReceived"] != int64(80) ||
		d["tcpFlagsSent"] != 0x12 || d["tcpFlagsReceived"] != 0x16 ||
		d["firstPacketMs"].(int64) > d["lastPacketMs"].(int64) || d["packetsTruncated"] != false {
		t.Fatal(d)
	}
	if len(j.traces) != 0 || len(b.traces) != 0 || j.pendingBytes != 0 || j.pending != 0 {
		t.Fatal("capture retained after delivery")
	}
}

func TestPacketTraceLimitsAndIPv6Fragments(t *testing.T) {
	var b ledger
	j := newPacketJournal(&b)
	app, dst := netip.MustParseAddr("fd02::10"), netip.MustParseAddr("2001:db8::23")
	fragment := func(first bool) []byte {
		f := make([]byte, 1248)
		f[0], f[6], f[40] = 0x60, unix.IPPROTO_FRAGMENT, unix.IPPROTO_UDP
		binary.BigEndian.PutUint16(f[4:], uint16(len(f)-40))
		copy(f[8:], app.AsSlice())
		copy(f[24:], dst.AsSlice())
		f[47] = 33
		if first {
			f[43] = 1
			binary.BigEndian.PutUint16(f[48:], source.Port())
			binary.BigEndian.PutUint16(f[50:], 443)
			binary.BigEndian.PutUint16(f[52:], 2400)
		} else {
			binary.BigEndian.PutUint16(f[42:], 1200)
		}
		return f
	}
	head, tail := fragment(true), fragment(false)
	j.observe(tail, true) // Orphan fragments do not create flows.
	j.observe(head, true)
	j.observe(tail, true)
	e := b.start(packet{source: app, IP: dst, Protocol: "udp", Port: 443}, source.Port(), decision{})
	j.attach(e, nil)
	for range 10 {
		j.observe(head, true)
		j.observe(tail, true)
	}
	recv := bytes.Clone(head)
	copy(recv[8:], dst.AsSlice())
	copy(recv[24:], app.AsSlice())
	binary.BigEndian.PutUint16(recv[48:], 443)
	binary.BigEndian.PutUint16(recv[50:], source.Port())
	j.observe(recv, false)
	e.end("closed")
	row := b.poll()[0]
	checkPackets(t, row, head, tail, head, recv)
	d := row["details"].(map[string]any)
	if d["packetsSent"] != int64(22) || d["packetsReceived"] != int64(1) || d["packetsCaptured"] != 4 || d["packetsTruncated"] != true {
		t.Fatal(d)
	}
}

func TestPacketTraceTUNRefusedDNS(t *testing.T) {
	fds, err := unix.Socketpair(unix.AF_UNIX, unix.SOCK_DGRAM|unix.SOCK_NONBLOCK, 0)
	if err != nil {
		t.Fatal(err)
	}
	app := os.NewFile(uintptr(fds[1]), "test-app")
	defer app.Close()
	app.SetDeadline(time.Now().Add(3 * time.Second))
	r := new(router)
	if err := r.configure(settings{Profile: profile{Route: "block"}}, fds[0]); err != nil {
		unix.Close(fds[0])
		t.Fatal(err)
	}
	previous := runtimeRouter
	runtimeRouter = r
	t.Cleanup(func() {
		stopPacketFile()
		r.stop()
		runtimeRouter = previous
	})
	// Use the control operations Android calls. Stopping the service must
	// finish the live file as well as return per-event packet prefixes.
	file, err := os.CreateTemp(t.TempDir(), "live-*.pcap")
	if err != nil {
		t.Fatal(err)
	}
	fd, err := unix.Dup(int(file.Fd()))
	file.Close()
	if err != nil {
		t.Fatal(err)
	}
	if _, err := call([]byte(`{"op":"beginPcap"}`), fd); err != nil {
		t.Fatal(err)
	}
	resolver := netip.AddrPortFrom(dnsV4, 53)
	// Two queries on one DNS socket. The event is finished before the
	// corresponding local refusal is written back to the app.
	var requests, replies [][]byte
	for i := range 2 {
		message, _ := dnsQuery(t, "test.example.org", dnsmessage.TypeAAAA)
		message[1] = byte(i)
		raw := ipv4Frame(source, resolver, "udp", 0, message)
		if _, err := app.Write(raw); err != nil {
			t.Fatal(err)
		}
		response := make([]byte, 1500)
		n, err := app.Read(response)
		if err != nil || n < 40 || parseDNS(t, response[28:n]).RCode != dnsmessage.RCodeRefused {
			t.Fatal("no DNS refusal", err)
		}
		requests = append(requests, raw)
		replies = append(replies, response[:n])
	}
	result, err := call([]byte(`{"op":"stop"}`), -1)
	if err != nil {
		t.Fatal(err)
	}
	rows := result.(map[string]any)["events"].([]map[string]any)
	deadline := time.Now().Add(3 * time.Second)
	for packetFileStatus()["done"] != true && time.Now().Before(deadline) {
		time.Sleep(time.Millisecond)
	}
	if status := packetFileStatus(); status["done"] != true || status["packets"] != int64(4) ||
		status["recording"] != false || status["failed"] != false || status["dropped"] != int64(0) {
		t.Fatal(status)
	}
	contents, err := os.ReadFile(file.Name())
	if err != nil {
		t.Fatal(err)
	}
	checkPackets(t, map[string]any{"pcap": contents, "hasPackets": true}, requests[0], replies[0], requests[1], replies[1])
	if len(rows) != 2 {
		t.Fatalf("expected two events, got %d", len(rows))
	}
	for i, row := range rows {
		if row["status"] != "blocked" || row["dns"] != true {
			t.Fatal("lost DNS decision")
		}
		checkPackets(t, row, requests[i], replies[i])
	}
}

func TestPacketTraceRejectsMalformedFrames(t *testing.T) {
	request := ipv4Frame(source, target, "tcp", 2, nil)
	for n := range len(request) {
		incomplete := bytes.Clone(request[:n])
		if n >= 4 {
			binary.BigEndian.PutUint16(incomplete[2:], uint16(n))
		}
		if _, ok := readPacketHeader(incomplete, true); ok {
			t.Fatalf("accepted %d-byte partial header", n)
		}
	}
	for _, size := range []int{256, 512} {
		if err := (previewOptions{LimitKiB: size}).validate(); err != nil {
			t.Fatal(err)
		}
	}
}
