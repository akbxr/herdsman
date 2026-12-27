package main

// Long polls: what the phone shows (the herd, a chat, a folder's changes)
// is asked for with the version it has and ?wait=, the seconds the answer
// may take. While nothing is new the request is held, so the phone's radio
// rests; what changes is there after one trip instead of at the next poll.
//
//   GET …?version=&wait=25    → the whole answer, with its version, right away
//   GET …?version=V&wait=25   → the new answer as soon as V is old, else after
//                               25 s {"unchanged": true, "version": V}
//
// Without wait (an older app) the answer comes right away, as it always did.
// With it, every answer has the header Herdsman-Waits: a server from before
// doesn't, and the phone asks it every few seconds as it used to.
//
// However many requests wait for a thing, one goroutine looks at it, and only
// while somebody waits (and a little longer: the next request is on its way).
// With no phone about, nothing runs.

import (
	"context"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"net/http"
	"strconv"
	"sync"
	"time"
)

const (
	// The longest a request is held: Cloudflare gives up on one that stays
	// silent for 125 s, a phone's network may forget it earlier.
	waitMost = 50 * time.Second
	// Looks at one thing are at least this far apart, however often it is
	// woken: a burst of events is one change.
	lookGap     = 100 * time.Millisecond
	waitsHeader = "Herdsman-Waits"
	// How long a thing is still looked at after the last request for it ended.
	followLinger = 10 * time.Second
)

// look finds what there is now: a value, a version that differs when the
// value does, and when to look again unless something happens before. all: at
// everything, not only at what is cheap to look at often.
type look func(ctx context.Context, all bool) (val any, version string, next time.Duration, err error)

// followed is one thing being looked at.
type followed struct {
	users int       // the requests waiting for it (under follows' lock)
	left  time.Time // when the last one ended

	mu      sync.Mutex
	val     any
	version string
	err     error
	began   time.Time     // when the look that found val began; zero before the first
	changed chan struct{} // closed and replaced when the version or err is new
	looked  chan struct{} // closed and replaced after every look
	poke    chan struct{} // look now
}

type follows struct {
	sync.Mutex
	m      map[string]*followed
	linger time.Duration // for tests; 0: followLinger
}

// follow joins the look at key, starting it when nobody does yet. leave it
// when done.
func (s *server) follow(key string, start func() look) (f *followed, leave func()) {
	s.follows.Lock()
	defer s.follows.Unlock()
	f = s.follows.m[key]
	if f == nil {
		f = &followed{changed: make(chan struct{}), looked: make(chan struct{}), poke: make(chan struct{}, 1)}
		if s.follows.m == nil {
			s.follows.m = map[string]*followed{}
		}
		s.follows.m[key] = f
		go s.keepLooking(key, f, start())
	}
	f.users++
	return f, func() {
		s.follows.Lock()
		f.users--
		f.left = time.Now()
		s.follows.Unlock()
	}
}

func (s *server) keepLooking(key string, f *followed, lk look) {
	all := true
	for {
		var woke <-chan struct{}
		if s.events != nil {
			woke = s.events.woke() // before the look: what happens during it is seen next
		}
		began := time.Now()
		val, version, next, err := lk(context.Background(), all)
		f.found(began, val, version, err)

		all = false
		t := time.NewTimer(max(next, lookGap))
		select {
		case <-t.C:
		case <-woke:
		case <-f.poke:
			all = true
		}
		t.Stop()
		if d := lookGap - time.Since(began); d > 0 {
			time.Sleep(d)
		}
		s.follows.Lock()
		linger := s.follows.linger
		if linger == 0 {
			linger = followLinger
		}
		if f.users == 0 && time.Since(f.left) > linger {
			delete(s.follows.m, key)
			s.follows.Unlock()
			return
		}
		s.follows.Unlock()
	}
}

func (f *followed) found(began time.Time, val any, version string, err error) {
	f.mu.Lock()
	defer f.mu.Unlock()
	isNew := f.began.IsZero() || version != f.version || (err == nil) != (f.err == nil)
	f.began, f.val, f.version, f.err = began, val, version, err
	if isNew {
		close(f.changed)
		f.changed = make(chan struct{})
	}
	close(f.looked)
	f.looked = make(chan struct{})
}

