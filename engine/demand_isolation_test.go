package main

import (
	"net/netip"
	"testing"
	"time"

	"golang.org/x/net/dns/dnsmessage"
)

func TestOnDemandWireGuardFollowsAppDNSAndPreservesStreams(t *testing.T) {
	primary, _ := isolatedProvider(t, guardOne, 1)
	media, _ := isolatedProvider(t, guardTwo, 2)
	player := netip.AddrPortFrom(source.Addr(), source.Port()+1)
	r := &router{host: func(in, out any) error {
		if o, ok := out.(*owner); ok {
			o.App = "example.browser"
			if in.(map[string]any)["sport"] == player.Port() {
				o.App = "example.media"
			}
		}
		return nil
	}}
	t.Cleanup(func() { r.stop() })
	setup := func(demand bool) settings {
		// The fixed default also has a saved timer from its previous use.
		timers := map[string]int{primary.ID: 5}
		if demand {
			timers[media.ID] = 5
		}
		return settings{Connections: []connection{primary, media}, Profile: profile{
			Route: primary.ID, DNS: "route", NoDirect: true,
			Enabled: []string{primary.ID, media.ID}, OnDemand: timers,
			Rules: []rule{
				{Enabled: true, Name: "Media", Apps: "example.media", Route: media.ID},
				{Enabled: true, Name: "Block file shares", Ports: "445", Route: "block"},
			},
		}}
	}
	if err := r.configure(setup(true), -1); err != nil {
		t.Fatal(err)
	}
	main, extra := r.links[primary.ID], r.links[media.ID]
	main.mu.RLock()
	ready := main.life.ready
	main.mu.RUnlock()
	select {
	case <-ready:
	case <-time.After(5 * time.Second):
		t.Fatal("fixed default did not start without traffic")
	}
	if main.status().Demand != nil {
		t.Fatal("fixed default inherited an idle timeout")
	}
	browser := markerStream(t, r, source, providerService)
	checkMarker(t, browser, 1)

	p := packet{owner: owner{App: "example.media"}, IP: providerService.Addr(), Protocol: "tcp", Port: 443}
	trace, err := r.trace(setup(true), p, failureScenario{})
	if out, ok := trace["outcome"].(simulatedOutcome); err != nil || !ok || out.Route != media.ID {
		t.Fatalf("preview missed the sleeping VPN: %v, %v", trace["outcome"], err)
	}
	if c, err := r.dial(t.Context(), "tcp", player, netip.AddrPortFrom(p.IP, 445)); err == nil {
		c.Close()
		t.Fatal("blocked traffic was forwarded")
	}
	if h := extra.status(); h.State != "Sleeping" || h.Demand == nil || len(h.Demand.History) != 0 {
		t.Fatalf("unrelated traffic, preview or blocked connection woke the VPN: %+v", h)
	}

	query := sendTestDNS(t, r, player, "host.example.test")
	wire, err := readFrame(query, false)
	query.Close()
	if err != nil {
		t.Fatal(err)
	}
	reply := parseDNS(t, wire)
	if reply.RCode != dnsmessage.RCodeSuccess || len(reply.Answers) != 1 {
		t.Fatalf("expected one DNS answer, got %v", reply)
	}
	if a, ok := reply.Answers[0].Body.(*dnsmessage.AResource); !ok || a.A != [4]byte{192, 0, 2, 2} {
		t.Fatal("DNS did not reach the media VPN's resolver")
	}
	if d := extra.status().Demand; d == nil || d.IdleUntil == 0 || len(d.History) != 1 || d.History[0].Reason != "dns:example.media" {
		t.Fatalf("DNS did not wake and release the selected VPN: %+v", d)
	}
	stream := markerStream(t, r, player, providerService)
	checkMarker(t, stream, 2)
	for _, demand := range []bool{false, true} {
		if err := r.configure(setup(demand), -1); err != nil {
			t.Fatal(err)
		}
		checkMarker(t, browser, 1)
		checkMarker(t, stream, 2)
		if d := extra.status().Demand; (d != nil) != demand || d != nil && (d.Users != 1 || d.IdleUntil != 0) {
			t.Fatalf("changing startup mode lost the active connection: %+v", d)
		}
	}
}
