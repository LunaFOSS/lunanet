package main

import (
	"errors"
	"maps"
	"net/netip"
	"strconv"
	"strings"
)

// A grant can narrow an existing route, but never chooses a path or
// overrides an earlier firewall, DNS or filter-list denial.
type accessScope struct {
	TrustedNetwork       string `json:"trustedNetwork,omitempty"`
	ExceptTrustedNetwork bool   `json:"exceptTrustedNetwork,omitempty"`
	App                  string `json:"app"`
	AppGroup             string `json:"appGroup,omitempty"`
	ServiceGroup         string `json:"serviceGroup,omitempty"`
	NetworkGroup         string `json:"networkGroup,omitempty"`
	ExceptNetworkGroup   bool   `json:"exceptNetworkGroup,omitempty"`
	Schedule             string `json:"schedule,omitempty"`
	Domain               string `json:"domain"`
	IP                   string `json:"ip"`
	Company              string `json:"company"`
	Operator             string `json:"operator"`
	ASN                  string `json:"asn"`
	DestinationGroup     string `json:"destinationGroup,omitempty"`
	Network              string `json:"network"`
	SSID                 string `json:"ssid"`
	Protocol             string `json:"protocol"`
	Port                 int    `json:"port"`
}

type accessGrant struct {
	accessScope
	ID, Action string
}

type appWatch struct{ App, Mode string }

type interactiveConfig struct {
	Mode, Expiry string
	Apps         []string
	AppGroup     string `json:"appGroup,omitempty"`
	Timeout      int
	Watches      []appWatch
	Grants       []accessGrant
	modes        map[string]string
	// Learning can produce many exact destinations for the same app.
	// Use the most selective lookup key and test remaining constraints.
	byName, byIP, byApp map[string][]*accessGrant
}

func appKey(app string) string {
	if app == "" {
		return "?"
	}
	return app
}

func (c *interactiveConfig) modeFor(app string) string {
	if mode := c.modes[appKey(app)]; mode != "" {
		if mode == "off" {
			return ""
		}
		return mode
	}
	if len(c.Apps) == 0 && c.AppGroup == "" && c.Mode != "off" {
		return c.Mode
	}
	return ""
}

func validAccessMode(s string) bool   { return s == "ask" || s == "block" }
func validAccessAction(s string) bool { return s == "allow" || s == "block" }

func (pr *profile) compileInteractive() error {
	c := &pr.Interactive
	if c.Timeout == 0 {
		c.Timeout = 30
	}
	if c.Timeout < 5 || c.Timeout > 120 || c.Expiry != "" && !validAccessAction(c.Expiry) ||
		c.Mode != "" && c.Mode != "off" && !validAccessMode(c.Mode) {
		return errors.New("Invalid interactive firewall settings")
	}
	c.modes = nil
	active := validAccessMode(c.Mode)
	group := pr.shared.apps[c.AppGroup]
	if c.AppGroup != "" && group == nil {
		return errors.New("Choose an existing app group for the interactive firewall")
	}
	if len(c.Apps)+len(c.Watches)+len(group) != 0 {
		c.modes = make(map[string]string)
		if active {
			for app := range group {
				c.modes[app] = c.Mode
			}
		}
		for _, app := range c.Apps {
			if strings.TrimSpace(app) == "" {
				return errors.New("Choose an app for the interactive firewall")
			}
			if validAccessMode(c.Mode) {
				c.modes[app] = c.Mode
			}
		}
		for _, w := range c.Watches {
			if strings.TrimSpace(w.App) == "" || w.Mode != "off" && !validAccessMode(w.Mode) {
				return errors.New("Invalid app watch")
			}
			c.modes[w.App] = w.Mode
			active = active || validAccessMode(w.Mode)
		}
	}
	// A prompt can create a temporary operator-specific grant. Invalidate
	// it on an operator database change just like an ordinary rule.
	if active {
		pr.usesOperator = true
	}
	c.byName, c.byIP, c.byApp = nil, nil, nil
	if len(c.Grants) == 0 {
		return nil
	}
	c.byName, c.byIP, c.byApp = map[string][]*accessGrant{}, map[string][]*accessGrant{}, map[string][]*accessGrant{}
	ids := make(map[string]bool, len(c.Grants))
	for _, grant := range c.Grants {
		if grant.ID == "" || ids[grant.ID] || !validAccessAction(grant.Action) || !grant.normalize(pr) {
			return errors.New("Invalid interactive firewall permission")
		}
		ids[grant.ID] = true
		switch {
		case grant.Domain != "":
			c.byName[grant.Domain] = append(c.byName[grant.Domain], &grant)
		case grant.IP != "":
			c.byIP[grant.IP] = append(c.byIP[grant.IP], &grant)
		case grant.AppGroup != "":
			for app := range pr.shared.apps[grant.AppGroup] {
				c.byApp[app] = append(c.byApp[app], &grant)
			}
		default:
			c.byApp[grant.App] = append(c.byApp[grant.App], &grant)
		}
	}
	return nil
}

