package main

import (
	"bytes"
	"context"
	"crypto/tls"
	"crypto/x509"
	"encoding/binary"
	"errors"
	"fmt"
	"io"
	"log"
	"net"
	"net/http"
	"net/http/httptest"
	"net/netip"
	"slices"
	"sync/atomic"
	"testing"
	"time"

	"github.com/quic-go/quic-go"
	"golang.org/x/net/dns/dnsmessage"
)

func TestDNSRequiresExplicitBootstrapAndSafeAuthority(t *testing.T) {
	for _, bad := range []string{
		"host#https://dns.test/query", "0.0.0.0#quic://dns.test", "192.0.2.2#http://dns.test/query",
		"192.0.2.2#https://dns.test", "192.0.2.2#https://user@dns.test/query", "192.0.2.2#https://dns.test/query?secret",
		"192.0.2.2#https://dns.test//test", "192.0.2.2#https://dns.test/../test", "192.0.2.2#https://dns.test/a%20b",
		"192.0.2.2#quic://dns.test/", "192.0.2.2#quic://dns.test:0", "192.0.2.2#quic://192.0.2.2",
		"192.0.2.2#dns.test:65536", "192.0.2.2#dns.test:001", "192.0.2.2#dns.test:80/path",
	} {
		if validResolver(bad) {
			t.Errorf("accepted %q", bad)
		}
	}
}

func TestDNSEncryptedBackupStaysOnItsRoute(t *testing.T) {
	const primary = "2001:db8::2#https://dns.test:4443/service/dns-query"
	const backup = "192.0.2.2#quic://second.test"
	wire, _ := dnsQuery(t, "site.test", dnsmessage.TypeA)
	for _, route := range []string{"a", "b"} {
		s := testDNS(t, profile{Route: "a", DNSFallback: route, BackupResolver: backup,
			Rules: []rule{{Enabled: true, Name: "Example", Domains: "site.test", Resolver: primary}}})
		var calls []string
		s.open = func(_ context.Context, _ uint64, id, proto string, addr netip.AddrPort) (net.Conn, error) {
			calls = append(calls, id+"/"+proto+"/"+addr.String())
			return nil, context.DeadlineExceeded
		}
		got := parseDNS(t, s.resolve(packet{Protocol: "tcp"}, 1234, wire))
		if got.RCode != dnsmessage.RCodeServerFailure || !slices.Equal(calls, []string{"a/tcp/[2001:db8::2]:4443", route + "/udp/192.0.2.2:853"}) {
			t.Fatalf("unexpected encrypted path %v", calls)
		}
		info := s.r.stats.poll()[0]["details"].(map[string]any)
		misses := info["dnsPrevious"].([]resolverMiss)
		if len(misses) != 1 || misses[0].Server != primary || misses[0].Backup || misses[0].Result != "TIMEOUT" ||
			info["dnsEndpoint"] != backup || info["dnsTransport"] != "quic" || info["dnsServerName"] != "second.test" ||
			info["dnsElapsedMs"] == nil || info["dnsBackupRoute"] != true {
			t.Fatalf("bad retry evidence: %+v", info)
		}
	}
	s := testDNS(t, profile{Route: "a", Resolver: backup, DNSFallback: "a", BackupResolver: "192.0.2.2#quic://SECOND.test:853"})
	if len(s.r.dnsTargets("a", decision{Resolver: backup}, "udp")) != 1 {
		t.Fatal("identical endpoint offered twice")
	}
}

