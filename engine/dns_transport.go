package main

import (
	"bytes"
	"context"
	"crypto/tls"
	"crypto/x509"
	"encoding/binary"
	"errors"
	"io"
	"mime"
	"net"
	"net/http"
	"net/http/httptrace"
	"net/netip"
	"net/url"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"

	"github.com/quic-go/quic-go"
)

type resolverEndpoint struct {
	addr                  netip.AddrPort
	transport, host, path string
}

func validResolver(setting string) bool {
	_, ok := parseResolver(setting, "udp")
	return setting == "" || ok
}

// The address is always numeric. An authority identifies the certificate
// and HTTP origin only. It must never cause a bootstrap DNS query.
func parseResolver(setting, client string) (resolverEndpoint, bool) {
	raw, spec, encrypted := strings.Cut(setting, "#")
	ip, err := netip.ParseAddr(raw)
	if err != nil || ip.IsUnspecified() || ip.IsMulticast() || ip.Is4In6() || ip.Zone() != "" {
		return resolverEndpoint{}, false
	}
	if !encrypted {
		return resolverEndpoint{addr: netip.AddrPortFrom(ip, 53), transport: client}, true
	}
	r := resolverEndpoint{transport: "tls"}
	port := uint16(853)
	if rest, ok := strings.CutPrefix(spec, "https://"); ok {
		r.transport, port = "https", 443
		host, path, found := strings.Cut(rest, "/")
		if !found || len(path) > 254 {
			return resolverEndpoint{}, false
		}
		spec, r.path = host, "/"+path
		if strings.Contains(r.path, "//") {
			return resolverEndpoint{}, false
		}
		for segment := range strings.SplitSeq(path, "/") {
			if segment == "." || segment == ".." {
				return resolverEndpoint{}, false
			}
			for _, c := range segment {
				if !(c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z' || c >= '0' && c <= '9' || strings.ContainsRune("-_.~", c)) {
					return resolverEndpoint{}, false
				}
			}
		}
	} else if rest, ok := strings.CutPrefix(spec, "quic://"); ok {
		r.transport, spec = "quic", rest
	}
	host, number, custom := strings.Cut(spec, ":")
	if !validDNSHost(host) || !strings.ContainsAny(host, "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ") {
		return resolverEndpoint{}, false
	}
	if custom {
		n, err := strconv.ParseUint(number, 10, 16)
		if err != nil || n == 0 || number[0] == '0' {
			return resolverEndpoint{}, false
		}
		port = uint16(n)
	}
	r.host, r.addr = strings.ToLower(host), netip.AddrPortFrom(ip, port)
	return r, true
}

func (r resolverEndpoint) protocol() string {
	if r.transport == "udp" || r.transport == "quic" {
		return "udp"
	}
	return "tcp"
}

var errBadDNSReply = errors.New("invalid resolver reply")

// Keep each exchange on the connected socket supplied by the route. The
// original query belongs to the app and can be needed again for a backup.
func (r resolverEndpoint) exchange(ctx context.Context, conn net.Conn, query []byte, roots *x509.CertPool, allowed func() bool, sent func() error) ([]byte, error) {
	authorize := func() error {
		if err := ctx.Err(); err != nil {
			return err
		}
		if allowed != nil && !allowed() {
			return errOffline
		}
		return nil
	}
	config := &tls.Config{ServerName: r.host, RootCAs: roots, MinVersion: tls.VersionTLS12}
	if r.transport == "https" || r.transport == "quic" {
		wire := bytes.Clone(query)
		binary.BigEndian.PutUint16(wire, 0)
		var reply []byte
		var err error
		if r.transport == "https" {
			reply, err = r.https(ctx, conn, wire, config, authorize, sent)
		} else {
			reply, err = r.quic(ctx, conn, wire, config, authorize, sent)
		}
		if err != nil {
			return nil, err
		}
		if len(reply) < 12 || binary.BigEndian.Uint16(reply) != 0 {
			return nil, errBadDNSReply
		}
		copy(reply[:2], query[:2])
		return reply, nil
	}
	if r.transport == "tls" {
		secure := tls.Client(conn, config)
		if err := secure.HandshakeContext(ctx); err != nil {
			return nil, err
		}
		conn = secure
	}
	if err := authorize(); err != nil {
		return nil, err
	}
	stream := r.transport != "udp"
	if err := writeFrame(conn, stream, query); err != nil {
		return nil, err
	}
	if err := sent(); err != nil {
		return nil, err
	}
	return readFrame(conn, stream)
}

const dnsMediaType = "application/dns-message"

