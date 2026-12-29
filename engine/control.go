package main

import (
	"encoding/json"
	"errors"
	"os"
	"sync"
	"time"

	"lunanet/wg"
)

// JNI serializes configuration and event delivery. A lookup or download
// holds a session reference instead, so a slow server can never delay Stop.
var control sync.Mutex

func call(data []byte, fd int) (any, error) {
	if fd >= 0 {
		defer func() {
			if fd >= 0 {
				_ = os.NewFile(uintptr(fd), "vpn").Close()
			}
		}()
	}
	var req struct {
		previewOptions
		replaySetup
		Preview        previewOptions
		Op, Text       string
		Action         string
		Seconds        int
		Scope          *accessScope
		ID, URL, Token string
		Record, Server string
		Custom         bool
		Version        string
		Epoch          uint64
		Cache          dnsCacheFilter
		Check          connectivityRequest
		Service        serviceRequest
		Website        websiteRequest
		Wake           wakeRequest
		Settings       settings
		Packet         packet
		Rows           []replayRow
		Details        bool
		Block          []byte
		Start          int
		Last           bool
	}
	if json.Unmarshal(data, &req) != nil {
		return nil, errors.New("Invalid request")
	}
	r := runtimeRouter
	switch req.Op {
	case "requests":
		return r.approvals.requests(), nil
	case "revoke":
		if err := r.revoke(req.ID); err != nil {
			return nil, err
		}
		return map[string]bool{"ok": true}, nil
	case "respond":
		if err := r.respond(req.ID, req.Action, req.Seconds, req.Scope); err != nil {
			return nil, err
		}
		return map[string]bool{"ok": true}, nil
	case "interfaceStatus":
		r.mu.RLock()
		defer r.mu.RUnlock()
		return map[string]any{"interrupted": r.interrupted()}, nil
	case "lookupOptions":
		return r.lookupOptions(req.Text, req.Custom), nil
	case "dnsCache":
		return r.dnsCache(req.Epoch, nil)
	case "clearDnsCache":
		return r.dnsCache(req.Epoch, &req.Cache)
	case "domainCatalog":
		return map[string]string{"text": catalogText}, nil
	case "domainInfo":
		return domainInfo(req.Text, req.Settings.Profile.Lists)
	case "lookupDNS":
		return r.lookupDNS(req.ID, req.Text, req.Record, req.Server, req.Epoch, req.Custom, req.Token)
	case "cancelLookup":
		dnsChecks.cancel(req.ID)
		return nil, nil
	case "websiteOptions":
		return r.websiteOptions(req.Website.URL), nil
	case "discoveryAllowed":
		return map[string]bool{"allowed": r.discoveryAllowed(&req.Settings.Profile)}, nil
	case "wakeOptions":
		return r.prepareWake(&req.Settings.Profile, req.Wake)
	case "wakeRelay":
		return nil, r.wakeRelay(req.Wake, req.Epoch)
	case "checkWebsite":
		return r.checkWebsite(req.Website)
	case "cancelWebsite":
		websiteChecks.cancel(req.ID)
		return nil, nil
	case "registration":
		menu := r.lookupOptions(req.Text, false)
		if menu.Registration == "" || menu.Epoch != req.Epoch {
			return nil, errors.New("Registration is unavailable for this target or the network changed.")
		}
		return r.registration(req.ID, req.Text, req.Epoch)
	case "fetch":
		return r.fetch(req.ID, req.URL)
	case "connectivityOptions":
		return r.connectivityOptions(req.ID)
	case "serviceOptions":
		return r.serviceOptions(req.Service), nil
	case "startServiceTest":
		return nil, r.startServiceTest(req.Service)
	case "serviceRound":
		return r.serviceRound(req.ID)
	case "stopServiceTest":
		r.stopServiceTest(req.ID)
		return nil, nil
	case "checkConnectivity":
		return r.checkConnectivity(req.Check)
	case "cancelConnectivity":
		connectivityChecks.cancel(req.ID)
		return nil, nil
	case "downloadDatabase":
		file := fd
		fd = -1
		return r.downloadDatabase(req.ID, req.Text, req.Record, req.Version, req.Epoch, file)
	case "cancelDatabase":
		cancelDatabase(req.Record)
		return nil, nil
	case "parse":
		c, err := wg.Parse(req.Text)
		if err != nil {
			return nil, errors.New("Invalid or unsupported WireGuard file")
		}
		var allowed []string
		for _, peer := range c.Peers {
			allowed = append(allowed, peer.AllowedIPs...)
		}
		return map[string]any{
			"dns": c.DNS, "addresses": c.Addresses,
			"endpoint": c.Peers[0].Endpoint, "allowed": allowed,
		}, nil
	case "checkWireChain":
		if _, err := req.Settings.prepareClients(); err != nil {
			return nil, err
		}
		return map[string]bool{"ok": true}, nil
	case "validate":
		return nil, req.Settings.Profile.compile()
	case "endPcap":
		stopPacketFile()
		return packetFileStatus(), nil
	case "pcapStatus":
		return packetFileStatus(), nil
	case "capture":
		return r.stats.capture(req.ID), nil
	case "beginCaptureRegex":
		return beginCaptureRegex(req.Text)
	case "captureRegex":
		return searchCaptureRegex(req.ID, req.Block, req.Start, req.Last)
	case "closeCaptureRegex":
		captureRegexes.Delete(req.ID)
		return nil, nil
	case "trace":
		return r.trace(req.Settings, req.Packet, req.Simulation, req.Links...)
	case "beginReplay":
		return beginReplay(req.replaySetup)
	case "replayBatch":
		return replayBatch(req.ID, req.Rows, req.Details)
	case "closeReplay":
		replays.Delete(req.ID)
		return nil, nil
	}

	control.Lock()
	defer control.Unlock()
	switch req.Op {
	case "remembered", "forgetDestination":
		var forget *oldDestination
		if req.Op == "forgetDestination" {
			forget = &oldDestination{req.Record, req.Text}
		}
		items, err := r.oldDestinations(req.ID, forget)
		return map[string]any{"items": items}, err
	case "configure":
		err := r.configureWithPreview(req.Settings, fd, req.Preview)
		if err == nil {
			fd = -1
		}
		return nil, err
	case "stop":
		// A completed TUN write can still be entering the packet journal.
		// Join its observer before closing the live capture queue.
		events := r.stop()
		stopPacketFile()
		return r.eventSnapshot(events, time.Now(), true), nil
	case "beginPcap":
		file := fd
		fd = -1
		return nil, r.beginPacketFile(file)
	case "events":
		return r.eventPage(), nil
	case "preview":
		if err := req.previewOptions.validate(); err != nil {
			return nil, err
		}
		r.stats.setPreview(req.previewOptions)
		return nil, nil
	case "refresh":
		r.stats.recheck(r, false)
		return nil, nil
	case "operatorChanged":
		r.operatorChanged()
		return nil, nil
	case "countryChanged":
		r.countryChanged()
		return nil, nil
	case "poll":
		return r.poll(), nil
	}
	return nil, errors.New("Unknown operation")
}

func request(data []byte, fd int) []byte {
	resp, err := call(data, fd)
	if err != nil {
		resp = map[string]string{"error": err.Error()}
	}
	b, _ := json.Marshal(resp)
	return b
}

func main() {}
