package main

import (
	"errors"
	"maps"
	"net/netip"
	"strings"
	"unicode/utf8"
)

var (
	virtualV4     = netip.MustParsePrefix("198.18.0.0/15")
	virtualV6     = netip.MustParsePrefix("fd91:7573:2::/64")
	lastVirtualV4 = netip.MustParseAddr("198.19.255.255")
)

type deviceService struct {
	ID, Name, Protocol string
	Port               int
}

type servicePort struct {
	protocol string
	port     int
}

type savedDevice struct {
	ID, Name, Hostname string
	Virtual            netip.Addr
	devicePath
	Paths    []devicePath
	Services []deviceService
	Wake     *wakeConfig `json:"wake,omitempty"`
	primary  *savedDevice
}

type devicePath struct {
	TrustedNetwork string `json:"trustedNetwork,omitempty"`
	fingerprint    string
	Route, Wifi    string
	OtherWifi      []string
	AnyWifi        bool
	IP             netip.Addr
	ssids          map[string]bool
}

func (p *devicePath) requiresWifi() bool {
	return p.AnyWifi || p.Wifi != "" || p.TrustedNetwork != ""
}

func (p *devicePath) compileWifi(multiplePaths bool) error {
	p.ssids, p.fingerprint = nil, ""
	hasNames := p.Wifi != "" || len(p.OtherWifi) > 0
	switch {
	case p.Route != "lan":
		if hasNames || p.AnyWifi || p.TrustedNetwork != "" {
			return errors.New("Only a local network path can specify Wi-Fi")
		}
		return nil
	case p.TrustedNetwork != "":
		if hasNames || p.AnyWifi {
			return errors.New("Choose one Wi-Fi restriction for the local path")
		}
		return nil
	case p.AnyWifi:
		if hasNames {
			return errors.New("Choose either specific Wi-Fi names or any Wi-Fi")
		}
		return nil
	case p.Wifi == "":
		if multiplePaths || len(p.OtherWifi) > 0 {
			return errors.New("Choose the Wi-Fi networks for local access")
		}
		return nil
	case len(p.OtherWifi) >= 32:
		return errors.New("Choose up to 32 Wi-Fi names")
	}
	p.ssids = make(map[string]bool, 1+len(p.OtherWifi))
	for _, ssid := range append([]string{p.Wifi}, p.OtherWifi...) {
		if missingSSID(ssid) || strings.TrimSpace(ssid) == "" || len(ssid) > 32 || strings.ContainsAny(ssid, "\n\r") {
			return errors.New("Choose a Wi-Fi name up to 32 bytes")
		}
		if p.ssids[ssid] {
			return errors.New("Remove duplicate Wi-Fi names")
		}
		p.ssids[ssid] = true
	}
	return nil
}

func (v *savedDevice) first() *savedDevice {
	if v.primary != nil {
		return v.primary
	}
	return v
}

type deviceEndpoint struct {
	ip    netip.Addr
	route string
}

type deviceIndex struct {
	virtual map[netip.Addr]*savedDevice
	hosts   map[string]*savedDevice
	real    map[deviceEndpoint]*savedDevice
	paths   map[netip.Addr][]*savedDevice
}

func validVirtual(ip netip.Addr) bool {
	return ip.Zone() == "" && (virtualV4.Contains(ip) && ip != virtualV4.Addr() && ip != lastVirtualV4 ||
		virtualV6.Contains(ip) && ip != virtualV6.Addr())
}

func validDeviceName(name string) bool {
	return name != "" && name == strings.TrimSpace(name) && utf8.RuneCountInString(name) <= 100
}

func (pr *profile) compileDevices() error {
	pr.devices = deviceIndex{}
	if len(pr.Devices)+len(pr.RetiredVirtual) == 0 {
		return nil
	}
	idx := &pr.devices
	idx.virtual = make(map[netip.Addr]*savedDevice)
	idx.hosts = make(map[string]*savedDevice)
	idx.real = make(map[deviceEndpoint]*savedDevice)
	// Only the old app-facing address survives removal. An app may keep
	// using it long after a DNS reply has expired, even in another profile.
	for _, ip := range pr.RetiredVirtual {
		if !validVirtual(ip) {
			return errors.New("Invalid retired virtual address")
		}
		idx.virtual[ip] = nil
	}
	ids, names := map[string]bool{}, map[string]bool{}
	for i := range pr.Devices {
		v := &pr.Devices[i]
		name := strings.ToLower(v.Name)
		if !validID.MatchString(v.ID) || ids[v.ID] || !validDeviceName(v.Name) || names[name] {
			return errors.New("Give each device a unique name and ID")
		}
		ids[v.ID], names[name] = true, true
		if _, exists := idx.virtual[v.Virtual]; exists {
			return errors.New("That virtual address is already assigned or retired")
		}
		if err := idx.addPaths(v, pr.shared.trusted); err != nil {
			return err
		}
		if v.Wake != nil && !v.Wake.valid() {
			return errors.New("Review the Wake-on-LAN configuration")
		}
		idx.virtual[v.Virtual] = v
		if v.Hostname != "" {
			host := hostname(v.Hostname)
			if !validDNSName(host, true) || idx.hosts[host] != nil || !strings.ContainsAny(host, "abcdefghijklmnopqrstuvwxyz_") {
				return errors.New("Choose a unique hostname for this device")
			}
			idx.hosts[host] = v
		}
		if len(v.Services) > 128 {
			return errors.New("Save up to 128 services on one device")
		}
		serviceNames, serviceIDs := map[string]bool{}, map[string]bool{}
		endpoints := map[servicePort]bool{}
		for _, s := range v.Services {
			name := strings.ToLower(s.Name)
			if !validID.MatchString(s.ID) || serviceIDs[s.ID] || !validDeviceName(s.Name) || serviceNames[name] {
				return errors.New("Give each service a unique name and ID")
			}
			serviceNames[name], serviceIDs[s.ID] = true, true
			pair := servicePort{s.Protocol, s.Port}
			if s.Port < 1 || s.Port > 65535 || s.Port == 53 || (s.Protocol != "tcp" && s.Protocol != "udp") || endpoints[pair] {
				return errors.New("Choose a unique TCP or UDP port for each service. Port 53 is reserved for DNS")
			}
			endpoints[pair] = true
		}
	}
	return nil
}

