package flow

import (
	"context"
	"io"
	"net"
	"sync"
	"time"
)

func relay(ctx context.Context, local, remote net.Conn, stream bool, initial [][]byte) {
	idle, size := 75*time.Second, 65535
	if stream {
		idle, size = 15*time.Minute, 16*1024
	} else if c, ok := remote.(interface{ IdleTimeout() time.Duration }); ok {
		// An interactive DNS decision may outlast ordinary UDP inactivity.
		idle = max(idle, c.IdleTimeout())
	}
	closeBoth := sync.OnceFunc(func() {
		local.Close()
		remote.Close()
	})
	defer context.AfterFunc(ctx, closeBoth)()
	defer closeBoth()
	timer := time.AfterFunc(idle, closeBoth)
	defer timer.Stop()
	if paced, ok := remote.(interface{ SetTransferProgress(func()) }); ok {
		paced.SetTransferProgress(func() { timer.Reset(idle) })
	}

	copyTo := func(dst, src net.Conn) {
		b := make([]byte, size)
		for {
			n, readErr := src.Read(b)
			if n > 0 || (!stream && readErr == nil) {
				timer.Reset(idle)
				if sent, err := dst.Write(b[:n]); err != nil || sent != n {
					closeBoth()
					return
				}
			}
			if readErr != nil {
				if wc, ok := dst.(interface{ CloseWrite() error }); stream && ok && readErr == io.EOF && wc.CloseWrite() == nil {
					timer.Reset(30 * time.Second)
					return
				}
				closeBoth()
				return
			}
		}
	}
	var send sync.WaitGroup
	send.Go(func() {
		for _, b := range initial {
			if ctx.Err() != nil {
				closeBoth()
				return
			}
			if stream && len(b) == 0 {
				continue
			}
			if n, err := remote.Write(b); err != nil || n != len(b) {
				closeBoth()
				return
			}
			timer.Reset(idle)
		}
		clear(initial)
		initial = nil
		copyTo(remote, local)
	})
	copyTo(local, remote)
	send.Wait()
}
