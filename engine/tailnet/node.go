package tailnet

import (
	"context"
	"errors"
	"net"
	"net/netip"
	"net/url"
	"path/filepath"
	"sort"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"tailscale.com/client/local"
	"tailscale.com/envknob"
	"tailscale.com/feature/buildfeatures"
	"tailscale.com/ipn"
	"tailscale.com/ipn/ipnstate"
	"tailscale.com/net/tsaddr"
	"tailscale.com/tailcfg"
	"tailscale.com/tsnet"
	"tailscale.com/types/logger"
)

type Peer struct {
	ID, Name             string
	IPs, Routes          []string
	Online, Exit         bool
	Expired              bool      `json:",omitempty"`
	Endpoint             string    `json:",omitempty"`
	Path                 *peerPath `json:",omitempty"`
	Mullvad              bool      `json:",omitempty"`
	Country, CountryCode string    `json:",omitempty"`
	City, CityCode       string    `json:",omitempty"`
}

type Status struct {
	State, URL, Suffix string
	SelfIPv4           string `json:",omitempty"`
	ExitReady          bool
	Peers              []Peer
}

// Dial failures the router can identify without exposing tsnet internals.
var (
	ErrUnavailable   = errors.New("tailnet is not connected")
	ErrNoRoute       = errors.New("no tailnet route")
	ErrRouteNotReady = errors.New("tailnet route is not ready")
)

type stateStore struct {
	mu    sync.Mutex
	read  func(string) ([]byte, error)
	write func(string, []byte) error
}

func (s *stateStore) ReadState(id ipn.StateKey) ([]byte, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	val, err := s.read(string(id))
	if err == nil && val == nil {
		return nil, ipn.ErrStateNotExist
	}
	return val, err
}

func (s *stateStore) WriteState(id ipn.StateKey, value []byte) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	return s.write(string(id), value)
}

type Node struct {
	server   *tsnet.Server
	exit     string
	latest   atomic.Pointer[snapshot]
	ctx      context.Context
	stop     context.CancelFunc
	done     chan struct{}
	dials    sync.RWMutex
	connects peerConnects
}

const privateBuild = !buildfeatures.HasLogTail && !buildfeatures.HasNetLog &&
	!buildfeatures.HasCacheNetMap && !buildfeatures.HasTaildrop && buildfeatures.HasTailnetLock

var disableLogs = sync.OnceFunc(envknob.SetNoLogsNoSupport)

func New(ctx context.Context, hostname, exit string, read func(string) ([]byte, error), write func(string, []byte) error, dir string, protect func(Status) error) (*Node, error) {
	if !privateBuild {
		return nil, errors.New("Tailscale privacy build tags required")
	}
	if !filepath.IsAbs(dir) || hostname == "" || read == nil || write == nil {
		return nil, errors.New("invalid Tailscale settings")
	}
	if err := ctx.Err(); err != nil {
		return nil, err
	}
	disableLogs()
	s := &tsnet.Server{
		Dir:      dir,
		Hostname: hostname,
		Store:    &stateStore{read: read, write: write},
		Logf:     logger.Discard,
		UserLogf: logger.Discard,
	}
	client, err := s.LocalClient()
	if err != nil {
		s.Close()
		return nil, errors.New("Tailscale startup failed")
	}
	if err := ctx.Err(); err != nil {
		s.Close()
		return nil, err
	}
	n := &Node{server: s, exit: exit, done: make(chan struct{})}
	n.ctx, n.stop = context.WithCancel(context.Background())
	n.latest.Store(&snapshot{Status: Status{State: "Starting"}})
	go n.monitor(client, protect)
	return n, nil
}

func (n *Node) Close() {
	n.stop()
	<-n.done
}

func (n *Node) NetworkChanged() {
	n.dials.RLock()
	defer n.dials.RUnlock()
	if n.ctx.Err() == nil {
		n.connects.clear()
		n.server.Sys().NetMon.Get().InjectEvent()
	}
}

// Status shares the immutable peer list across flows.
func (n *Node) Status() Status {
	return n.latest.Load().Status
}

func (n *Node) monitor(client *local.Client, protect func(Status) error) {
	defer close(n.done)
	defer func() {
		n.latest.Store(&snapshot{Status: Status{State: "Stopped"}})
		n.dials.Lock()
		n.server.Close()
		n.dials.Unlock()
	}()
	configured := false
	for n.ctx.Err() == nil {
		ctx, cancel := context.WithTimeout(n.ctx, 5*time.Second)
		s, err := client.Status(ctx)
		if err == nil && s.BackendState == "Running" {
			if !configured {
				_, err = client.EditPrefs(ctx, &ipn.MaskedPrefs{
					Prefs: ipn.Prefs{
						RouteAll:   true,
						ShieldsUp:  true,
						ExitNodeID: tailcfg.StableNodeID(n.exit),
					},
					RouteAllSet: true, ShieldsUpSet: true,
					ExitNodeIDSet: true, ExitNodeIPSet: true,
					CorpDNSSet: true,
				})
				if err == nil {
					configured = true
					s, err = client.Status(ctx)
				}
			}
		} else {
			configured = false
		}
		cancel()
		delay := time.Second
		if err == nil {
			next := fromStatus(s, n.exit)
			n.connects.apply(next)
			if next.State == "Running" && protect != nil && protect(next.Status) != nil {
				next = &snapshot{Status: Status{State: "Unavailable"}}
			}
			n.latest.Store(next)
			if configured {
				delay = 4 * time.Second
			}
		} else {
			n.latest.Store(&snapshot{Status: Status{State: "Unavailable"}})
		}
		select {
		case <-n.ctx.Done():
			return
		case <-time.After(delay):
		}
	}
}

