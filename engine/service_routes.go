package main

import (
	"net/netip"
	"slices"
	"strings"
	"time"
)

type serviceRequest struct {
	Host, DeviceID, ID, Server, Token string
	Epoch                             uint64
	Port, Count, Family               int
}

type serviceRoute struct {
	ID, Name, IP, Issue string
	Servers             []string
}

type serviceMenu struct {
	Epoch                   uint64
	DeviceID, Device, Issue string
	Routes                  []serviceRoute
}

func (r *router) serviceOptions(req serviceRequest) serviceMenu {
	ip, err := netip.ParseAddr(req.Host)
	name := ""
	var dns lookupMenu
	if err != nil {
		name = hostname(req.Host)
		if !validDNSName(name, true) || !strings.ContainsAny(name, "abcdefghijklmnopqrstuvwxyz_") {
			return serviceMenu{Issue: "Enter a single hostname or IP address."}
		}
		// Reuse the lookup tool's protected resolver and MagicDNS choices.
		dns = r.lookupOptions(name, false)
	} else if !validAnswerIP(ip) {
		return serviceMenu{Issue: "Choose a unicast address outside this phone’s loopback and VPN interface."}
	}
	r.mu.RLock()
	defer r.mu.RUnlock()
	if r.session == nil || r.session.Err() != nil || r.interrupted() || name != "" && dns.Epoch != r.epoch {
		return serviceMenu{Issue: "The active network changed. Reload connections."}
	}
	pr := &r.conf.Profile
	menu := serviceMenu{Epoch: r.epoch}
	v, reserved := pr.devices.lookup(packet{IP: ip, Domain: name, Query: name != ""})
	if req.DeviceID != "" && (v == nil || v.ID != req.DeviceID || ip.IsValid() && ip != v.Virtual) {
		return serviceMenu{Issue: "The saved device or its virtual IP changed."}
	}
	if reserved && v == nil {
		return serviceMenu{Issue: "This device address is retired."}
	}
	if v != nil {
		menu.DeviceID, menu.Device = v.ID, v.Name
		paths := pr.devices.paths[v.Virtual]
		if len(paths) == 0 {
			paths = []*savedDevice{v}
		}
		for _, path := range paths {
			label := r.metadata(path.Route).Name
			if path.Route == "lan" {
				label = "Local network · no VPN"
			}
			issue := r.serviceIssue(path.Route, path.IP, hostname(v.Hostname), path)
			menu.Routes = append(menu.Routes, serviceRoute{ID: path.Route, Name: label, IP: path.IP.String(), Issue: issue})
		}
	} else if name != "" {
		public := publicHost(name)
		for _, route := range dns.Routes {
			if route.ID == "lan" {
				continue
			}
			var servers []string
			for _, server := range route.Servers {
				if server == peerDirectory {
					status := r.tailStatus(route.ID)
					if status == nil || len(peerAddresses(name, status.Peers)) == 0 {
						continue
					}
				} else if route.PeerOnly || !public {
					continue
				}
				servers = append(servers, server)
			}
			if len(servers) > 0 {
				menu.Routes = append(menu.Routes, serviceRoute{ID: route.ID, Name: route.Name, Servers: servers})
			}
		}
	} else {
		add := func(id, label string) {
			issue := r.serviceIssue(id, ip, "", nil)
			menu.Routes = append(menu.Routes, serviceRoute{ID: id, Name: label, IP: ip.String(), Issue: issue})
		}
		for _, c := range r.conf.Connections {
			if slices.Contains(pr.Enabled, c.ID) {
				add(c.ID, c.Name)
			}
		}
		if !pr.NoDirect {
			if local(ip) {
				add("lan", "Local network · no VPN")
			} else {
				add("direct", "Regular internet · no VPN")
			}
		}
	}
	if len(menu.Routes) == 0 {
		menu.Issue = "No eligible connection. For a private service, use its IP, saved device or Tailscale name."
	}
	return menu
}

// Called under r.mu for both the local preview and each real socket. Saved
// paths explicitly disambiguate overlapping networks. A raw IP cannot do so.
func (r *router) serviceIssue(id string, ip netip.Addr, name string, v *savedDevice) string {
	pr := &r.conf.Profile
	p := packet{IP: ip, Domain: name, Protocol: "tcp", mapped: v}
	if v != nil {
		if v.Route != id || v.IP != ip {
			return "Saved device path changed."
		}
		p.IP = v.Virtual
	}
	if !validAnswerIP(ip) {
		return "Unsupported destination address."
	}
	if !pr.allowsTool(p, id, "") {
		return "Blocked by global protection."
	}
	if isDirect(id) && pr.NoDirect {
		return "The profile disallows connections without a VPN."
	}
	if v != nil {
		if issue := r.deviceIssue(v); issue != "" {
			return issue
		}
	} else {
		if _, reserved := pr.devices.virtual[ip]; reserved || validVirtual(ip) {
			return "Use the saved device for this address."
		}
		if match, _ := r.matchTail(packet{IP: ip}, false); match != "" && match != id {
			return "Reserved or ambiguous Tailscale address. Choose a saved device path."
		}
	}
	switch id {
	case "lan":
		if !local(ip) || !slices.ContainsFunc(r.conf.Env.LANRoutes, func(p netip.Prefix) bool {
			return p.Bits() > 1 && p.Contains(ip)
		}) {
			return "No local route to this address."
		}
		if r.conf.Env.LocalAccessDenied {
			return "Allow local network access in Android settings."
		}
	case "direct":
		if privateAnswer(ip) {
			return "Use a private network path for this address."
		}
	default:
		l := r.links[id]
		if l == nil || !slices.Contains(pr.Enabled, id) {
			return "VPN unavailable."
		}
		if l.cfg.Kind == "tail" {
			status := r.tailStatus(id)
			if status == nil || status.State != "Running" || !r.resolverReachable(id, ip, status) {
				return "No path to this address on the selected Tailscale network."
			}
		} else {
			l.mu.RLock()
			ready := l.wire != nil || l.onDemand()
			l.mu.RUnlock()
			if !ready {
				return "VPN unavailable."
			}
			if !l.covers(ip) {
				return "The selected VPN has no route for this address."
			}
		}
	}
	return ""
}

// DNS lookups may name public services. Never turn an external DNS answer
// into a connection to a LAN, a virtual device, or an internal peer.
func (r *router) serviceAnswerIssue(req serviceRequest, chain dnsChain) string {
	if chain.invalid {
		return "Invalid DNS answer."
	}
	pr := &r.conf.Profile
	p := packet{Domain: hostname(req.Host), Query: true, App: "com.lunanet.app"}
	d := decision{}
	pr.checkAnswer(p, &d, chain.aliases, chain.evidence(time.Now()))
	if d.refusedAnswer() {
		return "Blocked by DNS answer protection."
	}
	for _, alias := range chain.aliases {
		p.Domain = alias
		if route, _ := r.matchTail(p, false); route != "" || pr.devices.hosts[alias] != nil ||
			pr.localNames.reserved(alias, time.Now()) || !pr.allowsTool(packet{Domain: alias}, req.ID, "") {
			return "The DNS alias is reserved or blocked."
		}
	}
	for _, ip := range chain.addresses {
		if !publicAddress(ip) {
			return "Non-public DNS answer. Test a private IP or saved device explicitly."
		}
	}
	return ""
}
