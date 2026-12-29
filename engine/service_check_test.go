package main

import (
	"context"
	"errors"
	"io"
	"net"
	"net/netip"
	"sync/atomic"
	"syscall"
	"testing"
	"time"

	"golang.org/x/net/dns/dnsmessage"
)

type serviceTestPath struct {
	testPath
	open func(context.Context, string, string) (net.Conn, error)
}

func (p *serviceTestPath) Dial(ctx context.Context, proto, address string) (net.Conn, error) {
	return p.open(ctx, proto, address)
}

func serviceFixture(t *testing.T) (*router, *serviceTestPath, serviceRequest) {
	t.Helper()
	r := testRouter(t, profile{Route: guardTwo, Enabled: []string{guardOne, guardTwo}, NoDirect: true})
	req := serviceRequest{Token: guardOne, ID: guardOne, Epoch: r.epoch, Host: "service.example.org", Server: "192.0.2.53", Count: 2, Port: 443}
	path := &serviceTestPath{}
	selected := addTestLink(r, connection{ID: req.ID, Kind: "wg"}, &path.testPath)
	selected.wire = path
	selected.conf.DNS = []string{req.Server}
	addTestLink(r, connection{ID: guardTwo, Kind: "wg"}, &testPath{dial: func(context.Context) (net.Conn, error) {
		t.Error("service check escaped to the profile default")
		return nil, errOffline
	}}).conf.DNS = []string{"192.0.2.54"}
	t.Cleanup(func() { r.stopServiceTest(req.Token) })
	return r, path, req
}

func serviceRows(t *testing.T, r *router, token string, wantDone bool) []serviceSample {
	t.Helper()
	result, err := r.serviceRound(token)
	if err != nil {
		t.Fatal(err)
	}
	round := result.(map[string]any)
	if round["done"] != wantDone {
		t.Fatalf("expected done=%t, got %+v", wantDone, round)
	}
	return round["results"].([]serviceSample)
}

func TestServiceRoundsPinBothFamiliesAndKeepRefusals(t *testing.T) {
	r, path, req := serviceFixture(t)
	v4 := netip.MustParseAddr("93.184.216.34")
	v6 := netip.MustParseAddr("2606:4700:4700::1111")
	var queries, dials4, dials6 atomic.Int32
	both := make(chan struct{})
	path.open = func(_ context.Context, proto, address string) (net.Conn, error) {
		switch proto + " " + address {
		case "udp 192.0.2.53:53":
			return dnsPeer(proto, func(wire []byte) []byte {
				var q dnsmessage.Message
				if q.Unpack(wire) != nil || len(q.Questions) != 1 || hostname(q.Questions[0].Name.String()) != req.Host {
					t.Error("unexpected service question")
					return nil
				}
				// Neither family should have to wait for the other's DNS reply.
				if queries.Add(1) == 2 {
					close(both)
				}
				select {
				case <-both:
					return addressAnswer(q, []netip.Addr{v4, v6})
				case <-time.After(2 * time.Second):
					t.Error("second query never arrived")
					return nil
				}
			}), nil
		case "tcp 93.184.216.34:443":
			dials4.Add(1)
			return nil, syscall.ECONNREFUSED
		case "tcp [2606:4700:4700::1111]:443":
			dials6.Add(1)
			c, peer := net.Pipe()
			peer.Close()
			return c, nil
		default:
			t.Errorf("unexpected %s destination %s", proto, address)
			return nil, errOffline
		}
	}
	if err := r.startServiceTest(req); err != nil {
		t.Fatal(err)
	}
	for i := 1; i <= req.Count; i++ {
		rows := serviceRows(t, r, req.Token, i == req.Count)
		if len(rows) != 2 || rows[0].Family != 4 || rows[0].IP != v4.String() || rows[0].Failure != "Connection refused" ||
			rows[1].Family != 6 || rows[1].IP != v6.String() || rows[1].Failure != "" {
			t.Fatalf("wrong family results: %+v", rows)
		}
		for _, row := range rows {
			if row.Issue != "" || row.ElapsedUs <= 0 || row.DNSUs <= 0 {
				t.Fatalf("missing measurement: %+v", row)
			}
		}
	}
	if _, err := r.serviceRound(req.Token); err == nil {
		t.Fatal("completed run accepted another round")
	}
	if queries.Load() != 2 || dials4.Load() != 2 || dials6.Load() != 2 {
		t.Fatalf("queries=%d IPv4 attempts=%d IPv6 attempts=%d", queries.Load(), dials4.Load(), dials6.Load())
	}
	if q := r.links[req.ID].quality.snapshot(time.Now()); q != nil && q.Attempts > 0 {
		t.Fatalf("active probes affected automatic selection: %+v", q)
	}
}

