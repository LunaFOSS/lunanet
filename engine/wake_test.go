package main

import (
	"bytes"
	"context"
	"io"
	"net"
	"net/netip"
	"testing"

	"lunanet/tailnet"
)

func TestLocalWakeAndDiscoveryRespectBothPolicies(t *testing.T) {
	r := &router{}
	v := labDevices()[0]
	v.Route = "lan"
	v.Wake = &wakeConfig{Local: true, MAC: "02:00:00:00:00:01"}
	q := wakeRequest{Device: v, Broadcast: netip.MustParseAddr("192.168.1.255")}
	result, err := r.prepareWake(&profile{}, q)
	if err != nil || len(result.Packet) != 102 {
		t.Fatalf("invalid local packet: %v", err)
	}
	if !r.discoveryAllowed(&profile{}) || r.discoveryAllowed(&profile{NoDirect: true}) {
		t.Fatal("local discovery ignored direct restriction")
	}
	if _, err := r.prepareWake(&profile{NoDirect: true}, q); err == nil {
		t.Fatal("local wake bypassed noDirect")
	}
	blocked := func(ip string) profile {
		return profile{Protections: []protection{{Enabled: true, ID: guardTwo, Name: "Test", Requirement: "block", IPs: ip}}}
	}
	for _, ip := range []string{v.IP.String(), v.Virtual.String(), q.Broadcast.String()} {
		pr := blocked(ip)
		if _, err := r.prepareWake(&pr, q); err == nil {
			t.Fatalf("ignored block on %s", ip)
		}
	}
	for _, ip := range []string{"224.0.0.251", "ff02::fb"} {
		pr := blocked(ip)
		if r.discoveryAllowed(&pr) {
			t.Fatalf("ignored discovery block on %s", ip)
		}
	}
	active := testRouter(t, profile{Route: "block", NoDirect: true})
	if active.discoveryAllowed(&profile{}) {
		t.Fatal("discovery bypassed running profile")
	}
	if _, err := active.prepareWake(&profile{}, q); err == nil {
		t.Fatal("wake bypassed running profile")
	}
}

func TestRelayWakePinsNetworkDeviceAndPeer(t *testing.T) {
	v := labDevices()[0]
	v.Wake = &wakeConfig{MAC: "02:00:00:00:00:01", Route: guardOne, Peer: "relay1", IP: "100.64.0.45", Port: 40009}
	q := wakeRequest{Device: v, Remote: true}
	r := testRouter(t, profile{Route: "block", Enabled: []string{guardOne}, NoDirect: true, Devices: []savedDevice{v}})
	peer := tailnet.Peer{ID: "relay1", Name: "relay.example", IPs: []string{v.Wake.IP}, Online: true}
	path := &serviceTestPath{testPath: testPath{status: tailnet.Status{State: "Running", Peers: []tailnet.Peer{peer}}}}
	link := addTestLink(r, connection{ID: guardOne, Kind: "tail"}, &path.testPath)
	link.node = path
	var dials int
	received := make(chan []byte, 1)
	path.open = func(_ context.Context, proto, address string) (net.Conn, error) {
		dials++
		if proto != "udp" || address != "100.64.0.45:40009" {
			t.Fatalf("unexpected relay target %s %s", proto, address)
		}
		a, b := net.Pipe()
		go func() { defer b.Close(); wire, _ := io.ReadAll(b); received <- wire }()
		return a, nil
	}
	plan, err := r.prepareWake(&profile{}, q)
	if err != nil || dials != 0 {
		t.Fatalf("preview failed: %v", err)
	}
	if err := r.wakeRelay(q, plan.Epoch); err != nil {
		t.Fatal(err)
	}
	want := append(bytes.Repeat([]byte{255}, 6), bytes.Repeat([]byte{2, 0, 0, 0, 0, 1}, 16)...)
	if got := <-received; !bytes.Equal(got, want) {
		t.Fatal("unexpected payload")
	}
	if err := r.wakeRelay(q, plan.Epoch+1); err == nil {
		t.Fatal("accepted stale menu")
	}
	altered := *v.Wake
	altered.Port++
	q.Device.Wake = &altered
	if err := r.wakeRelay(q, plan.Epoch); err == nil {
		t.Fatal("accepted unapproved port")
	}
	q.Device.Wake = v.Wake
	for _, change := range []func(*tailnet.Peer){
		func(p *tailnet.Peer) { p.ID = "reassigned" },
		func(p *tailnet.Peer) { p.IPs = nil; p.Routes = []string{"100.64.0.45/32"} },
		func(p *tailnet.Peer) { p.Online = false },
		func(p *tailnet.Peer) { p.Expired = true },
	} {
		copy := peer
		change(&copy)
		path.status.Peers = []tailnet.Peer{copy}
		if err := r.wakeRelay(q, plan.Epoch); err == nil {
			t.Fatal("unavailable peer was accepted")
		}
	}
	path.status.Peers = []tailnet.Peer{peer}
	r.conf.Profile.Protections = []protection{{ID: guardTwo, Name: "Block", Enabled: true, IPs: v.Wake.IP, Requirement: "block"}}
	if err := r.conf.Profile.compileProtections(); err != nil {
		t.Fatal(err)
	}
	if err := r.wakeRelay(q, plan.Epoch); err == nil || dials != 1 {
		t.Fatal("relay escaped global protection")
	}
}
