package main

import (
	"context"
	"io"
	"net"
	"net/http"
	"net/http/httptrace"
	"net/url"
	"slices"
	"strconv"
	"strings"
	"sync/atomic"
	"time"
)

const websiteBodyLimit = 1 << 20

type websiteHeader struct{ Name, Value string }

func (p *servicePlan) readWebsite(start time.Time, u *url.URL, stream net.Conn, out *websiteResult) {
	var first atomic.Int64
	trace := &httptrace.ClientTrace{GotFirstResponseByte: func() { first.CompareAndSwap(0, sinceUs(start)) }}
	ctx := httptrace.WithClientTrace(p.ctx, trace)
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, u.String(), nil)
	if err != nil {
		out.Issue = errWebsiteURL.Error()
		return
	}
	req.Header.Set("User-Agent", "")
	// The HTTP layer may consume this verified socket once. It has no
	// independent dialing, proxy, resolver, redirect or cookie handling.
	var taken atomic.Bool
	dial := func(ctx context.Context, _, _ string) (net.Conn, error) {
		if ctx.Err() != nil || p.ctx.Err() != nil || taken.Swap(true) {
			return nil, errOffline
		}
		return stream, nil
	}
	transport := &http.Transport{
		DialContext: dial, DialTLSContext: dial, ForceAttemptHTTP2: true,
		DisableKeepAlives: true, DisableCompression: true, MaxResponseHeaderBytes: 64 << 10,
	}
	defer transport.CloseIdleConnections()
	resp, err := transport.RoundTrip(req)
	out.FirstByteUs = first.Load()
	if err != nil {
		out.Issue = "Couldn’t read a valid HTTP response."
		if p.ctx.Err() != nil {
			out.Issue = "Timed out waiting for a response."
		}
		return
	}
	defer resp.Body.Close()
	out.Status, out.Reason, out.Protocol = resp.StatusCode, http.StatusText(resp.StatusCode), resp.Proto
	if resp.StatusCode != http.StatusSwitchingProtocols {
		began := time.Now()
		n, readErr := io.Copy(io.Discard, io.LimitReader(resp.Body, websiteBodyLimit+1))
		out.DownloadUs = sinceUs(began)
		out.Bytes, out.Limited = min(n, websiteBodyLimit), n > websiteBodyLimit
		if readErr != nil {
			out.Issue = "The response body ended early or timed out."
		}
	}
	out.responseHeaders(resp.Header)
	switch resp.StatusCode {
	case 301, 302, 303, 307, 308:
		locations := resp.Header.Values("Location")
		if len(locations) != 1 || locations[0] == "" {
			out.RedirectIssue = "The response has no unique redirect destination."
		} else {
			out.NextURL, out.RedirectIssue = p.r.websiteRedirect(u, locations[0])
		}
	}
}

func (out *websiteResult) responseHeaders(h http.Header) {
	names := make([]string, 0, len(h))
	for name := range h {
		names = append(names, name)
	}
	slices.Sort(names)
	for _, name := range names {
		for _, value := range h[name] {
			if len(out.Headers) >= 160 {
				out.HeadersLimited = true
				return
			}
			switch strings.ToLower(name) {
			case "set-cookie":
				value = websiteCookie(value)
			case "authorization", "proxy-authorization", "cookie", "set-cookie2", "authentication-info", "proxy-authentication-info":
				value = "<hidden>"
			case "location":
				u, err := url.Parse(value)
				if err != nil || u.User != nil || u.Opaque != "" || strings.Contains(value, "\\") {
					value = "<hidden>"
				} else {
					u.Fragment, u.RawFragment = "", ""
					value = u.String()
				}
			}
			out.Headers = append(out.Headers, websiteHeader{websiteText(name, 256, &out.HeadersLimited), websiteText(value, 4096, &out.HeadersLimited)})
		}
	}
}

// Show attributes without passing cookie values or malformed cookies to Android.
func websiteCookie(raw string) string {
	c, err := http.ParseSetCookie(raw)
	if err != nil {
		return "<hidden>"
	}
	// Cookie.String can log malformed attributes. Only render known fields.
	parts := []string{c.Name + "=<hidden>"}
	if c.Path != "" {
		parts = append(parts, "Path="+c.Path)
	}
	if c.Domain != "" {
		parts = append(parts, "Domain="+c.Domain)
	}
	if c.MaxAge != 0 {
		parts = append(parts, "Max-Age="+strconv.Itoa(max(c.MaxAge, 0)))
	}
	if !c.Expires.IsZero() {
		parts = append(parts, "Expires="+c.Expires.UTC().Format(http.TimeFormat))
	}
	if c.Secure {
		parts = append(parts, "Secure")
	}
	if c.HttpOnly {
		parts = append(parts, "HttpOnly")
	}
	if c.Partitioned {
		parts = append(parts, "Partitioned")
	}
	switch c.SameSite {
	case http.SameSiteLaxMode:
		parts = append(parts, "SameSite=Lax")
	case http.SameSiteStrictMode:
		parts = append(parts, "SameSite=Strict")
	case http.SameSiteNoneMode:
		parts = append(parts, "SameSite=None")
	}
	return strings.Join(parts, "; ")
}
