package main

import (
	"bytes"
	"encoding/binary"
	"strings"
	"testing"
	"time"
)

func TestLogHTTPReplacesDNSOnlyInTheLog(t *testing.T) {
	var b ledger
	e := b.start(packet{Protocol: "tcp", Port: 8080, Domain: "dns.example"}, 1234,
		decision{Route: "vpn", Rule: "Browser"})
	e.noteLookup(association{domain: e.p.Domain, id: "lookup"})
	e.sent = []byte("POST /notes?key=secret HTTP/1.1\r\nhOsT:\tHTTP.Example.:8080\r\n")
	partial := e.record("active")
	if partial["domain"] != e.p.Domain || partial["visibility"] != "inferred" {
		t.Fatal("promoted an unfinished header", partial)
	}
	e.sent = append(e.sent, []byte("\r\n")...)
	e.received = []byte("HTTP/1.1 201 Created\r\n\r\n")
	for _, status := range []string{"active", "closed"} {
		row := e.record(status)
		info := row["details"].(map[string]any)
		if row["domain"] != "http.example" || row["visibility"] != "http" || row["applicationProtocol"] != "HTTP" ||
			row["route"] != "vpn" || row["rule"] != "Browser" || e.p.Domain != "dns.example" ||
			info["dnsHint"] != e.p.Domain || info["lookupId"] != "lookup" ||
			info["httpMethod"] != "POST" || info["httpPath"] != "/notes" || info["httpStatus"] != 201 {
			t.Fatalf("wrong %s HTTP record: %v", status, row)
		}
	}
	if partial["details"].(map[string]any)["httpStatus"] != nil {
		t.Fatal("later response changed a previous active snapshot")
	}
}

func TestLogHTTPRejectsAmbiguousOrInvalidHost(t *testing.T) {
	for _, header := range []string{
		"Host: a.example\r\nHost: b.example", "Host: \r\nHOST: b.example",
		"Host: a.example\r\n folded", "Host: a.example\r\nbad-header",
		"Host: 192.0.2.1", "Host: [2001:db8::1]:8080", "Host: a.example:65536",
		"Host: a.example:x", "Host: a.example:12:34", "Host: a.example/path",
		"Host: prefix..example", "Host: -bad.example", "Host: x-.example",
		"Host: " + strings.Repeat("a", 64) + ".example",
		"Host: a.example\r\nX: " + strings.Repeat("a", 32768),
	} {
		row := map[string]any{}
		logHTTP(row, nil, []byte("GET / HTTP/1.1\r\n"+header+"\r\n\r\n"), nil)
		if row["applicationProtocol"] != "HTTP" || row["domain"] != nil || row["visibility"] != nil {
			t.Errorf("unexpected host from %.50q: %v", header, row)
		}
	}
	for _, line := range []string{"GET /", "GET  HTTP/1.1", "G3T / HTTP/1.0", "GET / HTTP/2.0",
		"GET /" + strings.Repeat("x", 8192) + " HTTP/1.1"} {
		row := map[string]any{}
		logHTTP(row, nil, []byte(line+"\r\nHost: site.example\r\n\r\n"), nil)
		if len(row) > 0 {
			t.Errorf("accepted malformed request %.50q: %v", line, row)
		}
	}
}

// Synthetic ClientHello with the SNI extension followed by optional extra
// extensions. Put the last extension in a later TLS record to model a split.
func logTestHello(name string, trailing []byte) []byte {
	vector := func(b []byte) []byte { return append(binary.BigEndian.AppendUint16(nil, uint16(len(b))), b...) }
	host := append([]byte{0}, vector([]byte(name))...)
	sni := append([]byte{0, 0}, vector(vector(host))...)
	body := append([]byte{3, 3}, make([]byte, 32)...)
	body = append(body, 0, 0, 2, 0x13, 1, 1, 0)
	body = append(body, vector(append(sni, trailing...))...)
	message := append(binary.BigEndian.AppendUint32(nil, 1<<24|uint32(len(body))), body...)
	record := func(data []byte) []byte { return append([]byte{22, 3, 3}, vector(data)...) }
	if len(trailing) == 0 {
		return record(message)
	}
	split := len(message) - len(trailing)
	return append(record(message[:split]), record(message[split:])...)
}

