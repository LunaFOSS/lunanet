package main

import (
	"bufio"
	"errors"
	"io"
	"os"
	"sync"
	"sync/atomic"
	"time"
)

// A separate, user-selected file receives all app-side IP packets. A slow
// provider must never stall the VPN or a stop request.
type liveTrace struct {
	frames                 chan []byte
	written, dropped, size atomic.Int64
	failed, done           atomic.Bool
}

var live struct {
	sync.Mutex
	current   *liveTrace
	accepting bool
}

func startPacketFile(file io.WriteCloser) error {
	live.Lock()
	defer live.Unlock()
	if live.current != nil && !live.current.done.Load() {
		return errors.New("A capture file is still open.")
	}
	trace := &liveTrace{frames: make(chan []byte, 1024)}
	live.current, live.accepting = trace, true
	go trace.write(file)
	return nil
}

func tapLivePacket(frame []byte, now time.Time) {
	live.Lock()
	defer live.Unlock()
	if !live.accepting || len(frame) == 0 || len(frame) > 65535 {
		return
	}
	t := live.current
	if len(t.frames) == cap(t.frames) {
		t.dropped.Add(1)
		return
	}
	h := packetRecordHeader(now, len(frame))
	buf := make([]byte, len(h)+len(frame))
	copy(buf, h[:])
	copy(buf[len(h):], frame)
	t.frames <- buf
}

func stopPacketFile() {
	live.Lock()
	defer live.Unlock()
	if live.accepting {
		live.accepting = false
		close(live.current.frames)
	}
}

func (t *liveTrace) write(file io.WriteCloser) {
	w := bufio.NewWriterSize(file, 128<<10)
	defer func() {
		stopPacketFile()
		if w.Flush() != nil {
			t.failed.Store(true)
		}
		if file.Close() != nil {
			t.failed.Store(true)
		}
		for range t.frames {
		}
		t.done.Store(true)
	}()
	if _, err := w.Write(rawPCAPHeader()); err != nil {
		t.failed.Store(true)
		return
	}
	timer := time.NewTicker(time.Second)
	defer timer.Stop()
	for {
		select {
		case frame, ok := <-t.frames:
			if !ok {
				return
			}
			if _, err := w.Write(frame); err != nil {
				t.failed.Store(true)
				return
			}
			t.written.Add(1)
			t.size.Add(int64(len(frame)))
		case <-timer.C:
			if w.Flush() != nil {
				t.failed.Store(true)
				return
			}
		}
	}
}

func packetFileStatus() map[string]any {
	live.Lock()
	defer live.Unlock()
	t := live.current
	if t == nil {
		return nil
	}
	return map[string]any{"recording": live.accepting, "done": t.done.Load(), "failed": t.failed.Load(),
		"packets": t.written.Load(), "dropped": t.dropped.Load(), "size": t.size.Load() + 24}
}

// JNI transfers ownership of fd. Close it here on every failure.
func (r *router) beginPacketFile(fd int) error {
	if fd < 0 {
		return errors.New("Choose a file first.")
	}
	f := os.NewFile(uintptr(fd), "capture")
	if r.stack == nil {
		f.Close()
		return errors.New("Start Luna Net before recording.")
	}
	if err := startPacketFile(f); err != nil {
		f.Close()
		return err
	}
	return nil
}
