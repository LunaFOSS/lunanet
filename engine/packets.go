package main

import (
	"bytes"
	"encoding/binary"
	"net/netip"
	"sync"
	"time"

	"golang.org/x/sys/unix"
)

// The relay sees a TCP byte stream, not the packets exchanged by the app.
// Keep the original IP datagrams from the Android side in a separate prefix.
// The flow key always starts at the app, regardless of packet direction.
type packetKey struct {
	app, peer netip.AddrPort
	tcp       bool
	dnsID     uint16
}

type fragmentKey struct {
	src, dst netip.Addr
	id       uint32
	proto    byte
}

type packetHeader struct {
	key         packetKey
	flags       byte
	fragment    fragmentKey
	later, more bool
}

// Parse only the packet formats that the local stack accepts. A non-initial
// fragment has no transport ports. Never interpret its payload as a header.
func readPacketHeader(b []byte, sent bool) (h packetHeader, ok bool) {
	if len(b) < 20 {
		return h, false
	}
	ip := &h.fragment
	var body []byte
	switch b[0] >> 4 {
	case 4:
		offset := int(b[0]&15) * 4
		if offset < 20 || offset > len(b) || int(binary.BigEndian.Uint16(b[2:])) != len(b) {
			return h, false
		}
		ip.src, ip.dst = netip.AddrFrom4([4]byte(b[12:])), netip.AddrFrom4([4]byte(b[16:]))
		ip.proto = b[9]
		flags := binary.BigEndian.Uint16(b[6:])
		h.more, h.later = flags&0x2000 != 0, flags&0x1fff != 0
		ip.id = uint32(binary.BigEndian.Uint16(b[4:]))
		body = b[offset:]
	case 6:
		if len(b) < 40 || int(binary.BigEndian.Uint16(b[4:])) != len(b)-40 {
			return h, false
		}
		ip.src, ip.dst = netip.AddrFrom16([16]byte(b[8:])), netip.AddrFrom16([16]byte(b[24:]))
		ip.proto = b[6]
		body = b[40:]
		if ip.proto == unix.IPPROTO_FRAGMENT {
			if len(body) < 8 {
				return h, false
			}
			flags := binary.BigEndian.Uint16(body[2:])
			h.more, h.later = flags&1 != 0, flags&0xfff8 != 0
			ip.proto, ip.id = body[0], binary.BigEndian.Uint32(body[4:])
			body = body[8:]
		}
	default:
		return h, false
	}
	if ip.proto != unix.IPPROTO_UDP && ip.proto != unix.IPPROTO_TCP {
		return h, false
	}
	if h.later {
		return h, true
	}
	if len(body) < 8 {
		return h, false
	}
	h.key.app = netip.AddrPortFrom(ip.src, binary.BigEndian.Uint16(body))
	h.key.peer = netip.AddrPortFrom(ip.dst, binary.BigEndian.Uint16(body[2:]))
	if !sent {
		h.key.app, h.key.peer = h.key.peer, h.key.app
	}
	h.key.tcp = ip.proto == unix.IPPROTO_TCP
	if h.key.tcp {
		if len(body) < 20 {
			return h, false
		}
		offset := int(body[12]>>4) * 4
		if offset < 20 || offset > len(body) {
			return h, false
		}
		h.flags = body[13]
		body = body[offset:]
	} else {
		body = body[8:]
	}
	if h.key.peer.Port() == 53 {
		// The DNS resolver produces one event per question, even on a
		// shared socket. Only attribute complete, single-message TCP
		// segments by transaction ID. Stream control packets, split
		// frames and coalesced messages belong in the live capture.
		if h.key.tcp {
			if len(body) < 14 || int(binary.BigEndian.Uint16(body)) != len(body)-2 {
				return h, false
			}
			body = body[2:]
		}
		if len(body) < 2 {
			return h, false
		}
		h.key.dnsID = binary.BigEndian.Uint16(body)
	}
	return h, true
}

type fragmentOwner struct {
	trace *packetTrace
	until time.Time
}

type packetJournal struct {
	// Never take the routing or ledger lock while holding this lock.
	mu                    sync.Mutex
	book                  *ledger
	traces                map[packetKey]*packetTrace
	fragments             map[fragmentKey]fragmentOwner
	cleanup               time.Time
	pending, pendingBytes int
}

