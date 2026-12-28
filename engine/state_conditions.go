package main

import (
	"errors"
	"maps"
	"regexp"
	"strconv"
	"time"
)

type stateCondition struct {
	Charging         string `json:"charging,omitempty"`
	ScreenOn         string `json:"screenOn,omitempty"`
	Locked           string `json:"locked,omitempty"`
	Metered          string `json:"metered,omitempty"`
	Roaming          string `json:"roaming,omitempty"`
	BatteryMin       string `json:"batteryMin,omitempty"`
	BatteryMax       string `json:"batteryMax,omitempty"`
	TunnelID         string `json:"tunnelId,omitempty"`
	TunnelState      string `json:"tunnelState,omitempty"`
	ObservedApp      string `json:"observedApp,omitempty"`
	ObservedPhase    string `json:"observedPhase,omitempty"`
	minimum, maximum int
	active           bool
}

// Nil means no reading. Treating it as false could silently allow a
// direct route on a metered network or while the device is locked.
type deviceState struct {
	ScreenOn, Locked, Charging *bool
	Battery                    *int
	AppForeground              map[string]bool
}

func (s *stateCondition) needsDevice() bool {
	return s.ScreenOn != "" || s.Locked != "" || s.Charging != "" || s.BatteryMin != "" || s.BatteryMax != "" ||
		s.ObservedApp != "" || s.ObservedPhase != ""
}

func (s *stateCondition) hasState() bool { return s.active }

var observedPackage = regexp.MustCompile(`^[a-zA-Z][a-zA-Z0-9_]*(\.[a-zA-Z][a-zA-Z0-9_]*)*$`)

func (s *stateCondition) compileState() error {
	s.active = s.needsDevice() || s.Metered != "" || s.Roaming != "" || s.TunnelState != "" || s.TunnelID != ""
	if !s.active {
		return nil
	}
	for _, choice := range [...]string{s.Charging, s.ScreenOn, s.Locked, s.Metered, s.Roaming} {
		if choice != "" && choice != "yes" && choice != "no" {
			return errors.New("Choose a valid device or network condition")
		}
	}
	if s.TunnelID != "" || s.TunnelState != "" {
		if !validID.MatchString(s.TunnelID) || s.TunnelState != "up" && s.TunnelState != "down" {
			return errors.New("Choose a VPN and its status")
		}
	}
	if s.ObservedApp != "" || s.ObservedPhase != "" {
		if !observedPackage.MatchString(s.ObservedApp) || s.ObservedPhase != "foreground" && s.ObservedPhase != "background" {
			return errors.New("Choose an app to check and its activity")
		}
	}
	level := func(text string, fallback int) int {
		if text == "" {
			return fallback
		}
		n, err := strconv.ParseUint(text, 10, 8)
		if err != nil || n > 100 {
			return -1
		}
		return int(n)
	}
	s.minimum, s.maximum = level(s.BatteryMin, 0), level(s.BatteryMax, 100)
	if s.minimum < 0 || s.maximum < s.minimum {
		return errors.New("Use a battery range from 0 to 100%")
	}
	return nil
}

func fitsState(choice string, fact *bool) bool {
	return choice == "" || fact == nil || (choice == "yes") == *fact
}

func (s *stateCondition) stateMatches(p *packet) bool {
	if !fitsState(s.ScreenOn, p.ScreenOn) || !fitsState(s.Locked, p.Locked) || !fitsState(s.Charging, p.Charging) ||
		!fitsState(s.Metered, p.Metered) || !fitsState(s.Roaming, p.Roaming) {
		return false
	}
	if b := p.Battery; b != nil && *b >= 0 && *b <= 100 && (*b < s.minimum || *b > s.maximum) {
		return false
	}
	if s.ObservedApp != "" {
		if foreground, known := p.AppForeground[s.ObservedApp]; known && foreground != (s.ObservedPhase == "foreground") {
			return false
		}
	}
	if s.TunnelID != "" {
		up, known := p.TunnelStates[s.TunnelID]
		return !known || up == (s.TunnelState == "up")
	}
	return true
}

