package main

import (
	"bytes"
	"context"
	"encoding/json"
	"io"
	"net"
	"net/netip"
	"slices"
	"testing"
	"time"

	"golang.org/x/net/dns/dnsmessage"
	"golang.org/x/sys/unix"
	"lunanet/tailnet"
)

const previewApp = "org.example.browser"

type previewWire struct {
	net.Conn
	input  bytes.Reader
	output bytes.Buffer
}

func (w *previewWire) Read(p []byte) (int, error)  { return w.input.Read(p) }
func (w *previewWire) Write(p []byte) (int, error) { return w.output.Write(p) }
func (w *previewWire) Close() error                { return nil }

func previewRouter(t *testing.T) *router {
	t.Helper()
	r := new(router)
	fds, err := unix.Socketpair(unix.AF_UNIX, unix.SOCK_STREAM|unix.SOCK_NONBLOCK, 0)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { unix.Close(fds[1]) })
	// Stop the router before closing the peer. A peer EOF during the test
	// would signal an unexpected interface loss to the Android callback.
	previous := runtimeRouter
	runtimeRouter = r
	t.Cleanup(func() { r.stop(); runtimeRouter = previous })
	if _, err := call([]byte(`{"op":"configure","settings":{"profile":{"route":"vpn"}}}`), fds[0]); err != nil {
		t.Fatal(err)
	}
	return r
}

type previewResult struct {
	ID, Status                   string
	HasPayload                   bool
	SentPreview, ReceivedPreview []byte
	Up, Down                     int64
}

type previewResponse struct {
	previewResult
	Events     []previewResult
	MoreEvents bool
	Error      string
}

func queryPreview(t *testing.T, query string) previewResponse {
	t.Helper()
	var data previewResponse
	if err := json.Unmarshal(request([]byte(query), -1), &data); err != nil || data.Error != "" {
		t.Fatalf("engine request %s: %v, %q", query, err, data.Error)
	}
	return data
}

func TestPreviewForwardingAndBridge(t *testing.T) {
	r := previewRouter(t)
	r.host = func(_, out any) error {
		if o, ok := out.(*owner); ok {
			*o = owner{App: previewApp}
		}
		return nil
	}
	sent := bytes.Repeat([]byte{23, 3, 3, 0, 1, 0xff}, 900)
	received := bytes.Repeat([]byte{0x81, 0, 0xa2}, 2000)
	wire := new(previewWire)
	wire.input.Reset(received)
	addTestLink(r, connection{ID: "vpn", Kind: "wg"}, &testPath{
		dial: func(context.Context) (net.Conn, error) { return wire, nil },
	})
	c, err := r.dial(t.Context(), "tcp", source, target)
	if err != nil {
		t.Fatal(err)
	}
	for _, part := range [][]byte{sent[:7], sent[7:]} {
		buf := bytes.Clone(part)
		if n, err := c.Write(buf); err != nil || n != len(part) {
			t.Fatalf("write returned %d, %v", n, err)
		}
		clear(buf)
	}
	active := queryPreview(t, `{"op":"poll"}`).Events[0]
	if !active.HasPayload || len(active.SentPreview) != 0 {
		t.Fatal("active poll did not advertise bytes or sent duplicate bytes")
	}
	capture := `{"op":"capture","id":"` + active.ID + `"}`
	first := queryPreview(t, capture)
	got, err := io.ReadAll(c)
	if err != nil || !bytes.Equal(got, received) || !bytes.Equal(wire.output.Bytes(), sent) {
		t.Fatal("recording altered forwarded bytes")
	}
	clear(got)
	live := queryPreview(t, capture)
	queryPreview(t, `{"op":"preview","limitKiB":64}`)
	c.Close()
	last := queryPreview(t, `{"op":"poll"}`).Events[0]
	if len(first.ReceivedPreview) != 0 || !bytes.Equal(first.SentPreview, sent[:4096]) {
		t.Fatal("earlier snapshot was modified or misattributed")
	}
	for _, row := range []previewResult{live.previewResult, last} {
		if !bytes.Equal(row.SentPreview, sent[:4096]) || !bytes.Equal(row.ReceivedPreview, received[:4096]) {
			t.Fatal("prefix lost or changed by settings update")
		}
	}
	if last.Status != "closed" || last.Up != int64(len(sent)) || last.Down != int64(len(received)) ||
		!last.HasPayload || len(queryPreview(t, capture).SentPreview) != 0 {
		t.Fatal("incorrect counts or native bytes retained for a closed flow")
	}
}

