package main

import (
	"bytes"
	"reflect"
	"strings"
	"testing"
)

func compileCaptureRegex(t *testing.T, expression string) string {
	t.Helper()
	handle, err := beginCaptureRegex(expression)
	if err != nil {
		t.Fatal(err)
	}
	id := handle["id"]
	t.Cleanup(func() { captureRegexes.Delete(id) })
	return id
}

func TestCaptureRegexContext(t *testing.T) {
	for _, tc := range []struct {
		query, input string
		start        int
		want         [][2]int
	}{
		{`(?i)résumé\d+`, "Résumé12. résumé3", 0, [][2]int{{0, 10}, {12, 21}}},
		{`(?m)^abc`, "abcabc\nabc", 0, [][2]int{{0, 3}, {7, 10}}},
		{`^abc`, "Xabc", 1, nil},
		{`\babc\b`, "Xabc abc xyz", 1, [][2]int{{5, 8}}},
		{`(?m)^abc$`, "abc\nabc\n", 4, [][2]int{{4, 7}}},
		{`\babc`, "🙂abc", 4, [][2]int{{4, 7}}},
		{`a*`, "👍baa\xff", 0, [][2]int{{5, 7}}},
		{`$`, "one", 0, nil},
	} {
		id := compileCaptureRegex(t, tc.query)
		result, err := searchCaptureRegex(id, []byte(tc.input), tc.start, true)
		if err != nil || !reflect.DeepEqual(result.Hits, tc.want) || result.Next != len(tc.input) {
			t.Fatalf("%s: %+v, %v", tc.query, result, err)
		}
	}
}

func TestCaptureRegexWindow(t *testing.T) {
	id := compileCaptureRegex(t, `x$|A.+?Z`)
	block := append([]byte("a🙂AAZ"), bytes.Repeat([]byte("x"), maxCaptureMatch+4)...)
	window, err := searchCaptureRegex(id, block[:len(block)-5], 0, false)
	if err != nil || window.Next != 5 || len(window.Hits) != 0 {
		t.Fatalf("cut in UTF-8 rune: %+v, %v", window, err)
	}
	window, err = searchCaptureRegex(id, block[1:len(block)-2], 4, false)
	if err != nil || window.Next != 7 || !reflect.DeepEqual(window.Hits, [][2]int{{4, 7}}) {
		t.Fatalf("match spanning windows: %+v, %v", window, err)
	}
	final, err := searchCaptureRegex(id, block[4:], 4, true)
	if err != nil || !reflect.DeepEqual(final.Hits, [][2]int{{len(block) - 5, len(block) - 4}}) {
		t.Fatalf("final anchor: %+v, %v", final, err)
	}
}

func TestCaptureRegexLimitsAndRelease(t *testing.T) {
	for _, query := range []string{"sensitive[", "(sensitive){900}", strings.Repeat("a", 513)} {
		if _, err := beginCaptureRegex(query); err == nil || strings.Contains(err.Error(), "sensitive") {
			t.Fatal("invalid query accepted or exposed")
		}
	}
	id := compileCaptureRegex(t, `(a+)+b|x`)
	block := append(bytes.Repeat([]byte("a"), maxCaptureMatch+10), []byte("b"+strings.Repeat("x", 400))...)
	page, err := searchCaptureRegex(id, block, 0, true)
	if err != nil || !page.Clipped || len(page.Hits) != 100 || page.Next != len(block)-300 {
		t.Fatalf("bounded output: %+v, %v", page, err)
	}
	captureRegexes.Delete(id)
	if _, err := searchCaptureRegex(id, block, 0, true); err == nil {
		t.Fatal("search reused a released pattern")
	}
}
