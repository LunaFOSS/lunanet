package main

import (
	"errors"
	"net/netip"
	"time"
)

type dnsCacheFilter struct {
	Scope, Name, App string
	Through, Entry   uint64
}

func (f dnsCacheFilter) valid() bool {
	switch f.Scope {
	case "all", "shared":
		return true
	case "name":
		return f.Name != ""
	case "app":
		return f.App != ""
	case "entry":
		return f.Entry != 0
	}
	return false
}

func (f dnsCacheFilter) matches(row dnsCacheRow) bool {
	// Even for a bulk clear, keep replies that arrived after the user
	// reviewed the snapshot, including replacements at the same app and IP.
	if row.Entry > f.Through {
		return false
	}
	switch f.Scope {
	case "entry":
		return row.Entry == f.Entry
	case "shared":
		return row.App == ""
	case "app":
		return row.App == f.App
	case "name":
		return row.Name == f.Name
	}
	return f.Scope == "all"
}

type dnsCacheRow struct {
	Entry                         uint64
	App                           string
	IP                            netip.Addr
	Name                          string
	Multiple                      bool
	Lookup                        string
	ReplyMs, NameExpires, Expires int64
	TTL                           uint32
}

type dnsCacheView struct {
	Running, Isolated bool
	Profile           string
	Epoch, Through    uint64
	Removed           int
	Entries           []dnsCacheRow
}

func (r *router) dnsCache(epoch uint64, clear *dnsCacheFilter) (dnsCacheView, error) {
	r.mu.RLock()
	defer r.mu.RUnlock()
	running := r.session != nil && r.session.Err() == nil && !r.interrupted()
	if clear != nil {
		if !running || epoch != r.epoch {
			return dnsCacheView{}, errors.New("The network or profile changed. Refresh the DNS cache and try again.")
		}
		if !clear.valid() {
			return dnsCacheView{}, errors.New("Choose which DNS entries to clear.")
		}
	}
	if !running {
		return dnsCacheView{}, nil
	}
	a := &r.cache
	a.mu.Lock()
	defer a.mu.Unlock()
	now := time.Now()
	view := dnsCacheView{Running: true, Isolated: a.isolate, Profile: r.conf.Profile.ID,
		Epoch: r.epoch, Through: a.sequence, Entries: make([]dnsCacheRow, 0, len(a.table))}
	for k, v := range a.table {
		if !now.Before(v.expires) {
			delete(a.table, k)
			continue
		}
		row := dnsCacheRow{Entry: v.sequence, App: k.app, IP: k.ip, Name: v.domain, Multiple: v.domain == "",
			Lookup: v.id, ReplyMs: v.replyMs, TTL: v.ttl, Expires: v.expires.UnixMilli(), NameExpires: v.expires.UnixMilli()}
		if row.Multiple {
			// Keep the conflict marker until every competing answer has expired.
			// The latest answer can have a shorter lifetime than that marker.
			row.NameExpires = v.hintExpires.UnixMilli()
			if now.Before(v.hintExpires) {
				row.Name = v.hint
			} else {
				row.Lookup = ""
			}
		}
		if clear != nil && clear.matches(row) {
			delete(a.table, k)
			view.Removed++
			continue
		}
		view.Entries = append(view.Entries, row)
	}
	return view, nil
}