type snapshot struct {
	Status
	devices map[netip.Addr]string
	subnets []netip.Prefix
}

func fromStatus(s *ipnstate.Status, exit string) *snapshot {
	result := &snapshot{Status: Status{State: s.BackendState}, devices: make(map[netip.Addr]string)}
	if s.BackendState != "Running" {
		u, err := url.Parse(s.AuthURL)
		if err == nil && u.Scheme == "https" && u.User == nil && (u.Hostname() == "tailscale.com" || strings.HasSuffix(u.Hostname(), ".tailscale.com")) {
			result.URL = s.AuthURL
		}
		return result
	}
	if s.CurrentTailnet == nil {
		result.State = "Starting"
		return result
	}
	if s.CurrentTailnet.MagicDNSEnabled {
		result.Suffix = strings.TrimSuffix(s.CurrentTailnet.MagicDNSSuffix, ".")
	}
	for _, ip := range s.TailscaleIPs {
		if ip.Is4() {
			result.SelfIPv4 = ip.String()
			break
		}
	}
	if len(s.Peer) > 0 {
		result.Peers = make([]Peer, 0, len(s.Peer))
	}
	for _, p := range s.Peer {
		if !p.InNetworkMap || p.ID == "" {
			continue
		}
		peer := Peer{
			ID:      string(p.ID),
			Name:    strings.TrimSuffix(p.DNSName, "."),
			Online:  p.Online && !p.Expired,
			Expired: p.Expired,
			Exit:    p.ExitNodeOption,
		}
		peer.readPath(p)
		if peer.Exit {
			// Tailscale's status command recognizes Mullvad exits by their
			// provider DNS suffix. Keep this classification display-only.
			peer.Mullvad = strings.HasSuffix(strings.ToLower(peer.Name), ".mullvad.ts.net")
			if loc := p.Location; loc != nil {
				peer.Country, peer.CountryCode = loc.Country, loc.CountryCode
				peer.City, peer.CityCode = loc.City, loc.CityCode
			}
		}
		for _, ip := range p.TailscaleIPs {
			peer.IPs = append(peer.IPs, ip.String())
			if !p.Expired {
				result.devices[ip] = peer.ID
			}
		}
		if p.PrimaryRoutes != nil {
			for _, route := range p.PrimaryRoutes.All() {
				if !route.IsValid() || route.Bits() == 0 {
					continue
				}
				peer.Routes = append(peer.Routes, route.String())
				if !p.Expired {
					result.subnets = append(result.subnets, route)
				}
			}
		}
		if peer.ID == exit && p.ExitNode && peer.Exit && peer.Online {
			result.ExitReady = true
		}
		result.Peers = append(result.Peers, peer)
	}
	sort.Slice(result.Peers, func(i, j int) bool { return result.Peers[i].Name < result.Peers[j].Name })
	return result
}

func (s *snapshot) permits(ip netip.Addr) bool {
	if s.State != "Running" || !ip.IsGlobalUnicast() || ip.Is4In6() || ip.Zone() != "" {
		return false
	}
	if tsaddr.IsTailscaleIP(ip) {
		return s.devices[ip] != ""
	}
	for _, subnet := range s.subnets {
		if subnet.Contains(ip) {
			return true
		}
	}
	return s.ExitReady && !ip.IsPrivate()
}

func (n *Node) Dial(ctx context.Context, network, address string) (net.Conn, error) {
	dst, err := netip.ParseAddrPort(address)
	if err != nil || dst.Port() == 0 || (network != "tcp" && network != "udp") {
		return nil, errors.New("expected TCP or UDP and numeric destination")
	}
	n.dials.RLock()
	defer n.dials.RUnlock()
	s := n.latest.Load()
	if n.ctx.Err() != nil || s.State != "Running" {
		return nil, ErrUnavailable
	}
	if !s.permits(dst.Addr()) {
		return nil, ErrNoRoute
	}
	// Server.Dial can use the host dialer when a route disappears.
	d := n.server.Sys().Dialer.Get()
	if !d.UseNetstackForIP(dst.Addr()) {
		return nil, ErrRouteNotReady
	}
	ctx, cancel := context.WithCancel(ctx)
	defer cancel()
	stop := context.AfterFunc(n.ctx, cancel)
	defer stop()
	var conn net.Conn
	if network == "udp" {
		conn, err = d.NetstackDialUDP(ctx, dst)
	} else {
		start := time.Now()
		conn, err = d.NetstackDialTCP(ctx, dst)
		if id := s.devices[dst.Addr()]; err == nil && id != "" {
			n.connects.record(id, start)
		}
	}
	if err != nil && n.ctx.Err() != nil {
		return nil, ErrUnavailable
	}
	return conn, err
}
