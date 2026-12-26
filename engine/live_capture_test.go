package main

import (
	"bytes"
	"encoding/binary"
	"io"
	"os"
	"sync"
	"testing"
	"testing/synctest"
	"time"

	"golang.org/x/sys/unix"
)

type testCaptureFile struct {
	bytes.Buffer
	gate               <-chan struct{}
	writeErr, closeErr error
	closes             int
}

func (f *testCaptureFile) Write(p []byte) (int, error) {
	if f.gate != nil {
		<-f.gate
	}
	if f.writeErr != nil {
		return 0, f.writeErr
	}
	return f.Buffer.Write(p)
}

func (f *testCaptureFile) Close() error {
	f.closes++
	return f.closeErr
}

// Drive both the writer and its periodic flush with a deterministic clock.
func runCaptureTest(t *testing.T, test func(*testing.T)) {
	t.Helper()
	synctest.Test(t, func(t *testing.T) {
		defer func() {
			stopPacketFile()
			synctest.Wait()
			live.Lock()
			live.current = nil
			live.Unlock()
		}()
		test(t)
	})
}

func TestLiveCaptureContentsAndStop(t *testing.T) {
	runCaptureTest(t, func(t *testing.T) {
		f := new(testCaptureFile)
		if err := startPacketFile(f); err != nil {
			t.Fatal(err)
		}
		if err := startPacketFile(new(testCaptureFile)); err == nil {
			t.Fatal("replaced an active recording")
		}
		now := time.Unix(1234567890, 123456789)
		first := ipv4Frame(source, target, "tcp", 2, nil)
		reply := ipv4Frame(target, source, "tcp", 0x12, nil)
		scratch := bytes.Clone(first)
		tapLivePacket(nil, now)
		tapLivePacket(make([]byte, 65536), now)
		tapLivePacket(scratch, now)
		clear(scratch)
		synctest.Wait()
		time.Sleep(time.Second)
		synctest.Wait()
		if state := packetFileStatus(); state["recording"] != true || state["done"] != false || f.Len() != 24+16+len(first) {
			t.Fatalf("periodic flush failed: %v, %d bytes", state, f.Len())
		}
		tapLivePacket(reply, now.Add(time.Millisecond))
		stopPacketFile()
		stopPacketFile()
		tapLivePacket(reply, now)
		synctest.Wait()
		state := packetFileStatus()
		if state["recording"] != false || state["failed"] != false || state["done"] != true ||
			state["packets"] != int64(2) || state["dropped"] != int64(0) || state["size"] != int64(f.Len()) || f.closes != 1 {
			t.Fatalf("incorrect final status: %v, %d closes", state, f.closes)
		}
		checkPackets(t, map[string]any{"hasPackets": true, "pcap": f.Bytes()}, first, reply)
		if binary.LittleEndian.Uint32(f.Bytes()[24:]) != 1234567890 || binary.LittleEndian.Uint32(f.Bytes()[28:]) != 123456 {
			t.Fatal("incorrect timestamp or precision")
		}
	})
}

func TestLiveCaptureSlowWriterDropsAndDrains(t *testing.T) {
	runCaptureTest(t, func(t *testing.T) {
		gate := make(chan struct{})
		release := sync.OnceFunc(func() { close(gate) })
		defer release()
		f := &testCaptureFile{gate: gate}
		if err := startPacketFile(f); err != nil {
			t.Fatal(err)
		}
		frame := ipv4Frame(source, target, "tcp", 2, nil)
		tapLivePacket(frame, time.Now())
		synctest.Wait()
		time.Sleep(time.Second)
		synctest.Wait() // provider now blocked in Write
		capacity := cap(live.current.frames)
		for range capacity + 3 {
			tapLivePacket(frame, time.Now())
		}
		stopPacketFile()
		if state := packetFileStatus(); state["recording"] != false || state["done"] != false || state["dropped"] != int64(3) {
			t.Fatalf("stop should return while draining: %v", state)
		}
		if err := startPacketFile(new(testCaptureFile)); err == nil {
			t.Fatal("allowed a new session while draining the previous one")
		}
		release()
		synctest.Wait()
		state := packetFileStatus()
		if state["done"] != true || state["failed"] != false || state["packets"] != int64(capacity+1) ||
			state["dropped"] != int64(3) || f.Len() != 24+(capacity+1)*(16+len(frame)) {
			t.Fatalf("queued records were lost: %v, %d bytes", state, f.Len())
		}
	})
}

func TestLiveCaptureFileErrorsStopAndAllowRestart(t *testing.T) {
	runCaptureTest(t, func(t *testing.T) {
		for _, f := range []*testCaptureFile{{writeErr: io.ErrClosedPipe}, {closeErr: io.ErrClosedPipe}} {
			if err := startPacketFile(f); err != nil {
				t.Fatal(err)
			}
			tapLivePacket(ipv4Frame(source, target, "udp", 0, nil), time.Now())
			synctest.Wait()
			if f.writeErr != nil {
				time.Sleep(time.Second) // a failed flush must stop capture on its own
			} else {
				stopPacketFile()
			}
			synctest.Wait()
			state := packetFileStatus()
			if state["failed"] != true || state["recording"] != false || state["done"] != true || f.closes != 1 {
				t.Fatalf("file error lost: %v, %d closes", state, f.closes)
			}
		}
		f := new(testCaptureFile)
		if err := startPacketFile(f); err != nil {
			t.Fatal(err)
		}
		stopPacketFile()
		synctest.Wait()
		if state := packetFileStatus(); state["failed"] != false || state["packets"] != int64(0) || f.Len() != 24 {
			t.Fatalf("fresh capture inherited old state: %v", state)
		}
	})
}

func TestLiveCaptureRejectsMissingVPNAndClosesDescriptor(t *testing.T) {
	var r router
	if err := r.beginPacketFile(-1); err == nil {
		t.Fatal("accepted invalid descriptor")
	}
	file, err := os.CreateTemp(t.TempDir(), "test-*.pcap")
	if err != nil {
		t.Fatal(err)
	}
	defer file.Close()
	fd, err := unix.Dup(int(file.Fd()))
	if err != nil {
		t.Fatal(err)
	}
	if err := r.beginPacketFile(fd); err == nil {
		t.Fatal("accepted capture with VPN stopped")
	}
	if err := unix.Fstat(fd, new(unix.Stat_t)); err != unix.EBADF {
		t.Fatalf("capture descriptor leaked: %v", err)
	}
}
