package main

import (
	_ "embed"
	"net/netip"
	"strings"
	"sync"
)

//go:embed domain_catalog.tsv
var catalogText string

type domainClass struct {
	category, company string
}

type domainCatalog struct {
	domains    map[string]domainClass
	categories map[string]bool
	companies  map[string]bool
}

var catalog = sync.OnceValue(func() *domainCatalog {
	c := &domainCatalog{
		domains:    make(map[string]domainClass, strings.Count(catalogText, "\n")),
		categories: make(map[string]bool),
		companies:  make(map[string]bool),
	}
	// The remaining columns are display labels for Android.
	for row := range strings.SplitSeq(catalogText, "\n") {
		name, rest, _ := strings.Cut(row, "\t")
		category, rest, _ := strings.Cut(rest, "\t")
		company, _, ok := strings.Cut(rest, "\t")
		if !ok || category == "" || !validDNSName(name, true) {
			continue
		}
		c.domains[name] = domainClass{category, company}
		c.categories[category] = true
		if company != "" {
			c.companies[company] = true
		}
	}
	return c
})

// Packet names are already normalized. A more specific service replaces
// both fields of its parent, even when the service has no known company.
func (c *domainCatalog) classify(name string) domainClass {
	if c == nil || name == "" || !validDNSName(name, true) {
		return domainClass{}
	}
	for name != "" {
		if class, ok := c.domains[name]; ok {
			return class
		}
		_, name, _ = strings.Cut(name, ".")
	}
	return domainClass{}
}

// A local inspection shows all matching lists, including blocks overridden
// by an allow list. An IP-only entry provides no evidence about a hostname.
func domainInfo(value string, lists []filterList) (map[string]any, error) {
	name := hostname(value)
	blocks, allows := []string{}, []string{}
	var publicDomain string
	if _, err := netip.ParseAddr(name); err != nil && validDNSName(name, true) {
		publicDomain, _ = registrationTarget(name)
		for _, list := range lists {
			if !list.Enabled {
				continue
			}
			if err := list.compile(); err != nil {
				return nil, err
			}
			if !list.domains.matches(name) {
				continue
			}
			if list.Allow {
				allows = append(allows, list.Name)
			} else {
				blocks = append(blocks, list.Name)
			}
		}
	}
	return map[string]any{"blocks": blocks, "allows": allows, "publicDomain": publicDomain}, nil
}
