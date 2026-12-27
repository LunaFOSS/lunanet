package main

import (
	"context"
	"crypto/tls"
	"errors"
	"net"
	"net/netip"
	"slices"
	"strings"
	"sync"
	"time"

	"golang.org/x/net/dns/dnsmessage"
	"tailscale.com/net/stun"
)

const (
	v4Trace     = "1.1.1.1"
	v6Trace     = "2606:4700:4700::1111"
	stunHost    = "stun.cloudflare.com"
	dnsIdentity = "whoami.ds.akahelp.net"
)

type connectivityRequest struct {
	ID, Token, Server, URL string
	Epoch                  uint64
	HTTPS, UDP, DNS        bool
}

type observation struct {
	Kind, IP, Issue   string
	Transport, Subnet string
	Duration          int64
}

var connectivityChecks sync.Map // request UUID → context.CancelFunc

func cancelConnectivity(token string) {
	if cancel, ok := connectivityChecks.Load(token); ok {
		cancel.(context.CancelFunc)()
	}
}

func (r *router) connectivityOptions(id string) (any, error) {
	f, err := r.diagnosticRoute(id)
	if err != nil {
		return nil, errOffline
	}
	return map[string]any{"epoch": f.epoch, "servers": f.servers}, nil
}

// Pin the same route, resolver and policy epoch for the entire run. The manual
// tool never tries a second route, even to establish a comparison address.
func (r *router) checkConnectivity(check connectivityRequest) (any, error) {
	if !validID.MatchString(check.Token) || !(check.HTTPS || check.DNS || check.UDP) ||
		check.URL != "" && (!check.HTTPS || check.UDP || check.DNS) {
		return nil, errEndpoint
	}
	f, err := r.diagnosticRoute(check.ID)
	if err != nil || f.epoch != check.Epoch ||
		(check.UDP || check.DNS) && check.Server == "" ||
		check.Server != "" && (!validResolver(check.Server) || !slices.Contains(f.servers, check.Server)) {
		return nil, errLookupChanged
	}
	f.servers = nil
	if check.Server != "" {
		f.servers = []string{check.Server}
	}

	ctx, cancel := context.WithCancel(f.ctx)
	defer cancel()
	if _, busy := connectivityChecks.LoadOrStore(check.Token, cancel); busy {
		return nil, errOffline
	}
	defer connectivityChecks.Delete(check.Token)
	f.ctx = ctx
	observations := f.probe(check)
	if ctx.Err() != nil {
		return nil, errLookupChanged
	}
	return map[string]any{"results": observations}, nil
}

func (f downloadRoute) probe(check connectivityRequest) []observation {
	var kinds []string
	if check.URL != "" {
		kinds = append(kinds, "website")
	} else if check.HTTPS {
		kinds = append(kinds, "https4", "https6")
	}
	if check.UDP {
		kinds = append(kinds, "udp4", "udp6")
	}
	if check.DNS {
		kinds = append(kinds, "dns")
	}

	results := make([]observation, len(kinds))
	var pending sync.WaitGroup
	for i, kind := range kinds {
		pending.Go(func() {
			start := time.Now()
			ctx, stop := context.WithTimeout(f.ctx, 10*time.Second)
			defer stop()
			out := &results[i]
			out.Kind = kind
			switch kind {
			case "website":
				site := f
				site.ctx = ctx
				ip, err := site.download(check.URL, true, &tls.Config{MinVersion: tls.VersionTLS12})
				if errors.Is(err, errEndpoint) {
					out.Issue = "endpoint"
				} else if err != nil {
					out.Issue = "website"
				} else {
					out.IP = ip
				}
			case "https4":
				f.traceIP(ctx, v4Trace, out)
			case "https6":
				f.traceIP(ctx, v6Trace, out)
			case "udp4":
				f.stunIP(ctx, dnsmessage.TypeA, out)
			case "udp6":
				f.stunIP(ctx, dnsmessage.TypeAAAA, out)
			case "dns":
				f.resolverIP(ctx, check.Server, out)
			}
			out.Duration = time.Since(start).Milliseconds()
			if out.IP == "" && out.Issue == "" {
				out.Issue = "unanswered"
			}
			if ctx.Err() != nil {
				out.IP, out.Issue = "", "timeout"
			}
		})
	}
	pending.Wait()
	return results
}

