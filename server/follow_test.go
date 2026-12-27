package main

import (
	"context"
	"encoding/json"
	"errors"
	"net/http"
	"net/http/httptest"
	"os"
	"os/exec"
	"path/filepath"
	"sync"
	"sync/atomic"
	"testing"
	"time"
)

// thing is something followed in a test.
type thing struct {
	mu    sync.Mutex
	val   string
	err   error
	looks atomic.Int64
	every time.Duration
}

func (x *thing) set(v string, err error) {
	x.mu.Lock()
	x.val, x.err = v, err
	x.mu.Unlock()
}

func (x *thing) look() look {
	return func(context.Context, bool) (any, string, time.Duration, error) {
		x.looks.Add(1)
		x.mu.Lock()
		defer x.mu.Unlock()
		return x.val, x.val, x.every, x.err
	}
}

func (x *thing) serve(t *testing.T, s *server) *httptest.Server {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		wait, _ := waitOf(r)
		s.held(w, r, wait, "thing", x.look, 0, func(val any) (answer, error) {
			v := val.(string)
			return answer{v, func() any { return map[string]any{"version": v} }}, nil
		})
	}))
	t.Cleanup(srv.Close)
	return srv
}

func getJSON(t *testing.T, ctx context.Context, url string) (int, map[string]any) {
	req, _ := http.NewRequestWithContext(ctx, "GET", url, nil)
	res, err := http.DefaultClient.Do(req)
	if err != nil {
		return 0, map[string]any{"error": err.Error()}
	}
	defer res.Body.Close()
	var m map[string]any
	json.NewDecoder(res.Body).Decode(&m)
	return res.StatusCode, m
}

const shortLinger = 50 * time.Millisecond

func TestHeld(t *testing.T) {
	s := &server{events: newEventHub("/nonexistent/hc"), follows: follows{linger: shortLinger}}
	x := &thing{val: "a", every: time.Hour}
	srv := x.serve(t, s)
	ctx := context.Background()

	// Opened: right away. The same version: after the wait, in a few bytes.
	if _, m := getJSON(t, ctx, srv.URL+"/?wait=5"); m["version"] != "a" {
		t.Fatalf("opened: %v", m)
	}
	began := time.Now()
	if _, m := getJSON(t, ctx, srv.URL+"/?wait=1&version=a"); m["unchanged"] != true || m["version"] != "a" || time.Since(began) < 900*time.Millisecond {
		t.Errorf("nothing new: %v after %v", m, time.Since(began))
	}

	// Several wait; an event of the hub's has all of them answered at once,
	// from one look.
	before := x.looks.Load()
	var wg sync.WaitGroup
	for range 5 {
		wg.Add(1)
		go func() {
			defer wg.Done()
			began := time.Now()
			if _, m := getJSON(t, ctx, srv.URL+"/?wait=20&version=a"); m["version"] != "b" || time.Since(began) > 5*time.Second {
				t.Errorf("changed: %v after %v", m, time.Since(began))
			}
		}()
	}
	time.Sleep(200 * time.Millisecond)
	if n := x.looks.Load() - before; n > 2 {
		t.Errorf("%d looks for nothing", n)
	}
	x.set("b", nil)
	s.events.nudge()
	wg.Wait()

	// An error is news too, and is over when it is.
	done := make(chan int, 1)
	go func() { code, _ := getJSON(t, ctx, srv.URL+"/?wait=20&version=b"); done <- code }()
	time.Sleep(100 * time.Millisecond)
	x.set("b", errors.New("gone"))
	s.lookAgain() // as after something the phone did
	if code := <-done; code != http.StatusBadGateway {
		t.Errorf("error: %d", code)
	}
}

