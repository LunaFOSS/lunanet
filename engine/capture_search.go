package main

import (
	"bytes"
	"errors"
	"regexp"
	"regexp/syntax"
	"strconv"
	"sync"
	"sync/atomic"
	"unicode/utf8"
)

const maxCaptureMatch = 8 << 10

var (
	captureRegexes  sync.Map
	captureRegexID  atomic.Uint64
	errCaptureRegex = errors.New("Invalid or overly complex regular expression.")
)

type captureRegex struct {
	first, continued *regexp.Regexp
}

// Bound the expanded expression before compiling counted repetitions.
func captureRegexCost(re *syntax.Regexp) int {
	cost := 1
	if re.Op == syntax.OpLiteral {
		cost += len(re.Rune)
	}
	for _, sub := range re.Sub {
		cost += captureRegexCost(sub)
		if cost > 512 {
			return cost
		}
	}
	if re.Op == syntax.OpRepeat {
		cost *= max(re.Max, re.Min, 1)
	}
	return cost
}

func beginCaptureRegex(text string) (map[string]string, error) {
	if len(text) == 0 || len(text) > 512 {
		return nil, errCaptureRegex
	}
	tree, err := syntax.Parse(text, syntax.Perl)
	if err != nil || captureRegexCost(tree) > 512 {
		return nil, errCaptureRegex
	}
	first, err := regexp.Compile(text)
	if err != nil {
		return nil, errCaptureRegex
	}
	// A sliced input otherwise creates a new start-of-text and loses the
	// preceding character needed for line anchors and word boundaries.
	continued, err := regexp.Compile("(?s:.)(?:" + text + ")")
	if err != nil {
		return nil, errCaptureRegex
	}
	id := strconv.FormatUint(captureRegexID.Add(1), 10)
	captureRegexes.Store(id, captureRegex{first, continued})
	return map[string]string{"id": id}, nil
}

type captureRegexResult struct {
	Hits    [][2]int `json:"hits"`
	Next    int      `json:"next"`
	Clipped bool     `json:"clipped"`
}

func searchCaptureRegex(id string, block []byte, start int, last bool) (*captureRegexResult, error) {
	compiled, ok := captureRegexes.Load(id)
	end := len(block)
	if !last {
		// Reserve enough lookahead for a complete hit and one more rune
		// so the end of this block cannot satisfy an end anchor.
		end -= maxCaptureMatch + utf8.UTFMax
	}
	if !ok || len(block) > 64<<10 || start < 0 || start > utf8.UTFMax || start >= end {
		return nil, errors.New("Reopen the search and try again.")
	}
	if !last {
		// Preserve complete UTF-8 characters across windows, including
		// runs of malformed bytes (each decodes as one replacement rune).
		for pos := max(start, end-utf8.UTFMax+1); pos < end; {
			_, n := utf8.DecodeRune(block[pos:])
			pos += n
			if pos > end {
				end = pos
			}
		}
	}
	pattern := compiled.(captureRegex)
	result := &captureRegexResult{Next: start}
	// Finding many short matches can repeatedly scan a long alternative.
	// Yield to the caller for cancellation after bounded work or output.
	budget := 64 << 10
	var reader bytes.Reader
	for result.Next < end && len(result.Hits) < 100 && budget > 0 {
		at := result.Next
		re := pattern.first
		if at > 0 {
			_, previous := utf8.DecodeLastRune(block[:at])
			at -= previous
			re = pattern.continued
		}
		reader.Reset(block[at:])
		hit := re.FindReaderIndex(&reader)
		budget -= len(block) - at - reader.Len() + 1
		if hit == nil {
			result.Next = end
			break
		}
		from, to := at+hit[0], at+hit[1]
		if result.Next > 0 {
			_, n := utf8.DecodeRune(block[from:])
			from += n
		}
		switch {
		case from >= end:
			result.Next = end
		case from == to:
			_, n := utf8.DecodeRune(block[from:])
			result.Next = from + n
		case to-from > maxCaptureMatch:
			result.Clipped = true
			result.Next = min(to, end)
		default:
			result.Hits = append(result.Hits, [2]int{from, to})
			result.Next = to
		}
	}
	return result, nil
}