// lookNow asks for a look without waiting for its time.
func (f *followed) lookNow() {
	select {
	case f.poke <- struct{}{}:
	default:
	}
}

// now is what the last look found, and a channel closed when that changes.
// fresh: a look from before the call won't do.
func (f *followed) now(ctx context.Context, fresh bool) (val any, changed <-chan struct{}, err error) {
	asked := time.Now()
	for {
		f.mu.Lock()
		if !f.began.IsZero() && (!fresh || !f.began.Before(asked)) {
			defer f.mu.Unlock()
			return f.val, f.changed, f.err
		}
		looked, first := f.looked, f.began.IsZero()
		f.mu.Unlock()
		if !first {
			f.lookNow()
		}
		select {
		case <-looked:
		case <-ctx.Done():
			return nil, nil, ctx.Err()
		}
	}
}

// lookAgain has everything that is followed looked at now: the phone did
// something, and waits to see it.
func (s *server) lookAgain() {
	s.follows.Lock()
	defer s.follows.Unlock()
	for _, f := range s.follows.m {
		f.lookNow()
	}
}

// waitOf: how long the phone lets a request be held. ok: it said so, so it
// also knows the answers older apps don't.
func waitOf(r *http.Request) (wait time.Duration, ok bool) {
	n, err := strconv.Atoi(r.URL.Query().Get("wait"))
	if err != nil || n < 0 {
		return 0, false
	}
	return min(time.Duration(n)*time.Second, waitMost), true
}

// answer is what a request gets for a value: its version, and the reply when
// that isn't the one the phone has.
type answer struct {
	version string
	reply   func() any
}

// held answers a request that may wait. again: how often the answer is made
// anew though the look saw no change (0: never).
func (s *server) held(w http.ResponseWriter, r *http.Request, wait time.Duration, key string, start func() look, again time.Duration, of func(val any) (answer, error)) {
	ctx := r.Context()
	have := r.URL.Query().Get("version")
	w.Header().Set(waitsHeader, "1")
	f, leave := s.follow(key, start)
	defer leave()
	over := time.NewTimer(wait)
	defer over.Stop()
	fresh := have == "" // opened, or refreshed by hand
	for {
		val, changed, err := f.now(ctx, fresh)
		if ctx.Err() != nil {
			return // the phone went away
		}
		if err != nil {
			writeErr(w, http.StatusBadGateway, err)
			return
		}
		a, err := of(val)
		if err != nil {
			if ctx.Err() == nil {
				writeErr(w, http.StatusInternalServerError, err)
			}
			return
		}
		if have == "" || a.version != have {
			writeJSONGzip(w, r, a.reply())
			return
		}
		fresh = false
		if !waitFor(ctx, changed, over.C, again) {
			if ctx.Err() == nil {
				writeJSON(w, map[string]any{"unchanged": true, "version": have})
			}
			return
		}
	}
}

// waitFor waits for a change, or again; false when the time is over or the
// request ended.
func waitFor(ctx context.Context, changed <-chan struct{}, over <-chan time.Time, again time.Duration) bool {
	var recheck <-chan time.Time
	if again > 0 {
		t := time.NewTimer(again)
		defer t.Stop()
		recheck = t.C
	}
	select {
	case <-changed:
	case <-recheck:
	case <-over:
		return false
	case <-ctx.Done():
		return false
	}
	return true
}

// sumOf is a short name for a value: the same for the same JSON.
func sumOf(v any) string {
	b, _ := json.Marshal(v)
	return sumBytes(b)
}

func sumBytes(b []byte) string {
	h := sha256.Sum256(b)
	return hex.EncodeToString(h[:8])
}

// shape names the fields of a JSON object worth sending: nil for a field
// whole, a shape for an object or a list of them.
type shape map[string]shape

// only keeps what the shape names of a decoded JSON value.
func (sh shape) only(v any) any {
	if sh == nil {
		return v
	}
	switch v := v.(type) {
	case []any:
		out := make([]any, len(v))
		for i, x := range v {
			out[i] = sh.only(x)
		}
		return out
	case map[string]any:
		out := map[string]any{}
		for k, sub := range sh {
			if x, ok := v[k]; ok {
				out[k] = sub.only(x)
			}
		}
		return out
	}
	return v
}
