package main

import (
	"net/netip"

	"golang.org/x/net/dns/dnsmessage"
)

const dnsAliasLimit = 8

// Policy sees the entire answer chain. Only the copy for Activity is limited.
type dnsChain struct {
	aliases   []string
	addresses []netip.Addr
	answered  bool
	invalid   bool

	aliasTTL uint32
	ttls     map[netip.Addr]uint32
	ptr      []string
}

// Answers can arrive in any order. Visit each reachable owner once, so an
// unrelated bad RRset cannot invalidate a reply or supply routing evidence.
func answerChain(msg *dnsmessage.Message, q dnsmessage.Question) dnsChain {
	chain := dnsChain{aliasTTL: ^uint32(0)}
	name := hostname(q.Name.String())
	owners := make(map[string][]*dnsmessage.Resource)
	for i := range msg.Answers {
		rr := &msg.Answers[i]
		h := &rr.Header
		if h.Class != q.Class && q.Class != dnsmessage.ClassANY {
			continue
		}
		owner := hostname(h.Name.String())
		// An ANY-class question can receive answers in other namespaces.
		// Never follow an alias across classes into Internet addresses.
		if q.Class == dnsmessage.ClassANY && h.Class != dnsmessage.ClassINET {
			if owner == name && (q.Type == h.Type || q.Type == dnsmessage.TypeALL) {
				chain.answered = true
			}
			continue
		}
		owners[owner] = append(owners[owner], rr)
	}
	for {
		records, found := owners[name]
		if !found {
			return chain
		}
		if records == nil {
			return dnsChain{invalid: true}
		}
		owners[name] = nil // A second visit means a CNAME cycle.
		next, ok := chain.readOwner(records, q.Type)
		if !ok {
			return dnsChain{invalid: true}
		}
		if next == "" {
			return chain
		}
		chain.aliases = append(chain.aliases, next)
		name = next
	}
}

func (c *dnsChain) readOwner(records []*dnsmessage.Resource, typ dnsmessage.Type) (string, bool) {
	next := ""
	for _, rr := range records {
		h := &rr.Header
		if h.Type == typ || typ == dnsmessage.TypeALL {
			c.answered = true
		}
		// Unpack can read a body beyond its advertised length. Locally
		// constructed resources have no type or length until packed.
		switch body := rr.Body.(type) {
		case *dnsmessage.CNAMEResource:
			if h.Type != 0 && (h.Length < 2 || h.Length > 255) {
				return "", false
			}
			target := hostname(body.CNAME.String())
			if !validDNSName(target, true) || next != "" && target != next {
				return "", false
			}
			next = target
			c.aliasTTL = min(c.aliasTTL, h.TTL)
		case *dnsmessage.AResource:
			if h.Class == dnsmessage.ClassINET {
				if h.Type != 0 && h.Length != 4 {
					return "", false
				}
				c.addAddress(netip.AddrFrom4(body.A), h.TTL)
			}
		case *dnsmessage.AAAAResource:
			if h.Class == dnsmessage.ClassINET {
				if h.Type != 0 && h.Length != 16 {
					return "", false
				}
				c.addAddress(netip.AddrFrom16(body.AAAA), h.TTL)
			}
		case *dnsmessage.PTRResource:
			// A reverse lookup can supply a display name but never a route.
			if len(c.ptr) < 16 {
				c.ptr = append(c.ptr, hostname(body.PTR.String()))
			}
		}
	}
	// A name cannot be both an alias and the owner of a terminal answer.
	return next, next == "" || len(c.addresses) == 0 && len(c.ptr) == 0
}

func (c *dnsChain) addAddress(ip netip.Addr, ttl uint32) {
	if c.ttls == nil {
		c.ttls = make(map[netip.Addr]uint32)
	}
	key := ip.Unmap()
	if old, found := c.ttls[key]; found {
		c.ttls[key] = min(old, ttl)
		return
	}
	c.addresses = append(c.addresses, ip)
	c.ttls[key] = ttl
}