func TestServiceChecksSavedPathEachRoundWithoutFallback(t *testing.T) {
	v := twoPathDevice()
	r, lan, tail := pathRouter(t, profile{Route: "direct"})
	defer lan.Close()
	defer tail.Close()
	req := serviceRequest{Token: guardOne, Epoch: r.epoch, Host: v.Hostname, DeviceID: v.ID, ID: "lan", Port: 8096, Count: 5}
	if err := r.startServiceTest(req); err != nil {
		t.Fatal(err)
	}
	first := serviceRows(t, r, req.Token, false)[0]
	if first.IP != v.IP.String() || first.Issue != "" || first.Failure != "" || first.DNSUs != 0 || len(lan.servers) != 1 {
		t.Fatalf("unexpected saved LAN path: %+v", first)
	}
	lan.servers[0].SetReadDeadline(time.Now().Add(time.Second))
	if n, err := lan.servers[0].Read(make([]byte, 1)); n != 0 || err != io.EOF {
		t.Fatalf("wanted immediate EOF without application data, got %d bytes, %v", n, err)
	}
	r.conf.Env.SSID = "Different network"
	last := serviceRows(t, r, req.Token, true)[0]
	if last.Issue == "" || last.ElapsedUs != 0 || len(lan.destinations) != 1 || len(tail.destinations) != 0 {
		t.Fatalf("switched paths or tested an ineligible one: %+v", last)
	}
	req.ID, req.Host, req.Count = v.Paths[0].Route, v.Virtual.String(), 1
	if err := r.startServiceTest(req); err != nil {
		t.Fatal(err)
	}
	remote := serviceRows(t, r, req.Token, true)[0]
	if remote.IP != v.Paths[0].IP.String() || remote.ElapsedUs == 0 || len(tail.destinations) != 1 {
		t.Fatalf("explicit Tailscale check missed the saved endpoint: %+v", remote)
	}
}

func TestServiceMagicDNSCannotFollowAReassignedName(t *testing.T) {
	r, home, _ := lookupMapFixture(t)
	home.status = isolationMap("home")
	var attempts atomic.Int32
	home.dial = func(context.Context) (net.Conn, error) {
		attempts.Add(1)
		return nil, syscall.ECONNREFUSED
	}
	req := serviceRequest{Token: guardTwo, Epoch: r.epoch, ID: "home", Host: "nas", Server: peerDirectory, Port: 443, Count: 3, Family: 6}
	if err := r.startServiceTest(req); err != nil {
		t.Fatal(err)
	}
	first := serviceRows(t, r, req.Token, false)[0]
	if first.IP != home.status.Peers[0].IPs[1] || first.Failure != "Connection refused" {
		t.Fatalf("unexpected peer: %+v", first)
	}
	home.status.Peers[0].IPs[1] = "fd7a:115c:a1e0::42"
	if last := serviceRows(t, r, req.Token, true)[0]; last.Issue == "" || attempts.Load() != 1 {
		t.Fatalf("tested a changed peer mapping: %+v", last)
	}
}

func TestServiceRejectsMixedPrivateDNSBeforeAnyTCP(t *testing.T) {
	r, path, req := serviceFixture(t)
	req.Family = 4
	path.open = func(_ context.Context, proto, address string) (net.Conn, error) {
		if proto != "udp" || address != "192.0.2.53:53" {
			t.Errorf("unexpected dial %s %s", proto, address)
			return nil, errOffline
		}
		return dnsPeer(proto, func(wire []byte) []byte {
			var q dnsmessage.Message
			if q.Unpack(wire) != nil {
				return nil
			}
			return addressAnswer(q, []netip.Addr{netip.MustParseAddr("93.184.216.34"), netip.MustParseAddr("10.23.0.8")})
		}), nil
	}
	if err := r.startServiceTest(req); err != nil {
		t.Fatal(err)
	}
	rows := serviceRows(t, r, req.Token, true)
	if len(rows) != 1 || rows[0].IP != "93.184.216.34" || rows[0].Issue == "" || rows[0].ElapsedUs != 0 {
		t.Fatalf("expected the entire mixed answer to be rejected before connecting: %+v", rows)
	}
}

func TestServiceStopCancelsBusyRound(t *testing.T) {
	r, path, req := serviceFixture(t)
	req.Host, req.Server = "192.0.2.8", ""
	started := make(chan struct{})
	path.open = func(ctx context.Context, _, _ string) (net.Conn, error) {
		close(started)
		<-ctx.Done()
		return nil, ctx.Err()
	}
	if err := r.startServiceTest(req); err != nil {
		t.Fatal(err)
	}
	finished := make(chan error, 1)
	go func() {
		_, err := r.serviceRound(req.Token)
		finished <- err
	}()
	select {
	case <-started:
	case err := <-finished:
		t.Fatalf("round ended before dialing: %v", err)
	case <-time.After(2 * time.Second):
		t.Fatal("round never started")
	}
	if err := r.startServiceTest(req); err == nil {
		t.Fatal("duplicate token replaced an active run")
	}
	if _, err := r.serviceRound(req.Token); !errors.Is(err, errOffline) {
		t.Fatalf("overlapping round was not rejected: %v", err)
	}
	r.stopServiceTest(req.Token)
	select {
	case err := <-finished:
		if !errors.Is(err, errLookupChanged) {
			t.Fatalf("canceled round published results: %v", err)
		}
	case <-time.After(2 * time.Second):
		t.Fatal("cancel did not interrupt the TCP attempt")
	}
	if _, err := r.serviceRound(req.Token); err == nil {
		t.Fatal("stopped run continued")
	}
}

func TestServiceRejectsStaleAndUnlistedChoices(t *testing.T) {
	r, _, req := serviceFixture(t)
	for name, change := range map[string]func(*serviceRequest){
		"stale session":            func(q *serviceRequest) { q.Epoch++ },
		"another route's resolver": func(q *serviceRequest) { q.Server = "192.0.2.54" },
		"direct when disabled":     func(q *serviceRequest) { q.ID, q.Server, q.Host = "direct", "", "192.0.2.8" },
		"IPv6 for IPv4 literal":    func(q *serviceRequest) { q.Family, q.Server, q.Host = 6, "", "192.0.2.8" },
		"oversized run":            func(q *serviceRequest) { q.Count = 61 },
		"wrapped port":             func(q *serviceRequest) { q.Port = 65537 },
	} {
		modified := req
		change(&modified)
		if err := r.startServiceTest(modified); err == nil {
			r.stopServiceTest(modified.Token)
			t.Errorf("accepted %s", name)
		}
	}
}