// Numeric HTTPS targets keep IPv4 and IPv6 independent, including on an
// exit node with no DNS configured. Never fall through to the other family.
func (f downloadRoute) traceIP(ctx context.Context, address string, out *observation) {
	if !f.allowsTool(packet{IP: netip.MustParseAddr(address)}, "") {
		out.Issue = "blocked"
		return
	}
	url := "https://" + net.JoinHostPort(address, "443") + "/cdn-cgi/trace"
	resp, err := f.get(ctx, url, &tls.Config{MinVersion: tls.VersionTLS12}, "")
	if err != nil {
		return
	}
	defer resp.Body.Close()
	body, err := downloadBody(resp, 4096)
	if err == nil {
		out.IP = traceAddress(string(body))
	}
}

func traceAddress(body string) string {
	var address string
	for line := range strings.SplitSeq(body, "\n") {
		if value, ok := strings.CutPrefix(line, "ip="); ok {
			ip, err := netip.ParseAddr(strings.TrimSpace(value))
			if err != nil || !publicAddress(ip) || address != "" {
				return ""
			}
			address = ip.String()
		}
	}
	return address
}

func (f downloadRoute) stunIP(ctx context.Context, family dnsmessage.Type, out *observation) {
	if !f.allowsTool(packet{Domain: stunHost, Query: true}, f.servers[0]) {
		out.Issue = "blocked"
		return
	}
	addresses, err := f.lookup(ctx, stunHost, family)
	if err != nil {
		out.Issue = "lookup"
		return
	}
	if len(addresses) == 0 {
		out.Issue = "missing"
		return
	}
	ip := addresses[0]
	p := packet{Domain: stunHost, IP: ip, Port: 3478, Protocol: "udp"}
	if !f.allowsTool(p, "") {
		out.Issue = "blocked"
		return
	}
	conn, err := f.open(ctx, f.epoch, f.id, "udp", netip.AddrPortFrom(ip, 3478))
	if err != nil {
		return
	}
	defer conn.Close()
	defer context.AfterFunc(ctx, func() { conn.Close() })()
	if ctx.Err() != nil || !f.allowsTool(p, "") {
		return
	}
	tx := stun.NewTxID()
	// Binding request with no optional client identifier.
	request := append([]byte{0, 1, 0, 0, 0x21, 0x12, 0xa4, 0x42}, tx[:]...)
	if err := writeFrame(conn, false, request); err != nil {
		return
	}
	reply, err := readFrame(conn, false)
	if err != nil {
		return
	}
	id, mapped, err := stun.ParseResponse(reply)
	if err == nil && id == tx && publicAddress(mapped.Addr()) {
		out.IP = mapped.Addr().String()
	}
}

func (f downloadRoute) resolverIP(ctx context.Context, server string, out *observation) {
	if !f.allowsTool(packet{Domain: dnsIdentity, Query: true}, server) {
		out.Issue = "blocked"
		return
	}
	q, wire, err := newLookupQuery(dnsIdentity, dnsmessage.TypeTXT)
	if err != nil {
		return
	}
	msg, transport, err := f.queryResolver(ctx, server, q, wire, nil)
	if err != nil || msg.RCode != dnsmessage.RCodeSuccess {
		return
	}
	out.Transport = transport
	// Akamai's "ip" field is a random address from the EDNS Client Subnet.
	// Only "ns" identifies the resolver that contacted the authority.
	for _, answer := range msg.Answers {
		t, ok := answer.Body.(*dnsmessage.TXTResource)
		if !ok || len(t.TXT) != 2 || answer.Header.Class != dnsmessage.ClassINET ||
			!strings.EqualFold(answer.Header.Name.String(), q.Questions[0].Name.String()) {
			continue
		}
		switch t.TXT[0] {
		case "ns":
			ip, err := netip.ParseAddr(t.TXT[1])
			if err != nil || !publicAddress(ip) || out.IP != "" {
				out.IP = ""
				return
			}
			out.IP = ip.String()
		case "ecs":
			parts := strings.Split(t.TXT[1], "/")
			if len(parts) >= 2 {
				if prefix, err := netip.ParsePrefix(parts[0] + "/" + parts[1]); err == nil {
					out.Subnet = prefix.Masked().String()
				}
			}
		}
	}
}
