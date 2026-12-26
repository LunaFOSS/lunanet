package main

import (
	"bytes"
	"sync"
)

const (
	inlineLimit = 512 << 10
	streamChunk = 128 << 10
	packetChunk = 256 << 10
)

// Android encrypts each completed chunk on receipt. One worker bounds JNI
// concurrency across all flows. It never needs any router or recorder locks.
// An acknowledgement can complete even while the producer is idle.
type chunkWrite struct {
	id, part string
	index    int
	data     []byte
	packets  int
	done     chan struct{}
}

func newChunkQueue(save func(*chunkWrite) bool) chan *chunkWrite {
	queue := make(chan *chunkWrite, 8)
	go func() {
		for job := range queue {
			if save(job) {
				job.data = nil
			}
			close(job.done)
		}
	}()
	return queue
}

var platformChunks = sync.OnceValue(func() chan *chunkWrite { return newChunkQueue(platformChunk) })

// Keep at most one outstanding write per part. A write is committed before
// queuing the next one or publishing a snapshot. If storage fails, the failed
// chunk becomes the inline tail instead of letting a gap into the capture.
type capturePart struct {
	saved   int
	pending *chunkWrite
	failed  bool
}

func (p *capturePart) settle(tail *[]byte, packets *int) {
	job := p.pending
	if job == nil {
		return
	}
	<-job.done
	p.pending = nil
	if job.data == nil {
		p.saved++
		return
	}
	p.failed = true
	*tail = job.data
	if packets != nil {
		*packets = job.packets
	}
}

func (p *capturePart) spill(b *ledger, id, part string, tail *[]byte, packets *int) bool {
	p.settle(tail, packets)
	if p.failed {
		return false
	}
	job := &chunkWrite{id: id, part: part, index: p.saved, data: *tail, done: make(chan struct{})}
	if packets != nil {
		job.packets = *packets
	}
	queue := b.chunkQueue
	if queue == nil {
		queue = platformChunks()
	}
	queue <- job
	p.pending = job
	*tail = nil
	return true
}

func (p *capturePart) snapshot(out map[string]any, name string, tail *[]byte, packets *int) {
	p.settle(tail, packets)
	if p.saved > 0 {
		out[name] = p.saved
	}
	if p.failed {
		out["captureFailed"] = true
	}
}

type streamPart struct {
	capturePart
	prefix []byte
}

// Only an overflow needs disk chunks. A stream ending exactly on the
// boundary still has one inline tail, like a small capture.
func (e *event) captureStream(data []byte, sent bool) {
	tail, state, transferred, part := &e.received, &e.receivedPart, e.down, "received"
	if sent {
		tail, state, transferred, part = &e.sent, &e.sentPart, e.up, "sent"
	}
	if e.limit <= inlineLimit {
		*tail = e.append(*tail, data)
		return
	}
	left := int64(e.limit) - transferred
	if left <= 0 || state.failed {
		return
	}
	data = data[:min(int64(len(data)), left)]
	for len(data) > 0 {
		if len(*tail) == streamChunk {
			if state.prefix == nil {
				// HTTP parses at most 32 KiB. Keep the original client
				// hello for split TLS records and the reply signature.
				n := 64
				if sent && e.p.Protocol == "tcp" {
					n = 32768
					if isTLSHello(*tail) {
						n = streamChunk
					}
				}
				state.prefix = bytes.Clone((*tail)[:n])
			}
			if !state.spill(e.book, e.id, part, tail, nil) {
				return
			}
		}
		n := min(len(data), streamChunk-len(*tail))
		*tail = appendBounded(*tail, data[:n], streamChunk)
		data = data[n:]
	}
}

func (e *event) streamSnapshot(out map[string]any) {
	e.sentPart.snapshot(out, "sentChunks", &e.sent, nil)
	e.receivedPart.snapshot(out, "receivedChunks", &e.received, nil)
}
