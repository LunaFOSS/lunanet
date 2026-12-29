package main

import (
	"context"
	"crypto/x509"
	"encoding/json"
	"errors"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"net/netip"
	"slices"
	"strings"
	"sync/atomic"
	"testing"
	"time"

	"golang.org/x/net/dns/dnsmessage"
)

// Only the chosen tunnel can reach these synthetic services. Even the DNS
// answers are intercepted, so no public host is contacted.
func websiteFixture(t *testing.T, server *httptest.Server, port string) (*router, websiteRequest) {
	t.Helper()
	r, path, req := serviceFixture(t)
	path.open = func(ctx context.Context, proto, address string) (net.Conn, error) {
		switch proto + " " + address {
		case "udp 192.0.2.53:53":
			return dnsPeer(proto, func(wire []byte) []byte {
				var q dnsmessage.Message
				if q.Unpack(wire) != nil || len(q.Questions) != 1 || q.Questions[0].Name.String() != "example.com." {
					t.Error("unexpected DNS question")
					return nil
				}
				return addressAnswer(q, []netip.Addr{netip.MustParseAddr("93.184.216.34")})
			}), nil
		case "tcp 93.184.216.34:" + port:
			return new(net.Dialer).DialContext(ctx, proto, server.Listener.Addr().String())
		default:
			t.Errorf("unexpected %s destination %s", proto, address)
			return nil, errOffline
		}
	}
	return r, websiteRequest{URL: "example.com/a?test=1#private", Epoch: req.Epoch, ID: req.ID, Server: req.Server, Token: req.Token}
}

func TestWebsiteHTTPSChecksChainBeforeGETAndStopsAtRedirect(t *testing.T) {
	var gets atomic.Int32
	server := httptest.NewUnstartedServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		gets.Add(1)
		if r.Method != "GET" || r.URL.RequestURI() != "/a?test=1" || r.Host != "example.com" || r.TLS.ServerName != "example.com" || r.Header.Get("Cookie") != "" {
			t.Error("unexpected HTTP request")
		}
		w.Header().Set("Set-Cookie", "sid=secret; Secure; HttpOnly; SameSite=Strict; Path=/")
		w.Header().Set("Location", "../b#private")
		w.WriteHeader(http.StatusFound)
		io.WriteString(w, "move")
	}))
	server.EnableHTTP2 = true
	server.StartTLS()
	defer server.Close()
	r, req := websiteFixture(t, server, "443")
	result, err := r.checkWebsite(req)
	if err != nil || result.Verified || result.Issue == "" || len(result.Certificates) != 1 || gets.Load() != 0 {
		t.Fatalf("untrusted server must only show its certificate: %+v, %v", result, err)
	}
	roots := x509.NewCertPool()
	roots.AddCert(server.Certificate())
	u, err := websiteURL(req.URL)
	if err != nil {
		t.Fatal(err)
	}
	for _, only := range []bool{true, false} {
		p, err := r.prepareService(serviceRequest{Host: u.Hostname(), Port: 443, ID: req.ID, Server: req.Server, Epoch: req.Epoch})
		if err != nil {
			t.Fatal(err)
		}
		ctx, cancel := context.WithTimeout(p.ctx, 5*time.Second)
		p.ctx = ctx
		out := p.website(u, only, roots)
		cancel()
		if out.Issue != "" || !out.Verified || len(out.Certificates) != 1 || !slices.Contains(out.Certificates[0].Names, "example.com") || out.Certificates[0].Fingerprint != result.Certificates[0].Fingerprint || out.Certificates[0].NotAfter != server.Certificate().NotAfter.UnixMilli() {
			t.Fatalf("missing certificate details: %+v", out)
		}
		if only {
			if gets.Load() != 0 || out.Status != 0 {
				t.Fatal("certificate check sent HTTP")
			}
			continue
		}
		raw, _ := json.Marshal(out)
		if gets.Load() != 1 || out.Status != 302 || out.Protocol != "HTTP/2.0" || out.NextURL != "https://example.com/b" || out.Bytes != 4 || out.IP != "93.184.216.34" || strings.Contains(string(raw), "secret") || strings.Contains(string(raw), "private") || !strings.Contains(string(raw), "SameSite=Strict") {
			t.Fatalf("unexpected redirect response: %s", raw)
		}
		if out.DNSUs <= 0 || out.TCPUs <= 0 || out.TLSUs <= 0 || out.FirstByteUs < out.TLSUs || out.DownloadUs <= 0 || out.TotalUs < out.FirstByteUs {
			t.Fatalf("missing timing: %+v", out)
		}
	}
}

