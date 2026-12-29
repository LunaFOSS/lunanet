package main

import (
	"bytes"
	"context"
	"errors"
	"io"
	"net"
	"net/http"
	"os"
	"strings"
	"testing"
	"time"

	"golang.org/x/sys/unix"
)

func TestDatabaseArchives(t *testing.T) {
	now := time.Date(2027, 3, 31, 12, 0, 0, 0, time.UTC)
	const archive = "\x00\xff\xfe\x82binary"
	tag := strings.Repeat("0123456789abcdef", 4)
	for _, tc := range []struct {
		kind, url, version string
		failures           int
	}{
		{"country", "https://download.db-ip.com/free/dbip-country-lite-2027-03.mmdb.gz", "2027-03", 0},
		{"city", "https://download.db-ip.com/free/dbip-city-lite-2027-02.mmdb.gz", "2027-02", 1},
		{"asn", "https://download.db-ip.com/free/dbip-asn-lite-2027-01.mmdb.gz", "2027-01", 2},
		{"ghostery", "https://codeload.github.com/ghostery/trackerdb/zip/refs/heads/main", tag, 0},
		{"radar", "https://codeload.github.com/duckduckgo/tracker-radar/zip/refs/heads/main", tag, 0},
	} {
		t.Run(tc.kind, func(t *testing.T) {
			var result bytes.Buffer
			calls := 0
			got, err := publisher(tc.kind).download(now, "", &result, func(url string) (*http.Response, error) {
				calls++
				if calls <= tc.failures {
					return &http.Response{StatusCode: 404, Body: http.NoBody}, nil
				}
				if url != tc.url {
					t.Fatalf("unexpected archive %s", url)
				}
				header := make(http.Header)
				header.Set("ETag", `"`+tag+`"`)
				return &http.Response{StatusCode: 200, Body: io.NopCloser(strings.NewReader(archive)),
					ContentLength: -1, Header: header}, nil
			})
			if err != nil || got.Current || got.Version != tc.version || calls != tc.failures+1 || result.String() != archive {
				t.Fatalf("result %+v after %d attempts: %v", got, calls, err)
			}
		})
	}
}

func TestDatabaseVendorListsStayTogetherAndStopAtFirstFailure(t *testing.T) {
	for _, failed := range []int{-1, 2} {
		list := []string{"oui/oui.csv", "oui28/mam.csv", "oui36/oui36.csv", "iab/iab.csv"}
		calls := 0
		var downloaded bytes.Buffer
		_, err := publisher("mac").download(time.Now(), "", &downloaded, func(url string) (*http.Response, error) {
			if url != "https://standards-oui.ieee.org/"+list[calls] {
				t.Fatalf("unexpected download %q", url)
			}
			calls++
			if calls == failed {
				return nil, errDatabaseRoute
			}
			return &http.Response{StatusCode: 200, Body: io.NopCloser(strings.NewReader("rows")), ContentLength: 4}, nil
		})
		if failed < 0 {
			if err != nil || downloaded.String() != strings.Repeat("rows\n", len(list)) {
				t.Fatalf("combined download: %q, %v", downloaded.String(), err)
			}
		} else if err != errDatabaseRoute || calls != failed {
			t.Fatalf("continued after route failure: %d requests, %v", calls, err)
		}
	}
}

func TestDatabaseMatchesVersionLocallyBeforeStreaming(t *testing.T) {
	now := time.Date(2027, 3, 31, 12, 0, 0, 0, time.UTC)
	tag := strings.Repeat("0123456789abcdef", 4)
	quoted := `"` + tag + `"`
	for _, tc := range []struct {
		kind, installed, etag string
		current               bool
	}{
		{"country", "2027-03", `"6b0e6da6-3f93fd"`, true},
		{"asn", "2027-02", `"6b0e6da6-3f93fd"`, false},
		{"city", "2027-03", "", false},
		{"radar", tag, quoted, true},
		{"ghostery", tag, "W/" + quoted, true},
		{"radar", tag[:12], quoted, false},
		{"ghostery", tag, "", false},
		{"ghostery", "", "", false},
		{"radar", tag, tag, false},
		{"radar", tag, `"` + tag[:63] + `0"`, false},
	} {
		src := publisher(tc.kind)
		body := strings.NewReader("binary archive")
		result, err := src.download(now, tc.installed, io.Discard, func(url string) (*http.Response, error) {
			if strings.Contains(url, tag[:12]) {
				t.Fatal("installed revision included in request")
			}
			header := make(http.Header)
			if tc.etag != "" {
				header.Set("ETag", tc.etag)
			}
			return &http.Response{StatusCode: 200, Body: io.NopCloser(body), ContentLength: -1, Header: header}, nil
		})
		if err != nil || result.Current != tc.current || tc.current && result.Version != tc.installed ||
			tc.current && int64(body.Len()) != body.Size() || !tc.current && body.Len() != 0 {
			t.Fatalf("%+v: %+v, %d bytes unread, %v", tc, result, body.Len(), err)
		}
	}
}

