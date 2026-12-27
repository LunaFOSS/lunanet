package main

import (
	"encoding/hex"
	"net/netip"
	"strings"

	"golang.org/x/net/dns/dnsmessage"
	"lunanet/tailnet"
)

// Only complete host questions identify a single address. Leave reverse
// zones and ordinary DNS names alone.
func reverseAddress(name string) netip.Addr {
	if prefix, ok := strings.CutSuffix(name, ".in-addr.arpa"); ok {
		if ip, err := netip.ParseAddr(prefix); err == nil && ip.Is4() {
			a := ip.As4()
			return netip.AddrFrom4([4]byte{a[3], a[2], a[1], a[0]})
		}
	}
	if prefix, ok := strings.CutSuffix(name, ".ip6.arpa"); ok && len(prefix) == 63 {
		var digits [32]byte
		for i := range digits {
			if i > 0 && prefix[2*i-1] != '.' {
				return netip.Addr{}
			}
			digits[31-i] = prefix[2*i]
		}
		var a [16]byte
		if _, err := hex.Decode(a[:], digits[:]); err == nil {
			return netip.AddrFrom16(a).Unmap()
		}
	}
	return netip.Addr{}
}

func reverseAnswer(q dnsmessage.Message, status *tailnet.Status, ip netip.Addr) []byte {
	for _, peer := range status.Peers {
		for _, addr := range peer.IPs {
			if parsed, _ := netip.ParseAddr(addr); parsed != ip {
				continue
			}
			name := hostname(peer.Name)
			if !validDNSName(name, false) {
				continue
			}
			return ptrAnswer(q, name)
		}
	}
	return answer(q, nil, dnsmessage.RCodeNameError)
}

func ptrAnswer(q dnsmessage.Message, name string) []byte {
	question := q.Questions[0]
	if q.OpCode != 0 || question.Class != dnsmessage.ClassINET {
		return answer(q, nil, dnsmessage.RCodeRefused)
	}
	out := responseFor(q, dnsmessage.RCodeSuccess)
	if name != "" && question.Type == dnsmessage.TypePTR {
		ptr, err := dnsmessage.NewName(name + ".")
		if err != nil {
			return nil
		}
		out.Answers = []dnsmessage.Resource{{
			Header: dnsmessage.ResourceHeader{Name: question.Name, Class: dnsmessage.ClassINET, TTL: 30},
			Body:   &dnsmessage.PTRResource{PTR: ptr},
		}}
	}
	b, _ := out.Pack()
	return b
}
