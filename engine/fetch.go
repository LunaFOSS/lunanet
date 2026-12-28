package main

import (
	"context"
	"crypto/tls"
	"errors"
	"io"
	"net"
	"net/http"
	"net/netip"
	"strconv"
	"strings"
	"time"
	"unicode/utf8"

	"golang.org/x/net/dns/dnsmessage"
)

const maxFilterBytes = 4 << 20

var errFetch = errors.New("Download failed")
var errEndpoint = errors.New("Public HTTPS address required")

var publicIPv6 = netip.MustParsePrefix("2000::/3")
var reservedNetworks = []netip.Prefix{
	netip.MustParsePrefix("0.0.0.0/8"),
	netip.MustParsePrefix("100.64.0.0/10"),
	netip.MustParsePrefix("192.0.0.0/24"),
	netip.MustParsePrefix("192.0.2.0/24"),
	netip.MustParsePrefix("192.88.99.0/24"),
	netip.MustParsePrefix("198.18.0.0/15"),
	netip.MustParsePrefix("198.51.100.0/24"),
	netip.MustParsePrefix("203.0.113.0/24"),
	netip.MustParsePrefix("240.0.0.0/4"),
	netip.MustParsePrefix("2001::/23"),
	netip.MustParsePrefix("2001:db8::/32"),
	netip.MustParsePrefix("2002::/16"),
	netip.MustParsePrefix("3fff::/20"),
}

func publicAddress(ip netip.Addr) bool {
	if !ip.IsGlobalUnicast() || ip.IsPrivate() || ip.Zone() != "" || ip.Is6() && !publicIPv6.Contains(ip) {
		return false
	}
	for _, prefix := range reservedNetworks {
		if prefix.Contains(ip) {
			return false
		}
	}
	return true
}

func publicHost(name string) bool {
	if ip, err := netip.ParseAddr(name); err == nil {
		return publicAddress(ip)
	}
	if !validDNSHost(name) || !strings.Contains(name, ".") {
		return false
	}
	name = strings.ToLower(name)
	for _, suffix := range []string{".local", ".localhost", ".home.arpa", ".internal", ".lan", ".onion", ".ts.net"} {
		if strings.HasSuffix(name, suffix) {
			return false
		}
	}
	return true
}

type downloadRoute struct {
	dnsSession
	id      string
	servers []string
}

func (r *router) downloadRoute(id string) (downloadRoute, error) {
	r.mu.RLock()
	defer r.mu.RUnlock()
	if r.session == nil || r.session.Err() != nil || r.interrupted() {
		return downloadRoute{}, errOffline
	}
	f := downloadRoute{dnsSession: dnsSession{r, r.session, r.epoch, r.opener(socketOrigin{reason: "download"})}, id: id}
	pr := &r.conf.Profile
	if id == "direct" && !pr.NoDirect {
		f.servers = pr.resolversFor(connection{ID: id}, r.conf.Env.Servers).preferred
		return f, nil
	}
	l := r.links[id]
	if l == nil || !validID.MatchString(id) {
		return downloadRoute{}, errOffline
	}
	l.mu.RLock()
	defer l.mu.RUnlock()
	switch {
	case l.cfg.Kind == "wg" && (l.wire != nil || l.onDemand()):
		f.servers = pr.resolversFor(r.metadata(id), l.conf.DNS).preferred
	case l.cfg.Kind == "tail" && l.node != nil && l.node.Status().ExitReady:
		f.servers = pr.resolversFor(r.metadata(id), nil).preferred
	default:
		return downloadRoute{}, errOffline
	}
	return f, nil
}

func (f downloadRoute) lookup(ctx context.Context, host string, kind dnsmessage.Type) ([]netip.Addr, error) {
	q, wire, err := newLookupQuery(host, kind)
	if err != nil {
		return nil, errEndpoint
	}
	name := q.Questions[0].Name
	for _, server := range f.servers {
		if ctx.Err() != nil {
			break
		}
		wait, done := context.WithTimeout(ctx, 3*time.Second)
		msg, _, err := f.queryResolver(wait, server, q, wire, nil)
		done()
		if err != nil {
			continue
		}
		if msg.RCode != dnsmessage.RCodeSuccess {
			return nil, errFetch
		}
		var addresses []netip.Addr
		for _, a := range msg.Answers {
			if a.Header.Class != dnsmessage.ClassINET || !strings.EqualFold(a.Header.Name.String(), name.String()) {
				continue
			}
			var ip netip.Addr
			switch body := a.Body.(type) {
			case *dnsmessage.CNAMEResource:
				name = body.CNAME
				continue
			case *dnsmessage.AResource:
				if kind != dnsmessage.TypeA {
					continue
				}
				ip = netip.AddrFrom4(body.A)
			case *dnsmessage.AAAAResource:
				if kind != dnsmessage.TypeAAAA {
					continue
				}
				ip = netip.AddrFrom16(body.AAAA)
			default:
				continue
			}
			if !publicAddress(ip) {
				return nil, errEndpoint
			}
			addresses = append(addresses, ip)
		}
		return addresses, nil
	}
	return nil, errFetch
}

