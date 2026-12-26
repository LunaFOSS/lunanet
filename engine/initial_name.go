package main

import (
	"bytes"
	"encoding/binary"
	"strconv"
)

const (
	initialNameLimit = 64 << 10
	httpHeadLimit    = 32 << 10
)

// data is the accumulated start of a TCP stream. Only wait for more data
// while it can still complete a ClientHello or an HTTP/1 request head.
func inspectInitialName(data []byte) (name, source string, done bool) {
	if len(data) == 0 {
		return "", "", false
	}
	if data[0] == 22 {
		hello, done := firstClientHello(data[:min(len(data), initialNameLimit)])
		if hello == nil {
			return "", "", done || len(data) >= initialNameLimit
		}
		host, outer := clientHelloName(hello)
		if host == "" {
			return "", "", true
		}
		if outer {
			return host, "outer", true
		}
		return host, "tls", true
	}
	head, done := firstHTTPHead(data)
	if head.host == "" {
		return "", "", done || len(data) >= httpHeadLimit
	}
	return head.host, "http", true
}

// The four-byte handshake header can itself straddle TLS records. Find
// the end before joining fragments so partial reads don't keep copying
// the same handshake. A single record can be read directly in place.
func firstClientHello(wire []byte) (hello []byte, done bool) {
	var header [4]byte
	size := 0
	for pos := 0; ; {
		record := wire[pos:]
		if len(record) > 0 && record[0] != 22 ||
			len(record) > 1 && record[1] != 3 ||
			len(record) > 2 && record[2] > 4 {
			return nil, true
		}
		if len(record) < 5 {
			return nil, false
		}
		n := int(binary.BigEndian.Uint16(record[3:5]))
		if n == 0 || n > 16384 || size+n > initialNameLimit {
			return nil, true
		}
		if size < len(header) {
			filled := size + copy(header[size:], record[5:min(len(record), 5+n)])
			if filled > 0 && header[0] != 1 {
				return nil, true
			}
		}
		need := 4 + int(binary.BigEndian.Uint32(header[:])&0xffffff)
		if need > initialNameLimit {
			return nil, true
		}
		if len(record) < n+5 {
			return nil, false
		}
		size += n
		pos += 5 + n
		if size < need {
			continue
		}
		if size == n {
			return record[5 : 5+need], true
		}
		hello = make([]byte, 0, need)
		for len(hello) < need {
			n := int(binary.BigEndian.Uint16(wire[3:5]))
			hello = append(hello, wire[5:5+min(n, need-len(hello))]...)
			wire = wire[5+n:]
		}
		return hello, true
	}
}

type httpHead struct {
	method, target []byte
	host           string
	websocket      bool
}

func methodByte(ch byte) bool { return ch >= 'A' && ch <= 'Z' || ch == '-' }

func firstHTTPHead(data []byte) (head httpHead, done bool) {
	if len(data) != 0 && !methodByte(data[0]) {
		return head, true
	}
	data = data[:min(len(data), httpHeadLimit)]
	line, headers, complete := bytes.Cut(data, []byte("\r\n"))
	if !complete {
		line = bytes.TrimSuffix(line, []byte("\r"))
	}
	if len(line) > 8192 {
		return head, true
	}
	method, rest, _ := bytes.Cut(line, []byte(" "))
	if len(method) > 24 {
		return head, true
	}
	for _, ch := range method {
		if !methodByte(ch) {
			return head, true
		}
	}
	target, vers, ok := bytes.Cut(rest, []byte(" "))
	if !complete {
		if !ok {
			return head, false
		}
		possible := bytes.HasPrefix([]byte("HTTP/1.0"), vers) || bytes.HasPrefix([]byte("HTTP/1.1"), vers)
		return head, len(target) == 0 || !possible
	}
	if !ok || len(target) == 0 || (!bytes.Equal(vers, []byte("HTTP/1.0")) && !bytes.Equal(vers, []byte("HTTP/1.1"))) {
		return head, true
	}
	head.method, head.target = method, target
	var host []byte
	for {
		var h []byte
		h, headers, ok = bytes.Cut(headers, []byte("\r\n"))
		if !ok {
			return head, false
		}
		if len(h) == 0 {
			// A later Host could conflict. Require a complete header block.
			if len(host) != 0 {
				head.host = logHostname(string(host))
			}
			return head, true
		}
		if h[0] == ' ' || h[0] == '\t' {
			return head, true
		}
		key, v, present := bytes.Cut(h, []byte(":"))
		if !present {
			return head, true
		}
		if bytes.EqualFold(key, []byte("Upgrade")) && bytes.EqualFold(bytes.TrimSpace(v), []byte("websocket")) {
			head.websocket = true
		}
		if !bytes.EqualFold(key, []byte("Host")) {
			continue
		}
		if host != nil {
			return head, true
		}
		value, port, hasPort := bytes.Cut(bytes.Trim(v, " \t"), []byte(":"))
		if len(value) == 0 || len(value) > 254 {
			return head, true
		}
		if hasPort {
			if _, err := strconv.ParseUint(string(port), 10, 16); err != nil {
				return head, true
			}
		}
		host = value
	}
}
