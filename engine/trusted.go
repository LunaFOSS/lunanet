package main

import (
	"errors"
	"regexp"
	"slices"
)

const (
	trustedUnknown = "Trusted network unavailable"
	trustedAway    = "Outside trusted network"
)

// Android compares live Wi-Fi details with each saved definition. Only
// the verdict and a fingerprint of the criteria are needed for routing.
type trustedNetwork struct {
	ID, Fingerprint string
}

var validFingerprint = regexp.MustCompile("^[0-9a-f]{64}$")

func (idx *groupIndex) compileTrusted(saved []trustedNetwork) error {
	if len(saved) == 0 {
		return nil
	}
	idx.trusted = make(map[string]string, len(saved))
	for _, item := range saved {
		if !validID.MatchString(item.ID) || idx.trusted[item.ID] != "" || !validFingerprint.MatchString(item.Fingerprint) {
			return errors.New("Invalid trusted network")
		}
		idx.trusted[item.ID] = item.Fingerprint
	}
	return nil
}

func (idx *groupIndex) validTrusted(id string, outside bool) bool {
	return id == "" && !outside || idx.trusted[id] != ""
}

type wifiSet struct {
	names   map[string]bool
	trusted []string
}

func (g *wifiSet) consistent(name, id string, exceptID, outside bool) bool {
	if g == nil {
		return true
	}
	if name != "" && (outside && g.names[name] || !outside && !g.names[name] && len(g.trusted) == 0) {
		return false
	}
	if id != "" && slices.Contains(g.trusted, id) {
		if outside && !exceptID || !outside && exceptID && len(g.names)+len(g.trusted) == 1 {
			return false
		}
	}
	return true
}

type wifiReading struct {
	kind, name string
	trusted    map[string]string
}

func (w wifiReading) member(id string) (bool, string) {
	switch w.trusted[id] {
	case "match":
		if w.kind == "wifi" {
			return true, ""
		}
	case "away":
		return false, ""
	}
	return false, trustedUnknown
}

// A group matches any one confirmed member. A missing reading can
// establish neither membership nor exclusion when no member matched.
func (w wifiReading) group(g *wifiSet) (bool, string) {
	var issue string
	if len(g.names) != 0 {
		issue = networkIssue(w.kind, w.name)
		if issue == "" && w.kind == "wifi" && g.names[w.name] {
			return true, ""
		}
	}
	for _, id := range g.trusted {
		matched, missing := w.member(id)
		if matched {
			return true, ""
		}
		if missing != "" {
			issue = missing
		}
	}
	return false, issue
}

// Combine individual conditions with AND. A known miss settles the
// result, even when a different condition could not be checked.
func (w wifiReading) condition(name, id string, exceptID bool, group *wifiSet, outside bool) (bool, string) {
	var issue string
	if name != "" {
		issue = networkIssue(w.kind, w.name)
		if issue == "" && (w.kind != "wifi" || w.name != name) {
			return false, ""
		}
	}
	if id != "" {
		matched, missing := w.member(id)
		if missing != "" {
			issue = missing
		} else if matched == exceptID {
			return false, ""
		}
	}
	if group != nil {
		matched, missing := w.group(group)
		if missing != "" {
			issue = missing
		} else if matched == outside {
			return false, ""
		}
	}
	return true, issue
}

func (r *rule) wifiCondition(p *packet) (bool, string) {
	if r.wifiGroup == nil && r.SSID == "" && r.TrustedNetwork == "" {
		return true, ""
	}
	w := wifiReading{p.Network, p.SSID, p.Trusted}
	return w.condition(r.SSID, r.TrustedNetwork, r.ExceptTrustedNetwork, r.wifiGroup, r.ExceptNetworkGroup)
}

func (r *rule) unknownWiFi(p *packet) string {
	_, issue := r.wifiCondition(p)
	return issue
}

// Store decisions by criteria fingerprint. Renaming a network or
// adding a rule can reuse this evidence. Editing the criteria cannot.
func (pr *profile) trustedReadings(trusted map[string]string) map[string]string {
	if len(pr.shared.trusted) == 0 || len(trusted) == 0 {
		return nil
	}
	out := make(map[string]string, len(pr.shared.trusted))
	for id, key := range pr.shared.trusted {
		v := trusted[id]
		// Identical definitions should report identical readings.
		if existing, ok := out[key]; ok && existing != v || v != "match" && v != "away" {
			v = "unknown"
		}
		out[key] = v
	}
	return out
}

func (pr *profile) recordedTrust(readings map[string]string) map[string]string {
	if len(readings) == 0 || len(pr.shared.trusted) == 0 {
		return nil
	}
	out := make(map[string]string, len(pr.shared.trusted))
	for id, key := range pr.shared.trusted {
		out[id] = readings[key]
	}
	return out
}