func (r resolverEndpoint) https(ctx context.Context, conn net.Conn, wire []byte, config *tls.Config, authorize, sent func() error) ([]byte, error) {
	config.NextProtos = []string{"h2", "http/1.1"}
	secure := tls.Client(conn, config)
	if err := secure.HandshakeContext(ctx); err != nil {
		return nil, err
	}
	host := r.host
	if port := r.addr.Port(); port != 443 {
		host = net.JoinHostPort(host, strconv.Itoa(int(port)))
	}
	u := url.URL{Scheme: "https", Host: host, Path: r.path}
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, u.String(), bytes.NewReader(wire))
	if err != nil {
		return nil, errOffline
	}
	req.Header.Set("Accept", dnsMediaType)
	req.Header.Set("Content-Type", dnsMediaType)
	req.Header.Set("User-Agent", "")
	// One authenticated connection, no proxy, retries, redirects or cookies.
	var once sync.Once
	tr := &http.Transport{
		ForceAttemptHTTP2: true, DisableCompression: true, DisableKeepAlives: true,
		MaxResponseHeaderBytes: 32 << 10,
		DialTLSContext: func(context.Context, string, string) (net.Conn, error) {
			var c net.Conn
			once.Do(func() { c = secure })
			if c == nil {
				return nil, errOffline
			}
			return c, nil
		},
	}
	defer tr.CloseIdleConnections()
	if err := authorize(); err != nil {
		return nil, err
	}
	// WroteRequest can run on a transport goroutine. Charge on this
	// goroutine, including a completed write followed by a read timeout.
	var wrote atomic.Bool
	trace := &httptrace.ClientTrace{WroteRequest: func(info httptrace.WroteRequestInfo) {
		if info.Err == nil {
			wrote.Store(true)
		}
	}}
	res, err := tr.RoundTrip(req.WithContext(httptrace.WithClientTrace(ctx, trace)))
	if res != nil {
		defer res.Body.Close()
	}
	if wrote.Load() || res != nil {
		if limit := sent(); limit != nil {
			return nil, limit
		}
	}
	if err != nil {
		return nil, err
	}
	if res.StatusCode < 200 || res.StatusCode > 299 {
		return nil, errOffline
	}
	media, _, err := mime.ParseMediaType(res.Header.Get("Content-Type"))
	if err != nil || media != dnsMediaType || res.Header.Get("Content-Encoding") != "" || res.ContentLength > 65535 {
		return nil, errBadDNSReply
	}
	b, err := io.ReadAll(io.LimitReader(res.Body, 65536))
	if len(b) > 65535 {
		return nil, errBadDNSReply
	}
	return b, err
}

// quic-go expects a PacketConn. A route gives us a connected datagram
// socket, which only exchanges packets with this one numeric peer.
type resolverPackets struct {
	net.Conn
	peer *net.UDPAddr
}

func (p resolverPackets) ReadFrom(b []byte) (int, net.Addr, error) {
	n, err := p.Read(b)
	return n, p.peer, err
}

func (p resolverPackets) WriteTo(b []byte, addr net.Addr) (int, error) {
	udp, ok := addr.(*net.UDPAddr)
	if !ok || udp.AddrPort() != p.peer.AddrPort() {
		return 0, errOffline
	}
	return p.Write(b)
}

func (r resolverEndpoint) quic(ctx context.Context, conn net.Conn, wire []byte, config *tls.Config, authorize, sent func() error) ([]byte, error) {
	config.MinVersion, config.NextProtos = tls.VersionTLS13, []string{"doq"}
	p := resolverPackets{conn, net.UDPAddrFromAddrPort(r.addr)}
	session, err := quic.Dial(ctx, p, p.peer, config, &quic.Config{
		MaxIncomingStreams: -1, MaxIncomingUniStreams: -1,
		DisablePathMTUDiscovery: true, InitialPacketSize: 1200,
	})
	if err != nil {
		return nil, err
	}
	defer session.CloseWithError(0, "")
	stream, err := session.OpenStreamSync(ctx)
	if err != nil {
		return nil, err
	}
	if deadline, ok := ctx.Deadline(); ok {
		stream.SetDeadline(deadline)
	}
	if err := authorize(); err != nil {
		return nil, err
	}
	if err := writeFrame(stream, true, wire); err != nil {
		return nil, err
	}
	if err := sent(); err != nil {
		return nil, err
	}
	if err := stream.Close(); err != nil {
		return nil, err
	}
	reply, err := readFrame(stream, true)
	if err != nil {
		return nil, err
	}
	// A standard single-question exchange has exactly one response and FIN.
	var extra [1]byte
	if n, err := stream.Read(extra[:]); n != 0 || err != io.EOF {
		if n == 0 && err != nil {
			return nil, err
		}
		return nil, errBadDNSReply
	}
	return reply, nil
}
