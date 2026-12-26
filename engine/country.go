package main

import (
	"errors"
	"net/netip"
	"strings"
)

// ISO 3166-1 alpha-2 and XK, which can appear in offline IP databases.
const countryCodes = " AD AE AF AG AI AL AM AO AQ AR AS AT AU AW AX AZ BA BB BD BE BF BG BH BI BJ " +
	"BL BM BN BO BQ BR BS BT BV BW BY BZ CA CC CD CF CG CH CI CK CL CM CN CO CR " +
	"CU CV CW CX CY CZ DE DJ DK DM DO DZ EC EE EG EH ER ES ET FI FJ FK FM FO FR " +
	"GA GB GD GE GF GG GH GI GL GM GN GP GQ GR GS GT GU GW GY HK HM HN HR HT HU " +
	"ID IE IL IM IN IO IQ IR IS IT JE JM JO JP KE KG KH KI KM KN KP KR KW KY KZ " +
	"LA LB LC LI LK LR LS LT LU LV LY MA MC MD ME MF MG MH MK ML MM MN MO MP MQ " +
	"MR MS MT MU MV MW MX MY MZ NA NC NE NF NG NI NL NO NP NR NU NZ OM PA PE PF " +
	"PG PH PK PL PM PN PR PS PT PW PY QA RE RO RS RU RW SA SB SC SD SE SG SH SI " +
	"SJ SK SL SM SN SO SR SS ST SV SX SY SZ TC TD TF TG TH TJ TK TL TM TN TO TR " +
	"TT TV TW TZ UA UG UM US UY UZ VA VC VE VG VI VN VU WF WS XK YE YT ZA ZM ZW "

func validCountry(code string) bool {
	return len(code) == 2 && strings.Contains(countryCodes, " "+code+" ")
}

func compileCountries(s string) (map[string]bool, error) {
	if s == "" {
		return nil, nil
	}
	codes := make(map[string]bool)
	for code := range strings.SplitSeq(s, ",") {
		if codes[code] || code != "?" && !validCountry(code) {
			return nil, errors.New("Invalid destination country")
		}
		codes[code] = true
	}
	return codes, nil
}

func (s *ruleScope) matchesCountry(p *packet, r *rule) bool {
	if s.country == "" {
		// On DNS requests the packet address belongs to the resolver.
		if p.Query || !publicAddress(p.IP) {
			return false
		}
		s.country = p.country
		if s.country == "" {
			s.country = lookupCountry(p.IP, s.host)
			if s.country == "" {
				s.unavailable = r
			}
		}
	}
	return r.countries[s.country]
}

// A blank result identifies an unmapped public address. A null result or
// failed callback means the database could not be checked at all.
func lookupCountry(ip netip.Addr, host func(any, any) error) string {
	var code *string
	if host == nil || host(map[string]any{"op": "country", "ip": ip.String()}, &code) != nil || code == nil {
		return ""
	}
	if *code == "" {
		return "?"
	}
	if !validCountry(*code) {
		return ""
	}
	return *code
}
