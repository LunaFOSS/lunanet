package main

import (
	"errors"
	"maps"
	"slices"
	"sort"
	"strconv"
	"strings"
	"time"
)

// Group IDs belong to the profile. Keep the saved definitions separate from
// their compiled indexes so every rule and permission sees the same version.
type appGroup struct{ ID, Name, Apps string }
type service struct{ Protocol, Ports string }
type serviceGroup struct {
	ID, Name string
	Services []service
}
type networkGroup struct {
	ID, Name string
	SSIDs    []string
}
type timeWindow struct {
	Days  []int // ISO weekdays, Monday = 1
	Hours string
}
type schedule struct {
	ID, Name string
	Windows  []timeWindow
}

type groupIndex struct {
	apps, networks map[string]map[string]bool
	services       map[string]*serviceSet
	schedules      map[string]*weekSchedule
}

func (idx *groupIndex) compile(pr *profile) error {
	*idx = groupIndex{}
	if len(pr.AppGroups)+len(pr.ServiceGroups)+len(pr.NetworkGroups)+len(pr.Schedules) == 0 {
		return nil
	}
	names := make(map[string]bool)
	unique := func(id, name string) bool {
		name = strings.ToLower(strings.TrimSpace(name))
		if !validID.MatchString(id) || name == "" || names[name] {
			return false
		}
		names[name] = true
		return true
	}
	idx.apps = make(map[string]map[string]bool, len(pr.AppGroups))
	for _, g := range pr.AppGroups {
		if !unique(g.ID, g.Name) || idx.apps[g.ID] != nil {
			return errors.New("Give each app group a unique name and ID")
		}
		apps := pieces(g.Apps)
		if len(apps) == 0 {
			return errors.New("Add at least one app to the group")
		}
		set := make(map[string]bool, len(apps))
		for _, name := range apps {
			set[name] = true
		}
		idx.apps[g.ID] = set
	}
	clear(names)
	idx.networks = make(map[string]map[string]bool, len(pr.NetworkGroups))
	for _, g := range pr.NetworkGroups {
		if !unique(g.ID, g.Name) || idx.networks[g.ID] != nil {
			return errors.New("Give each network group a unique name and ID")
		}
		if len(g.SSIDs) == 0 {
			return errors.New("Add a Wi-Fi network to the group")
		}
		set := make(map[string]bool, len(g.SSIDs))
		for _, ssid := range g.SSIDs {
			if strings.TrimSpace(ssid) == "" || ssid == "<unknown ssid>" || strings.Contains(ssid, "\n") {
				return errors.New("Enter a Wi-Fi name")
			}
			if set[ssid] {
				return errors.New("Remove duplicate Wi-Fi names")
			}
			set[ssid] = true
		}
		idx.networks[g.ID] = set
	}
	clear(names)
	idx.services = make(map[string]*serviceSet, len(pr.ServiceGroups))
	for _, g := range pr.ServiceGroups {
		if !unique(g.ID, g.Name) || idx.services[g.ID] != nil {
			return errors.New("Give each service group a unique name and ID")
		}
		set, err := compileServices(g.Services)
		if err != nil {
			return err
		}
		idx.services[g.ID] = set
	}
	clear(names)
	idx.schedules = make(map[string]*weekSchedule, len(pr.Schedules))
	for _, g := range pr.Schedules {
		if !unique(g.ID, g.Name) || idx.schedules[g.ID] != nil {
			return errors.New("Give each schedule a unique name and ID")
		}
		set, err := compileSchedule(g.Windows)
		if err != nil {
			return err
		}
		idx.schedules[g.ID] = set
	}
	return nil
}

func (idx *groupIndex) bind(r *rule) error {
	if r.AppGroup != "" {
		set := idx.apps[r.AppGroup]
		if set == nil {
			return errors.New("Choose an existing app group")
		}
		// A group and individual packages are a single target, including
		// during early website inspection and indexed rule selection.
		if r.apps == nil {
			r.apps = set
		} else {
			maps.Copy(r.apps, set)
		}
	}
	r.services = idx.services[r.ServiceGroup]
	r.ssids = idx.networks[r.NetworkGroup]
	r.window = idx.schedules[r.Schedule]
	if r.ServiceGroup != "" && r.services == nil {
		return errors.New("Choose an existing service group")
	}
	if (r.NetworkGroup != "" || r.ExceptNetworkGroup) && r.ssids == nil {
		return errors.New("Choose an existing network group")
	}
	if r.Schedule != "" && r.window == nil {
		return errors.New("Choose an existing schedule")
	}
	if !consistentWiFi(r.SSID, r.ssids, r.ExceptNetworkGroup) {
		return errors.New("The Wi-Fi name and group can’t match together")
	}
	return nil
}

type portRanges [][2]int

func compilePorts(text string) (portRanges, error) {
	parts := pieces(text)
	if len(parts) == 0 {
		return nil, errors.New("Enter a port or port range")
	}
	out := make(portRanges, 0, len(parts))
	for _, s := range parts {
		a, b, pair := strings.Cut(s, "-")
		if !pair {
			b = a
		}
		lo, e := strconv.Atoi(a)
		hi, f := strconv.Atoi(b)
		if e != nil || f != nil || lo < 1 || hi > 65535 || hi < lo {
			return nil, errors.New("Invalid port range")
		}
		out = append(out, [2]int{lo, hi})
	}
	return out.merged(), nil
}

