package main

import (
	"net/netip"
	"slices"
	"strconv"
	"strings"
	"sync"
	"time"

	"golang.org/x/net/dns/dnsmessage"
)

type association struct {
	domain string
	ticket *dnsTicket
	// The last answer can identify a likely name for the log even when
	// competing valid answers rule it out as a routing decision.
	hint        string
	hintExpires time.Time
	expires     time.Time
	id          string
	replyMs     int64
	ttl         uint32
	shared      bool
	sequence    uint64
}

type cacheKey struct {
	ip  netip.Addr
	app string
}

type associations struct {
	mu       sync.Mutex
	table    map[cacheKey]association
	isolate  bool
	sequence uint64
}

func (a *associations) configure(isolate bool) {
	a.mu.Lock()
	a.isolate = isolate
	a.table = nil
	a.mu.Unlock()
}

func (a *associations) clear() {
	a.mu.Lock()
	a.table = nil
	a.mu.Unlock()
}

func (a *associations) lookup(p packet) association {
	a.mu.Lock()
	defer a.mu.Unlock()
	for _, app := range []string{p.App, ""} {
		if app == "" && a.isolate {
			break
		}
		if v := a.table[cacheKey{p.IP.Unmap(), app}]; time.Now().Before(v.expires) {
			return v
		}
	}
	return association{}
}

type dnsRecords struct {
	answers, aliases, records []string
}

func (a *associations) save(e *event, msg *dnsmessage.Message, q dnsmessage.Question) dnsRecords {
	if msg.Truncated || !msg.Response || msg.OpCode != 0 || msg.RCode != 0 || len(msg.Questions) != 1 {
		return dnsRecords{}
	}
	got := msg.Questions[0]
	if got.Class != q.Class || got.Type != q.Type || !strings.EqualFold(got.Name.String(), q.Name.String()) {
		return dnsRecords{}
	}
	for _, rr := range msg.Additionals {
		if h := rr.Header; h.Type == dnsmessage.TypeOPT && h.ExtendedRCode(msg.RCode) != 0 {
			return dnsRecords{}
		}
	}
	return a.saveChain(e, answerChain(msg, q))
}

func (a *associations) saveChain(e *event, chain dnsChain) dnsRecords {
	if chain.invalid {
		return dnsRecords{}
	}
	out := dnsRecords{
		aliases: slices.Clone(chain.aliases[:min(dnsAliasLimit, len(chain.aliases))]),
		answers: chain.ptr,
	}
	if len(chain.addresses) == 0 {
		return out
	}
	for _, ip := range chain.addresses {
		if len(out.answers) == 16 {
			break
		}
		address := ip.String()
		ttl := strconv.FormatUint(uint64(chain.ttls[ip.Unmap()]), 10)
		out.answers = append(out.answers, address)
		out.records = append(out.records, address+" · TTL "+ttl+" s")
	}
	p := e.p
	app := p.attributedApp()
	a.mu.Lock()
	defer a.mu.Unlock()
	if a.table == nil || len(a.table) >= 8192 {
		a.table = map[cacheKey]association{}
	}
	now := time.Now()
	for ip, ttl := range chain.ttls {
		k := cacheKey{ip, app}
		// Keep the address's advertised TTL for Activity. Routing evidence
		// expires as soon as any link from the original name expires.
		lifetime := time.Duration(min(ttl, chain.aliasTTL, 300)) * time.Second
		a.sequence++
		v := association{
			sequence: a.sequence,
			ticket:   e.ticket,
			domain:   p.Domain, expires: now.Add(lifetime),
			id: e.id, replyMs: now.UnixMilli(), ttl: ttl, shared: app == "",
		}
		if old := a.table[k]; old.domain != v.domain && now.Before(old.expires) {
			v.hint, v.hintExpires = v.domain, v.expires
			v.domain = ""
			if old.expires.After(v.expires) {
				v.expires = old.expires
			}
		}
		a.table[k] = v
	}
	return out
}
