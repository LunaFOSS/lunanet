package main

import (
	"context"
	"encoding/hex"
	"errors"
	"io"
	"net/http"
	"os"
	"strings"
	"sync"
	"time"
)

var (
	databaseTransfers sync.Map // request UUID → context.CancelFunc
	errDatabaseFile   = errors.New("Couldn’t save download")
	errDatabaseRoute  = errors.New("Connection unavailable")
)

type databaseSource struct {
	host, path string
	limit      int64
}

const ieeeHost = "standards-oui.ieee.org"

type databaseResult struct {
	Version string `json:"version"`
	Current bool   `json:"current"`
}

// Only fetch the publisher's archive. codeload serves the ZIP directly
// without following redirects from the GitHub web UI or API.
func publisher(kind string) databaseSource {
	switch kind {
	case "country", "asn", "city":
		return databaseSource{"download.db-ip.com", "/free/dbip-" + kind + "-lite-", 256 << 20}
	case "ghostery":
		return databaseSource{"codeload.github.com", "/ghostery/trackerdb/zip/refs/heads/main", 32 << 20}
	case "radar":
		return databaseSource{"codeload.github.com", "/duckduckgo/tracker-radar/zip/refs/heads/main", 256 << 20}
	case "mac":
		return databaseSource{ieeeHost, "", 8 << 20}
	}
	return databaseSource{}
}

func cancelDatabase(token string) {
	if cancel, ok := databaseTransfers.Load(token); ok {
		cancel.(context.CancelFunc)()
	}
}

// JNI transfers a temporary file. Android validates it before installation.
// Cancellation uses its own command so a stalled request cannot delay Stop.
func (r *router) downloadDatabase(id, kind, token, installed string, epoch uint64, fd int) (out any, err error) {
	if fd < 0 {
		return nil, errDatabaseFile
	}
	file := os.NewFile(uintptr(fd), "download")
	defer func() {
		if file.Close() != nil && err == nil {
			out, err = nil, errDatabaseFile
		}
	}()
	source := publisher(kind)
	if source.host == "" || !validID.MatchString(token) {
		return nil, errFetch
	}
	f, err := r.diagnosticRoute(id)
	if err != nil || f.epoch != epoch || len(f.servers) == 0 {
		return nil, errDatabaseRoute
	}
	f.open = r.opener(socketOrigin{reason: "download"})
	ctx, cancel := context.WithTimeout(f.ctx, 15*time.Minute)
	defer cancel()
	if _, exists := databaseTransfers.LoadOrStore(token, cancel); exists {
		return nil, errFetch
	}
	defer databaseTransfers.Delete(token)

	allowed := func() bool { return r.lookupChoice(id, source.host, epoch).Registration }
	config := guardedTLS(allowed, errDatabaseRoute)
	result, err := source.download(time.Now(), installed, file, func(url string) (*http.Response, error) {
		if !allowed() {
			return nil, errDatabaseRoute
		}
		return f.get(ctx, url, config, "")
	})
	if f.ctx.Err() != nil || !allowed() {
		return nil, errDatabaseRoute
	}
	if ctx.Err() != nil {
		return nil, errFetch
	}
	if err != nil {
		return nil, err
	}
	return result, nil
}

func (s databaseSource) download(now time.Time, installed string, dst io.Writer, get func(string) (*http.Response, error)) (databaseResult, error) {
	if s.host == ieeeHost {
		// Preserve the four CSV headers. Android requires every registry
		// before publishing the new index, even on the first download.
		for _, path := range []string{"/oui/oui.csv", "/oui28/mam.csv", "/oui36/oui36.csv", "/iab/iab.csv"} {
			s.path = path
			if _, err := s.archive(now, "", dst, get); err != nil {
				return databaseResult{}, err
			}
			if _, err := io.WriteString(dst, "\n"); err != nil {
				return databaseResult{}, errDatabaseFile
			}
		}
		return databaseResult{}, nil
	}
	return s.archive(now, installed, dst, get)
}

func (s databaseSource) archive(now time.Time, installed string, dst io.Writer, get func(string) (*http.Response, error)) (databaseResult, error) {
	// The day may be absent in the previous month. Advance from the first.
	now = now.UTC()
	month := time.Date(now.Year(), now.Month(), 1, 0, 0, 0, 0, time.UTC)
	monthly := s.host == "download.db-ip.com"
	for age := 0; age <= 2; age++ {
		url := "https://" + s.host + s.path
		var version string
		if monthly {
			version = month.AddDate(0, -age, 0).Format("2006-01")
			url += version + ".mmdb.gz"
		}
		resp, err := get(url)
		if err != nil {
			return databaseResult{}, err
		}
		if monthly && resp.StatusCode == http.StatusNotFound {
			resp.Body.Close()
			continue
		}
		defer resp.Body.Close()
		encoding := resp.Header.Get("Content-Encoding")
		if resp.StatusCode != http.StatusOK || resp.ContentLength > s.limit ||
			resp.ContentLength >= 0 && resp.ContentLength < 4 || encoding != "" && encoding != "identity" {
			return databaseResult{}, errFetch
		}
		// Compare locally. The request never discloses the installed revision.
		tag := strings.TrimPrefix(resp.Header.Get("ETag"), "W/")
		if len(resp.Header.Values("ETag")) == 1 && len(tag) > 2 && tag[0] == '"' && tag[len(tag)-1] == '"' {
			tag = tag[1 : len(tag)-1]
			if !monthly && len(tag) == 64 {
				if _, err := hex.DecodeString(tag); err == nil {
					version = tag
				}
			}
			if installed != "" && installed == version {
				return databaseResult{Version: version, Current: true}, nil
			}
		}
		n, err := io.Copy(dst, io.LimitReader(resp.Body, s.limit+1))
		var fileError *os.PathError
		if errors.As(err, &fileError) || errors.Is(err, io.ErrShortWrite) {
			return databaseResult{}, errDatabaseFile
		}
		if err != nil || n < 4 || n > s.limit || resp.ContentLength >= 0 && n != resp.ContentLength {
			return databaseResult{}, errFetch
		}
		return databaseResult{Version: version}, nil
	}
	return databaseResult{}, errFetch
}
