package main

import (
	"errors"
	"math"
	"net/netip"
	"slices"
	"strings"
	"time"

	"golang.org/x/net/dns/dnsmessage"
)

const localAnswer = "answer"

func validAnswerIP(ip netip.Addr) bool {
	if !ip.IsValid() || ip.Zone() != "" || ip.Is4In6() || ip.IsLoopback() ||
		ip.IsUnspecified() || ip.IsMulticast() || ip == dnsV4 || ip == dnsV6 ||
		ip == dnsV4.Prev() || ip == dnsV6.Prev() {
		return false
	}
	return !ip.Is4() || ip.As4()[0] > 0 && ip.As4()[0] < 240
}

func (r *rule) compileDNS() error {
	r.answers = nil
	if r.DNS != localAnswer {
		if r.Answer != "" {
			return errors.New("Select a local DNS answer before entering addresses")
		}
		if r.DNSNoFallback && (r.DNS == "block" || r.DNS == "" && r.Resolver == "") {
			return errors.New("Choose a DNS route or server before disabling its backup")
		}
		return nil
	}
	if r.Resolver != "" || r.DNSNoFallback {
		return errors.New("Local answers do not use a DNS server or backup")
	}
	if r.Route == "block" {
		return errors.New("A block prevents the local answer")
	}
	names := r.domains
	if r.group != nil {
		if len(names) > 0 {
			return errors.New("Use either website names or a destination group for local answers")
		}
		names = r.group.domains
	}
	if len(names) == 0 || r.IPs != "" || r.MatchAnyTarget && (r.Apps != "" || r.AppGroup != "") {
		return errors.New("Local DNS answers need a website name that every lookup must match")
	}
	for name := range names {
		if !validDNSName(name, true) {
			return errors.New("Invalid domain pattern")
		}
	}
	addresses := pieces(r.Answer)
	if len(addresses) < 1 || len(addresses) > 8 {
		return errors.New("Enter one to eight IP addresses for this answer")
	}
	for _, address := range addresses {
		ip, err := netip.ParseAddr(address)
		if err != nil || !validAnswerIP(ip) {
			return errors.New("Enter a valid destination IP for this answer")
		}
		if r.Route == "lan" && !local(ip) {
			return errors.New("Local network only needs a private or link-local address")
		}
		if slices.Contains(r.answers, ip) {
			return errors.New("Remove duplicate addresses from this answer")
		}
		r.answers = append(r.answers, ip)
	}
	return nil
}

// Reserve names independently of the rule's conditions and app attribution.
// A missed Wi-Fi condition, hidden owner or earlier stop must not silently
// pass a private name to the default resolver. A second, named DNS rule can
// still select a different answer or server away from home.
type nameExpiry struct{ exact, subdomains int64 }
type localNames map[string]nameExpiry

func (pr *profile) reserveNames(r *rule) {
	names := r.domains
	if r.group != nil {
		names = r.group.domains
	}
	if pr.localNames == nil {
		pr.localNames = make(localNames, len(names))
	}
	until := r.Expires
	if until == 0 {
		until = math.MaxInt64
	}
	for name, match := range names {
		limit := pr.localNames[name]
		if match&apex != 0 {
			limit.exact = max(limit.exact, until)
		}
		if match&descendants != 0 {
			limit.subdomains = max(limit.subdomains, until)
		}
		pr.localNames[name] = limit
	}
}

func (names localNames) reserved(name string, at time.Time) bool {
	if len(names) == 0 {
		return false
	}
	ms := at.UnixMilli()
	if names[name].exact > ms {
		return true
	}
	for {
		var ok bool
		if _, name, ok = strings.Cut(name, "."); !ok {
			return false
		}
		if names[name].subdomains > ms {
			return true
		}
	}
}

func (r *rule) namesDomain(name string) bool {
	return r.domains.matches(name) || r.group != nil && r.group.domains.matches(name)
}

func (d decision) dnsBackup(pr *profile) string {
	if d.dnsNoFallback || d.DNS == localAnswer {
		return ""
	}
	return pr.DNSFallback
}

// Return an empty successful answer for other record types and missing
// families. Sending a second question upstream would disclose the name.
func addressAnswer(q dnsmessage.Message, addresses []netip.Addr) []byte {
	question := q.Questions[0]
	if q.OpCode != 0 || question.Class != dnsmessage.ClassINET {
		return answer(q, nil, dnsmessage.RCodeRefused)
	}
	out := responseFor(q, dnsmessage.RCodeSuccess)
	for _, ip := range addresses {
		h := dnsmessage.ResourceHeader{Name: question.Name, Class: dnsmessage.ClassINET, TTL: 30}
		if ip.Is4() && (question.Type == dnsmessage.TypeA || question.Type == dnsmessage.TypeALL) {
			out.Answers = append(out.Answers, dnsmessage.Resource{Header: h, Body: &dnsmessage.AResource{A: ip.As4()}})
		}
		if ip.Is6() && (question.Type == dnsmessage.TypeAAAA || question.Type == dnsmessage.TypeALL) {
			out.Answers = append(out.Answers, dnsmessage.Resource{Header: h, Body: &dnsmessage.AAAAResource{AAAA: ip.As16()}})
		}
	}
	b, _ := out.Pack()
	return b
}