type packetTrace struct {
	journal        *packetJournal
	key            packetKey
	bound, retired bool
	first, last    time.Time
	count, total   [2]int64
	flags          [2]byte
	id             string
	chunks         capturePart
	limit          int
	used           [2]int
	full           [2]bool
	data           []byte
	captured       int
}

type finishedTrace struct {
	trace *packetTrace
	row   map[string]any
}

func newPacketJournal(b *ledger) *packetJournal {
	return &packetJournal{book: b, traces: make(map[packetKey]*packetTrace), fragments: make(map[fragmentKey]fragmentOwner)}
}

// A SYN or the first UDP datagram arrives before the router can identify the
// app. Bound pre-dial staging independently of recorder retention. Spoofed
// packets or malformed datagrams may never produce a flow at all.
const (
	maxPendingTuples      = 2048
	maxPendingPacketBytes = 8 << 20
)

func (j *packetJournal) sweep(now time.Time) {
	if now.Before(j.cleanup) {
		return
	}
	j.cleanup = now.Add(5 * time.Second)
	for k, t := range j.traces {
		if !t.bound && now.Sub(t.first) > 30*time.Second {
			delete(j.traces, k)
			j.pending--
			j.pendingBytes -= len(t.data)
			t.data = nil
		}
	}
	for k, f := range j.fragments {
		if now.After(f.until) || j.traces[f.trace.key] != f.trace {
			delete(j.fragments, k)
		}
	}
}

func (j *packetJournal) observe(frame []byte, sent bool) {
	tapLivePacket(frame, time.Now())
	h, ok := readPacketHeader(frame, sent)
	if !ok {
		return
	}
	j.mu.Lock()
	defer j.mu.Unlock()
	// Serialize event timestamps with packet order across both directions.
	now := time.Now()
	j.sweep(now)
	t := j.traces[h.key]
	if h.later {
		f, found := j.fragments[h.fragment]
		if !found || now.After(f.until) || j.traces[f.trace.key] != f.trace {
			return
		}
		t = f.trace
		if !h.more {
			delete(j.fragments, h.fragment)
		}
	} else {
		start := sent && (!h.key.tcp || h.flags&0x12 == 0x02 || h.key.peer.Port() == 53)
		if start && (t == nil || t.retired) {
			if j.pending >= maxPendingTuples {
				return
			}
			limit := captureLimit(int(j.book.limitKiB.Load()))
			t = &packetTrace{journal: j, key: h.key, limit: limit, first: now}
			j.traces[h.key] = t
			j.pending++
		}
		if t == nil {
			return
		}
		if h.more && len(j.fragments) < maxPendingTuples {
			j.fragments[h.fragment] = fragmentOwner{t, now.Add(30 * time.Second)}
		}
	}
	direction := 0
	if !sent {
		direction = 1
	}
	t.record(now, frame, direction, h.flags)
}

// Once bound, a packet prefix belongs to this event until delivery, even
// if another connection opens on exactly the same ports before the next poll.
func (j *packetJournal) attach(e *event, query []byte) {
	if j == nil {
		return
	}
	k := packetKey{
		app:  netip.AddrPortFrom(e.p.source, e.src),
		peer: netip.AddrPortFrom(e.p.IP, uint16(e.p.Port)),
		tcp:  e.p.Protocol == "tcp",
	}
	if len(query) >= 2 {
		k.dnsID = binary.BigEndian.Uint16(query)
	}
	j.mu.Lock()
	defer j.mu.Unlock()
	t := j.traces[k]
	if t == nil || t.bound {
		return
	}
	t.bound = true
	j.pending--
	j.pendingBytes -= len(t.data)
	// Settings can change while the connection is awaiting an app identity.
	t.limit, t.id = e.limit, e.id
	if t.used[0] > t.limit || t.used[1] > t.limit {
		t.data, t.captured = nil, 0
		t.full = [2]bool{true, true}
	} else if t.limit > inlineLimit && len(t.data) > packetChunk {
		// Packets staged before attribution had no event ID. Split that
		// bounded buffer on the original record boundaries now.
		staged := t.data[24:]
		t.data, t.captured = nil, 0
		for len(staged) > 0 {
			size := 16 + int(binary.LittleEndian.Uint32(staged[8:]))
			if !t.appendRecord(staged[:16], staged[16:size]) {
				break
			}
			staged = staged[size:]
		}
	}
	e.trace = t
}

