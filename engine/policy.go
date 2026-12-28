package main

import (
	"errors"
	"net/netip"
	"regexp"
	"strconv"
	"strings"
	"time"
)

type connection struct {
	ID, Name, Kind, Host, Config, Exit, Provider, Group string
	Hops                                                []string `json:"hops,omitempty"`
}

type profile struct {
	wirePaths wirePaths
	dnsProtection
	Budgets                                                           []dataBudget `json:"budgets,omitempty"`
	budgetIndex                                                       map[string]*dataBudget
	watches                                                           map[usageWindow]map[string]bool
	PoolSelections                                                    map[string]selectionPreferences `json:"poolSelections,omitempty"`
	ruleSelections                                                    map[string]selectionPreferences
	OnDemand                                                          map[string]int       `json:"onDemand,omitempty"`
	ServerSelection                                                   selectionPreferences `json:"serverSelection,omitzero"`
	TrustedNetworks                                                   []trustedNetwork     `json:"trustedNetworks,omitempty"`
	Devices                                                           []savedDevice        `json:"devices,omitempty"`
	RetiredVirtual                                                    []netip.Addr         `json:"retiredVirtual,omitempty"`
	devices                                                           deviceIndex
	localNames                                                        localNames
	usesSchedule                                                      bool
	usesDevice                                                        bool
	stateTunnels                                                      map[string]bool
	ID                                                                string
	IsolateDNS                                                        bool `json:"isolateDns,omitempty"`
	Interactive                                                       interactiveConfig
	AppGroups                                                         []appGroup     `json:"appGroups,omitempty"`
	ServiceGroups                                                     []serviceGroup `json:"serviceGroups,omitempty"`
	NetworkGroups                                                     []networkGroup `json:"networkGroups,omitempty"`
	Schedules                                                         []schedule     `json:"schedules,omitempty"`
	shared                                                            groupIndex
	DestinationGroups                                                 []destinationGroup `json:"destinationGroups,omitempty"`
	groups                                                            map[string]*destinationGroup
	usesOperator                                                      bool
	Name, Route, Fallback, DNS, Resolver, DNSFallback, BackupResolver string
	Enabled                                                           []string
	TailRoutes, NoDirect, RequireOwner                                bool
	Rules                                                             []rule
	Protections                                                       []protection
	Lists                                                             []filterList
	index                                                             *ruleIndex
	catalog                                                           *domainCatalog
	websites                                                          websiteScope
	usesPhase, usesCountry                                            bool
}

type rule struct {
	ServerSelection *selectionPreferences `json:"serverSelection,omitempty"`
	bandwidthAction
	band *bandwidthRule
	trafficCondition
	TrustedNetwork       string `json:"trustedNetwork,omitempty"`
	ExceptTrustedNetwork bool   `json:"exceptTrustedNetwork,omitempty"`
	stateCondition
	Answer                                                                 string `json:"answer,omitempty"`
	DNSNoFallback                                                          bool   `json:"dnsNoFallback,omitempty"`
	answers                                                                []netip.Addr
	DestinationGroup                                                       string `json:"destinationGroup,omitempty"`
	AppGroup                                                               string `json:"appGroup,omitempty"`
	ServiceGroup                                                           string `json:"serviceGroup,omitempty"`
	NetworkGroup                                                           string `json:"networkGroup,omitempty"`
	ExceptNetworkGroup                                                     bool   `json:"exceptNetworkGroup,omitempty"`
	Schedule                                                               string `json:"schedule,omitempty"`
	services                                                               *serviceSet
	wifiGroup                                                              *wifiSet
	window                                                                 *weekSchedule
	ASNs                                                                   string `json:"asns,omitempty"`
	Operators                                                              string `json:"operators,omitempty"`
	group                                                                  *destinationGroup
	asns, operators                                                        map[string]bool
	ID                                                                     string `json:"id,omitempty"`
	Name, Apps, Domains, IPs, Ports, Protocol, Network, SSID, Phase, Hours string
	Route, Fallback, DNS, Resolver                                         string
	Expires                                                                int64
	Enabled, Bypass                                                        bool
	Category                                                               string `json:"category,omitempty"`
	Company                                                                string `json:"company,omitempty"`
	Countries                                                              string `json:"countries,omitempty"`
	ExceptDomains                                                          string `json:"exceptDomains,omitempty"`
	MatchAnyTarget                                                         bool   `json:"matchAnyTarget,omitempty"`
	Stop                                                                   string `json:"stop,omitempty"`
	apps, countries                                                        map[string]bool
	domains, exceptDomains                                                 domainSet
	addresses                                                              addressSet
	ports                                                                  portRanges
	start, end                                                             int
}

