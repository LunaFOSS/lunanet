package main

import (
	"net/netip"
	"strconv"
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
}

type cacheKey struct {
	ip  netip.Addr
	app string
}

type associations struct {
	mu    sync.Mutex
	table map[cacheKey]association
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
		if v := a.table[cacheKey{p.IP, app}]; time.Now().Before(v.expires) {
			return v
		}
	}
	return association{}
}

type dnsRecords struct {
	answers, aliases, records []string
}

func (a *associations) save(e *event, msg *dnsmessage.Message, q dnsmessage.Question) dnsRecords {
	if msg.Truncated || !msg.Response || msg.RCode != 0 || len(msg.Questions) != 1 || msg.Questions[0] != q {
		return dnsRecords{}
	}
	p := e.p
	app := p.App
	if app == "android" || app == "com.android.resolv" {
		app = ""
	}
	a.mu.Lock()
	defer a.mu.Unlock()
	if a.table == nil || len(a.table) >= 8192 {
		a.table = map[cacheKey]association{}
	}
	name := q.Name
	var answers, aliases, records []string
	now := time.Now()
	for _, ans := range msg.Answers {
		if ans.Header.Name != name {
			continue
		}
		var ip netip.Addr
		switch body := ans.Body.(type) {
		case *dnsmessage.CNAMEResource:
			name = body.CNAME
			if len(aliases) < 8 {
				aliases = append(aliases, hostname(name.String()))
			}
			continue
		case *dnsmessage.AResource:
			ip = netip.AddrFrom4(body.A)
		case *dnsmessage.AAAAResource:
			ip = netip.AddrFrom16(body.AAAA)
		case *dnsmessage.PTRResource:
			// Display the answer without turning a reverse lookup into
			// evidence that an app connected to this hostname.
			if len(answers) < 16 {
				answers = append(answers, hostname(body.PTR.String()))
			}
			continue
		default:
			continue
		}
		if len(answers) < 16 {
			address := ip.String()
			answers = append(answers, address)
			records = append(records, address+" · TTL "+strconv.FormatUint(uint64(ans.Header.TTL), 10)+" s")
		}
		k := cacheKey{ip, app}
		v := association{
			ticket: e.ticket,
			domain: p.Domain, expires: now.Add(time.Duration(min(ans.Header.TTL, 300)) * time.Second),
			id: e.id, replyMs: now.UnixMilli(), ttl: ans.Header.TTL, shared: app == "",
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
	return dnsRecords{answers, aliases, records}
}
