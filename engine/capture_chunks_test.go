package main

import (
	"bytes"
	"io"
	"strconv"
	"testing"
	"time"
)

func chunkLedger(t *testing.T, limit int, save func(*chunkWrite) bool) *ledger {
	t.Helper()
	opts := previewOptions{LimitKiB: limit}
	if err := opts.validate(); err != nil {
		t.Fatal(err)
	}
	b := &ledger{chunkQueue: newChunkQueue(save)}
	b.setPreview(opts)
	t.Cleanup(func() { close(b.chunkQueue) })
	return b
}

// Simulate the synchronous byte-array copy into Android's capture callback.
// Read the stored chunks only after a snapshot has acknowledged their writes.
type savedChunks map[string][][]byte

func (s savedChunks) write(t *testing.T, id string, failAt int, job *chunkWrite) bool {
	if job.id != id || job.index != len(s[job.part]) {
		t.Error("chunk sent out of order or to the wrong event")
	}
	if job.index == failAt {
		return false
	}
	switch job.part {
	case "sent", "received":
		if len(job.data) != streamChunk {
			t.Errorf("stream chunk has %d bytes", len(job.data))
		}
	case "pcap":
		if len(job.data) > packetChunk || !bytes.HasPrefix(job.data, rawPCAPHeader()) {
			t.Error("invalid packet chunk")
		}
	default:
		t.Error("unknown capture part")
	}
	s[job.part] = append(s[job.part], bytes.Clone(job.data))
	return true
}

func (s savedChunks) join(t *testing.T, part string, row map[string]any) []byte {
	t.Helper()
	info, ok := row["details"].(map[string]any)
	if !ok {
		info = row
	}
	chunks, _ := info[part+"Chunks"].(int)
	if chunks != len(s[part]) {
		t.Fatalf("snapshot count %d, stored %d", chunks, len(s[part]))
	}
	field := part + "Preview"
	if part == "pcap" {
		field = part
	}
	tail, _ := row[field].([]byte)
	if part != "pcap" {
		if len(tail) == 0 || len(tail) > streamChunk {
			t.Fatal("invalid stream tail")
		}
		return append(bytes.Join(s[part], nil), tail...)
	}
	if len(tail) > packetChunk || !bytes.HasPrefix(tail, rawPCAPHeader()) {
		t.Fatal("invalid PCAP tail")
	}
	data := rawPCAPHeader()
	for _, chunk := range s[part] {
		data = append(data, chunk[24:]...)
	}
	return append(data, tail[24:]...)
}

func TestLargePreviewRoundTripAndLiveSnapshots(t *testing.T) {
	for _, kib := range []int{513, 1024, 4096, 16384, 16385, 1<<31 - 1, -1} {
		t.Run(strconv.Itoa(kib), func(t *testing.T) {
			saved := savedChunks{}
			var e *event
			b := chunkLedger(t, kib, func(job *chunkWrite) bool {
				return saved.write(t, e.id, -1, job)
			})
			e = b.start(packet{Protocol: "tcp"}, 10, decision{})
			sent := bytes.Repeat([]byte{1, 2, 3, 4, 5}, 231111)
			received := bytes.Repeat([]byte{6, 7, 8}, 3*streamChunk)
			copy(sent, "POST /notes HTTP/1.1\r\nHost: notes.example\r\n\r\n")
			copy(received, "HTTP/1.1 201 Created\r\n\r\n")
			wire := new(previewWire)
			wire.input.Reset(received)
			c := e.track(wire)
			c.Write(sent[:streamChunk])
			first := b.capture(e.id)
			if first["sentChunks"] != nil || !bytes.Equal(first["sentPreview"].([]byte), sent[:streamChunk]) {
				t.Fatal("exact boundary should be delivered inline")
			}
			b.setPreview(previewOptions{LimitKiB: 4})
			buf := bytes.Clone(sent[streamChunk:])
			c.Write(buf)
			clear(buf)
			if n, err := io.Copy(io.Discard, c); err != nil || n != int64(len(received)) || !bytes.Equal(wire.output.Bytes(), sent) {
				t.Fatal("capture changed relay traffic")
			}
			limit := captureLimit(kib)
			check := func(row map[string]any) {
				if !bytes.Equal(saved.join(t, "sent", row), sent[:min(limit, len(sent))]) ||
					!bytes.Equal(saved.join(t, "received", row), received[:min(limit, len(received))]) {
					t.Fatal("incorrect captured bytes")
				}
			}
			live := b.poll()[0]
			d := live["details"].(map[string]any)
			if d["limitKiB"] != kib || d["httpStatus"] != 201 || live["domain"] != "notes.example" ||
				live["applicationProtocol"] != "HTTP" || live["sentPreview"] != nil || d["sentChunks"] == nil {
				t.Fatal("incorrect live metadata or capture prefix lost")
			}
			check(b.capture(e.id))
			c.Close()
			check(b.poll()[0])
			next := b.start(packet{}, 10, decision{}).track(new(previewWire))
			next.Write(sent[:5000])
			next.Close()
			if len(b.poll()[0]["sentPreview"].([]byte)) != 4096 {
				t.Fatal("lower limit not applied to the next event")
			}
		})
	}
}