func TestDatabaseDownloadRejectsBadRepliesAndLimitsRetries(t *testing.T) {
	for _, tc := range []struct {
		kind, encoding, body  string
		status, length, calls int
	}{
		{"asn", "", "body", 302, 4, 1},
		{"city", "", "body", 404, 4, 3},
		{"country", "", "body", 429, 4, 1},
		{"ghostery", "", "body", 404, 4, 1},
		{"radar", "gzip", "body", 200, 4, 1},
		{"asn", "", "extra", 200, 5, 1},
		{"country", "", "", 200, 0, 1},
		{"radar", "", "extra", 200, -1, 1},
		{"ghostery", "", "bad", 200, 4, 1},
		{"radar", "", "", 200, -1, 1},
	} {
		s := publisher(tc.kind)
		s.limit = 4
		calls := 0
		now := time.Now()
		_, err := s.download(now, now.UTC().Format("2006-01"), io.Discard, func(string) (*http.Response, error) {
			calls++
			header := make(http.Header)
			header.Set("Content-Encoding", tc.encoding)
			header.Set("ETag", `"6b0e6da6-3f93fd"`)
			return &http.Response{StatusCode: tc.status, Body: io.NopCloser(strings.NewReader(tc.body)),
				Header: header, ContentLength: int64(tc.length)}, nil
		})
		if err != errFetch || calls != tc.calls {
			t.Fatalf("reply %+v: %d calls, err %v", tc, calls, err)
		}
	}
}

func databaseFD(t *testing.T) int {
	t.Helper()
	fd, err := unix.Open(os.DevNull, unix.O_WRONLY, 0)
	if err != nil {
		t.Fatal(err)
	}
	return fd
}

func TestDatabaseRejectsStaleOrUnauthorizedRouteAndClosesFile(t *testing.T) {
	const requestID = "72b213fc-a1e6-43cd-821c-38a58a27af3a"
	r, _, provider := lookupMapFixture(t)
	provider.dial = func(context.Context) (net.Conn, error) {
		t.Error("unexpected upstream query")
		return nil, errOffline
	}
	for _, tc := range []struct {
		id, kind string
		epoch    uint64
	}{
		{"direct", "ghostery", r.epoch},
		{r.conf.Profile.Route, "asn", r.epoch + 1},
		{r.conf.Profile.Route, "https://example.org/", r.epoch},
		{"home", "city", r.epoch},
	} {
		fd := databaseFD(t)
		if _, err := r.downloadDatabase(tc.id, tc.kind, requestID, "", tc.epoch, fd); err == nil {
			t.Fatalf("accepted %+v", tc)
		}
		if _, err := unix.FcntlInt(uintptr(fd), unix.F_GETFD, 0); !errors.Is(err, unix.EBADF) {
			t.Fatalf("unexpected descriptor state: %v", err)
		}
	}
}

func TestCancelDatabaseReleasesPendingLookup(t *testing.T) {
	const requestID = "14fb00fd-150a-427a-9dd6-8e84eeeee4e4"
	for _, kind := range []string{"country", "radar"} {
		t.Run(kind, func(t *testing.T) {
			r, _, provider := lookupMapFixture(t)
			started := make(chan struct{})
			provider.dial = func(ctx context.Context) (net.Conn, error) {
				close(started)
				<-ctx.Done()
				return nil, ctx.Err()
			}
			fd := databaseFD(t)
			done := make(chan error, 1)
			go func() {
				_, err := r.downloadDatabase(r.conf.Profile.Route, kind, requestID, "", r.epoch, fd)
				done <- err
			}()
			select {
			case <-started:
			case <-time.After(2 * time.Second):
				t.Fatal("selected route never reached")
			}
			if kind == "country" {
				if _, err := call([]byte(`{"op":"cancelDatabase","record":"`+requestID+`"}`), -1); err != nil {
					t.Fatal(err)
				}
			} else {
				r.stop()
			}
			select {
			case err := <-done:
				if err != errFetch && err != errDatabaseRoute {
					t.Fatalf("unexpected result: %v", err)
				}
			case <-time.After(time.Second):
				t.Fatal("lookup still active")
			}
			if _, ok := databaseTransfers.Load(requestID); ok {
				t.Fatal("completed transfer retained")
			}
		})
	}
}
