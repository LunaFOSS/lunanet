package main

import (
	"bytes"
	"encoding/binary"
	"testing"
)

func TestInspectInitialNameFragments(t *testing.T) {
	tls := logTestHello("Front.Example", nil)
	// Each byte occupies a new record, including the handshake length.
	var fragmented []byte
	for _, b := range tls[5:] {
		fragmented = append(fragmented, 22, 3, 3, 0, 1, b)
	}
	for _, test := range []struct {
		wire   []byte
		source string
	}{
		{tls, "tls"},
		{fragmented, "tls"},
		{logTestHello("Front.Example", []byte{0xfe, 0x0d, 0, 2, 0, 0}), "outer"},
		{[]byte("GET / HTTP/1.0\r\nHost: Front.Example\r\n\r\n"), "http"},
		{[]byte("POST /message HTTP/1.1\r\nhOSt: Front.Example.:8080\r\nContent-Length: 5\r\n\r\n"), "http"},
	} {
		for i := 0; i < len(test.wire); i++ {
			if name, source, done := inspectInitialName(test.wire[:i]); done || name != "" || source != "" {
				t.Fatalf("%s decided early at byte %d", test.source, i)
			}
		}
		for _, data := range [][]byte{test.wire, append(bytes.Clone(test.wire), make([]byte, initialNameLimit)...)} {
			before := bytes.Clone(data)
			name, source, done := inspectInitialName(data)
			if !done || name != "front.example" || source != test.source || !bytes.Equal(data, before) {
				t.Fatalf("%s incomplete, inconsistent name or input modified", test.source)
			}
		}
	}
}

func TestInspectInitialNameRejectsInvalidAndAmbiguous(t *testing.T) {
	for i, data := range [][]byte{
		{0}, {22, 2}, {22, 3, 3, 0, 0}, {22, 3, 3, 0xff, 0xff}, {22, 3, 3, 0, 20, 2},
		{22, 3, 3, 0, 10, 1, 0xff, 0xff, 0xff},
		logTestHello("192.0.2.1", nil),
		logTestHello("a.example", []byte{0, 0, 0, 6, 0, 4, 0, 0, 1, 'b'}),
		[]byte("SSH-2.0-OpenSSH"),
		[]byte("PRI * HTTP/2.0\r\n"),
		[]byte("GET / HTTP/1.1\r\nHost: a.example\r\nHost: b.example\r\n\r\n"),
		[]byte("POST / HTTP/1.1\r\n\r\nHost: b.example\r\n\r\n"),
		[]byte("GET / HTTP/1.1\r\nHost: 192.0.2.1:80\r\n\r\n"),
	} {
		if name, source, done := inspectInitialName(data); name != "" || source != "" || !done {
			t.Fatalf("case %d produced a name or requested more input", i)
		}
	}
}

func TestInspectInitialNameBounds(t *testing.T) {
	request := []byte("GET / HTTP/1.1\r\nHost: front.example\r\nX-Fill: ")
	head := append(request, bytes.Repeat([]byte{'x'}, httpHeadLimit-len(request)-4)...)
	head = append(head, "\r\n\r\n"...)
	large := append(bytes.Clone(head[:len(head)-4]), "X\r\n\r\n"...)
	if host, _, done := inspectInitialName(head); host != "front.example" || !done {
		t.Fatal("missing host at exact header limit")
	}
	if host, _, done := inspectInitialName(large); host != "" || !done {
		t.Fatal("read past header limit")
	}
	// Fill four records with a ClientHello that ends at or just past
	// the wire limit. The final padding extension must be present.
	first := len(logTestHello("front.example", nil)) - 5
	for _, extra := range []int{0, 1} {
		pad := initialNameLimit + extra - first - 4*5 - 4
		padding := binary.BigEndian.AppendUint16([]byte{0, 21}, uint16(pad))
		raw := logTestHello("front.example", append(padding, make([]byte, pad)...))
		message := append(bytes.Clone(raw[5:5+first]), raw[first+10:]...)
		var wire []byte
		for len(message) != 0 {
			n := min(16384, len(message))
			wire = binary.BigEndian.AppendUint16(append(wire, 22, 3, 3), uint16(n))
			wire = append(wire, message[:n]...)
			message = message[n:]
		}
		if name, _, done := inspectInitialName(wire); !done || (name == "front.example") != (extra == 0) {
			t.Fatalf("incorrect TLS inspection at %d bytes", len(wire))
		}
	}
}