type filterList struct {
	Name, Text     string
	Enabled, Allow bool
	domains        domainSet
	addresses      addressSet
}

type network struct {
	Trusted               map[string]string `json:"trusted,omitempty"`
	Metered, Roaming      *bool
	Network, SSID, Handle string
	Servers               []string
	LANRoutes             []netip.Prefix // nil means Android did not report the underlying routes
	Offset                int
	LocalAccessDenied     bool // Diagnostic only. Android decides whether a socket needs permission.
}

type owner struct {
	App        string
	UID        *int
	Background *bool
	deviceState
}

type packet struct {
	TestAliases, TestAddresses       string
	testDNS                          *dnsChain
	TrafficValue, TrafficConnections string
	BudgetSpent                      *bool
	usage                            *trafficSample
	mapped                           *savedDevice
	FollowPort                       int
	FollowProtocol                   string
	TunnelStates                     map[string]bool
	operator, asn                    string
	owner
	network
	source        netip.Addr // app-side address, never read from rule test input
	country       string     // reused only when rechecking the same flow
	websiteSource string
	otherName     string // unambiguous DNS evidence alongside a possible outer name
	inspected     bool
	IP            netip.Addr
	Domain        string
	Port          int
	Protocol      string
	Query         bool
}

type decision struct {
	selectionRule                                      string
	dnsChecks                                          []dnsFinding
	bandwidth                                          []*bandwidthRule
	device                                             *savedDevice
	plan                                               *devicePlan
	deviceBackup                                       bool
	answers                                            []netip.Addr
	dnsNoFallback                                      bool
	limits                                             []constraint
	deniedRoute                                        string
	Protection, Restriction, ProtectedBackup           string
	stateIssue                                         string
	minute                                             int
	log                                                ruleLog
	automatic, tailBlock                               string
	pinned                                             bool
	defaultBackup                                      bool
	DNSRule                                            string
	Route, Fallback, DNS, Resolver, Rule, List, Reason string
	Bypass                                             bool
	tailBackup, autoTail, directSkipped, lanUnknown    bool
	backupIssue, backupMatch                           string
	lanMatch                                           netip.Prefix
}

var validID = regexp.MustCompile("^[a-f0-9-]{36}$")

func pieces(s string) []string {
	return strings.FieldsFunc(s, func(c rune) bool { return c == ',' || c == ' ' || c == '\n' || c == '\t' || c == '\r' })
}

func hostname(s string) string { return strings.ToLower(strings.TrimSuffix(s, ".")) }

func local(ip netip.Addr) bool {
	return ip.IsPrivate() || ip.IsLinkLocalUnicast() || ip.IsLinkLocalMulticast()
}

func validWindow(s string) (int, int, bool) {
	a, b, ok := strings.Cut(s, "-")
	x, err := time.Parse("15:04", a)
	y, other := time.Parse("15:04", b)
	return x.Hour()*60 + x.Minute(), y.Hour()*60 + y.Minute(), ok && err == nil && other == nil
}