func TestPreviewSizes(t *testing.T) {
	for _, size := range []int{-2, 1 << 31} {
		if (previewOptions{LimitKiB: size}).validate() == nil {
			t.Fatalf("accepted %d KiB", size)
		}
	}
	for _, size := range []int{0, 1, 3, 4, 8, 16, 32, 64, 65} {
		var b ledger
		opts := previewOptions{LimitKiB: size}
		if err := opts.validate(); err != nil {
			t.Fatal(err)
		}
		b.setPreview(opts)
		wire := new(previewWire)
		data := bytes.Repeat([]byte{0xff, 0x81, 0, 0xa2, 0x42}, 14000)
		wire.input.Reset(data)
		c := b.start(packet{Protocol: "udp", Port: 443}, 10, decision{}).track(wire)
		for _, part := range [][]byte{data[:5], data[5:10000], data[10000:]} {
			c.Write(part)
		}
		io.Copy(io.Discard, c)
		c.Close()
		got := b.poll()[0]
		if size == 0 {
			size = 4
		}
		want := data[:size<<10]
		if !bytes.Equal(got["sentPreview"].([]byte), want) || !bytes.Equal(got["receivedPreview"].([]byte), want) {
			t.Fatal("expected a contiguous prefix for both directions")
		}
	}
}

func TestPreviewDNSVisibility(t *testing.T) {
	wire, q := dnsQuery(t, "test.example.org", dnsmessage.TypeAAAA)
	response := answer(q, []tailnet.Peer{{Name: "test.example.org", IPs: []string{"2001:db8::1"}}}, dnsmessage.RCodeSuccess)
	s := testDNS(t, profile{Route: "a"})
	s.open = func(_ context.Context, _ uint64, _, proto string, _ netip.AddrPort) (net.Conn, error) {
		return dnsPeer(proto, func([]byte) []byte { return response }), nil
	}
	p := packet{owner: owner{App: previewApp}, Protocol: "tcp", Port: 53}
	b := &s.r.stats
	if !bytes.Equal(s.resolve(p, 1234, wire), response) {
		t.Fatal("DNS response changed")
	}
	row := b.poll()[0]
	if row["dnsType"] != "AAAA" || row["dnsCode"] != "NOERROR" || !slices.Equal(row["dnsAnswers"].([]string), []string{"2001:db8::1"}) {
		t.Fatal("missing DNS details")
	}
	if !bytes.Equal(row["sentPreview"].([]byte), wire) || !bytes.Equal(row["receivedPreview"].([]byte), response) {
		t.Fatal("DNS preview differs from app-side messages")
	}
	s.r.conf.Profile.Route = "block"
	refusal := s.resolve(p, 1234, wire)
	if row := b.poll()[0]; row["dnsCode"] != "REFUSED" || row["status"] != "blocked" ||
		!bytes.Equal(row["receivedPreview"].([]byte), refusal) {
		t.Fatal("local DNS refusal missing")
	}
}

