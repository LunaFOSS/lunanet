package main

import (
	"encoding/json"
	"errors"
	"maps"
	"net/netip"
	"slices"
	"strings"

	"lunanet/tailnet"
)

// The host stores this key alongside the account's encrypted node state. It
// goes away with the identity and is never part of the configuration backup.
const reservationKey = "lunanet-private-destinations"

var errReservations = errors.New("Couldn’t load protected Tailscale destinations")

// A reservation can veto a route. Only a live map can be used as a destination.
// Keep authentication, online state, exit routes and peer labels out of it.
type reservations struct {
	Names, Suffixes []string
	Routes          []netip.Prefix
}

func (s *scope) size() int {
	return len(s.names) + len(s.suffixes) + len(s.routes)
}

func (s *scope) records() reservations {
	return reservations{
		Names:    slices.AppendSeq([]string{}, maps.Keys(s.names)),
		Suffixes: slices.AppendSeq([]string{}, maps.Keys(s.suffixes)),
		Routes:   slices.AppendSeq([]netip.Prefix{}, maps.Keys(s.routes)),
	}
}

func (r *router) readReservations(id string) (*tailClaims, error) {
	if r.host == nil || !validID.MatchString(id) {
		return nil, errReservations
	}
	var data []byte
	if r.host(map[string]any{"op": "read", "id": id, "key": reservationKey}, &data) != nil {
		return nil, errReservations
	}
	c := &tailClaims{previous: newScope()}
	if data == nil {
		return c, nil
	}
	var saved reservations
	if json.Unmarshal(data, &saved) != nil || saved.Names == nil || saved.Routes == nil || saved.Suffixes == nil {
		return nil, errReservations
	}
	for _, name := range saved.Names {
		if !validDNSName(name, true) || hostname(name) != name {
			return nil, errReservations
		}
		c.previous.names[name] = true
	}
	for _, suffix := range saved.Suffixes {
		if !validDNSName(suffix, true) || hostname(suffix) != suffix {
			return nil, errReservations
		}
		c.previous.suffixes[suffix] = true
	}
	for _, prefix := range saved.Routes {
		if !prefix.IsValid() || prefix.Bits() == 0 || prefix != prefix.Masked() {
			return nil, errReservations
		}
		c.previous.addRoute(prefix)
	}
	c.saved = c.previous.size()
	return c, nil
}

// All saved accounts matter, including a temporarily disabled account whose
// private addresses could also be in use by a different, connected account.
func (r *router) loadClaims(s settings) (map[string]*tailClaims, error) {
	if s.Dir == "" {
		return nil, nil
	}
	r.mu.RLock()
	existing := maps.Clone(r.claims)
	r.mu.RUnlock()
	next := make(map[string]*tailClaims)
	for _, conn := range s.Connections {
		if conn.Kind != "tail" {
			continue
		}
		c := existing[conn.ID]
		if c == nil {
			var err error
			c, err = r.readReservations(conn.ID)
			if err != nil {
				return nil, err
			}
		}
		next[conn.ID] = c
	}
	return next, nil
}

func (s reservations) store(write func(string, []byte) error) error {
	data, err := json.Marshal(s)
	if err != nil {
		return err
	}
	return write(reservationKey, data)
}

// Called by the node monitor before it publishes a live map. Never wait for
// encrypted storage with a router or packet-path lock held. A failed write
// leaves the new addresses reserved in memory and the node unavailable.
func (c *tailClaims) protect(status tailnet.Status, write func(string, []byte) error) error {
	c.writer.Lock()
	defer c.writer.Unlock()
	c.prepared = c.observe(&status)
	if c.prepared == nil {
		return errOffline
	}
	c.mu.Lock()
	size := c.previous.size()
	if c.saved == size {
		c.mu.Unlock()
		return nil
	}
	data := c.previous.records()
	c.mu.Unlock()
	if err := data.store(write); err != nil {
		return err
	}
	c.saved = size
	return nil
}

// Recheck only when a published routing map changes, not when online flags
// or the ordering of the peers change.
func (c *tailClaims) changed(active *scope) bool {
	c.mu.Lock()
	defer c.mu.Unlock()
	last := c.checked
	c.checked = active
	return !sameScope(last, active)
}

func sameScope(a, b *scope) bool {
	return a == b || a != nil && b != nil && maps.Equal(a.routes, b.routes) &&
		maps.Equal(a.names, b.names) && maps.Equal(a.suffixes, b.suffixes)
}

type oldDestination struct {
	Kind, Value string
}

func (s *scope) missing(live *scope) []oldDestination {
	var items []oldDestination
	for name := range s.names {
		if !live.names[name] {
			items = append(items, oldDestination{"name", name})
		}
	}
	for suffix := range s.suffixes {
		if !live.suffixes[suffix] {
			items = append(items, oldDestination{"suffix", suffix})
		}
	}
	for route := range s.routes {
		if !live.routes[route] {
			text := route.String()
			if route.IsSingleIP() {
				text = route.Addr().String()
			}
			items = append(items, oldDestination{"address", text})
		}
	}
	slices.SortFunc(items, func(a, b oldDestination) int {
		if a.Kind != b.Kind {
			return strings.Compare(a.Kind, b.Kind)
		}
		return strings.Compare(a.Value, b.Value)
	})
	return items
}

// Serialized with configure/stop by control and with new maps by writer.
// Require confirmation of the specific entry, even if the list has changed.
func (r *router) oldDestinations(id string, forget *oldDestination) ([]oldDestination, error) {
	r.mu.RLock()
	c, l := r.claims[id], r.links[id]
	r.mu.RUnlock()
	if c == nil || l == nil || r.host == nil {
		return nil, errOffline
	}
	c.writer.Lock()
	defer c.writer.Unlock()
	live := c.observe(l.status().Tail)
	if live == nil {
		return nil, errOffline
	}
	c.mu.Lock()
	items := c.previous.missing(live)
	c.mu.Unlock()
	if forget == nil {
		return items, nil
	}
	index := slices.Index(items, *forget)
	if index < 0 || c.prepared != nil && !sameScope(c.prepared, live) {
		return nil, errors.New("Device list changed. Reopen the list.")
	}
	c.mu.Lock()
	next := newScope()
	maps.Copy(next.names, c.previous.names)
	maps.Copy(next.suffixes, c.previous.suffixes)
	for route := range c.previous.routes {
		if forget.Kind != "address" || (route.String() != forget.Value && (!route.IsSingleIP() || route.Addr().String() != forget.Value)) {
			next.addRoute(route)
		}
	}
	c.mu.Unlock()
	switch forget.Kind {
	case "name":
		delete(next.names, forget.Value)
	case "suffix":
		delete(next.suffixes, forget.Value)
	}
	err := next.records().store(func(key string, data []byte) error {
		return r.host(map[string]any{"op": "write", "id": id, "key": key, "data": data}, nil)
	})
	if err != nil {
		return nil, errors.New("Couldn’t forget this destination")
	}
	c.mu.Lock()
	c.previous = next
	c.saved = next.size()
	c.mu.Unlock()
	return slices.Delete(items, index, index+1), nil
}
