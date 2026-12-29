package main

import (
	"bytes"
	"context"
	"errors"
	"net"
	"net/netip"
	"slices"
	"time"
)

// Discovery and local wake can run without a VPN session. During a handoff
// both the selected policy and the installed policy must allow the operation.
func (r *router) permitsLocalTool(pr *profile, allowed func(*profile) bool) bool {
	if pr.NoDirect || pr.compileProtections() != nil || !allowed(pr) {
		return false
	}
	r.mu.RLock()
	defer r.mu.RUnlock()
	return r.session == nil || (r.serviceCurrent(r.epoch) && r.conf.Protection == "" && !r.conf.Profile.NoDirect && allowed(&r.conf.Profile))
}

func (r *router) discoveryAllowed(pr *profile) bool {
	return r.permitsLocalTool(pr, func(p *profile) bool {
		for _, addr := range []string{"224.0.0.251", "ff02::fb"} {
			if !p.allowsTool(packet{IP: netip.MustParseAddr(addr), Protocol: "udp"}, "lan", "") {
				return false
			}
		}
		return true
	})
}

type wakeConfig struct {
	MAC             string
	Local           bool
	Route, Peer, IP string
	Port            int
}

func (w *wakeConfig) valid() bool {
	mac, err := net.ParseMAC(w.MAC)
	if err != nil || len(mac) != 6 || mac[0]&1 != 0 || bytes.Equal(mac, make([]byte, 6)) {
		return false
	}
	if w.Route == "" {
		return w.Local && w.IP == "" && w.Peer == "" && w.Port == 0
	}
	ip, err := netip.ParseAddr(w.IP)
	return err == nil && ip.Zone() == "" && !ip.Is4In6() && isTailIP(ip) && validID.MatchString(w.Route) && w.Peer != "" && len(w.Peer) <= 128 && w.Port > 0 && w.Port <= 65535
}

func (w *wakeConfig) magic() []byte {
	mac, _ := net.ParseMAC(w.MAC)
	return append(bytes.Repeat([]byte{0xff}, 6), bytes.Repeat(mac, 16)...)
}

type wakeRequest struct {
	Device    savedDevice
	Broadcast netip.Addr
	Remote    bool
}

type wakePlan struct {
	Epoch  uint64
	Packet []byte `json:",omitempty"`
}

var errWake = errors.New("Wake path unavailable. Check the network, device and global protections.")

// The virtual device, its LAN address and the actual packet destination
// can all have different global protections.
func (q *wakeRequest) allowed(pr *profile, route string, dst netip.Addr) bool {
	v := &q.Device
	if !pr.allowsTool(packet{IP: dst, Protocol: "udp"}, route, "") {
		return false
	}
	for _, path := range append([]devicePath{v.devicePath}, v.Paths...) {
		if path.Route == "lan" {
			return pr.allowsTool(packet{IP: v.Virtual, mapped: &savedDevice{devicePath: path}, Domain: v.Hostname, Protocol: "udp"}, route, "")
		}
	}
	return q.Remote && pr.allowsTool(packet{IP: v.Virtual, Domain: v.Hostname, Protocol: "udp"}, route, "")
}

func (r *router) prepareWake(pr *profile, q wakeRequest) (*wakePlan, error) {
	w := q.Device.Wake
	if w == nil || !w.valid() || !validVirtual(q.Device.Virtual) {
		return nil, errWake
	}
	if !q.Remote {
		if !w.Local || !q.Broadcast.Is4() || !q.Broadcast.IsPrivate() || !r.permitsLocalTool(pr, func(p *profile) bool { return q.allowed(p, "lan", q.Broadcast) }) {
			return nil, errWake
		}
		// Android derives the broadcast from the active interface and binds
		// the datagram socket to that exact network before sending.
		return &wakePlan{Packet: w.magic()}, nil
	}
	r.mu.RLock()
	defer r.mu.RUnlock()
	if _, err := r.relayTarget(&q, r.epoch); err != nil {
		return nil, err
	}
	return &wakePlan{Epoch: r.epoch}, nil
}

// Caller holds r.mu. A subnet route, an exit node or another peer that
// inherited the same IP cannot stand in for the approved relay.
func (r *router) relayTarget(q *wakeRequest, epoch uint64) (netip.AddrPort, error) {
	pr := &r.conf.Profile
	v := pr.devices.virtual[q.Device.Virtual]
	w := q.Device.Wake
	if !r.serviceCurrent(epoch) || r.conf.Protection != "" || !q.Remote || v == nil || v.ID != q.Device.ID || v.Wake == nil || w == nil || *v.Wake != *w || !w.valid() || !slices.Contains(pr.Enabled, w.Route) {
		return netip.AddrPort{}, errWake
	}
	ip, err := netip.ParseAddr(w.IP)
	status := r.tailStatus(w.Route)
	if err != nil || status == nil || status.State != "Running" {
		return netip.AddrPort{}, errWake
	}
	approved := wakeRequest{Device: *v, Remote: true}
	for _, peer := range status.Peers {
		if peer.ID != w.Peer || !peer.Online || peer.Expired || peer.Mullvad || !slices.ContainsFunc(peer.IPs, func(s string) bool { a, _ := netip.ParseAddr(s); return a == ip }) {
			continue
		}
		if !approved.allowed(pr, w.Route, ip) || !pr.allowsTool(packet{IP: ip, Domain: peer.Name, Protocol: "udp"}, w.Route, "") {
			break
		}
		return netip.AddrPortFrom(ip, uint16(w.Port)), nil
	}
	return netip.AddrPort{}, errWake
}

func (r *router) wakeRelay(q wakeRequest, epoch uint64) error {
	r.mu.RLock()
	dst, err := r.relayTarget(&q, epoch)
	session := r.session
	r.mu.RUnlock()
	if err != nil {
		return err
	}
	ctx, cancel := context.WithTimeout(session, 4*time.Second)
	defer cancel()
	w := q.Device.Wake
	conn, err := r.openSocket(ctx, epoch, w.Route, "udp", dst, nil, socketOrigin{reason: "check"})
	if err != nil {
		return errWake
	}
	defer conn.Close()
	deadline, _ := ctx.Deadline()
	conn.SetWriteDeadline(deadline)
	r.mu.RLock()
	_, err = r.relayTarget(&q, epoch)
	r.mu.RUnlock()
	if err != nil || ctx.Err() != nil {
		return errWake
	}
	msg := w.magic()
	if n, err := conn.Write(msg); err != nil || n != len(msg) {
		return errWake
	}
	return nil
}