func (ranges portRanges) merged() portRanges {
	if len(ranges) < 2 {
		return ranges
	}
	slices.SortFunc(ranges, func(a, b [2]int) int { return a[0] - b[0] })
	out := ranges[:1]
	for _, chunk := range ranges[1:] {
		last := &out[len(out)-1]
		if chunk[0] <= last[1]+1 {
			last[1] = max(last[1], chunk[1])
		} else {
			out = append(out, chunk)
		}
	}
	return out
}

func (ranges portRanges) contains(port int) bool {
	i := sort.Search(len(ranges), func(i int) bool { return ranges[i][1] >= port })
	return i < len(ranges) && ranges[i][0] <= port
}

// Preserve protocol/port pairs. UDP 53 plus TCP 443 must not enable UDP 443.
type serviceSet struct{ tcp, udp portRanges }

func compileServices(rows []service) (*serviceSet, error) {
	if len(rows) == 0 {
		return nil, errors.New("Add a service to the group")
	}
	out := &serviceSet{}
	for _, s := range rows {
		if s.Protocol != "tcp" && s.Protocol != "udp" && (s.Protocol != "" || s.Ports == "") {
			return nil, errors.New("Choose TCP, UDP or enter service ports")
		}
		ports := portRanges{{1, 65535}}
		if s.Ports != "" {
			var err error
			if ports, err = compilePorts(s.Ports); err != nil {
				return nil, err
			}
		}
		if s.Protocol != "udp" {
			out.tcp = append(out.tcp, ports...)
		}
		if s.Protocol != "tcp" {
			out.udp = append(out.udp, ports...)
		}
	}
	out.tcp = out.tcp.merged()
	out.udp = out.udp.merged()
	return out, nil
}

func (s *serviceSet) matches(protocol string, port int) bool {
	return protocol == "tcp" && s.tcp.contains(port) || protocol == "udp" && s.udp.contains(port)
}

const dayMinutes = 24 * 60
const weekMinutes = 7 * dayMinutes

// A bitmap keeps evaluation constant-time even with overlapping windows.
type weekSchedule [(weekMinutes + 63) / 64]uint64

func compileSchedule(rows []timeWindow) (*weekSchedule, error) {
	if len(rows) == 0 {
		return nil, errors.New("Add a time window to the schedule")
	}
	out := new(weekSchedule)
	for _, w := range rows {
		if len(w.Days) == 0 || len(w.Days) > 7 {
			return nil, errors.New("Choose days for the schedule")
		}
		start, end := 0, dayMinutes
		if w.Hours != "" {
			var ok bool
			start, end, ok = validWindow(w.Hours)
			if !ok || len(w.Hours) != len("00:00-00:00") || start == end {
				return nil, errors.New("Use HH:mm-HH:mm for schedule hours")
			}
			if end < start {
				end += dayMinutes
			}
		}
		var seen [8]bool
		for _, d := range w.Days {
			if d < 1 || d > 7 || seen[d] {
				return nil, errors.New("Invalid schedule days")
			}
			seen[d] = true
			// Overnight windows belong to their starting weekday.
			for i := start; i < end; i++ {
				m := ((d-1)*dayMinutes + i) % weekMinutes
				out[m/64] |= 1 << uint(m%64)
			}
		}
	}
	return out, nil
}

func localWeekMinute(at time.Time, offset int) int {
	local := at.UTC().Add(time.Duration(offset) * time.Minute)
	return (int(local.Weekday())+6)%7*dayMinutes + local.Hour()*60 + local.Minute()
}

func (s *weekSchedule) contains(m int) bool { return s != nil && s[m/64]&(1<<uint(m%64)) != 0 }

func missingSSID(ssid string) bool { return ssid == "" || ssid == "<unknown ssid>" }

func networkIssue(network, ssid string) string {
	switch network {
	case "wifi":
		if missingSSID(ssid) {
			return "Wi-Fi name unavailable"
		}
	case "mobile", "ethernet", "other":
	default:
		return "Network type unavailable"
	}
	return ""
}

func consistentWiFi(name string, group map[string]bool, outside bool) bool {
	return name == "" || group == nil || group[name] != outside
}

// A missing Wi-Fi name is neither trusted nor outside the group. Rules
// and denials defer the failure until all other constraints have matched.
func matchesWiFi(network, ssid, name string, group map[string]bool, outside, includeUnknown bool) bool {
	if name == "" && group == nil {
		return true
	}
	if networkIssue(network, ssid) != "" {
		return includeUnknown && (network == "wifi" || group != nil)
	}
	if name != "" && (network != "wifi" || name != ssid) {
		return false
	}
	return group == nil || (network == "wifi" && group[ssid]) != outside
}

func (r *rule) unknownWiFi(p *packet) string {
	if r.ssids == nil && r.SSID == "" {
		return ""
	}
	return networkIssue(p.Network, p.SSID)
}

func (r *rule) groupConditions(p *packet, at time.Time) bool {
	if r.services != nil && !r.services.matches(p.Protocol, p.Port) {
		return false
	}
	if r.window != nil && !r.window.contains(localWeekMinute(at, p.Offset)) {
		return false
	}
	return matchesWiFi(p.Network, p.SSID, r.SSID, r.ssids, r.ExceptNetworkGroup, true)
}