func (r *rule) compile() error {
	if err := r.validateBandwidth(); err != nil {
		return err
	}
	if err := r.validateTraffic(); err != nil {
		return err
	}
	if err := r.compileState(); err != nil {
		return err
	}
	if r.Stop != "" && r.Stop != "match" && r.Stop != "miss" {
		return errors.New("Invalid rule stop condition")
	}
	if r.Stop == "miss" && r.Protocol == "" && r.Network == "" && strings.TrimSpace(r.SSID) == "" &&
		r.Phase == "" && r.Hours == "" && r.Ports == "" && r.ServiceGroup == "" &&
		r.NetworkGroup == "" && r.TrustedNetwork == "" && r.Schedule == "" && !r.hasState() && !r.present() {
		return errors.New("Add a condition before skipping later rules when it fails")
	}
	if r.Fallback == matchingTail && !isDirect(r.Route) {
		return errors.New("Matching Tailscale backup needs a direct rule")
	}
	if r.Category != "" && !catalog().categories[r.Category] {
		return errors.New("Unknown domain category")
	}
	if r.Company != "" && !catalog().companies[r.Company] {
		return errors.New("Unknown domain company")
	}
	if r.ExceptDomains != "" && r.Category == "" && r.Company == "" {
		return errors.New("Domain exceptions need a category or company")
	}
	if r.Countries != "" && (r.Route == "" && !r.bandwidthAction.enabled() || r.DNS != "" || r.Resolver != "") {
		return errors.New("Country rules cannot change DNS lookups")
	}
	// Index pasted lists once. Matching a flow should not parse every name again.
	r.apps, r.addresses, r.ports = nil, addressSet{}, nil
	var err error
	if err = r.compileOwner(); err != nil {
		return err
	}
	if r.countries, err = compileCountries(r.Countries); err != nil {
		return err
	}
	if r.domains, err = compileDomains(r.Domains); err != nil {
		return err
	}
	if r.exceptDomains, err = compileDomains(r.ExceptDomains); err != nil {
		return err
	}
	for name := range r.exceptDomains {
		if !validDNSName(name, true) {
			return errors.New("Invalid domain exception")
		}
	}
	apps, ips := pieces(r.Apps), pieces(r.IPs)
	if r.Apps != "" && len(apps) == 0 || r.IPs != "" && len(ips) == 0 {
		return errors.New("Empty rule condition")
	}
	if r.MatchAnyTarget && r.DestinationGroup == "" && r.AppGroup == "" && len(apps)+len(r.domains)+len(ips) == 0 {
		return errors.New("Choose at least one app, website or IP address.")
	}
	if len(apps) > 0 {
		r.apps = make(map[string]bool, len(apps))
		for _, s := range apps {
			r.apps[s] = true
		}
	}
	for _, s := range ips {
		if !r.addresses.add(s) {
			return errors.New("Invalid address, range or CIDR")
		}
	}
	if r.Ports != "" {
		if r.ports, err = compilePorts(r.Ports); err != nil {
			return err
		}
	}
	if r.Hours != "" {
		var ok bool
		r.start, r.end, ok = validWindow(r.Hours)
		if !ok || r.start == r.end {
			return errors.New("Use HH:mm-HH:mm")
		}
	}
	if !validResolver(r.Resolver) {
		return errors.New("Invalid resolver")
	}
	return r.compileDNS()
}

func (r *rule) conditions(p *packet, at time.Time) bool {
	if r.Protocol != "" && p.Protocol != r.Protocol || r.Network != "" && r.Network != p.Network {
		return false
	}
	if r.Phase != "" && (p.Background == nil || (*p.Background) != (r.Phase == "background")) {
		return false
	}
	if r.Hours != "" {
		t := at.UTC().Add(time.Duration(p.Offset) * time.Minute)
		m := t.Hour()*60 + t.Minute()
		if r.start < r.end && (m < r.start || m >= r.end) || r.end < r.start && m < r.start && m >= r.end {
			return false
		}
	}
	return (len(r.ports) == 0 || r.ports.contains(p.Port)) && r.groupConditions(p, at) && r.matchesTraffic(p) && (!r.hasState() || r.stateMatches(p))
}

func (l *filterList) compile() error {
	l.domains, l.addresses = make(domainSet), addressSet{}
	for line := range strings.SplitSeq(l.Text, "\n") {
		line, _, _ = strings.Cut(line, "#")
		f := strings.Fields(line)
		if len(f) == 0 || strings.HasPrefix(f[0], "!") {
			continue
		}
		if _, err := netip.ParseAddr(f[0]); err == nil && len(f) > 1 {
			f = f[1:]
		}
		for _, s := range f {
			if l.addresses.add(s) {
				continue
			}
			s = hostname(strings.TrimSuffix(strings.TrimPrefix(s, "||"), "^"))
			if !validDomain(s) || !strings.Contains(s, ".") {
				return errors.New("Unsupported list entry")
			}
			l.domains.add(s)
		}
	}
	if len(l.domains) == 0 && len(l.addresses.exact) == 0 && l.addresses.exactOnly() {
		return errors.New("Empty list")
	}
	return nil
}