// Test for unavailable readings only after every known condition and
// target matched. A missing reading must not fire either type of stop.
func (r *rule) unknownCondition(p *packet) string {
	if issue := r.unknownWiFi(p); issue != "" {
		return issue
	}
	if issue := r.missingTraffic(p); issue != "" {
		return issue
	}
	if !r.hasState() {
		return ""
	}
	switch {
	case r.Metered != "" && p.Metered == nil:
		return "Metering status unavailable"
	case r.Roaming != "" && p.Roaming == nil:
		return "Roaming status unavailable"
	case r.Locked != "" && p.Locked == nil:
		return "Device lock status unavailable"
	case r.ScreenOn != "" && p.ScreenOn == nil:
		return "Screen status unavailable"
	case r.Charging != "" && p.Charging == nil:
		return "Charging status unavailable"
	case (r.BatteryMin != "" || r.BatteryMax != "") && (p.Battery == nil || *p.Battery < 0 || *p.Battery > 100):
		return "Battery level unavailable"
	}
	if r.ObservedApp != "" {
		if _, ok := p.AppForeground[r.ObservedApp]; !ok {
			return "App activity unavailable"
		}
	}
	if r.TunnelID != "" {
		if _, ok := p.TunnelStates[r.TunnelID]; !ok {
			return "VPN status unavailable"
		}
	}
	return ""
}

func (r *router) readDevice() deviceState {
	var sample deviceState
	if r.host == nil || r.host(map[string]any{"op": "deviceState"}, &sample) != nil {
		return deviceState{}
	}
	return sample
}

type tunnelReadings struct {
	states map[string]bool
	names  map[string]string
}

// Build once per configuration or status change. Flows share this immutable
// sample. A deleted VPN has no reading, even when a rule wants "off".
func (r *router) publishTunnels() {
	needed := r.conf.Profile.stateTunnels
	if len(needed) == 0 {
		r.lastTunnels.Store(nil)
		return
	}
	out := &tunnelReadings{states: make(map[string]bool, len(needed)), names: make(map[string]string, len(needed))}
	for _, c := range r.conf.Connections {
		if !needed[c.ID] {
			continue
		}
		l := r.monitoredLink(c.ID)
		out.states[c.ID] = r.conf.Env.Network != "offline" && l != nil && l.confirmed.Load()
		out.names[c.ID] = eventLabel(c.Name)
	}
	r.lastTunnels.Store(out)
}

func (r *router) tunnelSnapshot() map[string]bool {
	if sample := r.lastTunnels.Load(); sample != nil {
		return sample.states
	}
	return nil
}

func sameReading[T comparable](a, b *T) bool {
	return a == b || a != nil && b != nil && *a == *b
}

func (s deviceState) same(other deviceState) bool {
	return sameReading(s.ScreenOn, other.ScreenOn) && sameReading(s.Locked, other.Locked) &&
		sameReading(s.Charging, other.Charging) && sameReading(s.Battery, other.Battery) &&
		maps.Equal(s.AppForeground, other.AppForeground)
}

// An upstream dial or resolver handshake can cross a schedule boundary.
// Re-evaluate only if an input changed, before handing data to that path.
func (r *router) stateAllows(ev *event, state deviceState, route string, match association) bool {
	pr := &r.conf.Profile
	if !pr.usesDevice && !pr.usesSchedule && len(pr.stateTunnels) == 0 {
		return true
	}
	p := ev.p
	if (!pr.usesDevice || state.same(p.deviceState)) &&
		(!pr.usesSchedule || ev.d.minute == localWeekMinute(time.Now(), p.Offset)) &&
		(len(pr.stateTunnels) == 0 || maps.Equal(p.TunnelStates, r.tunnelSnapshot())) {
		return true
	}
	p.deviceState = state
	return r.samePolicy(ev, p, route, match)
}

func (p *packet) noteState(details map[string]any) {
	if p.Charging != nil {
		details["charging"] = *p.Charging
	}
	if p.Locked != nil {
		details["locked"] = *p.Locked
	}
	if p.Battery != nil {
		details["battery"] = *p.Battery
	}
	if p.Metered != nil {
		details["metered"] = *p.Metered
	}
	if p.Roaming != nil {
		details["roaming"] = *p.Roaming
	}
	if len(p.TunnelStates) != 0 {
		details["tunnelStates"] = p.TunnelStates
	}
	if len(p.AppForeground) != 0 {
		details["appForeground"] = p.AppForeground
	}
}