func TestLogLateTLSAndOuterNames(t *testing.T) {
	for _, test := range []struct {
		trailing   []byte
		visibility string
	}{
		{nil, "tls"},
		{[]byte{0, 21, 0, 2, 0, 0}, "tls"},        // padding
		{[]byte{0xfe, 0x0d, 0, 2, 0, 0}, "outer"}, // encrypted client hello
	} {
		wire := logTestHello("Front.Example", test.trailing)
		original := bytes.Clone(wire)
		var b ledger
		e := b.start(packet{Protocol: "tcp", Port: 443}, 1234, decision{})
		e.noteLookup(association{hint: "recent.example", hintExpires: time.Now().Add(time.Minute)})
		for i := 0; i < len(wire); i++ {
			e.sent = wire[:i]
			row := e.record("active")
			if row["domain"] != "recent.example" || row["visibility"] != "inferred" {
				t.Fatalf("used partial ClientHello at byte %d: %v", i, row)
			}
		}
		e.sent = wire
		for _, status := range []string{"active", "closed"} {
			row := e.record(status)
			info := row["details"].(map[string]any)
			if row["applicationProtocol"] != "TLS" || row["domain"] != "front.example" || row["visibility"] != test.visibility ||
				info["dnsHint"] != "recent.example" || info["lookupMultiple"] != true || e.p.Domain != "" || !bytes.Equal(wire, original) {
				t.Fatalf("wrong name, evidence or modified input: %v", row)
			}
		}
	}
}

func TestLogTLSInvalidNamesAndDuplicateExtensions(t *testing.T) {
	for _, wire := range [][]byte{
		logTestHello("bad name", nil),
		logTestHello("192.0.2.2", nil),
		logTestHello("a.example", []byte{0, 0, 0, 6, 0, 4, 0, 0, 1, 'b'}),
		logTestHello("a.example", []byte{0xfe, 0x0d, 0, 5, 1}),
		{22, 3, 3, 0xff, 0xff, 1},
	} {
		if name, _ := tlsLogName(wire); name != "" {
			t.Errorf("accepted %q from malformed TLS", name)
		}
	}
}

func TestLogApplicationProtocols(t *testing.T) {
	const upgrade = "GET /chat HTTP/1.1\r\nHost: chat.example\r\nUpgrade: websocket\r\n\r\n"
	for _, test := range []struct {
		port                 int
		sent, received, want string
	}{
		{80, "GET / HTTP/1.0\r\n\r\n", "", "HTTP"},
		{80, upgrade, "HTTP/1.1 101 Switching Protocols\r\n\r\n", "WebSocket"},
		{80, upgrade, "HTTP/1.1 403 Forbidden\r\n\r\n", "HTTP"},
		{80, "PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n", "", "HTTP/2"},
		{443, "", "\x16\x03\x03\x00\x01\x02", "TLS"},
		{2222, "", "SSH-2.0-Example", "SSH"},
		{5900, "", "RFB 003.008\n", "VNC"},
		{143, "", "* OK Hello", "IMAP"},
		{110, "", "+OK ready", "POP3"},
		{25, "", "220 service", "SMTP"},
		{587, "EHLO example", "", "SMTP"},
		{21, "", "220 service", "FTP"},
		{1883, "\x10\x0a\x00\x04MQTT\x04\x02", "", "MQTT"},
		{6881, "\x13BitTorrent protocol", "", "BitTorrent"},
		{443, "unknown", "", ""},
	} {
		var b ledger
		e := b.start(packet{Protocol: "tcp", Port: test.port}, 0, decision{})
		e.sent, e.received = []byte(test.sent), []byte(test.received)
		row := e.record("active")
		if got, _ := row["applicationProtocol"].(string); got != test.want {
			t.Errorf("TCP %d: got %q, want %q", test.port, got, test.want)
		}
	}
	for _, test := range []struct {
		port        int
		frame, want string
	}{
		{443, "\xc0\x00\x00\x00\x01\x01a\x01b", "QUIC"},
		{443, "\xc0\x6b\x33\x43\xcf\x00\x00", "QUIC"},
		{443, "\xc0\x00\x00\x00\x01\x00\x04z", ""},
		{3478, "\x00\x01\x00\x00\x21\x12\xa4\x42" + strings.Repeat("a", 12), "STUN"},
		{4444, "\x16\xfe\xfd" + strings.Repeat("\x00", 10), "DTLS"},
		{123, "\x23" + strings.Repeat("\x00", 47), "NTP"},
		{5353, strings.Repeat("\x00", 12), "mDNS"},
		{1900, "M-SEARCH * HTTP/1.1", "SSDP"},
		{1900, "NOTIFY * HTTP/1.1", "SSDP"},
		{443, "", ""},
	} {
		frame := []byte(test.frame)
		if datagramProtocol(frame, nil, test.port) != test.want || datagramProtocol(nil, frame, test.port) != test.want {
			t.Errorf("UDP %d: expected %q for %q", test.port, test.want, frame)
		}
	}
	var b ledger
	e := b.start(packet{Query: true, Protocol: "tcp", Domain: "lookup.example"}, 0, decision{})
	e.sent = []byte(upgrade)
	if row := e.record("active"); row["applicationProtocol"] != "DNS" || row["visibility"] != "query" || row["domain"] != "lookup.example" {
		t.Fatalf("lost explicit DNS name: %v", row)
	}
}
