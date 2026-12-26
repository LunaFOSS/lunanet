package main

import (
	"errors"
	"net/netip"
	"slices"
	"strings"
	"testing"
)

func TestRegistrationTarget(t *testing.T) {
	for value, want := range map[string]string{
		"8.8.8.8":                "8.8.8.8",
		"2606:4700:4700:0::1111": "2606:4700:4700::1111",
		"WWW.GoLang.Org.":        "golang.org",
		"images.bbc.co.uk":       "bbc.co.uk",
		"foo.bar.github.io":      "github.io",
		"www.bücher.de":          "xn--bcher-kva.de",
	} {
		got, err := registrationTarget(value)
		if err != nil || got != want {
			t.Errorf("registrationTarget(%q) = %q, %v", value, got, err)
		}
	}
	for _, value := range []string{
		"", "printer", "nas.home.arpa", "2.0.0.10.in-addr.arpa", "server.local", "server.lan",
		"server.internal", "server.ts.net", "private.org.ts.net.", "example.org", "s.example.net",
		"localhost", "localdomain.invalid", "camera.example", "co.uk", "a..org", "https://golang.org",
		"user:password@google.com", "google.com?next=1", "google.com/path", "go.unknown_tld",
		"127.0.0.1", "100.64.0.1", "10.111.0.2", "192.168.1.1", "172.16.0.1", "192.0.2.4",
		"2001:db8::1", "fc00::1", "fe80::1%eth0", "ff02::1", "::ffff:10.1.2.3", "::", "::1",
	} {
		if v, err := registrationTarget(value); err == nil || v != "" {
			t.Errorf("unsafe registration target %q normalized to %q", value, v)
		}
	}
}

func TestRegistrationRejectsWrongRoute(t *testing.T) {
	r := testRouter(t, profile{Route: "direct"})
	r.conf.Env.Servers = []string{"10.111.0.2"}
	if _, err := r.registration("direct", "8.8.8.8", r.epoch+1); !errors.Is(err, errRegistrationRoute) {
		t.Fatalf("changed route: %v", err)
	}
	r.conf.Profile.NoDirect = true
	if _, err := r.registration("direct", "8.8.8.8", r.epoch); !errors.Is(err, errRegistrationRoute) {
		t.Fatalf("forbidden direct route: %v", err)
	}
	if _, err := r.registration("direct", "nas.local", r.epoch); !errors.Is(err, errRegistrationTarget) {
		t.Fatalf("local name reached download path: %v", err)
	}
}

func TestRegistrationBootstrapAndFields(t *testing.T) {
	for _, tc := range []struct {
		input, target, file, service, path, record, field, value string
	}{
		{
			"files.golang.org", "golang.org", "dns", "org", "domain/golang.org",
			`{"objectClassName":"domain","ldhName":"GOLANG.ORG","events":[{"eventAction":"registration","eventDate":"2013-01-01"}],
			"entities":[{"roles":["registrar"],"vcardArray":["vcard",[["fn",{},"text","Display"],["org",{},"text","Sample Org"]]]}],
			"nameservers":[{"ldhName":"ns1.golang.org"}],"secureDNS":{"delegationSigned":true},"ext":42}`,
			"Registrar", "Sample Org",
		},
		{
			"8.8.8.8", "8.8.8.8", "ipv4", "8.8.0.0/16", "ip/8.8.8.8",
			`{"objectClassName":"ip network","name":"Example Network","country":"US","startAddress":"8.8.8.0","endAddress":"8.8.8.255","cidr0_cidrs":[{"v4prefix":"8.8.8.0","length":24}],"ext":42}`,
			"Network prefixes", "8.8.8.0/24",
		},
		{
			"2606:4700:4700::1111", "2606:4700:4700::1111", "ipv6", "2606:4700::/32", "ip/2606:4700:4700::1111",
			`{"objectClassName":"ip network","startAddress":"2606:4700:4700::","endAddress":"2606:4700:4700::ffff","ext":42}`,
			"Address range", "2606:4700:4700:: – 2606:4700:4700::ffff",
		},
	} {
		t.Run(tc.file, func(t *testing.T) {
			target, err := registrationTarget(tc.input)
			if err != nil {
				t.Fatal(err)
			}
			var calls []string
			got, err := lookupRegistration(target, func(u string, limit int64) ([]byte, error) {
				calls = append(calls, u)
				switch len(calls) {
				case 1:
					return []byte(`{"services":[
						[["8.0.0.0/8","2600::/12","rg"],["https://other.example.com/"]],
						[["` + tc.service + `"],["http://insecure.example.net","https://rdap.example.net/registry/"]],
						[["8.0.0.0/8","2600::/12","rg"],["https://other.example.com/"]]]}`), nil
				case 2:
					return []byte(tc.record), nil
				default:
					t.Fatal("unexpected additional request")
					return nil, nil
				}
			})
			want := []string{"https://data.iana.org/rdap/" + tc.file + ".json", "https://rdap.example.net/registry/" + tc.path}
			if err != nil || !slices.Equal(calls, want) || got["server"] != "rdap.example.net" || got["target"] != tc.target {
				t.Fatalf("requests %v result %v error %v", calls, got, err)
			}
			if !strings.Contains(got["raw"].(string), `"ext": 42`) {
				t.Fatalf("missing raw extension: %v", got)
			}
			for _, f := range got["fields"].([]map[string]string) {
				if f["label"] == tc.field && f["value"] == tc.value {
					return
				}
			}
			t.Fatalf("missing field: %v", got)
		})
	}
}

func TestRegistrationRejectsUnsafeRegistry(t *testing.T) {
	for _, u := range []string{
		"http://rdap.example.org", "https://192.168.0.42", "https://[fe80::1]/", "https://network.local",
		"https://user:pass@host.example.org/", "https://rdap.example.org/?id=bad", "https://rdap.example.org:444",
	} {
		index := []byte(`{"services":[[["org"],["https://parent.example.net/"]],[["golang.org"],["` + u + `"]]]}`)
		if got := registrationServer(index, "golang.org", netip.Addr{}); got != nil {
			t.Errorf("accepted %s as %s", u, got)
		}
	}
}

func TestRegistrationRejectsMismatchedReply(t *testing.T) {
	for _, tc := range []struct{ target, record string }{
		{"golang.org", `{"objectClassName":"domain","ldhName":"other.org"}`},
		{"golang.org", `{"objectClassName":"entity","ldhName":"golang.org"}`},
		{"8.8.8.8", `{"objectClassName":"ip network","startAddress":"9.0.0.0","endAddress":"9.255.255.255"}`},
		{"8.8.8.8", `{"objectClassName":"ip network","startAddress":"8.0.0.0","endAddress":"fe80::1"}`},
		{"8.8.8.8", `{"errorCode": 404}`},
	} {
		_, err := lookupRegistration(tc.target, func(u string, _ int64) ([]byte, error) {
			if strings.HasPrefix(u, "https://data.iana.org/") {
				return []byte(`{"services":[[["8.0.0.0/8","org"],["https://rdap.example.net"]]]}`), nil
			}
			return []byte(tc.record), nil
		})
		if !errors.Is(err, errRegistrationReply) {
			t.Errorf("accepted %q: %v", tc.record, err)
		}
	}
}

func TestRegistrationBoundsRawFormatting(t *testing.T) {
	raw := `{"extension":1e400,"items":` + strings.Repeat("[", 100) + "0" + strings.Repeat("]", 100) + "}"
	if registrationJSON([]byte(raw)) != raw {
		t.Fatal("excessively nested JSON should remain unexpanded")
	}
}