func (s *accessScope) normalize(pr *profile) bool {
	if s.AppGroup != "" && (s.App != "" || pr.shared.apps[s.AppGroup] == nil) ||
		s.ServiceGroup != "" && pr.shared.services[s.ServiceGroup] == nil ||
		(s.NetworkGroup != "" || s.ExceptNetworkGroup) && pr.shared.networks[s.NetworkGroup] == nil ||
		!pr.shared.validTrusted(s.TrustedNetwork, s.ExceptTrustedNetwork) ||
		!pr.shared.networks[s.NetworkGroup].consistent(s.SSID, s.TrustedNetwork, s.ExceptTrustedNetwork, s.ExceptNetworkGroup) ||
		s.Schedule != "" && pr.shared.schedules[s.Schedule] == nil {
		return false
	}
	if s.Domain != "" {
		s.Domain = hostname(s.Domain)
		if !validDNSName(s.Domain, true) {
			return false
		}
	}
	if s.IP != "" {
		ip, err := netip.ParseAddr(s.IP)
		if err != nil || ip.Zone() != "" || ip.Is4In6() || ip.IsUnspecified() || ip.IsMulticast() {
			return false
		}
		s.IP = ip.String()
	}
	if s.ASN != "" {
		n, err := strconv.ParseUint(s.ASN, 10, 32)
		if err != nil || n == 0 {
			return false
		}
		s.ASN = strconv.FormatUint(n, 10)
	}
	if s.App != "" && strings.TrimSpace(s.App) == "" || s.Operator != "" && strings.TrimSpace(s.Operator) == "" ||
		s.Company != "" && !catalog().companies[s.Company] || s.DestinationGroup != "" && pr.groups[s.DestinationGroup] == nil ||
		s.Port < 0 || s.Port > 65535 || s.Protocol != "" && s.Protocol != "tcp" && s.Protocol != "udp" ||
		s.Network != "" && s.Network != "wifi" && s.Network != "mobile" && s.Network != "ethernet" && s.Network != "other" ||
		s.SSID != "" && s.Network != "" && s.Network != "wifi" {
		return false
	}
	return s.App != "" || s.Domain != "" || s.IP != "" || s.Company != "" || s.Operator != "" || s.ASN != "" ||
		s.DestinationGroup != "" || s.Network != "" || s.SSID != "" || s.AppGroup != "" || s.NetworkGroup != "" || s.TrustedNetwork != ""
}

// Fields participating in deduplication. A process with an unrecognized
// package must never share a one-shot approval with another UID.
type accessTarget struct {
	accessScope
	Trusted     map[string]string `json:"trusted,omitempty"`
	OtherName   string            `json:"otherName,omitempty"`
	DNS         bool              `json:"dns"`
	Route       string            `json:"route"`
	uid         int
	minute      int // policy time, excluded from prompt identity
	unknownPort uint16
	addr        netip.Addr
	realIP      string
}

func targetFor(p packet, src uint16, d decision, route string, host func(any, any) error) accessTarget {
	t := accessTarget{accessScope: accessScope{App: appKey(p.App), Domain: p.Domain, Network: p.Network, SSID: p.SSID,
		Protocol: p.Protocol, Port: p.Port, Company: catalog().classify(p.Domain).company},
		Trusted: p.Trusted, Route: route, OtherName: p.otherName, DNS: p.Query, uid: -1, minute: d.minute}
	if p.UID != nil {
		t.uid = *p.UID
	}
	if p.App == "" && t.uid < 0 {
		t.unknownPort = src
	}
	if p.IP.IsValid() && !p.Query {
		t.addr, t.IP = p.IP, p.IP.String()
		if d.device != nil {
			t.realIP = d.device.IP.String()
		}
		if d.log.operator != "" {
			p.operator, p.asn = d.log.operator, d.log.asn
		}
		t.Operator, t.ASN, _ = p.networkOwner(host)
	}
	return t
}