func (l *filterList) matches(p packet) bool {
	return l.Enabled && (l.domains.matches(p.Domain) || l.addresses.matchesPacket(&p))
}

func (pr *profile) compile() error {
	for id, minutes := range pr.OnDemand {
		if !validID.MatchString(id) || minutes < 1 || minutes > 1440 {
			return errors.New("Invalid on-demand VPN settings")
		}
	}
	for i := range pr.Lists {
		if err := pr.Lists[i].compile(); err != nil {
			return err
		}
	}
	return pr.compileRules()
}

func (pr *profile) compileRules() error {
	if err := pr.wirePaths.validate(); err != nil {
		return err
	}
	if err := pr.compileDNSProtection(); err != nil {
		return err
	}
	for pool, prefs := range pr.PoolSelections {
		_, name, _ := strings.Cut(pool, ":")
		if !pooled(pool) || strings.TrimSpace(name) == "" {
			return errors.New("invalid server selection group")
		}
		if err := prefs.validate(); err != nil {
			return err
		}
	}
	if err := pr.ServerSelection.validate(); err != nil {
		return err
	}
	pr.ruleSelections = nil
	if err := pr.shared.compile(pr); err != nil {
		return err
	}
	if err := pr.compileBudgets(); err != nil {
		return err
	}
	if err := pr.compileDevices(); err != nil {
		return err
	}
	if err := pr.compileProtections(); err != nil {
		return err
	}
	// Interactive rules can create a temporary grant for any saved schedule.
	pr.usesSchedule = len(pr.Schedules) != 0 && (validAccessMode(pr.Interactive.Mode) ||
		len(pr.Interactive.Watches) != 0 || len(pr.Interactive.Grants) != 0)
	pr.usesDevice, pr.stateTunnels = false, nil
	pr.usesOperator = false
	if err := pr.compileGroups(); err != nil {
		return err
	}
	pr.index, pr.catalog, pr.usesPhase, pr.usesCountry = nil, nil, false, false
	pr.localNames = nil
	if pr.DNS == localAnswer || pr.DNSFallback == localAnswer {
		return errors.New("Set a local DNS answer on a rule with a website name")
	}
	if pr.Fallback == matchingTail || pr.DNSFallback == matchingTail {
		return errors.New("Matching Tailscale backup is available in direct rules only")
	}
	if !validResolver(pr.BackupResolver) || pr.BackupResolver != "" && (pr.DNSFallback == "" || pr.DNSFallback == "block") {
		return errors.New("Invalid backup resolver or route")
	}
	if !validResolver(pr.Resolver) {
		return errors.New("Invalid resolver")
	}
	for i := range pr.Rules {
		r := &pr.Rules[i]
		r.group = pr.groups[r.DestinationGroup]
		if r.DestinationGroup != "" && r.group == nil {
			return errors.New("Choose an existing destination group")
		}
		if err := r.compile(); err != nil {
			return err
		}
		if r.ServerSelection != nil {
			if err := r.ServerSelection.validate(); err != nil {
				return err
			}
			if _, duplicate := pr.ruleSelections[r.ID]; r.ID == "" || duplicate {
				return errors.New("server selection requires a unique rule ID")
			}
			if pr.ruleSelections == nil {
				pr.ruleSelections = make(map[string]selectionPreferences)
			}
			pr.ruleSelections[r.ID] = *r.ServerSelection
		}
		r.band = nil
		if r.bandwidthAction.enabled() {
			id := r.ID
			if id == "" {
				id = "#" + strconv.Itoa(i)
			}
			r.band = &bandwidthRule{r.bandwidthAction, pr.ID, id, eventLabel(r.Name)}
		}
		if r.BudgetID != "" && pr.budgetIndex[r.BudgetID] == nil {
			return errors.New("Choose an existing data budget")
		}
		if err := pr.shared.bind(r); err != nil {
			return err
		}
		if !r.Enabled {
			continue
		}
		pr.watchTraffic(r)
		if r.DNS == localAnswer {
			pr.reserveNames(r)
		}
		if r.Category != "" || r.Company != "" {
			pr.catalog = catalog()
		}
		if r.Phase != "" {
			pr.usesPhase = true
		}
		pr.usesDevice = pr.usesDevice || r.needsDevice()
		pr.usesSchedule = pr.usesSchedule || r.Hours != "" || r.Schedule != ""
		if r.TunnelID != "" {
			if pr.stateTunnels == nil {
				pr.stateTunnels = make(map[string]bool)
			}
			pr.stateTunnels[r.TunnelID] = true
		}
		pr.usesOperator = pr.usesOperator || r.hasOwner()
		if r.countries != nil {
			pr.usesCountry = true
		}
	}
	hasDomainLists := false
	for i := range pr.Lists {
		if pr.Lists[i].Enabled && len(pr.Lists[i].domains) > 0 {
			hasDomainLists = true
			break
		}
	}
	pr.index = indexRules(pr.Rules)
	pr.websites = indexWebsites(pr.Rules, hasDomainLists)
	return pr.compileInteractive()
}