func TestCaptureAllFlowsAcrossPagesAndStop(t *testing.T) {
	for _, interrupted := range []bool{false, true} {
		name := "drain"
		if interrupted {
			name = "stop during drain"
		}
		t.Run(name, func(t *testing.T) {
			r := previewRouter(t)
			if _, err := call([]byte(`{"op":"configure","settings":{"profile":{"route":"direct"}},"preview":{"limitKiB":64}}`), -1); err != nil {
				t.Fatal(err)
			}
			want := map[string][]byte{}
			var connections []*tracked
			for i := range 65 {
				data := bytes.Repeat([]byte{byte(i + 1)}, 64<<10)
				c := r.stats.start(packet{Protocol: "tcp"}, 10, decision{}).track(new(previewWire))
				c.Write(data)
				want[c.id] = data
				connections = append(connections, c)
			}
			for _, c := range connections[:60] {
				c.Close()
			}
			active := 0
			checked := 0
			check := func(page previewResponse) {
				for _, e := range page.Events {
					if e.Status == "active" {
						if page.MoreEvents || len(e.SentPreview) != 0 || !e.HasPayload {
							t.Fatal("active snapshots must appear only on last page, without duplicating payload")
						}
						active++
						continue
					}
					if !e.HasPayload || e.Status != "closed" || len(want[e.ID]) == 0 || !bytes.Equal(want[e.ID], e.SentPreview) {
						t.Fatal("missing, duplicated, or mismatched closed flow")
					}
					delete(want, e.ID)
					checked++
				}
			}
			page := queryPreview(t, `{"op":"poll"}`)
			if !page.MoreEvents {
				t.Fatal("large payloads were not paged")
			}
			check(page)
			if !interrupted {
				for page.MoreEvents {
					page = queryPreview(t, `{"op":"events"}`)
					check(page)
				}
				if active != 5 || checked != 60 {
					t.Fatalf("active=%d closed=%d", active, checked)
				}
			}
			page = queryPreview(t, `{"op":"stop"}`)
			check(page)
			for page.MoreEvents {
				page = queryPreview(t, `{"op":"events"}`)
				check(page)
			}
			if len(want) != 0 || checked != 65 || interrupted && active != 0 {
				t.Fatal("stop lost completed captures or repeated a stale active set")
			}
			if next := queryPreview(t, `{"op":"events"}`); len(next.Events) != 0 || next.MoreEvents {
				t.Fatal("queued events retained after delivery")
			}
		})
	}
}

func TestBacklogNeverDropsCompletedEventsOrHangsOnStop(t *testing.T) {
	for _, operation := range []string{"poll", "configure", "stop"} {
		t.Run(operation, func(t *testing.T) {
			r := testRouter(t, profile{Route: "block"})
			for range backlog / rowEstimate {
				r.stats.start(packet{}, 10, decision{}).end("blocked")
			}
			if r.stats.drained == nil {
				t.Fatal("failed to saturate queue")
			}
			app, peer := net.Pipe()
			defer peer.Close()
			flow := r.stats.start(packet{}, 10, decision{}).track(app)
			doneRead := make(chan struct{})
			go func() { flow.Read(make([]byte, 10)); close(doneRead) }()

			query, _ := dnsQuery(t, "pending.example.org", dnsmessage.TypeA)
			dns := dnsSession{r: r, ctx: r.session, epoch: r.epoch}
			doneDNS := make(chan struct{})
			go func() { dns.resolve(packet{Protocol: "udp", Port: 53}, 42, query); close(doneDNS) }()
			select {
			case <-doneDNS:
				t.Fatal("new request should wait for storage")
			case <-time.After(10 * time.Millisecond):
			}
			done := make(chan int, 1)
			go func() {
				total := 0
				switch operation {
				case "poll":
					total = len(r.stats.poll())
				case "configure":
					if err := r.configure(settings{Profile: profile{Route: "block"}}, -1); err != nil {
						t.Error(err)
					}
				}
				total += len(r.stop())
				done <- total
			}()
			select {
			case n := <-done:
				if n < backlog/rowEstimate+1 {
					t.Fatalf("lost completed records: %d", n)
				}
			case <-time.After(2 * time.Second):
				t.Fatal("stop blocked by saturated queue")
			}
			for _, wait := range []chan struct{}{doneDNS, doneRead} {
				select {
				case <-wait:
				case <-time.After(time.Second):
					t.Fatal("pending operation missed cancellation")
				}
			}
		})
	}
}
