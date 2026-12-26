package main

import (
	"bufio"
	"context"
	"crypto/ed25519"
	"crypto/rand"
	"crypto/tls"
	"crypto/x509"
	"errors"
	"fmt"
	"io"
	"math/big"
	"net"
	"net/http"
	"net/netip"
	"slices"
	"strings"
	"sync/atomic"
	"testing"
	"time"

	"golang.org/x/net/dns/dnsmessage"
	"lunanet/tailnet"
)

func TestFetchOnlyExplicitActiveRoute(t *testing.T) {
	const id = "11111111-2222-3333-4444-555555555555"
	r := testRouter(t, profile{Route: id, NoDirect: true, DNSFallback: "direct"})
	r.conf.Env.Servers = []string{"192.168.1.1"}
	for _, name := range []string{"", "provider:test", "group:anything", "lan", "direct", id} {
		if _, err := r.downloadRoute(name); err == nil {
			t.Fatalf("permitted %q", name)
		}
	}
	l := addTestLink(r, connection{Kind: "wg", ID: id}, &testPath{})
	l.conf.DNS = []string{"10.0.0.2"}
	f, err := r.downloadRoute(id)
	if err != nil || !slices.Equal(f.servers, l.conf.DNS) {
		t.Fatalf("wrong resolver for %s: %v", id, err)
	}
	if err := r.configure(settings{}, -1); err != nil {
		t.Fatal(err)
	}
	if f.ctx.Err() == nil {
		t.Fatal("stale route remains usable")
	}
	r.conf.Env.Servers = []string{"192.168.1.1"}
	f, err = r.downloadRoute("direct")
	if err != nil || !slices.Equal(f.servers, r.conf.Env.Servers) {
		t.Fatal("wrong direct resolver")
	}
	node := &testPath{status: tailnet.Status{State: "Running"}}
	addTestLink(r, connection{Kind: "tail", ID: id}, node)
	if _, err := r.downloadRoute(id); err == nil {
		t.Fatal("tailnet without an exit was accepted")
	}
	node.status.ExitReady = true
	if f, err := r.downloadRoute(id); err != nil || len(f.servers) > 0 {
		t.Fatal("tailnet selected a system resolver")
	}
	r.stop()
	if _, err := r.fetch(id, "https://example.org", true); err == nil {
		t.Fatal("inactive router performed a download")
	}
}

func TestFetchRejectsUnsafeEndpointsBeforeDial(t *testing.T) {
	f := downloadRoute{dnsSession: testDNS(t, profile{}), id: "a", servers: []string{"10.0.0.1"}}
	for _, u := range []string{
		"http://example.org", "https://user:pass@example.org/", "https://example.org/#redirect",
		"https://localhost", "https://camera.local", "https://host.private.ts.net",
		"https://127.0.0.1", "https://10.0.2.2", "https://100.100.100.100", "https://169.254.169.254",
		"https://192.168.1.1", "https://[::1]", "https://[fc00::1]", "https://[::ffff:127.0.0.1]",
		"https://[64:ff9b::7f00:1]", "https://[2002:7f00:1::]", "https://[2001:db8::1]",
	} {
		if _, err := f.download(u, true, nil); !errors.Is(err, errEndpoint) {
			t.Errorf("accepted %s", u)
		}
	}
}

func TestFetchRejectsPrivateDNSAnswers(t *testing.T) {
	f := downloadRoute{dnsSession: testDNS(t, profile{}), id: "a", servers: []string{"10.0.0.1"}}
	var attempts []string
	f.open = func(_ context.Context, _ uint64, id, proto string, dst netip.AddrPort) (net.Conn, error) {
		attempts = append(attempts, proto)
		if id != "a" || dst.String() != "10.0.0.1:53" {
			t.Error("dialed unsafe target")
			return nil, errOffline
		}
		return dnsPeer(proto, func(b []byte) []byte {
			var q dnsmessage.Message
			if err := q.Unpack(b); err != nil {
				return nil
			}
			if proto == "udp" {
				q.Response, q.Truncated = true, true
				reply, _ := q.Pack()
				return reply
			}
			return answer(q, []tailnet.Peer{{Name: "lists.example.org", IPs: []string{"93.184.216.34", "192.168.0.5"}}}, dnsmessage.RCodeSuccess)
		}), nil
	}
	if _, err := f.dial(t.Context(), "lists.example.org", 443); !errors.Is(err, errEndpoint) || !slices.Equal(attempts, []string{"udp", "tcp"}) {
		t.Fatalf("expected rejection of a mixed public/private reply after TCP retry, attempts %v, error %v", attempts, err)
	}
}