var dnsV4 = netip.MustParseAddr("10.111.0.2")
var dnsV6 = netip.MustParseAddr("fd91:7573:1::2")

func (pr *profile) decideFor(p packet, at time.Time, privateRoute string, mode decisionMode, host func(any, any) error) decision {
	v, reserved := pr.devices.lookup(p)
	return pr.decideBound(p, at, privateRoute, mode, host, v, reserved, "")
}

func (pr *profile) decideBound(p packet, at time.Time, privateRoute string, mode decisionMode, host func(any, any) error, v *savedDevice, reserved bool, autoBackup string) decision {
	if reserved && v == nil {
		return decision{Route: "block", Reason: "Retired virtual address"}
	}
	if reserved && p.IP == v.Virtual && (p.Query || p.Port == 53) {
		return decision{Route: "block", Reason: "Device DNS port", device: v}
	}
	if !p.Query {
		p.mapped = v
	}
	if v != nil && (!pr.TailRoutes || privateRoute != v.Route && !(p.Query && v.hasRoute(privateRoute))) {
		privateRoute = ""
	}
	// Android sends system lookups to a synthetic IP. A LAN rule must not redirect them.
	if p.Query && (p.IP == dnsV4 || p.IP == dnsV6) {
		p.IP = netip.Addr{}
	}
	d := decision{Route: pr.Route, Fallback: pr.Fallback, DNS: pr.DNS, Resolver: pr.Resolver, Reason: "Default", device: v}
	if pr.usesSchedule {
		d.minute = localWeekMinute(at, p.Offset)
	}
	if privateRoute != "" {
		d.Route = privateRoute
		d.Fallback = ""
		d.Reason = "Tailnet"
	}
	if pr.RequireOwner && p.App == "" {
		return decision{Route: "block", Reason: "Unknown app", device: v}
	}
	pr.applyRules(&d, &p, at, mode, host, autoBackup)
	d.bindDevice(p, autoBackup)
	d.limits = pr.constraints(p)
	if !d.Bypass {
		list, block := pr.filter(p)
		// An allowlist entry for a public cover name must not waive a
		// block on the DNS name behind it, or vice versa.
		if !block && p.otherName != "" {
			p.Domain = p.otherName
			if other, denied := pr.filter(p); denied || list == "" {
				list, block = other, denied
			}
		}
		d.List = list
		if block && d.Route != "block" && pr.queryBlocked(p, &d, at) {
			d.Route = "block"
			d.Reason = "Filter"
		}
	}
	if d.Route == "" || d.Route == "lan" && !local(p.destination()) && !(p.Query && d.DNS == localAnswer) || pr.NoDirect && isDirect(d.Route) {
		d.Route = "block"
		d.Reason = "Restricted route"
	}
	if d.Route == "block" {
		d.Fallback = ""
	}
	d.protect(p)
	return d
}

func (pr *profile) filter(p packet) (name string, blocked bool) {
	for i := range pr.Lists {
		l := &pr.Lists[i]
		if l.matches(p) {
			if l.Allow {
				return l.Name, false
			}
			name, blocked = l.Name, true
		}
	}
	return
}
