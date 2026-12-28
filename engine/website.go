package main

import (
	"context"
	"errors"
	"io"
	"net"
	"time"

	"github.com/wzshiming/sni/quicsni"
	"lunanet/flow"
)

// The opening message is still unknown. Index only app and address
// requirements. Keep OR rules reachable through their website target.
type websiteScope struct {
	index ruleIndex
	lists bool
}

func indexWebsites(rules []rule, lists bool) websiteScope {
	w := websiteScope{lists: lists}
	// Stops after the last website rule only matter if they can
	// prevent a later filter list exception.
	last := -1
	for i := range rules {
		r := &rules[i]
		if r.Enabled && (r.affectsWebsite() || lists && r.Bypass) {
			last = i
		}
	}
	for i := range rules[:last+1] {
		r := &rules[i]
		if !r.Enabled || !r.affectsWebsite() && r.Stop == "" && !(lists && r.Bypass) {
			continue
		}
		if r.MatchAnyTarget || !w.index.indexAppAndIP(i, r) {
			w.index.shared = append(w.index.shared, i)
		}
	}
	return w
}

func (r *rule) affectsWebsite() bool {
	return r.needsName() &&
		(r.Route != "" || r.bandwidthAction.enabled() || r.Bypass || r.Stop != "")
}

func (pr *profile) needsWebsite(p *packet, at time.Time) bool {
	needed, _ := pr.websiteCheck(p, at)
	return needed
}

// Return the first rule that could need a name, or nil when only filters
// or the interactive firewall require it.
func (pr *profile) websiteCheck(p *packet, at time.Time) (bool, *rule) {
	if paths := pr.devices.paths[p.IP]; len(paths) != 0 {
		probe := *p
		for _, v := range paths {
			probe.mapped = v
			if needed, trigger := pr.websiteForPath(&probe, at); needed {
				return true, trigger
			}
		}
		return false, nil
	}
	p.mapped = pr.devices.virtual[p.IP]
	return pr.websiteForPath(p, at)
}

func (pr *profile) websiteForPath(p *packet, at time.Time) (bool, *rule) {
	if pr.RequireOwner && p.App == "" {
		return false, nil
	}
	if pr.protectedWebsite(p.App) {
		return true, nil
	}
	w := &pr.websites
	interactive := pr.Interactive.modeFor(p.App) != ""
	lists := w.lists
	if len(w.index.shared) == 0 && w.index.apps == nil && w.index.ips == nil {
		return lists || interactive, nil
	}
	var trigger *rule
	w.index.visit(pr.Rules, p, domainClass{}, domainClass{}, func(r *rule) bool {
		target, pass := r.target(p, at, nil)
		if target == outsideTarget || (r.countries != nil || r.hasOwner()) && !publicAddress(p.IP) {
			return true
		}
		if target == dependsOnName {
			trigger = r
			return false
		}
		stop := !pass || r.Stop == "match"
		if r.countries != nil || r.hasOwner() {
			// Don't assume a country-dependent exception. If a stop
			// could prevent a later list bypass, keep the name too.
			return !(stop && lists)
		}
		if pass && r.Bypass {
			lists = false
		}
		return !stop
	})
	return trigger != nil || lists || interactive, trigger
}

const (
	// Server-first protocols need an upstream connection for their greeting.
	greetingWait = 250 * time.Millisecond
	webStartWait = 5 * time.Second
	messageWait  = 2 * time.Second
)

const (
	clientClosed      = "The app disconnected before sending its request."
	incompleteRequest = "Luna couldn't finish checking the first request before connecting."
)

// The app's local connection is the only socket used here. Cancellation
// interrupts a pending read without holding the router lock. Initial bytes
// belong to the relay, which sends them once on the final approved path.
func (p *packet) readWebsite(session context.Context, client *flow.Client) string {
	c := client.Accept()
	if c == nil {
		return clientClosed
	}
	cancel := context.AfterFunc(session, func() { c.Close() })
	defer cancel()
	p.inspected = true
	if p.Protocol == "udp" {
		return p.readQUIC(c, client)
	}

	wait := greetingWait
	switch p.Port {
	case 80, 443, 8080, 8443:
		wait = webStartWait
	}
	if err := c.SetReadDeadline(time.Now().Add(wait)); err != nil {
		return incompleteRequest
	}
	data := make([]byte, 0, 4096)
	for {
		if len(data) == cap(data) {
			larger := make([]byte, len(data), min(len(data)*2, initialNameLimit))
			copy(larger, data)
			data = larger
		}
		n, err := c.Read(data[len(data):cap(data)])
		if n > 0 {
			first := len(data) == 0
			data = data[:len(data)+n]
			name, source, done := inspectInitialName(data)
			if done {
				client.Initial = [][]byte{data}
				p.noteWebsite(name, source)
				return ""
			}
			if first && c.SetReadDeadline(time.Now().Add(messageWait)) != nil {
				return incompleteRequest
			}
		}
		if err != nil {
			var timeout net.Error
			if errors.As(err, &timeout) && timeout.Timeout() {
				if len(data) == 0 && wait == greetingWait {
					return ""
				}
			} else if !errors.Is(err, io.EOF) || len(data) == 0 {
				return clientClosed
			}
			// Short commands in other protocols can resemble an HTTP method.
			// Never forward a partial ClientHello or recognized HTTP header.
			if len(data) > 0 && wait == greetingWait && data[0] != 22 {
				if h, _ := firstHTTPHead(data); h.method != nil {
					return incompleteRequest
				}
				client.Initial = [][]byte{data}
				return ""
			}
			return incompleteRequest
		}
	}
}

func (p *packet) readQUIC(c net.Conn, client *flow.Client) string {
	if c.SetReadDeadline(time.Now().Add(messageWait)) != nil {
		return incompleteRequest
	}
	// PeekHost stops at the first non-QUIC datagram and preserves the
	// boundaries of split Initial packets. Bound memory as well as time.
	reader := &initialDatagrams{Conn: c}
	name, data, err := quicsni.PeekHost(reader)
	if reader.failed || len(data) == 0 {
		return incompleteRequest
	}
	client.Initial = data
	if err == nil {
		p.noteWebsite(logHostname(name), "quic")
	}
	return ""
}

type initialDatagrams struct {
	net.Conn
	bytes  int
	failed bool
}

func (r *initialDatagrams) Read(b []byte) (int, error) {
	if r.bytes >= initialNameLimit {
		r.failed = true
		return 0, io.ErrShortBuffer
	}
	n, err := r.Conn.Read(b)
	r.bytes += n
	r.failed = err != nil || r.bytes > initialNameLimit
	return n, err
}

func (p *packet) noteWebsite(name, source string) {
	if name == "" {
		return
	}
	p.Domain, p.websiteSource = name, source
}
