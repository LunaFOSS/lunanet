package tailnet

import (
	"cmp"
	"net/netip"
	"strings"
	"sync"
	"time"

	"tailscale.com/ipn/ipnstate"
)

type peerPath struct {
	Active        bool   `json:",omitempty"`
	Relay         string `json:",omitempty"`
	PeerRelay     string `json:",omitempty"`
	Protocol      string `json:",omitempty"`
	LastHandshake int64  `json:",omitempty"`
	LastWrite     int64  `json:",omitempty"`
	LastSeen      int64  `json:",omitempty"`
	RxBytes       int64  `json:",omitempty"`
	TxBytes       int64  `json:",omitempty"`
	TCPConnectMs  int64  `json:",omitempty"`
}

func endpoint(raw string) string {
	addr, err := netip.ParseAddrPort(raw)
	if err != nil || addr.Port() == 0 || addr.Addr().Zone() != "" || !addr.Addr().IsGlobalUnicast() {
		return ""
	}
	return addr.String()
}

func (peer *Peer) readPath(p *ipnstate.PeerStatus) {
	path := peerPath{
		Active:        peer.Online && p.Active,
		Protocol:      cmp.Or(p.Protocol, p.LastProtocol),
		LastHandshake: max(0, p.LastHandshake.UnixMilli()),
		LastWrite:     max(0, p.LastWrite.UnixMilli()),
		RxBytes:       p.RxBytes,
		TxBytes:       p.TxBytes,
	}
	if !peer.Online {
		path.LastSeen = max(0, p.LastSeen.UnixMilli())
	}
	// Relay is also set when the peer has a direct connection. Tailscale
	// reports DERP only for active peers with neither UDP endpoint.
	if path.Active {
		switch {
		case p.PeerRelay != "":
			address, _, _ := strings.Cut(p.PeerRelay, ":vni:")
			path.PeerRelay = endpoint(address)
		case p.CurAddr != "":
			peer.Endpoint = endpoint(p.CurAddr)
		default:
			path.Relay = p.Relay
		}
	}
	if path != (peerPath{}) {
		peer.Path = &path
	}
}

// Only time successful TCP connections to the peer itself. Traffic through
// a subnet router or exit measures the service beyond it. Index by stable
// ID inside one node so address reuse cannot transfer another peer's timing.
type peerConnects struct {
	mu             sync.Mutex
	networkChanged time.Time
	last           map[string]tcpConnect
}

type tcpConnect struct {
	start time.Time
	ms    int64
}

func (c *peerConnects) record(id string, start time.Time) {
	sample := tcpConnect{start, max(1, time.Since(start).Milliseconds())}
	c.mu.Lock()
	defer c.mu.Unlock()
	if start.Before(c.networkChanged) {
		return
	}
	if c.last == nil {
		c.last = make(map[string]tcpConnect)
	}
	c.last[id] = sample
}

func (c *peerConnects) clear() {
	c.mu.Lock()
	c.networkChanged = time.Now()
	c.last = nil
	c.mu.Unlock()
}

func (c *peerConnects) apply(s *snapshot) {
	c.mu.Lock()
	defer c.mu.Unlock()
	if len(c.last) == 0 {
		return
	}
	for id, sample := range c.last {
		if time.Since(sample.start) > 2*time.Minute {
			delete(c.last, id)
		}
	}
	for _, peer := range s.Peers {
		if peer.Path != nil && peer.Path.Active {
			peer.Path.TCPConnectMs = c.last[peer.ID].ms
		}
	}
}
