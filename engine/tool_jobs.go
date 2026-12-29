package main

import (
	"context"
	"sync"
	"time"
)

// Tool requests run outside the control lock. Their visit can end even
// before an IO worker reaches the native call, including during a handoff.
type toolJobs struct{ active sync.Map }

var websiteChecks, dnsChecks, connectivityChecks toolJobs

func (j *toolJobs) start(parent context.Context, token string) (context.Context, func(), error) {
	if !validID.MatchString(token) || parent.Err() != nil {
		return nil, nil, errOffline
	}
	ctx, stop := context.WithCancel(parent)
	if _, loaded := j.active.LoadOrStore(token, stop); loaded {
		stop()
		return nil, nil, errOffline
	}
	return ctx, func() { stop(); j.active.Delete(token) }, nil
}

func (j *toolJobs) cancel(token string) {
	if !validID.MatchString(token) {
		return
	}
	// A short-lived marker covers a Stop that raced registration. Tokens
	// are unique to one request and never reused for the next sample.
	if job, loaded := j.active.LoadOrStore(token, nil); !loaded {
		time.AfterFunc(30*time.Second, func() { j.active.CompareAndDelete(token, nil) })
	} else if job != nil {
		job.(context.CancelFunc)()
	}
}
