package wg

import (
	"bufio"
	"bytes"
	"crypto/ecdh"
	"encoding/base64"
	"errors"
	"fmt"
	"net"
	"net/netip"
	"strconv"
	"strings"
)

type Config struct {
	Addresses []string
	DNS       []string
	Peers     []Peer
	MTU       int
	port      uint16
	private   [32]byte
}

type Peer struct {
	Endpoint   string
	AllowedIPs []string
	public     [32]byte
	preshared  [32]byte
	keepalive  uint16
}

func Parse(text string) (Config, error) {
	if len(text) > 1<<20 || strings.IndexByte(text, 0) >= 0 {
		return Config{}, errors.New("invalid WireGuard file")
	}
	c := Config{MTU: 1280}
	lines := bufio.NewScanner(strings.NewReader(strings.TrimPrefix(text, "\ufeff")))
	lines.Buffer(nil, 1<<20)
	var seen map[string]bool
	for i := 1; lines.Scan(); i++ {
		line := lines.Text()
		if pos := strings.IndexAny(line, "#;"); pos >= 0 {
			line = line[:pos]
		}
		line = strings.TrimSpace(line)
		if line == "" {
			continue
		}
		if strings.EqualFold(line, "[Interface]") && seen == nil {
			seen = make(map[string]bool)
			continue
		}
		if strings.EqualFold(line, "[Peer]") && seen != nil && len(c.Peers) < 256 {
			c.Peers = append(c.Peers, Peer{keepalive: 25})
			seen = make(map[string]bool)
			continue
		}
		k, v, ok := strings.Cut(line, "=")
		k = strings.ToLower(strings.TrimSpace(k))
		v = strings.TrimSpace(v)
		single := k != "address" && k != "dns" && k != "allowedips"
		if seen == nil || !ok || v == "" || (single && seen[k]) || !c.set(k, v) {
			return Config{}, fmt.Errorf("invalid or unsupported WireGuard setting on line %d", i)
		}
		seen[k] = true
	}
	if lines.Err() != nil || len(c.Addresses) == 0 || c.private == [32]byte{} || len(c.Peers) == 0 {
		return Config{}, errors.New("expected WireGuard interface with private key, address and peer")
	}
	keys := map[[32]byte]bool{}
	routes := map[string]int{}
	for i, peer := range c.Peers {
		if peer.public == [32]byte{} || peer.Endpoint == "" || len(peer.AllowedIPs) == 0 || keys[peer.public] {
			return Config{}, fmt.Errorf("expected unique public key, endpoint and AllowedIPs for peer %d", i+1)
		}
		keys[peer.public] = true
		for _, prefix := range peer.AllowedIPs {
			if owner, ok := routes[prefix]; ok && owner != i {
				return Config{}, errors.New("conflicting WireGuard peers for one prefix")
			}
			routes[prefix] = i
		}
	}
	return c, nil
}

func (c *Config) set(k, v string) bool {
	if len(c.Peers) == 0 {
		switch k {
		case "privatekey":
			return decodeKey(&c.private, v)
		case "address":
			return prefixes(&c.Addresses, v, false)
		case "dns":
			// wg-quick permits search domains alongside resolver addresses.
			// Validate both, but only pass addresses to Luna's resolver.
			for entry := range strings.SplitSeq(v, ",") {
				entry = strings.TrimSpace(entry)
				if ip, err := netip.ParseAddr(entry); err == nil && usable(ip) {
					c.DNS = append(c.DNS, ip.String())
				} else if !validName(entry) {
					return false
				}
			}
			return true
		case "mtu":
			n, err := strconv.ParseUint(v, 10, 16)
			c.MTU = int(n)
			return err == nil && n >= 576 && n <= 9000
		case "listenport":
			return number(&c.port, v)
		case "table":
			return strings.EqualFold(v, "off") || strings.EqualFold(v, "auto")
		}
		return false
	}
	p := &c.Peers[len(c.Peers)-1]
	switch k {
	case "publickey":
		return decodeKey(&p.public, v)
	case "presharedkey":
		return decodeKey(&p.preshared, v)
	case "endpoint":
		if _, _, ok := splitEndpoint(v); !ok {
			return false
		}
		p.Endpoint = v
		return true
	case "allowedips":
		return prefixes(&p.AllowedIPs, v, true)
	case "persistentkeepalive":
		if strings.EqualFold(v, "off") {
			v = "0"
		}
		return number(&p.keepalive, v)
	}
	return false
}