// Bind each endpoint once at compile time. The device alias and service
// list stay shared, while policy always sees one concrete route and IP.
func (idx *deviceIndex) addPaths(v *savedDevice, trusted map[string]string) error {
	if len(v.Paths) >= 8 {
		return errors.New("Save up to 8 access paths per device")
	}
	paths := []*savedDevice{v}
	for _, path := range v.Paths {
		bound := *v
		bound.devicePath, bound.primary = path, v
		paths = append(paths, &bound)
	}
	seen := map[string]bool{}
	for _, b := range paths {
		if !validVirtual(b.Virtual) || b.IP.BitLen() != b.Virtual.BitLen() || !validAnswerIP(b.IP) ||
			virtualV6.Contains(b.IP) || !(b.IP.IsPrivate() || tailV4.Contains(b.IP)) {
			return errors.New("Choose a private address and a virtual address of the same IP version")
		}
		if !validID.MatchString(b.Route) && !(b.Route == "lan" && local(b.IP)) {
			return errors.New("Choose a dedicated VPN or local network for this device")
		}
		if seen[b.Route] {
			return errors.New("Choose a different network for each device path")
		}
		seen[b.Route] = true
		if err := b.compileWifi(len(paths) > 1); err != nil {
			return err
		}
		if b.TrustedNetwork != "" {
			b.fingerprint = trusted[b.TrustedNetwork]
			if b.fingerprint == "" {
				return errors.New("Choose an existing trusted network for the local path")
			}
		}
		key := deviceEndpoint{b.IP, b.Route}
		if idx.real[key] != nil {
			return errors.New("This address is already saved on that network")
		}
		idx.real[key] = b
	}
	if len(paths) > 1 {
		if idx.paths == nil {
			idx.paths = make(map[netip.Addr][]*savedDevice)
		}
		idx.paths[v.Virtual] = paths
	}
	return nil
}

func (p packet) destination() netip.Addr {
	if p.mapped != nil && !p.Query {
		return p.mapped.IP
	}
	return p.IP
}

// A reserved address with no device is a retired mapping. Check the
// resolver address first so a DNS question cannot bypass that reservation.
func (idx deviceIndex) lookup(p packet) (*savedDevice, bool) {
	if idx.virtual == nil {
		return nil, false
	}
	if v, ok := idx.virtual[p.IP]; ok || !p.Query {
		return v, ok
	}
	if ip := reverseAddress(p.Domain); ip.IsValid() {
		if v, ok := idx.virtual[ip]; ok {
			return v, true
		}
	}
	v := idx.hosts[p.Domain]
	return v, v != nil
}

// The virtual address selects a network, never permission. Both sides
// of a pinned route and backup must belong to the saved device.
func (d *decision) bindDevice(p packet, autoBackup string) {
	v := d.device
	if v == nil || d.Route == "block" {
		return
	}
	if p.Query {
		if d.DNS != "block" {
			d.DNS, d.Resolver, d.DNSRule = localAnswer, "", v.Name
			d.answers, d.dnsNoFallback = nil, false
			if p.Domain == hostname(v.Hostname) {
				d.answers = []netip.Addr{v.Virtual}
			}
		}
		return
	}
	if d.pinned && d.Route != v.Route && !(v.Route == "lan" && d.Route == "direct") {
		primary := d.Route
		if primary == "direct" {
			primary = "lan"
		}
		backup := d.Fallback
		if backup == matchingTail {
			backup = autoBackup
		} else if backup == "direct" {
			backup = "lan"
		}
		if backup != v.Route || !v.hasRoute(primary) {
			d.Route, d.Reason, d.Fallback = "block", "Device route conflict", ""
			return
		}
		d.deviceBackup = true
	}
	if !d.pinned {
		d.Reason = "Saved device"
	}
	d.Route, d.Fallback, d.pinned = v.Route, "", true
}

