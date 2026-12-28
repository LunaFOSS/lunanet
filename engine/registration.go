package main

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"net/http"
	"net/netip"
	"net/url"
	"strconv"
	"strings"
	"time"

	"golang.org/x/net/idna"
	"golang.org/x/net/publicsuffix"
)

var (
	errRegistrationTarget = errors.New("Registration is available only for public IP addresses and registered domains.")
	errRegistrationRoute  = errors.New("The network changed. Reload routes and DNS servers.")
	errRegistrationServer = errors.New("No HTTPS registry is listed for this address or domain.")
	errRegistrationReply  = errors.New("The registry didn’t return a matching registration record.")
)

// Also used for the offline preview. Never send the original host or a
// customer label under a private suffix such as github.io to the registry.
func registrationTarget(value string) (string, error) {
	if ip, err := netip.ParseAddr(value); err == nil {
		if publicAddress(ip) {
			return ip.String(), nil
		}
		return "", errRegistrationTarget
	}
	name, err := idna.Lookup.ToASCII(value)
	name = hostname(name)
	if err != nil || !publicHost(name) || strings.HasSuffix(name, ".arpa") {
		return "", errRegistrationTarget
	}
	for candidate := name; candidate != ""; {
		suffix, icann := publicsuffix.PublicSuffix(candidate)
		if icann {
			prefix, ok := strings.CutSuffix(name, "."+suffix)
			if !ok {
				break
			}
			target := prefix[strings.LastIndexByte(prefix, '.')+1:] + "." + suffix
			switch target {
			case "ts.net", "example.com", "example.net", "example.org":
				return "", errRegistrationTarget
			}
			return target, nil
		}
		_, candidate, _ = strings.Cut(suffix, ".")
	}
	return "", errRegistrationTarget
}

// Both requests use one selected route and timeout. No HTTP redirects,
// WHOIS fallback, direct retry or cross-session cache.
func (r *router) registration(id, value string, epoch uint64) (any, error) {
	target, err := registrationTarget(value)
	if err != nil {
		return nil, err
	}
	f, err := r.diagnosticRoute(id)
	if err != nil || f.epoch != epoch {
		return nil, errRegistrationRoute
	}
	// Only servers offered for registry lookups can resolve registry hosts.
	// A comparison may have offered more servers on this same route.
	f.servers = r.lookupChoice(id, value, epoch).RegistryServers
	if len(f.servers) == 0 {
		return nil, errRegistrationRoute
	}
	ctx, cancel := context.WithTimeout(f.ctx, 20*time.Second)
	defer cancel()
	allowed := func() bool { return r.lookupChoice(id, value, epoch).Registration }
	config := guardedTLS(allowed, errRegistrationRoute)
	result, err := lookupRegistration(target, func(endpoint string, limit int64) ([]byte, error) {
		if !allowed() {
			return nil, errRegistrationRoute
		}
		resp, err := f.get(ctx, endpoint, config, "application/rdap+json, application/json")
		if err != nil {
			return nil, errors.New("Couldn’t reach the registration service through this connection.")
		}
		defer resp.Body.Close()
		switch resp.StatusCode {
		case http.StatusNotFound:
			return nil, errors.New("The registry has no record for this address or domain.")
		case http.StatusTooManyRequests:
			return nil, errors.New("The registry is limiting requests. Try again later.")
		}
		body, err := downloadBody(resp, limit)
		if err != nil {
			return nil, errors.New("Couldn’t read the registration service’s reply.")
		}
		return body, nil
	})
	if f.ctx.Err() != nil || !allowed() {
		return nil, errRegistrationRoute
	}
	if ctx.Err() != nil {
		return nil, errors.New("The registration lookup timed out.")
	}
	return result, err
}

func lookupRegistration(target string, get func(string, int64) ([]byte, error)) (map[string]any, error) {
	ip, _ := netip.ParseAddr(target)
	bootstrap, kind := "dns", "domain"
	if ip.Is4() {
		bootstrap, kind = "ipv4", "ip"
	} else if ip.Is6() {
		bootstrap, kind = "ipv6", "ip"
	}
	index, err := get("https://data.iana.org/rdap/"+bootstrap+".json", 1<<20)
	if err != nil {
		return nil, err
	}
	registry := registrationServer(index, target, ip)
	if registry == nil {
		return nil, errRegistrationServer
	}
	data, err := get(registry.JoinPath(kind, target).String(), 256<<10)
	if err != nil {
		return nil, err
	}
	var record rdapRecord
	if json.Unmarshal(data, &record) != nil || !record.matches(target, ip) {
		return nil, errRegistrationReply
	}
	return map[string]any{
		"target": target, "server": registry.Hostname(),
		"fields": record.fields(), "raw": registrationJSON(data),
	}, nil
}

