package main

import (
	"context"
	"errors"
	"maps"
	"net"
	"net/netip"
	"slices"
	"time"

	"golang.org/x/net/dns/dnsmessage"
	"lunanet/wg"
)

var (
	errInvalidChain      = errors.New("InvalidWireChain")
	errWireChainConflict = errors.New("WireChainConflict")
)

// Keys are selectable routes. Values contain only the original servers,
// in order, including the exit. Profiles keep just their enabled paths.
type wirePaths map[string][]string

func (pr *profile) addWirePath(id string, hops []string) {
	if hops == nil || !slices.Contains(pr.Enabled, id) {
		return
	}
	if pr.wirePaths == nil {
		pr.wirePaths = make(wirePaths)
	}
	pr.wirePaths[id] = hops
}

func (paths wirePaths) equal(other wirePaths) bool {
	return maps.EqualFunc(paths, other, slices.Equal[[]string])
}

func (paths wirePaths) validate() error {
	for id, path := range paths {
		if !validID.MatchString(id) || len(path) < 2 {
			return errInvalidChain
		}
		seen := map[string]bool{id: true}
		for _, hop := range path {
			if seen[hop] {
				return errors.New("WireChainLoop")
			}
			if !validID.MatchString(hop) || paths[hop] != nil {
				return errInvalidChain
			}
			seen[hop] = true
		}
	}
	return nil
}

func (c connection) sourceID() string {
	if len(c.Hops) != 0 {
		return c.Hops[len(c.Hops)-1]
	}
	return c.ID
}

type wireHop struct {
	ID   string `json:"id"`
	Name string `json:"name"`
}

type hopHealth struct {
	ID, Name, State string
	Handshake       int64
}

// A provider may give several servers the same client key. It
// is the pair that identifies a session on the remote peer. Two different
// transports for that pair would compete for its return traffic.
type wireSession struct{ client, peer [32]byte }

func (l *link) sessions() []wireSession {
	client := l.conf.InterfaceID()
	ids := make([]wireSession, len(l.conf.Peers))
	for i, p := range l.conf.Peers {
		ids[i] = wireSession{client, p.PeerID()}
	}
	return ids
}

func (paths wirePaths) validateHops(all map[string]*link, enabled []string) error {
	sessions := make(map[string][]wireSession)
	owners := make(map[wireSession]string)
	for route, path := range paths {
		active := slices.Contains(enabled, route)
		var prev *link
		seen := make(map[wireSession]bool)
		for _, id := range path {
			l := all[id]
			if l == nil || l.cfg.Kind != "wg" {
				return errInvalidChain
			}
			if sessions[id] == nil {
				sessions[id] = l.sessions()
			}
			for _, key := range sessions[id] {
				if seen[key] {
					return errors.New("WireChainIdentity")
				}
				seen[key] = true
				if active {
					if source, ok := owners[key]; ok && source != id {
						return errWireChainConflict
					}
					owners[key] = id
				}
			}
			if prev != nil {
				if err := wg.ValidateHop(prev.conf, l.conf); err != nil {
					if errors.Is(err, wg.ErrHopDNS) {
						return errors.New("WireChainDns")
					}
					return errors.New("WireChainRoute")
				}
			}
			prev = l
		}
	}
	// An alias of a hop might also be selected as a standalone server.
	if len(owners) > 0 {
		for _, id := range enabled {
			l := all[id]
			if l == nil || l.cfg.Kind != "wg" {
				continue
			}
			keys := sessions[id]
			if keys == nil {
				keys = l.sessions()
			}
			for _, key := range keys {
				if source, ok := owners[key]; ok && source != id {
					return errWireChainConflict
				}
			}
		}
	}
	return nil
}

// Validate every saved path before starting clients. Only the profile's
// enabled routes may promote a transit client to a selectable connection.
func (s *settings) prepareClients() (map[string]*link, error) {
	paths := make(wirePaths)
	chains := make(map[string]connection)
	for _, c := range s.Connections {
		if c.Hops == nil {
			continue
		}
		if c.Kind != "wg" || c.Config != "" || paths[c.ID] != nil {
			return nil, errInvalidChain
		}
		paths[c.ID], chains[c.ID] = c.Hops, c
	}
	if len(paths) == 0 {
		return prepareLinks(s.Connections, s.Profile.Enabled)
	}
	if err := paths.validate(); err != nil {
		return nil, err
	}
	var selected []string
	for _, c := range s.Connections {
		if c.Hops == nil && paths[c.ID] != nil {
			return nil, errInvalidChain
		}
		selected = append(selected, c.Hops...)
	}
	for _, id := range s.Profile.Enabled {
		if paths[id] == nil {
			selected = append(selected, id)
		}
	}
	all, err := prepareLinks(s.Connections, selected)
	if err != nil {
		return nil, errInvalidChain
	}
	if err := paths.validateHops(all, s.Profile.Enabled); err != nil {
		return nil, err
	}

	// A shared prefix (including a separately selected entry) owns a
	// single client. A source reached through a different prefix cannot.
	used := make(map[string]*link)
	for _, id := range s.Profile.Enabled {
		path := paths[id]
		if path == nil {
			if all[id] == nil {
				continue
			}
			path = []string{id}
		}
		var prev *link
		for _, hop := range path {
			l := all[hop]
			if used[hop] == nil {
				used[hop] = l
				l.parent, l.transit = prev, true
			} else if l.parent != prev {
				return nil, errWireChainConflict
			}
			prev = l
		}
		if !prev.transit && prev.cfg.ID != id {
			return nil, errWireChainConflict
		}
		prev.transit = false
		if c, named := chains[id]; named {
			prev.cfg = c
		}
	}
	return activeWireLinks(used)
}