func fetchTLS(t *testing.T) (server, client *tls.Config) {
	t.Helper()
	pub, priv, err := ed25519.GenerateKey(rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	cert := &x509.Certificate{
		SerialNumber: big.NewInt(1), DNSNames: []string{"lists.example.org"}, IPAddresses: []net.IP{net.ParseIP("2606:4700:4700::1111")},
		NotBefore: time.Now().Add(-time.Minute), NotAfter: time.Now().Add(time.Hour),
	}
	der, err := x509.CreateCertificate(rand.Reader, cert, cert, pub, priv)
	if err != nil {
		t.Fatal(err)
	}
	leaf, err := x509.ParseCertificate(der)
	if err != nil {
		t.Fatal(err)
	}
	roots := x509.NewCertPool()
	roots.AddCert(leaf)
	return &tls.Config{Certificates: []tls.Certificate{{Certificate: [][]byte{der}, PrivateKey: priv}}}, &tls.Config{RootCAs: roots}
}

func TestFetchUsesPinnedRouteForDNSAndHTTPS(t *testing.T) {
	server, client := fetchTLS(t)
	for _, tc := range []struct {
		url, body string
		code      int
		ip        bool
	}{
		{"https://lists.example.org/hosts", "0.0.0.0 tracker.example.org\n", 200, false},
		{"https://[2606:4700:4700::1111]/ip", "93.184.216.34", 200, true},
		{"https://lists.example.org/redirect", "0.0.0.0 tracker.example.org", 302, false},
	} {
		t.Run(tc.url, func(t *testing.T) {
			f := downloadRoute{dnsSession: testDNS(t, profile{}), id: "a", servers: []string{"10.0.0.1"}}
			var lookups, requests atomic.Int32
			f.open = func(ctx context.Context, epoch uint64, id, proto string, dst netip.AddrPort) (net.Conn, error) {
				if id != "a" || epoch != f.epoch {
					t.Error("route changed")
					return nil, errOffline
				}
				if proto == "udp" && dst.String() == "10.0.0.1:53" {
					lookups.Add(1)
					return dnsPeer(proto, func(b []byte) []byte {
						var q dnsmessage.Message
						if err := q.Unpack(b); err != nil {
							return nil
						}
						return answer(q, []tailnet.Peer{{Name: "lists.example.org", IPs: []string{"93.184.216.34"}}}, dnsmessage.RCodeSuccess)
					}), nil
				}
				if proto != "tcp" || dst.Port() != 443 || dst.Addr().String() != "93.184.216.34" && dst.Addr().String() != "2606:4700:4700::1111" {
					t.Errorf("unexpected upstream: %s %v", proto, dst)
					return nil, errOffline
				}
				requests.Add(1)
				app, peer := net.Pipe()
				go func() {
					defer peer.Close()
					peer.SetDeadline(time.Now().Add(3 * time.Second))
					conn := tls.Server(peer, server)
					req, err := http.ReadRequest(bufio.NewReader(conn))
					if err != nil || req.Method != "GET" || req.Header.Get("User-Agent") != "" {
						t.Errorf("unexpected request: %v", err)
						return
					}
					fmt.Fprintf(conn, "HTTP/1.1 %d Status\r\nLocation: https://refused.example.org/\r\nContent-Length: %d\r\n\r\n%s", tc.code, len(tc.body), tc.body)
				}()
				return app, nil
			}
			got, err := f.download(tc.url, tc.ip, client)
			if tc.code == 200 && (got != tc.body || err != nil) || tc.code == 302 && err == nil {
				t.Fatalf("unexpected result %q, %v", got, err)
			}
			if requests.Load() != 1 || tc.ip && lookups.Load() != 0 || !tc.ip && lookups.Load() != 1 {
				t.Fatalf("requests %d, lookups %d", requests.Load(), lookups.Load())
			}
		})
	}
}

func TestFetchContentValidation(t *testing.T) {
	for _, tc := range []struct {
		body string
		ip   bool
	}{
		{"", false}, {"<html>error</html>", false}, {"test.invalid\x00", false}, {strings.Repeat("x", maxFilterBytes+1), false},
		{"127.0.0.1", true}, {"{\"ip\":\"8.8.8.8\"}", true}, {"8.8.8.8\n1.1.1.1", true},
	} {
		resp := &http.Response{StatusCode: 200, ContentLength: -1, Body: io.NopCloser(strings.NewReader(tc.body))}
		if _, err := downloadText(resp, tc.ip); err == nil {
			t.Errorf("accepted invalid %d-byte response", len(tc.body))
		}
	}
}