func splitEndpoint(raw string) (string, uint16, bool) {
	host, port, err := net.SplitHostPort(raw)
	var n uint16
	if err != nil || !number(&n, port) || n == 0 {
		return "", 0, false
	}
	if ip, err := netip.ParseAddr(host); err == nil {
		return host, n, usable(ip)
	}
	return host, n, validName(host)
}

func number(dst *uint16, v string) bool {
	n, err := strconv.ParseUint(v, 10, 16)
	*dst = uint16(n)
	return err == nil
}

func decodeKey(dst *[32]byte, v string) bool {
	b, err := base64.StdEncoding.Strict().DecodeString(v)
	if err != nil || len(b) != 32 || bytes.Equal(b, make([]byte, 32)) {
		return false
	}
	copy(dst[:], b)
	return true
}

func validName(name string) bool {
	name = strings.TrimSuffix(name, ".")
	if len(name) == 0 || len(name) > 253 || strings.Trim(name, "0123456789.") == "" {
		return false
	}
	for part := range strings.SplitSeq(name, ".") {
		if len(part) == 0 || len(part) > 63 || part[0] == '-' || part[len(part)-1] == '-' {
			return false
		}
		for _, ch := range part {
			if !(ch >= 'a' && ch <= 'z' || ch >= 'A' && ch <= 'Z' || ch >= '0' && ch <= '9' || ch == '-') {
				return false
			}
		}
	}
	return true
}

func usable(ip netip.Addr) bool {
	return ip.IsValid() && ip.Zone() == "" && !ip.IsUnspecified() && !ip.IsMulticast() && !ip.Is4In6()
}

func prefixes(dst *[]string, v string, route bool) bool {
	for part := range strings.SplitSeq(v, ",") {
		part = strings.TrimSpace(part)
		p, err := netip.ParsePrefix(part)
		if err != nil {
			ip, err := netip.ParseAddr(part)
			if err != nil || ip.Zone() != "" {
				return false
			}
			p = netip.PrefixFrom(ip, ip.BitLen())
		}
		if p.Addr().Is4In6() {
			return false
		}
		if route {
			p = p.Masked()
		} else if !usable(p.Addr()) {
			return false
		}
		*dst = append(*dst, p.String())
	}
	return true
}

func (c Config) ListenPort() uint16 { return c.port }

// InterfaceID returns the public key so aliases of the same private scalar
// are recognized when checking a chain for duplicate interfaces.
func (c Config) InterfaceID() [32]byte {
	key, err := ecdh.X25519().NewPrivateKey(c.private[:])
	if err != nil || c.private == [32]byte{} {
		return [32]byte{}
	}
	return [32]byte(key.PublicKey().Bytes())
}

// PeerID identifies the remote half of a WireGuard session. A provider
// can assign the same client public key to several distinct peers.
func (p Peer) PeerID() [32]byte { return p.public }

// CanReach checks the configured interface and peer routes without starting a tunnel.
func (c Config) CanReach(ip netip.Addr) bool {
	if !usable(ip) || !c.hasFamily(ip.Is6()) {
		return false
	}
	for _, peer := range c.Peers {
		for _, raw := range peer.AllowedIPs {
			if prefix, err := netip.ParsePrefix(raw); err == nil && prefix.Contains(ip) {
				return true
			}
		}
	}
	return false
}

func (c Config) hasFamily(ipv6 bool) bool {
	for _, raw := range c.Addresses {
		if p, err := netip.ParsePrefix(raw); err == nil && p.Addr().Is6() == ipv6 {
			return true
		}
	}
	return false
}

var (
	ErrHopDNS   = errors.New("WireGuard endpoint hostname requires reachable DNS on the previous hop")
	errHopRoute = errors.New("WireGuard endpoint outside routes on the previous hop")
)

// ValidateHop performs no lookups. Resolved endpoints are checked again at startup.
func ValidateHop(parent, child Config) error {
	needsDNS := false
	for _, peer := range child.Peers {
		host, _, ok := splitEndpoint(peer.Endpoint)
		if !ok {
			return errors.New("invalid WireGuard endpoint")
		}
		ip, err := netip.ParseAddr(host)
		if err != nil {
			needsDNS = true
		} else if !parent.CanReach(ip) {
			return errHopRoute
		}
	}
	if needsDNS {
		for _, raw := range parent.DNS {
			if ip, err := netip.ParseAddr(raw); err == nil && parent.CanReach(ip) {
				return nil
			}
		}
		return ErrHopDNS
	}
	return nil
}