func activeWireLinks(used map[string]*link) (map[string]*link, error) {
	// Listen ports belong to the immediate parent's network namespace.
	type binding struct {
		parent *link
		port   uint16
	}
	ports := map[binding]bool{}
	active := make(map[string]*link, len(used))
	for _, l := range used {
		active[l.cfg.ID] = l
		if l.parent != nil && l.conf.ListenPort() != 0 {
			key := binding{l.parent, l.conf.ListenPort()}
			if ports[key] {
				return nil, errors.New("WireChainPort")
			}
			ports[key] = true
		}
	}
	return active, nil
}

func (r *router) wirePathLabels() map[string][]wireHop {
	if len(r.conf.Profile.wirePaths) == 0 {
		return nil
	}
	names := make(map[string]string, len(r.conf.Connections))
	for _, c := range r.conf.Connections {
		names[c.ID] = c.Name
	}
	paths := make(map[string][]wireHop)
	for id, hops := range r.conf.Profile.wirePaths {
		for _, hop := range hops {
			paths[id] = append(paths[id], wireHop{hop, eventLabel(names[hop])})
		}
	}
	return paths
}

func (l *link) idle(pr *profile) time.Duration {
	if l.transit {
		// The last inner client releasing its lease can coincide with a
		// profile edit or an on-demand server switch.
		return time.Minute
	}
	return pr.idleFor(l.cfg.ID)
}

type nestedWire struct {
	*wg.Tunnel
	lease *wireLease
}

func (w *nestedWire) Close() {
	w.Tunnel.Close()
	w.lease.Close()
}

func (l *link) startWire(ctx context.Context, cfg wg.Config) (wirePath, error) {
	if l.parent == nil {
		return startWire(ctx, cfg)
	}
	// Reserve the *whole lifetime* of the inner interface, including idle
	// time and keepalives. The parent can itself be an on-demand client.
	path, lease, _ := l.parent.reserve(ctx, netip.Addr{}, socketOrigin{reason: "chain"})
	if path == nil {
		return nil, errOffline
	}
	var parent *wg.Tunnel
	switch p := path.(type) {
	case *wg.Tunnel:
		parent = p
	case *nestedWire:
		parent = p.Tunnel
	default:
		lease.Close()
		return nil, errOffline
	}
	lookup := func(ctx context.Context, host string) ([]netip.Addr, error) {
		return lookupWireEndpoint(ctx, host, l.parent.conf.DNS, path)
	}
	tunnel, err := wg.NewThrough(ctx, cfg, parent, lookup)
	if err != nil {
		lease.Close()
		return nil, err
	}
	return &nestedWire{tunnel, lease}, nil
}

// Bootstrap is transport traffic. The only socket available here belongs
// to the preceding hop, including the TCP retry for a truncated response.
func lookupWireEndpoint(ctx context.Context, host string, servers []string, path wirePath) ([]netip.Addr, error) {
	s := dnsSession{open: func(ctx context.Context, _ uint64, _, proto string, dst netip.AddrPort) (net.Conn, error) {
		if !path.Allows(dst.Addr()) {
			return nil, errOffline
		}
		return path.Dial(ctx, proto, dst.String())
	}}
	for _, kind := range []dnsmessage.Type{dnsmessage.TypeA, dnsmessage.TypeAAAA} {
		q, wire, err := newLookupQuery(host, kind)
		if err != nil {
			return nil, errOffline
		}
		for _, server := range servers {
			if err := ctx.Err(); err != nil {
				return nil, err
			}
			wait, done := context.WithTimeout(ctx, 3*time.Second)
			msg, _, err := s.queryEndpoint(wait, "", server, q, wire, nil)
			done()
			if err != nil || msg.RCode != dnsmessage.RCodeSuccess {
				continue
			}
			chain := answerChain(&msg, q.Questions[0])
			if !chain.invalid {
				for _, ip := range chain.addresses {
					if path.Allows(ip) {
						return []netip.Addr{ip}, nil
					}
				}
			}
		}
	}
	return nil, errOffline
}

func recentHandshake(last time.Time) bool {
	age := time.Since(last)
	return age >= 0 && age < 3*time.Minute
}

// The caller pins the exit with a read lock or a lease. For a known
// destination follow the actual peer endpoint at each hop. A handshake
// with another peer on the same interface cannot confirm this path.
func (l *link) wireReady(w wirePath, ip netip.Addr) bool {
	for {
		if w == nil {
			return false
		}
		if ip.IsValid() {
			last, endpoint := w.PeerHandshake(ip)
			if !recentHandshake(last) || l.parent != nil && !endpoint.IsValid() {
				return false
			}
			ip = endpoint
		} else if !recentHandshake(w.LastHandshake()) {
			return false
		}
		l = l.parent
		if l == nil {
			return true
		}
		l.mu.RLock()
		w = l.wire
		l.mu.RUnlock()
	}
}
