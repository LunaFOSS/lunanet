package main

import (
	"net/netip"
	"strings"
)

// Each bucket holds rule positions in profile order. A required app, exact IP
// or domain suffix can narrow an AND rule. An OR rule needs every possible
// entry point, or the shared bucket if one target has no exact index.
type ruleIndex struct {
	shared                []int
	apps                  map[string][]int
	ips                   map[netip.Addr][]int
	domains               map[string][]int
	categories, companies map[string][]int
}

func indexRules(rules []rule) *ruleIndex {
	// A short list is cheap to scan and can itself contain large pasted lists.
	if len(rules) < 8 {
		return nil
	}
	idx := &ruleIndex{}
	for i := range rules {
		r := &rules[i]
		if !r.Enabled {
			continue
		}
		// Catalog targets are required even when other targets use OR.
		if r.MatchAnyTarget || len(r.apps) == 0 {
			if r.Company != "" {
				if idx.companies == nil {
					idx.companies = make(map[string][]int)
				}
				idx.companies[r.Company] = append(idx.companies[r.Company], i)
				continue
			}
			if r.Category != "" {
				if idx.categories == nil {
					idx.categories = make(map[string][]int)
				}
				idx.categories[r.Category] = append(idx.categories[r.Category], i)
				continue
			}
		}
		if (!r.addresses.exactOnly() || r.group != nil) && r.MatchAnyTarget {
			idx.shared = append(idx.shared, i)
			continue
		}
		indexed := idx.indexAppAndIP(i, r)
		if (!indexed || r.MatchAnyTarget) && len(r.domains) != 0 {
			if idx.domains == nil {
				idx.domains = make(map[string][]int)
			}
			for suffix := range r.domains {
				idx.domains[suffix] = append(idx.domains[suffix], i)
			}
			indexed = true
		}
		if !indexed {
			idx.shared = append(idx.shared, i)
		}
	}
	return idx
}

func (idx *ruleIndex) indexAppAndIP(i int, r *rule) bool {
	indexed := false
	if len(r.apps) != 0 {
		if idx.apps == nil {
			idx.apps = make(map[string][]int)
		}
		for app := range r.apps {
			idx.apps[app] = append(idx.apps[app], i)
		}
		indexed = true
	}
	if (!indexed || r.MatchAnyTarget) && r.addresses.exactOnly() && len(r.addresses.exact) != 0 {
		if idx.ips == nil {
			idx.ips = make(map[netip.Addr][]int)
		}
		for ip := range r.addresses.exact {
			idx.ips[ip] = append(idx.ips[ip], i)
		}
		indexed = true
	}
	return indexed
}

// Merge the few relevant buckets without building or sorting a per-flow list.
// A rule may appear in multiple buckets, e.g. an app OR its destination.
func (pr *profile) visitRules(p *packet, class, other domainClass, visit func(*rule) bool) {
	idx := pr.index
	if idx == nil {
		for i := range pr.Rules {
			if !visit(&pr.Rules[i]) {
				return
			}
		}
		return
	}
	idx.visit(pr.Rules, p, class, other, visit)
}

func (idx *ruleIndex) visit(rules []rule, p *packet, class, other domainClass, visit func(*rule) bool) {
	app := p.App
	if app == "" {
		app = "?"
	}
	var local [8][]int
	buckets := local[:0]
	add := func(ids []int) {
		if len(ids) != 0 {
			buckets = append(buckets, ids)
		}
	}
	add(idx.shared)
	add(idx.apps[app])
	add(idx.ips[p.IP])
	if p.mapped != nil {
		add(idx.ips[p.mapped.IP])
	}
	addName := func(name string, c domainClass) {
		if c.category != "" {
			add(idx.categories[c.category])
			add(idx.companies[c.company])
		}
		if len(idx.domains) != 0 {
			for name != "" {
				add(idx.domains[name])
				_, name, _ = strings.Cut(name, ".")
			}
		}
	}
	addName(p.Domain, class)
	if p.otherName != "" {
		addName(p.otherName, other)
	}
	for len(buckets) > 1 {
		next := buckets[0][0]
		for _, ids := range buckets[1:] {
			next = min(next, ids[0])
		}
		if !visit(&rules[next]) {
			return
		}
		left := buckets[:0]
		for _, ids := range buckets {
			if ids[0] == next {
				ids = ids[1:]
			}
			if len(ids) != 0 {
				left = append(left, ids)
			}
		}
		buckets = left
	}
	if len(buckets) == 1 {
		for _, i := range buckets[0] {
			if !visit(&rules[i]) {
				return
			}
		}
	}
}