func TestNoLimitExceedsLargestPreset(t *testing.T) {
	writes := 0
	b := chunkLedger(t, -1, func(job *chunkWrite) bool {
		if job.index != writes || len(job.data) != streamChunk || job.data[0] != byte(writes) {
			t.Error("unexpected stream chunk")
		}
		writes++
		return true
	})
	e := b.start(packet{Protocol: "udp"}, 10, decision{})
	for i := range 131 {
		e.captureStream(bytes.Repeat([]byte{byte(i)}, streamChunk), false)
		e.down += streamChunk
		if cap(e.received) > streamChunk {
			t.Fatal("unbounded inline buffer")
		}
	}
	e.end("closed")
	row := b.poll()[0]
	if writes != 130 || row["details"].(map[string]any)["receivedChunks"] != 130 ||
		!bytes.Equal(row["receivedPreview"].([]byte), bytes.Repeat([]byte{130}, streamChunk)) {
		t.Fatal("capture stopped at the largest preset")
	}
}

func TestChunkedPacketsAndFailedStorage(t *testing.T) {
	for _, tc := range []struct{ limit, failAt int }{{-1, -1}, {1024, -1}, {-1, 1}} {
		t.Run(strconv.Itoa(tc.limit)+"/"+strconv.Itoa(tc.failAt), func(t *testing.T) {
			saved := savedChunks{}
			var e *event
			b := chunkLedger(t, tc.limit, func(job *chunkWrite) bool {
				return saved.write(t, e.id, tc.failAt, job)
			})
			j := newPacketJournal(b)
			e = b.start(packet{source: source.Addr(), IP: target.Addr(), Protocol: "udp", Port: 443}, source.Port(), decision{})
			var frames [][]byte
			for i := range 40 {
				a, z := source, target
				if i%2 != 0 {
					a, z = z, a
				}
				frame := ipv4Frame(a, z, "udp", 0, bytes.Repeat([]byte{byte(i)}, 60000))
				j.observe(frame, i%2 == 0)
				frames = append(frames, frame)
				if i == 5 {
					j.attach(e, nil) // More than one chunk was staged before attribution.
				}
			}
			wire := new(previewWire)
			c := e.track(wire)
			sent := bytes.Repeat([]byte{1, 2, 3}, streamChunk+3)
			c.Write(sent)
			if !bytes.Equal(sent, wire.output.Bytes()) {
				t.Fatal("storage failure interrupted forwarding")
			}
			want := 40
			if tc.limit == 1024 {
				want = 34 // 17 full packets each way
			}
			if tc.failAt >= 0 {
				want = 8 // One saved chunk, one failed chunk as the inline tail.
				sent = sent[:streamChunk*2]
			}
			check := func(row map[string]any) {
				trace := saved.join(t, "pcap", row)
				checkPackets(t, map[string]any{"hasPackets": true, "pcap": trace}, frames[:want]...)
				if !bytes.Equal(saved.join(t, "sent", row), sent) {
					t.Fatal("stream capture contains a gap")
				}
			}
			live := b.capture(e.id)
			check(live)
			if live["packetsCaptured"] != want || (live["captureFailed"] == true) != (tc.failAt >= 0) {
				t.Fatal("invalid live packet count or failure marker")
			}
			c.Close()
			finished := b.poll()[0]
			check(finished)
			d := finished["details"].(map[string]any)
			if d["packetsCaptured"] != want || d["packetsSent"] != int64(20) || d["packetsReceived"] != int64(20) ||
				d["packetsTruncated"] != (want < 40) || (d["captureFailed"] == true) != (tc.failAt >= 0) ||
				j.pendingBytes != 0 || len(j.traces) != 0 {
				t.Fatal(d)
			}
		})
	}
}

func TestSnapshotWaitsForChunkStorage(t *testing.T) {
	started, release := make(chan struct{}), make(chan struct{})
	b := chunkLedger(t, -1, func(_ *chunkWrite) bool {
		close(started)
		<-release
		return true
	})
	c := b.start(packet{}, 10, decision{}).track(new(previewWire))
	c.Write(make([]byte, streamChunk+1))
	<-started
	done := make(chan map[string]any, 1)
	go func() { done <- b.capture(c.id) }()
	select {
	case <-done:
		close(release)
		t.Fatal("snapshot exposed an unacknowledged write")
	case <-time.After(10 * time.Millisecond):
	}
	close(release)
	select {
	case live := <-done:
		if live["sentChunks"] != 1 {
			t.Fatal("acknowledged chunk missing")
		}
	case <-time.After(time.Second):
		t.Fatal("stalled after chunk delivery")
	}
	c.Close()
}
