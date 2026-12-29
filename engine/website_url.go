package main

import (
	"errors"
	"net"
	"net/netip"
	"net/url"
	"slices"
	"strconv"
	"strings"
	"unicode"

	"golang.org/x/net/idna"
)

type websiteRequest struct {
	URL, ID, DeviceID, Server, Token string
	Epoch                            uint64
	CertificateOnly                  bool
}

type websiteMenu struct {
	serviceMenu
	URL, Host string
}

var errWebsiteURL = errors.New("Enter an HTTP or HTTPS address without credentials.")

func websiteURL(input string) (*url.URL, error) {
	raw := strings.TrimSpace(input)
	if raw == "" || len(raw) > 8192 || strings.Contains(raw, "\\") ||
		strings.IndexFunc(raw, func(c rune) bool { return unicode.IsControl(c) || unicode.IsSpace(c) || unicode.Is(unicode.Cf, c) }) >= 0 {
		return nil, errWebsiteURL
	}
	if ip, err := netip.ParseAddr(raw); err == nil && ip.Is6() {
		raw = "[" + raw + "]"
	}
	if prefix, _, _ := strings.Cut(raw, "://"); prefix == raw || strings.ContainsAny(prefix, "/?#") {
		raw = "https://" + raw
	}
	u, err := url.Parse(raw)
	if err != nil || u.User != nil || u.Opaque != "" || u.Host == "" || strings.HasSuffix(u.Host, ":") || (u.Scheme != "https" && u.Scheme != "http") {
		return nil, errWebsiteURL
	}
	// Never send fragments, which can include tokens known only to the browser.
	u.Fragment, u.RawFragment = "", ""
	host := u.Hostname()
	port := u.Port()
	if port != "" {
		n, err := strconv.ParseUint(port, 10, 16)
		if err != nil || n == 0 {
			return nil, errWebsiteURL
		}
		port = strconv.FormatUint(n, 10)
	}
	if ip, err := netip.ParseAddr(host); err == nil {
		if !validAnswerIP(ip) || ip.IsLinkLocalUnicast() {
			return nil, errWebsiteURL
		}
		host = ip.String()
	} else {
		if strings.ContainsAny(u.Host, "[]") {
			return nil, errWebsiteURL
		}
		host, err = idna.Lookup.ToASCII(host)
		host = hostname(host)
		if err != nil || !validDNSHost(host) || !strings.ContainsAny(host, "abcdefghijklmnopqrstuvwxyz") {
			return nil, errWebsiteURL
		}
	}
	u.Host = host
	if port != "" {
		u.Host = net.JoinHostPort(host, port)
	} else if strings.Contains(host, ":") {
		u.Host = "[" + host + "]"
	}
	if u.Path == "" {
		u.Path = "/"
	}
	if len(u.String()) > 8192 {
		return nil, errWebsiteURL
	}
	return u, nil
}

func (r *router) websiteOptions(input string) websiteMenu {
	u, err := websiteURL(input)
	if err != nil {
		return websiteMenu{serviceMenu: serviceMenu{Issue: err.Error()}}
	}
	m := r.serviceOptions(serviceRequest{Host: u.Hostname()})
	return websiteMenu{m, u.String(), u.Hostname()}
}

func websitePort(u *url.URL) int {
	if p := u.Port(); p != "" {
		n, _ := strconv.Atoi(p)
		return n
	}
	if u.Scheme == "http" {
		return 80
	}
	return 443
}

// Resolve a Location for display only. The next request requires a new
// user action, with the full route, resolver and destination checked again.
func (r *router) websiteRedirect(base *url.URL, location string) (string, string) {
	if len(location) > 8192 {
		return "", "The redirect address is too long."
	}
	ref, err := url.Parse(location)
	if err != nil || ref.User != nil || ref.Opaque != "" || ref.Scheme != "" && ref.Host == "" || strings.Contains(location, "\\") {
		return "", "The redirect destination is invalid or contains credentials."
	}
	next, err := websiteURL(base.ResolveReference(ref).String())
	if err != nil {
		return "", "Only HTTP and HTTPS redirects without credentials are supported."
	}
	if next.Hostname() != base.Hostname() {
		host := next.Hostname()
		if !publicHost(host) {
			return "", "Open private destinations separately."
		}
		menu := r.serviceOptions(serviceRequest{Host: host})
		if menu.DeviceID != "" || slices.ContainsFunc(menu.Routes, func(route serviceRoute) bool {
			return slices.Contains(route.Servers, peerDirectory)
		}) {
			return "", "Open a saved device or private network name separately."
		}
	}
	return next.String(), ""
}