func (s accessScope) wifiCondition(pr *profile, t accessTarget) (bool, string) {
	w := wifiReading{t.Network, t.SSID, t.Trusted}
	return w.condition(s.SSID, s.TrustedNetwork, s.ExceptTrustedNetwork, pr.shared.networks[s.NetworkGroup], s.ExceptNetworkGroup)
}

func (s accessScope) matches(pr *profile, t accessTarget, deny bool) bool {
	if s.App != "" && s.App != t.App || s.Network != "" && s.Network != t.Network ||
		s.Port != 0 && s.Port != t.Port ||
		s.Protocol != "" && s.Protocol != t.Protocol || s.IP != "" && s.IP != t.IP && s.IP != t.realIP ||
		s.Domain != "" && s.Domain != t.Domain || s.Company != "" && s.Company != t.Company {
		return false
	}
	if s.DestinationGroup != "" {
		v := pr.devices.pathFor(t.addr, t.Route)
		if !pr.groupMatch(s.DestinationGroup, packet{Domain: t.Domain, IP: t.addr, mapped: v, Query: t.DNS}) {
			return false
		}
	}
	if s.AppGroup != "" && !pr.shared.apps[s.AppGroup][t.App] ||
		s.ServiceGroup != "" && !pr.shared.services[s.ServiceGroup].matches(t.Protocol, t.Port) ||
		s.Schedule != "" && !pr.shared.schedules[s.Schedule].contains(t.minute) {
		return false
	}
	if possible, issue := s.wifiCondition(pr, t); !possible || issue != "" && !deny {
		return false
	}
	if s.Operator != "" || s.ASN != "" {
		// Missing operator data cannot turn a scoped denial into permission.
		if t.Operator == "" {
			return deny && publicAddress(t.addr)
		}
		if s.Operator != "" && !strings.EqualFold(s.Operator, t.Operator) || s.ASN != "" && s.ASN != t.ASN {
			return false
		}
	}
	return true
}

func (t accessTarget) other() accessTarget {
	t.Domain, t.OtherName = t.OtherName, ""
	t.Company = catalog().classify(t.Domain).company
	return t
}

func (t accessTarget) sameRequest(other accessTarget) bool {
	return t.accessScope == other.accessScope && t.OtherName == other.OtherName && t.DNS == other.DNS &&
		t.Route == other.Route && t.uid == other.uid && t.unknownPort == other.unknownPort &&
		t.addr == other.addr && t.realIP == other.realIP && maps.Equal(t.Trusted, other.Trusted)
}

func (c *interactiveConfig) candidates(t accessTarget) [5][]*accessGrant {
	return [5][]*accessGrant{c.byApp[""], c.byApp[t.App], c.byName[t.Domain], c.byIP[t.IP], c.byIP[t.realIP]}
}

func (pr *profile) savedAccess(t accessTarget) string {
	action := ""
	for _, candidates := range pr.Interactive.candidates(t) {
		for _, g := range candidates {
			if g.matches(pr, t, g.Action == "block") {
				if g.Action == "block" {
					return "block"
				}
				action = "allow"
			}
		}
	}
	return action
}

// Check a cover name and a unique DNS name independently. An approval
// for one must not waive a denial or a missing approval for the other.
func (pr *profile) accessPolicy(t accessTarget) string {
	result := pr.savedAccess(t)
	if t.OtherName != "" {
		other := pr.savedAccess(t.other())
		if result == "block" || other == "block" {
			return "block"
		}
		if other != "allow" {
			result = ""
		}
	}
	if result != "" {
		return result
	}
	if pr.Interactive.modeFor(t.App) == "block" {
		return "strict"
	}
	return "ask"
}

// Test and history replay have no access to pending or temporary decisions.
func (pr *profile) previewAccess(p packet, d *decision, host func(any, any) error) string {
	if d.Route == "block" || p.Query && d.DNS == "block" || pr.Interactive.modeFor(p.App) == "" {
		return "off"
	}
	target := targetFor(p, 0, *d, d.Route, host)
	status := pr.accessPolicy(target)
	if status == "strict" || status == "block" {
		d.Route, d.Fallback, d.Resolver, d.DNS, d.Reason = "block", "", "", "block", "Interactive firewall"
		d.tailBackup = false
		if status == "strict" {
			d.Reason = "Outside allowlist"
		}
		return "block"
	}
	return status
}
