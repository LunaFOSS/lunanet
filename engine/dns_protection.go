package main

import (
	"errors"
	"net/netip"
	"slices"
	"strings"
	"time"
)

type dnsProtection struct {
	CNAMEPolicy   string         `json:"cnamePolicy,omitempty"`
	RebindPolicy  string         `json:"rebindPolicy,omitempty"`
	DNSExceptions []dnsException `json:"dnsExceptions,omitempty"`
	exceptions    map[dnsScope]int64
}

type dnsScope struct {
	Kind   string `json:"kind"`
	Domain string `json:"domain"`
	Alias  string `json:"alias,omitempty"`
	App    string `json:"app"`
}

type dnsException struct {
	dnsScope
	ID      string `json:"id"`
	Expires int64  `json:"expires"`
}

func exactDNSName(s string) bool {
	return validDNSName(s, true) && strings.ContainsAny(s, "abcdefghijklmnopqrstuvwxyz_") && s == hostname(s)
}

func (pr *dnsProtection) compileDNSProtection() error {
	for _, policy := range []string{pr.CNAMEPolicy, pr.RebindPolicy} {
		switch policy {
		case "", "off", "warn", "block":
		default:
			return errors.New("invalid DNS answer policy")
		}
	}
	pr.exceptions = nil
	if len(pr.DNSExceptions) == 0 {
		return nil
	}
	if len(pr.DNSExceptions) > 1000 {
		return errors.New("too many DNS exceptions")
	}
	ids := make(map[string]bool)
	pr.exceptions = make(map[dnsScope]int64)
	for _, x := range pr.DNSExceptions {
		_, duplicate := pr.exceptions[x.dnsScope]
		if !validID.MatchString(x.ID) || ids[x.ID] || duplicate || x.Expires < 0 ||
			!exactDNSName(x.Domain) || x.App != "" && (!observedPackage.MatchString(x.App) || x.App == "android" || x.App == "com.android.resolv") ||
			x.Kind != "alias" && x.Kind != "query" && x.Kind != "private" ||
			x.Kind == "alias" && (!exactDNSName(x.Alias) || x.Domain == x.Alias) || x.Kind != "alias" && x.Alias != "" {
			return errors.New("invalid DNS exception")
		}
		ids[x.ID] = true
		pr.exceptions[x.dnsScope] = x.Expires
	}
	return nil
}

type dnsFinding struct {
	Kind    string `json:"kind"`
	Action  string `json:"action"`
	Alias   string `json:"alias,omitempty"`
	List    string `json:"list,omitempty"`
	Address string `json:"address,omitempty"`
	Expires int64  `json:"expires,omitempty"`
	App     string `json:"app,omitempty"`
}

func (pr *dnsProtection) except(p packet, f dnsFinding, at int64) dnsFinding {
	scope := dnsScope{Kind: f.Kind, Domain: p.Domain, Alias: f.Alias, App: p.attributedApp()}
	for {
		if expires, found := pr.exceptions[scope]; found && (expires == 0 || at < expires) {
			f.Action, f.App, f.Expires = "except", scope.App, expires
			return f
		}
		if scope.App == "" {
			return f
		}
		scope.App = ""
	}
}

// An exception for the question can lift a domain-list block only. A
// separate block on the resolver IP must still prevent the exchange.
func (pr *profile) queryBlocked(p packet, d *decision, at time.Time) bool {
	if p.Query && d.DNS != "block" && exactDNSName(p.Domain) {
		if _, blocked := pr.filter(packet{IP: p.IP}); !blocked {
			check := pr.except(p, dnsFinding{Kind: "query", Action: "block", List: d.List}, at.UnixMilli())
			d.dnsChecks = []dnsFinding{check}
			return check.Action == "block"
		}
	}
	return true
}

func checksEnabled(policy string) bool { return policy == "warn" || policy == "block" }

func (pr *dnsProtection) inspectsAnswers(d decision) bool {
	return !d.Bypass && checksEnabled(pr.CNAMEPolicy) || checksEnabled(pr.RebindPolicy)
}

func privateAnswer(ip netip.Addr) bool {
	ip = ip.Unmap()
	return !ip.IsGlobalUnicast() || ip.IsPrivate() || tailV4.Contains(ip) || virtualV4.Contains(ip)
}

// Keep just the first private address as evidence. One is sufficient to
// decide the entire response, even when it occurs beyond the display cap.
type dnsEvidence struct {
	At         int64  `json:"at"`
	Private    string `json:"private,omitempty"`
	Invalid    bool   `json:"invalid,omitempty"`
	Incomplete bool   `json:"incomplete,omitempty"`
}

func (chain *dnsChain) evidence(at time.Time) dnsEvidence {
	proof := dnsEvidence{At: at.UnixMilli(), Invalid: chain.invalid}
	for _, ip := range chain.addresses {
		if privateAnswer(ip) {
			proof.Private = ip.String()
			break
		}
	}
	return proof
}

func (d *decision) refusedAnswer() bool {
	return slices.ContainsFunc(d.dnsChecks, func(f dnsFinding) bool { return f.Kind != "query" && f.Action == "block" })
}

// Evaluate the full chain before limiting diagnostics. A question, each
// CNAME target and the private-address check have independent exceptions.
func (pr *profile) checkAnswer(p packet, d *decision, aliases []string, proof dnsEvidence) {
	cname := !d.Bypass && checksEnabled(pr.CNAMEPolicy)
	rebind := checksEnabled(pr.RebindPolicy)
	if proof.Invalid && (cname || rebind) {
		action := "warn"
		if cname && pr.CNAMEPolicy == "block" || pr.RebindPolicy == "block" {
			action = "block"
		}
		d.dnsChecks = append(d.dnsChecks, dnsFinding{Kind: "invalid", Action: action})
	}
	if rebind && proof.Private != "" {
		f := dnsFinding{Kind: "private", Action: pr.RebindPolicy, Address: proof.Private}
		d.dnsChecks = append(d.dnsChecks, pr.except(p, f, proof.At))
	}
	if !cname {
		return
	}
	// Reserve room for the first unsuppressed match even if every earlier
	// alias was excepted. This also bounds the size of event metadata.
	count, matched := 0, false
	for _, alias := range aliases {
		if list, blocked := pr.filter(packet{Domain: alias}); blocked {
			f := pr.except(p, dnsFinding{Kind: "alias", Action: pr.CNAMEPolicy, Alias: alias, List: list}, proof.At)
			if count < 8 || !matched && f.Action != "except" {
				d.dnsChecks = append(d.dnsChecks, f)
				count++
			}
			matched = matched || f.Action != "except"
		}
	}
}

func (p packet) testAnswer() (dnsChain, error) {
	var chain dnsChain
	for _, name := range pieces(p.TestAliases) {
		alias := hostname(name)
		if !exactDNSName(alias) || alias == hostname(p.Domain) || slices.Contains(chain.aliases, alias) || len(chain.aliases) >= 64 {
			return dnsChain{}, errors.New("Enter up to 64 different CNAME targets without loops")
		}
		chain.aliases = append(chain.aliases, alias)
	}
	for _, value := range pieces(p.TestAddresses) {
		ip, err := netip.ParseAddr(value)
		if err != nil || ip.Zone() != "" || len(chain.addresses) >= 64 {
			return dnsChain{}, errors.New("Enter up to 64 IPv4 or IPv6 answer addresses")
		}
		chain.addresses = append(chain.addresses, ip)
	}
	return chain, nil
}
