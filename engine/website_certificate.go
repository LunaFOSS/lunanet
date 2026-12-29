package main

import (
	"crypto/sha256"
	"crypto/x509"
	"errors"
	"fmt"
	"strings"
	"unicode"
	"unicode/utf8"
)

type websiteCertificate struct {
	Subject, Issuer, Serial, Fingerprint string
	Names                                []string
	NotBefore, NotAfter                  int64
	Limited                              bool
}

func verificationIssue(err error) string {
	var host x509.HostnameError
	var issuer x509.UnknownAuthorityError
	var invalid x509.CertificateInvalidError
	switch {
	case errors.As(err, &host):
		return "The certificate doesn’t cover this host."
	case errors.As(err, &issuer):
		return "The certificate issuer isn’t trusted."
	case errors.As(err, &invalid) && invalid.Reason == x509.Expired:
		return "A certificate has expired or isn’t valid yet."
	default:
		return "The certificate could not be verified."
	}
}

// Bound and sanitize remote text before moving it across the native bridge.
func websiteText(raw string, limit int, limited *bool) string {
	if len(raw) > limit {
		*limited = true
		for limit > 0 && !utf8.RuneStart(raw[limit]) {
			limit--
		}
		raw = raw[:limit] + "…"
	}
	return strings.Map(func(c rune) rune {
		if unicode.IsControl(c) || unicode.Is(unicode.Cf, c) {
			return '�'
		}
		return c
	}, raw)
}

func (out *websiteResult) certificates(certs []*x509.Certificate) {
	const maxChain = 12
	out.ChainLimited = len(certs) > maxChain
	for _, cert := range certs[:min(len(certs), maxChain)] {
		digest := sha256.Sum256(cert.Raw)
		item := websiteCertificate{Fingerprint: fmt.Sprintf("% X", digest), NotBefore: cert.NotBefore.UnixMilli(), NotAfter: cert.NotAfter.UnixMilli()}
		item.Fingerprint = strings.ReplaceAll(item.Fingerprint, " ", ":")
		item.Subject = websiteText(cert.Subject.String(), 1024, &item.Limited)
		item.Issuer = websiteText(cert.Issuer.String(), 1024, &item.Limited)
		item.Serial = websiteText(strings.ToUpper(cert.SerialNumber.Text(16)), 256, &item.Limited)
		const maxNames = 128
		for _, name := range cert.DNSNames[:min(len(cert.DNSNames), maxNames)] {
			item.Names = append(item.Names, websiteText(name, 256, &item.Limited))
		}
		for _, ip := range cert.IPAddresses[:min(len(cert.IPAddresses), maxNames-len(item.Names))] {
			item.Names = append(item.Names, ip.String())
		}
		if len(item.Names) < len(cert.DNSNames)+len(cert.IPAddresses) {
			item.Limited = true
		}
		out.Certificates = append(out.Certificates, item)
	}
}