func (f downloadRoute) dial(ctx context.Context, host string, port uint16) (net.Conn, error) {
	open := func(ip netip.Addr) (net.Conn, error) {
		if !publicAddress(ip) || ctx.Err() != nil || !f.allowsTool(packet{IP: ip, Domain: host}, "") {
			return nil, errEndpoint
		}
		wait, cancel := context.WithTimeout(ctx, 5*time.Second)
		defer cancel()
		return f.open(wait, f.epoch, f.id, "tcp", netip.AddrPortFrom(ip, port))
	}
	if ip, err := netip.ParseAddr(host); err == nil {
		return open(ip)
	}
	for _, kind := range []dnsmessage.Type{dnsmessage.TypeA, dnsmessage.TypeAAAA} {
		addresses, err := f.lookup(ctx, host, kind)
		if err != nil {
			return nil, err
		}
		for _, ip := range addresses {
			if c, err := open(ip); err == nil {
				return c, nil
			}
		}
	}
	return nil, errFetch
}

func (f downloadRoute) download(url string, publicIP bool, config *tls.Config) (string, error) {
	ctx, cancel := context.WithTimeout(f.ctx, 20*time.Second)
	defer cancel()
	resp, err := f.get(ctx, url, config, "")
	if err != nil {
		return "", err
	}
	defer resp.Body.Close()
	return downloadText(resp, publicIP)
}

// DNS or TLS may have taken long enough for a public target to become
// private. Recheck after certificate verification, before sending the URL.
func guardedTLS(allowed func() bool, routeChanged error) *tls.Config {
	return &tls.Config{
		MinVersion: tls.VersionTLS12,
		VerifyConnection: func(tls.ConnectionState) error {
			if !allowed() {
				return routeChanged
			}
			return nil
		},
	}
}

// Use the selected route for both address resolution and the HTTPS request.
// The caller owns the response body and the context covering its lifetime.
func (f downloadRoute) get(ctx context.Context, url string, config *tls.Config, accept string) (*http.Response, error) {
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, url, nil)
	if err != nil || req.URL.Scheme != "https" || req.URL.User != nil || req.URL.Fragment != "" || !publicHost(req.URL.Hostname()) {
		return nil, errEndpoint
	}
	port := uint64(443)
	if p := req.URL.Port(); p != "" {
		port, err = strconv.ParseUint(p, 10, 16)
		if err != nil || port == 0 {
			return nil, errEndpoint
		}
	}
	req.Header.Set("User-Agent", "")
	if accept != "" {
		req.Header.Set("Accept", accept)
	}
	// A single RoundTrip has no proxy, redirect, cookie or ambient resolver path.
	transport := &http.Transport{
		DialContext: func(context.Context, string, string) (net.Conn, error) {
			c, err := f.dial(ctx, req.URL.Hostname(), uint16(port))
			if err == nil {
				context.AfterFunc(ctx, func() { c.Close() })
			}
			return c, err
		},
		TLSHandshakeTimeout:    8 * time.Second,
		TLSClientConfig:        config,
		DisableKeepAlives:      true,
		DisableCompression:     true,
		MaxResponseHeaderBytes: 64 << 10,
	}
	defer transport.CloseIdleConnections()
	resp, err := transport.RoundTrip(req)
	if err != nil {
		return nil, errFetch
	}
	return resp, nil
}

func downloadBody(resp *http.Response, maxSize int64) ([]byte, error) {
	encoding := resp.Header.Get("Content-Encoding")
	if resp.StatusCode != http.StatusOK || resp.ContentLength > maxSize || encoding != "" && encoding != "identity" {
		return nil, errFetch
	}
	body, err := io.ReadAll(io.LimitReader(resp.Body, maxSize+1))
	if err != nil || int64(len(body)) > maxSize || !utf8.Valid(body) {
		return nil, errFetch
	}
	return body, nil
}

func downloadText(resp *http.Response, publicIP bool) (string, error) {
	maxSize := int64(maxFilterBytes)
	if publicIP {
		maxSize = 128
	}
	body, err := downloadBody(resp, maxSize)
	if err != nil {
		return "", err
	}
	if publicIP {
		ip, err := netip.ParseAddr(strings.TrimSpace(string(body)))
		if err != nil || !publicAddress(ip) {
			return "", errors.New("Invalid public address")
		}
		return ip.String(), nil
	}
	text := strings.TrimPrefix(string(body), "\uFEFF")
	l := filterList{Text: text}
	if strings.IndexByte(text, 0) >= 0 || l.compile() != nil {
		return "", errors.New("Invalid filter list")
	}
	return text, nil
}

func (r *router) fetch(id, url string) (any, error) {
	f, err := r.downloadRoute(id)
	if err != nil {
		return nil, errors.New("Connection unavailable")
	}
	text, err := f.download(url, false, &tls.Config{MinVersion: tls.VersionTLS12})
	if err != nil {
		return nil, err
	}
	if f.ctx.Err() != nil {
		return nil, errFetch
	}
	return map[string]string{"text": text}, nil
}