func (d decision) sameDevice(other decision) bool {
	a, b := d.device, other.device
	return a == b || a != nil && b != nil && a.ID == b.ID && a.Route == b.Route && a.IP == b.IP && a.Virtual == b.Virtual &&
		a.TrustedNetwork == b.TrustedNetwork && a.fingerprint == b.fingerprint &&
		a.AnyWifi == b.AnyWifi && maps.Equal(a.ssids, b.ssids)
}

func (l *link) wireConflict(addr netip.Addr) bool {
	for _, ip := range l.deviceIPs {
		if ip == addr {
			return true
		}
	}
	for _, prefix := range l.deviceRoutes {
		if prefix.Bits() > 1 && prefix.Contains(addr) {
			return true
		}
	}
	return false
}

// A pair of /1 routes can implement an exit node. Neither half proves
// private reachability or ownership of a virtual address.
func (s *scope) coversDevice(ip netip.Addr) bool {
	if s == nil {
		return false
	}
	if s.routes[netip.PrefixFrom(ip, ip.BitLen())] {
		return true
	}
	for _, subnet := range s.subnets {
		if subnet.Bits() > 1 && subnet.Contains(ip) {
			return true
		}
	}
	return false
}

// Evaluate current routes, not remembered claims or a tailnet's default
// exit node. A withdrawn subnet cannot turn into an internet exit route.
func (r *router) deviceIssue(v *savedDevice) string {
	const unavailable = "Device route unavailable"
	const conflict = "Virtual address conflict"
	var reachable bool
	for _, l := range r.startingWG {
		if l.wireConflict(v.Virtual) {
			return conflict
		}
	}
	for _, prefix := range r.conf.Env.LANRoutes {
		if prefix.Bits() <= 1 {
			continue
		}
		if prefix.Contains(v.Virtual) {
			return conflict
		}
		if v.Route == "lan" && prefix.Contains(v.IP) {
			reachable = true
		}
	}
	for id, l := range r.links {
		switch l.cfg.Kind {
		case "tail":
			claims := r.claims[id]
			if claims == nil {
				continue
			}
			active := claims.observe(l.status().Tail)
			if active.coversDevice(v.Virtual) {
				return conflict
			}
			if id == v.Route {
				reachable = active.coversDevice(v.IP)
			}
		case "wg":
			if l.wireConflict(v.Virtual) {
				return conflict
			}
			if id != v.Route {
				continue
			}
			if len(l.conf.Peers) == 0 {
				// Simulation links carry no keys or WireGuard configuration.
				reachable = true
			}
			for _, prefix := range l.deviceRoutes {
				if prefix.Contains(v.IP) {
					reachable = true
					break
				}
			}
		}
	}
	if issue := v.networkIssue(r.conf.Env); issue != "" {
		return issue
	}
	if !reachable {
		return unavailable
	}
	return ""
}

func (p *devicePath) networkIssue(env network) string {
	if p.TrustedNetwork != "" {
		w := wifiReading{env.Network, env.SSID, env.Trusted}
		if match, issue := w.member(p.TrustedNetwork); issue != "" {
			return issue
		} else if !match {
			return trustedAway
		}
		return ""
	}
	if p.requiresWifi() && (env.Network != "wifi" || !p.AnyWifi && !p.ssids[env.SSID]) {
		return "Device Wi-Fi unavailable"
	}
	return ""
}

func (r *router) noteDevice(info map[string]any, v *savedDevice, p packet) {
	if v == nil {
		return
	}
	info["deviceId"], info["deviceName"] = v.ID, v.Name
	info["deviceIP"], info["deviceVirtual"] = v.IP.String(), v.Virtual.String()
	info["deviceRoute"] = v.Route
	delete(info, "deviceRouteName")
	if c := r.metadata(v.Route); c.Name != v.Route {
		info["deviceRouteName"] = c.Name
	}
	if len(v.Paths) > 0 {
		first := v.first()
		info["devicePathCount"] = 1 + len(v.Paths)
		info["devicePrimaryIP"], info["devicePrimaryRoute"] = first.IP.String(), first.Route
		if c := r.metadata(first.Route); c.Name != first.Route {
			info["devicePrimaryRouteName"] = c.Name
		}
	}
	if !p.Query {
		for _, s := range v.Services {
			if p.Port == s.Port && p.Protocol == s.Protocol {
				info["deviceService"], info["deviceServiceId"] = s.Name, s.ID
				break
			}
		}
	}
}

func (r *router) noteEndpoint(ev *event, route string) {
	if ev.d.device != nil || ev.p.Query || r.conf.Profile.devices.real == nil {
		return
	}
	if route == "direct" {
		route = "lan"
	}
	v := r.conf.Profile.devices.real[deviceEndpoint{ev.p.IP, route}]
	if v != nil && v.networkIssue(ev.p.network) == "" {
		r.noteDevice(ev.details, v, ev.p)
	}
}