func TestWebsiteHTTPBodyLimitAndPrivateRedirect(t *testing.T) {
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		w.Header().Set("Location", "//10.1.2.3/login")
		w.WriteHeader(http.StatusTemporaryRedirect)
		io.WriteString(w, strings.Repeat("x", websiteBodyLimit+10))
	}))
	defer server.Close()
	r, req := websiteFixture(t, server, "8080")
	req.URL = "http://example.com:8080/test"
	req.CertificateOnly = true
	if _, err := r.checkWebsite(req); err == nil {
		t.Fatal("certificate-only check allowed HTTP")
	}
	req.CertificateOnly = false
	out, err := r.checkWebsite(req)
	if err != nil || out.Issue != "" || out.Protocol != "HTTP/1.1" || out.TLSUs != 0 || !out.Limited || out.Bytes != websiteBodyLimit || out.NextURL != "" || out.RedirectIssue == "" {
		t.Fatalf("unexpected response: %+v, %v", out, err)
	}
}

func TestWebsiteCancellationInterruptsWaitingForHeaders(t *testing.T) {
	started := make(chan struct{})
	server := httptest.NewServer(http.HandlerFunc(func(_ http.ResponseWriter, req *http.Request) {
		close(started)
		select {
		case <-req.Context().Done():
		case <-time.After(5 * time.Second):
		}
	}))
	defer server.Close()
	r, req := websiteFixture(t, server, "80")
	req.URL = "http://example.com"
	done := make(chan error, 1)
	go func() { _, err := r.checkWebsite(req); done <- err }()
	select {
	case <-started:
	case err := <-done:
		t.Fatalf("request stopped before HTTP: %v", err)
	case <-time.After(3 * time.Second):
		t.Fatal("no request")
	}
	websiteChecks.cancel(req.Token)
	select {
	case err := <-done:
		if !errors.Is(err, errLookupChanged) {
			t.Fatalf("cancelled request returned %v", err)
		}
	case <-time.After(2 * time.Second):
		t.Fatal("cancel did not interrupt HTTP")
	}
}

func TestWebsiteDestinationValidationBeforeTraffic(t *testing.T) {
	r, path, req := serviceFixture(t)
	path.open = func(context.Context, string, string) (net.Conn, error) {
		t.Error("preview or stale request opened a socket")
		return nil, errOffline
	}
	for _, raw := range []string{"file:///etc/hosts", "https://me:pw@example.org/", "http://127.0.0.1", "[fe80::1]", "example.com:0", "https://example.org\\@evil.example/", "https://host.example/\r\nattack"} {
		if r.websiteOptions(raw).URL != "" {
			t.Errorf("accepted %q", raw)
		}
	}
	m := r.websiteOptions("Bücher.example:8443/test#omitted")
	if m.URL != "https://xn--bcher-kva.example:8443/test" || len(m.Routes) == 0 {
		t.Fatalf("bad menu: %+v", m)
	}
	base, _ := websiteURL("example.com")
	for _, raw := range []string{"http://user:pw@example.org", "//router.local", "//nas", "//[fd00::2]/", "javascript:alert(1)"} {
		if next, issue := r.websiteRedirect(base, raw); next != "" || issue == "" {
			t.Errorf("accepted redirect %q", raw)
		}
	}
	if _, err := r.checkWebsite(websiteRequest{URL: m.URL, Epoch: req.Epoch + 1, ID: req.ID, Server: req.Server, Token: req.Token}); err == nil {
		t.Fatal("accepted stale route")
	}
}