// RFC 9224. Choose the most specific prefix or DNS suffix before checking
// the service URLs. A more general entry could name a different registry.
func registrationServer(index []byte, target string, ip netip.Addr) *url.URL {
	var bootstrap struct{ Services [][][]string }
	if json.Unmarshal(index, &bootstrap) != nil {
		return nil
	}
	longest := -1
	var urls []string
	for _, service := range bootstrap.Services {
		if len(service) != 2 {
			continue
		}
		for _, entry := range service[0] {
			if ip.IsValid() {
				p, err := netip.ParsePrefix(entry)
				if err == nil && p.Contains(ip) && p.Bits() > longest {
					longest, urls = p.Bits(), service[1]
				}
			} else {
				s := hostname(entry)
				if len(s) > longest && (target == s || strings.HasSuffix(target, "."+s)) {
					longest, urls = len(s), service[1]
				}
			}
		}
	}
	for _, raw := range urls {
		u, err := url.Parse(raw)
		if err == nil && u.Scheme == "https" && publicHost(u.Hostname()) &&
			(u.Port() == "" || u.Port() == "443") && u.User == nil &&
			!u.ForceQuery && u.RawQuery == "" && u.Fragment == "" {
			return u
		}
	}
	return nil
}

type rdapRecord struct {
	ObjectClassName, LDHName, UnicodeName, Handle, ParentHandle string
	Name, Country, Type, StartAddress, EndAddress               string
	Status                                                      []string
	Nameservers                                                 []struct{ LDHName string }
	SecureDNS                                                   struct{ DelegationSigned *bool }
	Events                                                      []struct{ EventAction, EventDate string }
	Entities                                                    []struct {
		Handle     string
		Roles      []string
		VcardArray [2]json.RawMessage
	}
	CIDRs []struct {
		V4Prefix, V6Prefix string
		Length             int
	} `json:"cidr0_cidrs"`
}

func (rec rdapRecord) matches(target string, ip netip.Addr) bool {
	if !ip.IsValid() {
		return rec.ObjectClassName == "domain" && hostname(rec.LDHName) == target
	}
	start, err1 := netip.ParseAddr(rec.StartAddress)
	end, err2 := netip.ParseAddr(rec.EndAddress)
	return rec.ObjectClassName == "ip network" && err1 == nil && err2 == nil &&
		start.BitLen() == ip.BitLen() && end.BitLen() == ip.BitLen() &&
		start.Compare(ip) <= 0 && end.Compare(ip) >= 0
}

func (rec rdapRecord) fields() []map[string]string {
	var fields []map[string]string
	add := func(label, value string) {
		if len(fields) >= 48 || len(value) > 4096 {
			return
		}
		if value = strings.Join(strings.Fields(value), " "); value != "" {
			fields = append(fields, map[string]string{"label": label, "value": value})
		}
	}
	add("Network", rec.Name)
	add("Unicode domain", rec.UnicodeName)
	if rec.StartAddress != "" {
		add("Address range", rec.StartAddress+" – "+rec.EndAddress)
	}
	var prefixes []string
	for _, cidr := range rec.CIDRs {
		prefixes = append(prefixes, cidr.V4Prefix+cidr.V6Prefix+"/"+strconv.Itoa(cidr.Length))
	}
	add("Network prefixes", strings.Join(prefixes, ", "))
	add("Allocation type", rec.Type)
	add("Registry country", rec.Country)
	add("Registry ID", rec.Handle)
	add("Parent network", rec.ParentHandle)
	add("Status", strings.Join(rec.Status, ", "))
	for _, entity := range rec.Entities {
		name := registrationName(entity.VcardArray[1])
		if name == "" {
			name = entity.Handle
		}
		for _, role := range entity.Roles {
			switch role {
			case "registrant":
				add("Registrant", name)
			case "registrar":
				add("Registrar", name)
			case "abuse":
				add("Abuse contact", name)
			}
		}
	}
	for _, event := range rec.Events {
		switch event.EventAction {
		case "registration":
			add("Registered", event.EventDate)
		case "last changed":
			add("Last updated", event.EventDate)
		case "expiration":
			add("Expires", event.EventDate)
		case "transfer":
			add("Transferred", event.EventDate)
		}
	}
	if signed := rec.SecureDNS.DelegationSigned; signed != nil {
		if *signed {
			add("DNSSEC delegation", "Signed")
		} else {
			add("DNSSEC delegation", "Unsigned")
		}
	}
	for _, ns := range rec.Nameservers {
		add("Name server", ns.LDHName)
	}
	return fields
}

func registrationName(card json.RawMessage) string {
	var props [][4]json.RawMessage
	if json.Unmarshal(card, &props) != nil {
		return ""
	}
	var name string
	for _, prop := range props {
		var key, value string
		if json.Unmarshal(prop[0], &key) != nil || json.Unmarshal(prop[3], &value) != nil || value == "" {
			continue
		}
		switch key {
		case "org":
			return value
		case "fn":
			name = value
		}
	}
	return name
}

// Keep exact registry fields available, including unrecognized extensions.
// Limit indentation expansion on large or unusually deeply nested responses.
func registrationJSON(data []byte) string {
	if len(data) > 64<<10 {
		return string(data)
	}
	dec := json.NewDecoder(bytes.NewReader(data))
	dec.UseNumber() // Large extension values must not interrupt the nesting check.
	depth := 0
	for {
		token, err := dec.Token()
		if err != nil {
			break
		}
		switch token {
		case json.Delim('['), json.Delim('{'):
			depth++
			if depth > 16 {
				return string(data)
			}
		case json.Delim(']'), json.Delim('}'):
			depth--
		}
	}
	var out bytes.Buffer
	if json.Indent(&out, data, "", "  ") != nil || out.Len() > 256<<10 {
		return string(data)
	}
	return out.String()
}
