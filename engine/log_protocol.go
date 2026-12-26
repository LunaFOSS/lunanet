package main

import (
	"bytes"
	"encoding/binary"
	"net/netip"
	"strconv"

	"golang.org/x/crypto/cryptobyte"
)

// Enrich the copy leaving the engine without altering the original decision.
func (e *event) enrichLog(row map[string]any) {
	info, _ := row["details"].(map[string]any)
	if e.p.Query {
		row["applicationProtocol"] = "DNS"
		return
	}
	// A blocked request never enters the sent prefix. A capture limit
	// can also end before the name used to select the route.
	if source := e.p.websiteSource; source != "" {
		row["visibility"] = source
		switch source {
		case "tls", "outer":
			row["applicationProtocol"] = "TLS"
			return
		case "quic":
			row["applicationProtocol"] = "QUIC"
			return
		case "http":
			row["applicationProtocol"] = "HTTP"
		}
	}
	if hint, ok := info["dnsHint"].(string); ok && hint != "" && e.p.Domain == "" {
		row["domain"], row["visibility"] = hint, "inferred"
	}
	sent, received := e.sent, e.received
	if e.sentPart.prefix != nil {
		sent = e.sentPart.prefix
	}
	if e.receivedPart.prefix != nil {
		received = e.receivedPart.prefix
	}
	if e.p.Protocol == "udp" {
		if name := datagramProtocol(sent, received, e.p.Port); name != "" {
			row["applicationProtocol"] = name
		}
		return
	}
	if e.p.Protocol != "tcp" {
		return
	}
	client := func(s string) bool { return bytes.HasPrefix(sent, []byte(s)) }
	server := func(s string) bool { return bytes.HasPrefix(received, []byte(s)) }
	switch {
	case client("PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n"):
		row["applicationProtocol"] = "HTTP/2"
	case isTLSHello(sent) || isTLSHello(received):
		row["applicationProtocol"] = "TLS"
		if host, outer := tlsLogName(sent); host != "" {
			row["domain"], row["visibility"] = host, "tls"
			if outer {
				row["visibility"] = "outer"
			}
		}
	case client("SSH-") || server("SSH-"):
		row["applicationProtocol"] = "SSH"
	case server("RFB "):
		row["applicationProtocol"] = "VNC"
	case server("* OK ") && e.p.Port == 143:
		row["applicationProtocol"] = "IMAP"
	case server("+OK") && e.p.Port == 110:
		row["applicationProtocol"] = "POP3"
	case client("EHLO ") || client("HELO ") || (server("220 ") && (e.p.Port == 25 || e.p.Port == 587)):
		row["applicationProtocol"] = "SMTP"
	case server("220 ") && e.p.Port == 21:
		row["applicationProtocol"] = "FTP"
	case len(sent) >= 10 && sent[0] == 16 && bytes.Contains(sent[:min(len(sent), 12)], []byte("\x00\x04MQTT")):
		row["applicationProtocol"] = "MQTT"
	case client("\x13BitTorrent protocol"):
		row["applicationProtocol"] = "BitTorrent"
	default:
		logHTTP(row, info, sent, received)
	}
}

func logHostname(host string) string {
	host = hostname(host)
	if !validDNSName(host, true) {
		return ""
	}
	if _, err := netip.ParseAddr(host); err == nil {
		return ""
	}
	return host
}

func logHTTP(row, info map[string]any, sent, received []byte) {
	head, _ := firstHTTPHead(sent)
	if len(head.method) == 0 {
		return
	}
	if head.host != "" {
		row["domain"], row["visibility"] = head.host, "http"
	}
	row["applicationProtocol"] = "HTTP"
	if info != nil {
		info["httpMethod"] = string(head.method)
		path, _, _ := bytes.Cut(head.target, []byte("?"))
		info["httpPath"] = eventLabel(string(path))
		if len(received) >= 12 && bytes.HasPrefix(received, []byte("HTTP/1.")) && received[8] == ' ' {
			if status, err := strconv.Atoi(string(received[9:12])); err == nil && status >= 100 && status <= 599 {
				info["httpStatus"] = status
			}
		}
	}
	if head.websocket && bytes.HasPrefix(received, []byte("HTTP/1.1 101 ")) {
		row["applicationProtocol"] = "WebSocket"
	}
}

func isTLSHello(wire []byte) bool {
	return len(wire) >= 6 && wire[0] == 22 && wire[1] == 3 && wire[2] <= 4 && (wire[5] == 1 || wire[5] == 2)
}

func tlsLogName(wire []byte) (string, bool) {
	message, _ := firstClientHello(wire)
	if message == nil {
		return "", false
	}
	return clientHelloName(message)
}

func clientHelloName(message []byte) (string, bool) {
	data := cryptobyte.String(message)
	var hello, extensions, tmp cryptobyte.String
	if !data.Skip(1) || !data.ReadUint24LengthPrefixed(&hello) || !hello.Skip(34) ||
		!hello.ReadUint8LengthPrefixed(&tmp) || !hello.ReadUint16LengthPrefixed(&tmp) || !hello.ReadUint8LengthPrefixed(&tmp) ||
		!hello.ReadUint16LengthPrefixed(&extensions) || !hello.Empty() {
		return "", false
	}
	host := ""
	outer := false
	for !extensions.Empty() {
		var kind uint16
		var value cryptobyte.String
		if !extensions.ReadUint16(&kind) || !extensions.ReadUint16LengthPrefixed(&value) {
			return "", false
		}
		if kind == 0xfe0d {
			outer = true
		}
		if kind != 0 {
			continue
		}
		var list, name cryptobyte.String
		if host != "" || !value.ReadUint16LengthPrefixed(&list) || !value.Empty() || len(list) == 0 || list[0] != 0 ||
			!list.Skip(1) || !list.ReadUint16LengthPrefixed(&name) || !list.Empty() {
			return "", false
		}
		host = logHostname(string(name))
		if host == "" {
			return "", false
		}
	}
	return host, outer
}

func datagramProtocol(a, b []byte, port int) string {
	for _, p := range [][]byte{a, b} {
		if len(p) < 5 {
			continue
		}
		if p[0]&0xc0 == 0xc0 && len(p) >= 7 {
			version := binary.BigEndian.Uint32(p[1:5])
			n := int(p[5])
			if (version == 1 || version == 0x6b3343cf) && n <= 20 && len(p) > 6+n && p[6+n] <= 20 && len(p) >= 7+n+int(p[6+n]) {
				return "QUIC"
			}
		}
		if len(p) >= 20 && p[0]&0xc0 == 0 && binary.BigEndian.Uint32(p[4:8]) == 0x2112a442 {
			return "STUN"
		}
		if len(p) >= 13 && p[0] == 22 && p[1] == 0xfe && (p[2] == 0xfd || p[2] == 0xff) {
			return "DTLS"
		}
		if port == 123 && len(p) >= 48 && (p[0]>>3&7) == 4 {
			return "NTP"
		}
		if port == 5353 && len(p) >= 12 && (p[2]&0x78) == 0 {
			return "mDNS"
		}
		if bytes.HasPrefix(p, []byte("M-SEARCH * HTTP/1.1")) || (port == 1900 && bytes.HasPrefix(p, []byte("NOTIFY * HTTP/1.1"))) {
			return "SSDP"
		}
	}
	return ""
}