// A phone that goes away leaves nothing behind: its request ends with it, and
// soon after the last one nobody looks any more.
func TestHeldEnds(t *testing.T) {
	s := &server{follows: follows{linger: shortLinger}}
	x := &thing{val: "a", every: 10 * time.Millisecond}
	ended := make(chan struct{})
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		s.held(w, r, waitMost, "thing", x.look, 0, func(val any) (answer, error) { return answer{version: "a"}, nil })
		close(ended)
	}))
	defer srv.Close()
	ctx, cancel := context.WithCancel(context.Background())
	go func() { time.Sleep(200 * time.Millisecond); cancel() }()
	getJSON(t, ctx, srv.URL+"/?wait=50&version=a")
	select {
	case <-ended:
	case <-time.After(3 * time.Second):
		t.Fatal("the request is still held")
	}
	for i := 0; ; i++ {
		s.follows.Lock()
		n := len(s.follows.m)
		s.follows.Unlock()
		if n == 0 {
			break
		}
		if i > 100 {
			t.Fatal("still followed")
		}
		time.Sleep(20 * time.Millisecond)
	}
	n := x.looks.Load()
	time.Sleep(100 * time.Millisecond)
	if x.looks.Load() != n {
		t.Error("still looking")
	}
}

// The whole way: a transcript grows, and the phone that waits has what is new
// in a moment; the menu of an agent that waits comes along.
func TestChatWaits(t *testing.T) {
	home := t.TempDir()
	t.Setenv("HOME", home)
	os.MkdirAll(filepath.Join(home, ".claude", "sessions"), 0o755)
	os.WriteFile(filepath.Join(home, ".claude", "sessions", "4242.json"), []byte(`{"pid":4242,"sessionId":"abc-123","cwd":"/tmp/app"}`), 0o644)
	tr := filepath.Join(home, ".claude", "projects", "-tmp-app", "abc-123.jsonl")
	os.MkdirAll(filepath.Dir(tr), 0o755)
	os.WriteFile(tr, []byte(`{"type":"user","uuid":"1","parentUuid":null,"message":{"role":"user","content":"one"}}`+"\n"), 0o644)
	f := newFakeHerdr(t)
	f.on("pane.get", paneAnswer)
	f.on("pane.process_info", func(p map[string]any) (any, *herdrError) {
		return map[string]any{"type": "process_info", "process_info": map[string]any{
			"pane_id": p["pane_id"], "shell_pid": 100, "foreground_process_group_id": 4242,
			"foreground_processes": []any{map[string]any{"pid": 4242, "name": "claude", "argv": []string{"claude"}, "cwd": "/tmp"}},
		}}, nil
	})
	f.on("pane.read", func(map[string]any) (any, *herdrError) {
		return map[string]any{"type": "pane_read", "read": map[string]any{"text": "Do it?\n❯ 1. Yes\n  2. No\n", "truncated": false}}, nil
	})
	s := &server{hc: "/nonexistent/hc", herdrSock: f.sock, events: newEventHub("/nonexistent/hc"), follows: follows{linger: shortLinger}}
	srv := httptest.NewServer(http.HandlerFunc(s.chat))
	defer srv.Close()
	ctx := context.Background()
	url := srv.URL + "/api/chat?terminal=herdr:wF:p2&wait=20&version="

	_, m := getJSON(t, ctx, url)
	v, _ := m["version"].(string)
	if items, _ := m["items"].([]any); len(items) != 1 || v == "" {
		t.Fatalf("opened: %v", m)
	}

	got := make(chan map[string]any, 1)
	ask := func(v string) { go func() { _, m := getJSON(t, ctx, url+v); got <- m }() }
	within := func(what string, d time.Duration) map[string]any {
		t.Helper()
		select {
		case m := <-got:
			return m
		case <-time.After(d):
			t.Fatalf("%s: not told in %v", what, d)
			return nil
		}
	}
	ask(v)
	time.Sleep(300 * time.Millisecond)
	fh, _ := os.OpenFile(tr, os.O_APPEND|os.O_WRONLY, 0)
	fh.WriteString(`{"type":"last-prompt","leafUuid":"1"}` + "\n") // nothing to see
	time.Sleep(600 * time.Millisecond)
	select {
	case m := <-got:
		t.Fatalf("told of nothing: %v", m)
	default:
	}
	fh.WriteString(`{"type":"assistant","uuid":"2","parentUuid":"1","message":{"id":"m","role":"assistant","content":[{"type":"text","text":"two"}]}}` + "\n")
	fh.Close()
	m = within("a new answer", 2*time.Second)
	if d, _ := m["delta"].(map[string]any); d == nil || d["base"] != v || len(m["items"].([]any)) != 1 {
		t.Fatalf("a new answer: %v", m)
	}
	v = m["version"].(string)

	ask(v)
	time.Sleep(200 * time.Millisecond)
	s.events.add(ctx, AgentEvent{Terminal: "herdr:wF:p2", State: "blocked"})
	m = within("blocked", 2*time.Second)
	if m["same"] != true || m["status"].(map[string]any)["state"] != "blocked" {
		t.Fatalf("blocked: %v", m)
	}
	if p, _ := m["prompt"].(map[string]any); p == nil || len(p["options"].([]any)) != 2 {
		t.Errorf("without its menu: %v", m)
	}
}

