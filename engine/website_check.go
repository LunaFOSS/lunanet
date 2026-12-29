package main

import (
	"context"
	"crypto/tls"
	"crypto/x509"
	"errors"
	"net"
	"net/netip"
	"net/url"
	"sync"
	"time"
)

type websiteResult struct {
	URL, Host, IP, Issue                                  string
	DNSUs, TCPUs, TLSUs, FirstByteUs, DownloadUs, TotalUs int64
	TLS                                                   string
	Verified, ChainLimited                                bool
	Certificates                                          []websiteCertificate
	Protocol, Reason                                      string
	Status                                                int
	Headers                                               []websiteHeader
	HeadersLimited                                        bool
	Bytes                                                 int64
	Limited                                               bool
	NextURL, RedirectIssue                                string
}

func (r *router) checkWebsite(req websiteRequest) (*websiteResult, error) {
	u, err := websiteURL(req.URL)
	if err != nil || req.CertificateOnly && u.Scheme != "https" {
		return nil, errWebsiteURL
	}
	plan, err := r.prepareService(serviceRequest{Host: u.Hostname(), ID: req.ID, DeviceID: req.DeviceID,
		Epoch: req.Epoch, Server: req.Server, Port: websitePort(u)})
	if err != nil {
		return nil, err
	}
	ctx, done, err := websiteChecks.start(plan.ctx, req.Token)
	if err != nil {
		return nil, err
	}
	defer done()
	wait, cancel := context.WithTimeout(ctx, 25*time.Second)
	defer cancel()
	plan.ctx = wait
	result := plan.website(u, req.CertificateOnly, nil)
	if ctx.Err() != nil {
		return nil, errLookupChanged
	}
	return result, nil
}

func sinceUs(start time.Time) int64 { return max(1, time.Since(start).Microseconds()) }

// Measure wall time for the parallel DNS questions. A and AAAA can yield
// different paths, but neither question can change the selected connection.
func (p *servicePlan) websiteSocket(out *websiteResult) (net.Conn, *serviceEndpoint, string) {
	if p.req.Server != "" {
		start := time.Now()
		var wg sync.WaitGroup
		for i := range p.endpoints {
			e := &p.endpoints[i]
			wg.Go(func() { e.issue = p.resolve(e) })
		}
		wg.Wait()
		out.DNSUs = sinceUs(start)
	}
	start := time.Now()
	var issue string
	for i := range p.endpoints {
		e := &p.endpoints[i]
		if e.issue != "" {
			if issue == "" {
				issue = e.issue
			}
			continue
		}
		device, reason := p.path(e)
		if reason != "" {
			if issue == "" {
				issue = reason
			}
			continue
		}
		out.IP = e.ip.String()
		dst := netip.AddrPortFrom(e.ip, uint16(p.req.Port))
		ctx, stop := context.WithTimeout(p.ctx, 5*time.Second)
		c, err := p.r.openSocket(ctx, p.epoch, p.id, "tcp", dst, device, socketOrigin{reason: "check"})
		timedOut := ctx.Err() == context.DeadlineExceeded
		stop()
		out.TCPUs = sinceUs(start)
		if err == nil {
			return c, e, ""
		}
		if c != nil {
			c.Close()
		}
		switch {
		case timedOut:
			issue = "TCP setup timed out."
		case connectionRefused(err):
			issue = "The server refused the TCP connection."
		default:
			issue = "Couldn’t connect on this route."
		}
	}
	return nil, nil, issue
}

func (p *servicePlan) website(u *url.URL, certificateOnly bool, roots *x509.CertPool) *websiteResult {
	start := time.Now()
	out := &websiteResult{URL: u.String(), Host: u.Hostname()}
	defer func() { out.TotalUs = sinceUs(start) }()
	conn, endpoint, issue := p.websiteSocket(out)
	if conn == nil {
		out.Issue = issue
		return out
	}
	defer conn.Close()
	stop := context.AfterFunc(p.ctx, func() { conn.Close() })
	defer stop()
	if deadline, ok := p.ctx.Deadline(); ok {
		conn.SetDeadline(deadline)
	}
	allowed := func() bool {
		_, reason := p.path(endpoint)
		return reason == "" && p.ctx.Err() == nil
	}
	if !allowed() {
		out.Issue = "The route changed before the request."
		return out
	}
	stream := conn
	if u.Scheme == "https" {
		config := guardedTLS(allowed, errLookupChanged)
		config.ServerName, config.RootCAs = out.Host, roots
		config.NextProtos = []string{"h2", "http/1.1"}
		secure := tls.Client(conn, config)
		ctx, cancel := context.WithTimeout(p.ctx, 8*time.Second)
		began := time.Now()
		err := secure.HandshakeContext(ctx)
		out.TLSUs = sinceUs(began)
		cancel()
		if err != nil {
			var failure *tls.CertificateVerificationError
			switch {
			case errors.As(err, &failure):
				// Normal TLS verification can return the presented chain on failure.
				// Never retry without verification or send HTTP on this connection.
				out.certificates(failure.UnverifiedCertificates)
				out.Issue = verificationIssue(failure.Err)
			case errors.Is(err, errLookupChanged):
				out.Issue = "The route changed during TLS setup."
			case errors.Is(err, context.DeadlineExceeded):
				out.Issue = "TLS setup timed out."
			default:
				out.Issue = "Couldn’t establish TLS."
			}
			return out
		}
		state := secure.ConnectionState()
		out.Verified = true
		out.TLS = tls.VersionName(state.Version)
		out.certificates(state.PeerCertificates)
		if certificateOnly {
			return out
		}
		stream = secure
	}
	if !allowed() {
		out.Issue = "The route changed before the request."
		return out
	}
	p.readWebsite(start, u, stream, out)
	return out
}