// Classic PCAP 2.4, little endian with microsecond timestamps. LINKTYPE_RAW
// carries the exact IPv4/IPv6 packet without a made-up Ethernet header.
func rawPCAPHeader() []byte {
	b := make([]byte, 24)
	le := binary.LittleEndian
	le.PutUint32(b, 0xa1b2c3d4)
	le.PutUint16(b[4:], 2)
	le.PutUint16(b[6:], 4)
	le.PutUint32(b[16:], 65535)
	le.PutUint32(b[20:], 101)
	return b
}

func packetRecordHeader(now time.Time, length int) (b [16]byte) {
	le := binary.LittleEndian
	le.PutUint32(b[:], uint32(now.Unix()))
	le.PutUint32(b[4:], uint32(now.Nanosecond()/1000))
	le.PutUint32(b[8:], uint32(length))
	le.PutUint32(b[12:], uint32(length))
	return b
}

func (t *packetTrace) record(now time.Time, frame []byte, d int, flags byte) {
	// The PCAP merger uses the last packet as the next chunk's lower
	// bound, including when the wall clock is adjusted during a transfer.
	if now.UnixMicro() < t.last.UnixMicro() {
		now = t.last
	}
	t.last = now
	t.count[d]++
	t.total[d] += int64(len(frame))
	t.flags[d] |= flags
	if t.full[d] || t.chunks.failed {
		return
	}
	size := 16 + len(frame)
	if size > t.limit-t.used[d] || !t.bound && t.journal.pendingBytes+size+24 > maxPendingPacketBytes {
		t.full[d] = true
		return
	}
	oldLen := len(t.data)
	header := packetRecordHeader(now, len(frame))
	if !t.appendRecord(header[:], frame) {
		return
	}
	t.used[d] += size
	if !t.bound {
		t.journal.pendingBytes += len(t.data) - oldLen
	}
}

func (t *packetTrace) appendRecord(header, frame []byte) bool {
	size := len(header) + len(frame)
	capacity := 24 + 2*min(t.limit, maxPendingPacketBytes)
	if t.bound && t.limit > inlineLimit {
		capacity = packetChunk
		if len(t.data)+size > capacity && !t.chunks.spill(t.journal.book, t.id, "pcap", &t.data, &t.captured) {
			return false
		}
	}
	if len(t.data) == 0 {
		t.data = rawPCAPHeader()
	}
	if need := len(t.data) + size; need > cap(t.data) {
		dst := make([]byte, len(t.data), min(capacity, max(need, cap(t.data)*2)))
		copy(dst, t.data)
		t.data = dst
	}
	t.data = append(t.data, header...)
	t.data = append(t.data, frame...)
	t.captured++
	return true
}

func (t *packetTrace) retire() int {
	t.journal.mu.Lock()
	defer t.journal.mu.Unlock()
	t.retired = true
	return len(t.data)
}

func (t *packetTrace) copyPCAP(row map[string]any) {
	t.journal.mu.Lock()
	defer t.journal.mu.Unlock()
	t.chunks.snapshot(row, "pcapChunks", &t.data, &t.captured)
	row["packetsCaptured"] = t.captured
	if len(t.data) != 0 {
		row["pcap"] = bytes.Clone(t.data)
		row["hasPackets"] = true
	}
}

func (t *packetTrace) snapshot(row map[string]any, final bool) {
	j := t.journal
	j.mu.Lock()
	defer j.mu.Unlock()
	d := row["details"].(map[string]any)
	t.chunks.snapshot(d, "pcapChunks", &t.data, &t.captured)
	d["packetsSent"], d["packetsReceived"] = t.count[0], t.count[1]
	d["packetBytesSent"], d["packetBytesReceived"] = t.total[0], t.total[1]
	d["firstPacketMs"], d["lastPacketMs"] = t.first.UnixMilli(), t.last.UnixMilli()
	if t.key.tcp {
		d["tcpFlagsSent"], d["tcpFlagsReceived"] = int(t.flags[0]), int(t.flags[1])
	}
	d["packetsCaptured"] = t.captured
	d["packetsTruncated"] = t.full[0] || t.full[1] || t.chunks.failed
	if len(t.data) != 0 {
		row["hasPackets"] = true
	}
	if final {
		if j.traces[t.key] == t {
			delete(j.traces, t.key)
		}
		if len(t.data) != 0 {
			row["pcap"] = t.data
			t.data = nil
		}
	}
}
