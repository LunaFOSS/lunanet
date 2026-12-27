package main

import (
	"strings"

	"golang.org/x/net/dns/dnsmessage"
)

// Keep the app-facing wire code separate from the outcome of the lookup.
// A timeout and a resolver's own SERVFAIL can give the app the same reply.
type dnsReply struct {
	dnsRecords
	result, code, failure string
	server                string
}

type resolverMiss struct {
	Route   string `json:"route"`
	Name    string `json:"name,omitempty"`
	Server  string `json:"server"`
	Result  string `json:"result"`
	Elapsed int64  `json:"ms"`
}

// A lookup may span more than one activity poll or resolver attempt. Only
// publish it while an exchange is outstanding, using the final event's ID.
func (e *event) beginLookup(kind string, attempt int, target resolver, previous resolverMiss) {
	b := e.book
	b.mu.Lock()
	defer b.mu.Unlock()
	if b.lookups == nil {
		b.lookups = make(map[*event]string)
	}
	b.lookups[e] = kind
	e.details["attempts"] = attempt
	e.noteServerChoice(target.choice)
	if attempt > 1 {
		// Keep the final resolver separately. Bound earlier labels for large
		// folders, and never overwrite entries published by a pending poll.
		if misses, _ := e.details["dnsPrevious"].([]resolverMiss); len(misses) < 8 {
			e.details["dnsPrevious"] = append(misses, previous)
		}
		if isDirect(previous.Route) {
			e.details["directResolverMiss"] = true
		}
	}
	if target.fallback {
		e.details["dnsBackupRoute"] = target.backupRoute
	}
	e.routed(target.c, target.backupRoute && e.details["backupUsed"] != true)
	e.noteResolver(target.server)
}

// Classify the same decoded response used by the address cache. The capture
// limit can be much smaller than the message, so do this before trimming it.
func (reply *dnsReply) inspect(e *event, wire []byte, question dnsmessage.Question, cache *associations) {
	var msg dnsmessage.Message
	if msg.Unpack(wire) != nil {
		reply.result = "UNKNOWN"
		if len(wire) >= 12 {
			reply.code = dnsCode(dnsmessage.RCode(wire[3] & 15))
			if wire[2]&2 != 0 {
				reply.result = "TRUNCATED"
			}
		}
		return
	}
	code := msg.RCode
	for i := range msg.Additionals {
		h := &msg.Additionals[i].Header
		if h.Type == dnsmessage.TypeOPT {
			code = h.ExtendedRCode(code)
			break
		}
	}
	reply.code = dnsCode(code)
	switch {
	case msg.Truncated:
		reply.result = "TRUNCATED"
	case code > dnsmessage.RCodeRefused:
		reply.result = "OTHER_ERROR"
	case code != dnsmessage.RCodeSuccess:
		reply.result = reply.code
	default:
		reply.result = successfulDNSResult(&msg, question)
	}
	reply.dnsRecords = cache.save(e, &msg, question)
}

// RFC 2308 §2.2. The cache contains only addresses and PTR names, so it
// cannot tell a valid TXT, HTTPS or other answer from an empty response.
func successfulDNSResult(msg *dnsmessage.Message, q dnsmessage.Question) string {
	if msg.OpCode != 0 {
		return "OTHER_RESPONSE"
	}
	// RRsets can arrive out of order. Index aliases and terminal records
	// by owner, then follow only this question's chain, bounded on cycles.
	owners := map[string]string{}
	for i := range msg.Answers {
		rr := &msg.Answers[i]
		h := &rr.Header
		if h.Class != q.Class && q.Class != dnsmessage.ClassANY {
			continue
		}
		if h.Type == q.Type || q.Type == dnsmessage.TypeALL {
			if h.Name == q.Name {
				return "NOERROR"
			}
			owners[strings.ToLower(h.Name.String())] = ""
		} else if alias, ok := rr.Body.(*dnsmessage.CNAMEResource); ok {
			owners[strings.ToLower(h.Name.String())] = strings.ToLower(alias.CNAME.String())
		}
	}
	name := strings.ToLower(q.Name.String())
	for range len(owners) {
		next, ok := owners[name]
		if !ok {
			break
		}
		if next == "" {
			return "NOERROR"
		}
		name = next
	}
	ns := false
	for i := range msg.Authorities {
		switch msg.Authorities[i].Header.Type {
		case dnsmessage.TypeSOA:
			return "NODATA"
		case dnsmessage.TypeNS:
			ns = true
		}
	}
	if ns {
		return "REFERRAL"
	}
	if len(msg.Answers) == 0 {
		return "NODATA"
	}
	// For example, an alias without either a final answer or a negative SOA.
	return "OTHER_RESPONSE"
}

func (e *event) endDNS(status, kind string, reply dnsReply, response []byte) {
	received := e.append(nil, response)
	b := e.book
	b.mu.Lock()
	defer b.mu.Unlock()
	delete(b.lookups, e)
	e.received, e.down, e.failure = received, int64(len(response)), reply.failure
	if reply.server != "" {
		e.reason += " · DNS " + reply.server
	}
	e.noteReply(status, response)
	if len(reply.aliases) != 0 {
		e.details["dnsAliases"] = reply.aliases
	}
	if len(reply.records) != 0 {
		e.details["dnsRecords"] = reply.records
	}
	row := e.finish(status)
	row["dnsResult"] = reply.result
	if kind != "" {
		row["dnsType"] = kind
	}
	if reply.code != "" {
		row["dnsCode"] = reply.code
	}
	if len(reply.answers) != 0 {
		row["dnsAnswers"] = reply.answers
	}
}