func TestStateHoldsStill(t *testing.T) {
	in := `{"herdr":{"version":"1","layouts":[1],"panes":[{"pane_id":"p","terminal_title":"⠋ fix it","revision":5,"scroll":{"x":1}}]},"status":{"layout":"a","fps":60},"titles":{"t1":"x"}}`
	var v any
	json.Unmarshal([]byte(in), &v)
	slim := stateShape.only(v).(map[string]any)
	stillTitles(slim["herdr"].(map[string]any)["panes"])
	b, _ := json.Marshal(slim)
	if want := `{"herdr":{"panes":[{"pane_id":"p","terminal_title":"fix it"}]},"status":{"layout":"a"},"titles":{"t1":"x"}}`; string(b) != want {
		t.Errorf("got  %s\nwant %s", b, want)
	}
}

// The mark of a repository differs when anything the Changes tab shows does,
// and only then.
func TestChangesMark(t *testing.T) {
	dir := mustEval(t, t.TempDir())
	gitRun := func(args ...string) {
		t.Helper()
		if out, err := gitCmd(dir, args...); err != nil {
			t.Fatalf("git %v: %v %s", args, err, out)
		}
	}
	write := func(name, s string) { os.WriteFile(filepath.Join(dir, name), []byte(s), 0o644) }
	gitRun("init", "-q", "-b", "main")
	gitRun("config", "user.email", "a@b.c")
	gitRun("config", "user.name", "a")
	write("a b.txt", "one\n")
	gitRun("add", ".")
	gitRun("commit", "-qm", "x")
	ctx := context.Background()
	last := changesMark(ctx, dir)
	if last == "" || changesMark(ctx, dir) != last {
		t.Fatalf("not still: %q", last)
	}
	for _, c := range []struct {
		what string
		do   func()
	}{
		{"changed", func() { write("a b.txt", "two\n") }},
		{"changed again", func() { write("a b.txt", "three\n") }},
		{"a new file", func() { write("new", "x") }},
		{"staged", func() { gitRun("add", "new") }},
		{"committed", func() { gitRun("commit", "-qm", "y", "--", "new") }},
		{"a branch", func() { gitRun("checkout", "-qb", "other") }},
	} {
		c.do()
		now := changesMark(ctx, dir)
		if now == "" || now == last {
			t.Errorf("%s: %q, before %q", c.what, now, last)
		}
		if again := changesMark(ctx, dir); again != now {
			t.Errorf("%s: not still", c.what)
		}
		last = now
	}
	if m := changesMark(ctx, t.TempDir()); m != "" {
		t.Errorf("no repository: %q", m)
	}
}

func gitCmd(dir string, args ...string) ([]byte, error) {
	return exec.Command("git", append([]string{"-C", dir}, args...)...).CombinedOutput()
}