func TestDNSOverHTTPS(t *testing.T) {
	for _, h2 := range []bool{false, true} {
		t.Run(fmt.Sprint("HTTP2=", h2), func(t *testing.T) {
			wire, q := dnsQuery(t, "web.test", dnsmessage.TypeAAAA)
			saved := bytes.Clone(wire)
			var requests atomic.Int32
			server := httptest.NewUnstartedServer(http.HandlerFunc(func(w http.ResponseWriter, req *http.Request) {
				requests.Add(1)
				payload, err := io.ReadAll(req.Body)
				if err != nil || len(payload) != len(wire) || binary.BigEndian.Uint16(payload) != 0 || !bytes.Equal(payload[2:], wire[2:]) ||
					req.Method != "POST" || req.Header.Get("Content-Type") != dnsMediaType || req.Header.Get("Accept") != dnsMediaType ||
					req.TLS.ServerName != "example.com" || req.Host != "example.com:9443" || (req.ProtoMajor == 2) != h2 {
					t.Error("incorrect DNS request or TLS authority")
				}
				w.Header().Set("Content-Type", dnsMediaType)
				switch req.RequestURI {
				case "/redirect":
					http.Redirect(w, req, "/ok", http.StatusTemporaryRedirect)
					return
				case "/html":
					w.Header().Set("Content-Type", "text/html")
				case "/large":
					_, _ = w.Write(make([]byte, 65536))
					return
				case "/wrong-id":
					payload[0] = 1
				case "/ok":
				default:
					t.Error("unexpected request path")
				}
				payload[2] |= 0x80
				_, _ = w.Write(payload)
			}))
			server.EnableHTTP2 = h2
			server.Config.ErrorLog = log.New(io.Discard, "", 0)
			server.StartTLS()
			defer server.Close()
			roots := x509.NewCertPool()
			roots.AddCert(server.Certificate())
			for _, tc := range []struct {
				host, path             string
				allowed, send, success bool
			}{
				{"example.com", "ok", true, true, true},
				{"example.com", "ok", false, false, false},
				{"untrusted.test", "ok", true, false, false},
				{"example.com", "redirect", true, true, false},
				{"example.com", "html", true, true, false},
				{"example.com", "large", true, true, false},
				{"example.com", "wrong-id", true, true, false},
			} {
				endpoint, ok := parseResolver("192.0.2.8#https://"+tc.host+":9443/"+tc.path, "udp")
				if !ok {
					t.Fatal("invalid test endpoint")
				}
				conn, err := net.DialTimeout("tcp", server.Listener.Addr().String(), time.Second)
				if err != nil {
					t.Fatal(err)
				}
				ctx, cancel := context.WithTimeout(t.Context(), 3*time.Second)
				before := requests.Load()
				sent := 0
				resp, err := endpoint.exchange(ctx, conn, wire, roots, func() bool { return tc.allowed }, func() error { sent++; return nil })
				cancel()
				conn.Close()
				if (err == nil) != tc.success || tc.success && !validReply(q, resp) || !bytes.Equal(saved, wire) ||
					(sent == 1) != tc.send || requests.Load()-before != int32(sent) {
					t.Fatalf("%+v sent %d, got %v", tc, sent, err)
				}
			}
		})
	}
}

func TestDNSOverQUIC(t *testing.T) {
	// The loopback endpoint uses a test certificate for example.com.
	cert := httptest.NewTLSServer(nil)
	defer cert.Close()
	roots := x509.NewCertPool()
	roots.AddCert(cert.Certificate())
	listener, err := quic.ListenAddr("127.0.0.1:0", &tls.Config{Certificates: cert.TLS.Certificates, NextProtos: []string{"doq"}}, nil)
	if err != nil {
		t.Fatal(err)
	}
	defer listener.Close()
	for _, mode := range []string{"ok", "extra", "wrong-id"} {
		t.Run(mode, func(t *testing.T) {
			wire, q := dnsQuery(t, "quic.test", dnsmessage.TypeA)
			ctx, cancel := context.WithTimeout(t.Context(), 4*time.Second)
			defer cancel()
			result := make(chan error, 1)
			go func() {
				c, err := listener.Accept(ctx)
				if err != nil {
					result <- err
					return
				}
				st, err := c.AcceptStream(ctx)
				if err != nil {
					result <- err
					return
				}
				payload, err := readFrame(st, true)
				var extra [1]byte
				n, end := st.Read(extra[:])
				if err != nil || len(payload) != len(wire) || binary.BigEndian.Uint16(payload) != 0 ||
					!bytes.Equal(payload[2:], wire[2:]) || n != 0 || end != io.EOF ||
					c.ConnectionState().TLS.ServerName != "example.com" {
					result <- errors.New("invalid DoQ frame, SNI or FIN")
					return
				}
				payload[2] |= 0x80
				if mode == "wrong-id" {
					payload[1] = 1
				}
				if err := writeFrame(st, true, payload); err != nil {
					result <- err
					return
				}
				if mode == "extra" {
					_, _ = st.Write([]byte{1})
				}
				result <- st.Close()
			}()
			endpoint, ok := parseResolver("127.0.0.1#quic://example.com:"+fmt.Sprint(listener.Addr().(*net.UDPAddr).Port), "tcp")
			if !ok {
				t.Fatal("invalid test endpoint")
			}
			conn, err := net.Dial(endpoint.protocol(), endpoint.addr.String())
			if err != nil {
				t.Fatal(err)
			}
			defer conn.Close()
			resp, err := endpoint.exchange(ctx, conn, wire, roots, nil, func() error { return nil })
			if (mode == "ok" && (err != nil || !validReply(q, resp))) || (mode != "ok" && err != errBadDNSReply) {
				t.Fatalf("DoQ mode %s returned %v, %d bytes", mode, err, len(resp))
			}
			if err := <-result; err != nil {
				t.Fatal(err)
			}
		})
	}
}
