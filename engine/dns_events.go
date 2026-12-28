package main

import (
	"time"

	"golang.org/x/net/dns/dnsmessage"
)

// Keep the app-facing wire code separate from the outcome of the lookup.
// A timeout and a resolver's own SERVFAIL can give the app the same reply.
type dnsReply struct {
	interrupted bool
	profileID   string
	elapsed     *int64
	retryTCP    bool
	dnsRecords
	proof                 *dnsEvidence
	checks                []dnsFinding
	result, code, failure string
	server                string
}

func bandwidthTimeout() dnsReply {
	return dnsReply{interrupted: true, result: "TIMEOUT", failure: "The DNS lookup timed out waiting for bandwidth."}
}

type resolverMiss struct {
	Route   string `json:"route"`
	Name    string `json:"name,omitempty"`
	Server  string `json:"server"`
	Result  string `json:"result"`
	Elapsed int64  `json:"ms"`
	Backup  bool   `json:"backup"`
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
	if attempt > 1 || target.backupRoute {
		e.details["dnsBackupRoute"] = target.backupRoute
	}
	e.routed(target.c, target.backupRoute && e.details["backupUsed"] != true)
	e.limiter.apply(e.d.ratesFor(target.c))
	e.noteResolver(target)
}

// Classify the same decoded response used by the address cache. The capture
// limit can be much smaller than the message, so do this before trimming it.
func (reply *dnsReply) inspect(e *event, wire []byte, question dnsmessage.Question, cache *associations, upstream *profile) bool {
	var msg dnsmessage.Message
	if msg.Unpack(wire) != nil {
		reply.result = "UNKNOWN"
		if len(wire) >= 12 {
			reply.code = dnsCode(dnsmessage.RCode(wire[3] & 15))
			if wire[2]&2 != 0 {
				reply.result = "TRUNCATED"
			}
		}
		if upstream == nil {
			return false
		}
		if reply.result == "TRUNCATED" {
			// Preserve the TCP retry signal without exposing unchecked
			// partial records under a blocking policy.
			reply.retryTCP = upstream.RebindPolicy == "block" || !e.d.Bypass && upstream.CNAMEPolicy == "block"
			return false
		}
		return reply.check(e, upstream, dnsChain{invalid: true})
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
	chain := answerChain(&msg, question)
	switch {
	case msg.Truncated:
		reply.result = "TRUNCATED"
	case code > dnsmessage.RCodeRefused:
		reply.result = "OTHER_ERROR"
	case code != dnsmessage.RCodeSuccess:
		reply.result = reply.code
	default:
		reply.result = successfulDNSResult(&msg, chain.answered)
	}
	if upstream != nil && reply.check(e, upstream, chain) {
		return true
	}
	if !msg.Truncated && code == dnsmessage.RCodeSuccess && msg.OpCode == 0 && !chain.invalid {
		reply.dnsRecords = cache.saveChain(e, chain)
	}
	return false
}

func (reply *dnsReply) check(e *event, pr *profile, chain dnsChain) bool {
	proof := chain.evidence(time.Now())
	// Replay only the evidence we retained, never the result of a new lookup.
	proof.Incomplete = len(chain.aliases) > dnsAliasLimit
	reply.proof = &proof
	d := e.d
	pr.checkAnswer(e.p, &d, chain.aliases, proof)
	reply.checks = d.dnsChecks
	reply.aliases = chain.aliases[:min(len(chain.aliases), dnsAliasLimit)]
	if !d.refusedAnswer() {
		return false
	}
	reply.code, reply.result = "REFUSED", "REFUSED"
	return true
}

// RFC 2308 §2.2. The cache contains only addresses and PTR names, so it
// cannot tell a valid TXT, HTTPS or other answer from an empty response.
func successfulDNSResult(msg *dnsmessage.Message, answered bool) string {
	if msg.OpCode != 0 {
		return "OTHER_RESPONSE"
	}
	if answered {
		return "NOERROR"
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
	if reply.interrupted {
		e.details["dnsInterrupted"] = true
	}
	if reply.elapsed != nil {
		e.details["dnsElapsedMs"] = *reply.elapsed
	}
	e.received, e.down, e.failure = received, int64(len(response)), reply.failure
	if reply.proof != nil {
		e.details["dnsEvidence"] = reply.proof
	}
	if len(reply.checks) != 0 {
		e.d.dnsChecks = reply.checks
	}
	if len(e.d.dnsChecks) != 0 {
		e.details["dnsChecks"] = e.d.dnsChecks
		e.details["dnsProfile"] = reply.profileID
		if e.d.dnsChecks[0].Kind == "query" && e.d.dnsChecks[0].Action == "block" {
			e.reason = "Filter"
		}
		if e.d.refusedAnswer() {
			e.reason = "DNS answer protection"
			for _, check := range e.d.dnsChecks {
				if check.Kind == "alias" && check.Action == "block" {
					e.d.List = check.List
					break
				}
			}
		}
	}
	if reply.server != "" {
		e.reason += " · DNS " + reply.server
	}
	e.noteReply(status, response)
	if reply.retryTCP {
		e.details["dnsLocalReply"] = true
	}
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
