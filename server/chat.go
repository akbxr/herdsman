package main

// The conversation of the agent in a terminal, read from the agent's own
// transcript, for the phone's chat view: what you asked, what it answered,
// and the tools it ran in between (folded).
//
// Known agents and where they write:
//   tego         ~/.tego/sessions/<cwd>/<id>.jsonl, held open while it runs (lsof finds it)
//   Claude Code  ~/.claude/projects/<cwd, non-alphanumerics as ->/<session>.jsonl, the session
//                named in ~/.claude/sessions/<pid>.json
//   Codex        ~/.codex/sessions/YYYY/MM/DD/rollout-*.jsonl, the newest for the cwd
//
// The file is always the one that process names or holds open (it, or a
// process it started: a wrapper script runs the real program), never "the
// newest in that folder": two sessions in one folder would show each
// other's chat. A session that has said nothing yet has no file: the chat is
// empty.
//
// Transcripts grow to tens of MB: only the tail is read (more when a rewind
// went back further than that, or the phone scrolls back to older messages),
// what was read is kept, and a growing file only has its new lines read.

import (
	"bytes"
	"compress/gzip"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"hash/fnv"
	"maps"
	"math"
	"net/http"
	"os"
	"os/exec"
	"path"
	"path/filepath"
	"sort"
	"strconv"
	"strings"
	"sync"
	"time"
)

// ChatItem is one thing in the conversation.
type ChatItem struct {
	ID     string      `json:"id,omitempty"` // stable across reads: the transcript entry it starts at
	Kind   string      `json:"kind"`         // user, assistant, tools, note
	Text   string      `json:"text,omitempty"`
	Images []string    `json:"images,omitempty"` // ids for /api/image (chatimage.go), of your messages
	Media  []ChatMedia `json:"media,omitempty"`  // pictures and videos: yours, what tools saw, what answers name (chatmedia.go)
	Tools  []ChatTool  `json:"tools,omitempty"`
}

// ChatTool is one tool call, with a line about what it did.
type ChatTool struct {
	Name   string `json:"name"`
	Detail string `json:"detail,omitempty"` // the command, the file, the pattern
	Result string `json:"result,omitempty"` // the first lines of what came back
	Error  bool   `json:"error,omitempty"`
}

type chatResult struct {
	Agent   string      `json:"agent"`  // tego, claude, codex; "" when unknown
	Source  string      `json:"source"` // the transcript's path; "" when none was found
	Items   []ChatItem  `json:"items"`
	Version string      `json:"version"`          // changes when the transcript does
	Status  *AgentEvent `json:"status,omitempty"` // what it reports now: waiting for you, and on what
	Start   bool        `json:"start"`            // nothing older to come: the items begin the conversation (or the most read does)
	Limit   int         `json:"limit"`            // the most items asked for
	Current             // the model and thinking level it runs with now (models.go)
	Work    *ChatWork   `json:"work,omitempty"`   // its todo list and subagents (work.go)
	Prompt  *prompt     `json:"prompt,omitempty"` // with ?wait=: the menu it shows while it waits for you (prompt.go)
	Delta   *chatDelta  `json:"delta,omitempty"`  // with ?wait=: the items are only those that changed (chatdelta.go)
}

// The most read of a transcript on this Mac: back to where a rewind branched
// off, or to older messages (a variable for tests).
var chatReadMax int64 = 128 << 20

const (
	chatTail     = 3 << 20 // bytes read from the end of a transcript
	chatMaxItems = 120     // items sent unless the phone asks for more (?limit=)
	chatAllItems = 20000   // the most it may ask for: the whole conversation, for search
)

// The items a read gave, for one transcript (on one machine) and limit,
// until the file changes.
type chatKey struct {
	machine, path string
	limit         int
}

type chatCacheEntry struct {
	size  int64
	mtime time.Time
	items []ChatItem
	start bool
	work  *ChatWork
	keys  []itemKey // of the items (chatdelta.go)
}

var chatCache = struct {
	sync.Mutex
	m map[chatKey]chatCacheEntry
}{m: map[chatKey]chatCacheEntry{}}

// chatLimit: ?limit=, within bounds; the default when absent.
func chatLimit(r *http.Request) int {
	n, err := strconv.Atoi(r.URL.Query().Get("limit"))
	if err != nil || n <= 0 {
		return chatMaxItems
	}
	return min(n, chatAllItems)
}

// cachedChat: the items of the last read, if the file hasn't changed since
// and the images they name can still be served.
func cachedChat(path string, limit int, st os.FileInfo) (chatCacheEntry, bool) {
	return cachedChatOn("", path, limit, st.Size(), st.ModTime())
}

func cachedChatOn(machine, path string, limit int, size int64, mtime time.Time) (chatCacheEntry, bool) {
	chatCache.Lock()
	c, ok := chatCache.m[chatKey{machine, path, limit}]
	chatCache.Unlock()
	if !ok || c.size != size || !c.mtime.Equal(mtime) {
		return c, false
	}
	for _, it := range c.items {
		for _, id := range it.Images {
			if !images.has(id) {
				return c, false
			}
		}
		for _, m := range it.Media {
			if !images.fresh(m.ID) {
				return c, false
			}
		}
	}
	return c, true
}

// GET /api/chat?terminal=t12[&version=…][&limit=300][&wait=25]: the last
// limit items of the conversation (120 by default) and whether they reach
// its start. The phone asks for more as you scroll back, and keeps asking
// with that limit; with the version of its last answer, an unchanged
// conversation comes back without its items (same: true). With wait the
// request is held while nothing at all is new (follow.go), and a changed
// conversation comes as what changed in it (chatdelta.go).
func (s *server) chat(w http.ResponseWriter, r *http.Request) {
	t := r.URL.Query().Get("terminal")
	if !validTerminal(t) {
		writeErr(w, http.StatusBadRequest, errors.New("need terminal"))
		return
	}
	limit, have := chatLimit(r), r.URL.Query().Get("version")
	if wait, ok := waitOf(r); ok {
		again := chatMediaEvery
		if s.hostOf(t).remote() {
			again = 0
		}
		s.held(w, r, wait, "chat:"+t, func() look { return s.lookAtChat(t) }, again, func(val any) (answer, error) {
			return chatAnswer(r.Context(), val.(chatLook), limit, have, true)
		})
		return
	}
	val, _, _, err := s.lookAtChat(t)(r.Context(), true)
	if err != nil {
		writeErr(w, http.StatusBadGateway, err)
		return
	}
	a, err := chatAnswer(r.Context(), val.(chatLook), limit, have, false)
	if err != nil {
		writeErr(w, http.StatusInternalServerError, err)
		return
	}
	writeJSONGzip(w, r, a.reply())
}

const (
	chatEvery      = 250 * time.Millisecond // how often a followed transcript's size is looked at
	chatFullEvery  = 2 * time.Second        // the terminal: what runs in it, and its screen
	chatMediaEvery = 3 * time.Second        // whether the pictures shown are still those files

	// Right after an agent changes its state its screen still follows (the
	// menu it asks with), and a session it began opens its file.
	chatSoon      = 1500 * time.Millisecond
	chatSoonEvery = 400 * time.Millisecond
)

// chatLook: what a look at a terminal finds of its chat: whose transcript it
// is and how big it is now, and what its screen says.
type chatLook struct {
	h           host
	agent, path string
	there       bool // the transcript could be looked at: size and mtime
	size        int64
	mtime       time.Time
	status      *AgentEvent
	current     Current
	prompt      *prompt
}

func (l chatLook) version() string {
	return fmt.Sprintf("%s %s %v %d %d ", l.agent, l.path, l.there, l.size, l.mtime.UnixNano()) + l.restSum(nil)
}

// restSum stands for everything in the answer but the conversation. A
// status reported again as it was isn't new, unless it asks something of you:
// your answer names the event (answer.go).
func (l chatLook) restSum(work *ChatWork) string {
	st := AgentEvent{}
	if l.status != nil {
		st = *l.status
		st.At = 1
		if st.State == "working" || st.State == "idle" {
			st.Seq = 0
		}
	}
	return sumOf([]any{st, l.current, l.prompt, work})
}

// lookAtChat looks at the transcript's size each time, and now and then at
// the terminal: which transcript is its agent's (it changes with /clear), and
// the model and menu on the screen.
func (s *server) lookAtChat(t string) look {
	l := chatLook{h: s.hostOf(t)}
	var full, soon time.Time // when the terminal was last looked at; until when more often
	return func(ctx context.Context, all bool) (any, string, time.Duration, error) {
		now := time.Now()
		var status *AgentEvent
		if s.events != nil {
			status = s.events.statusOf(t)
		}
		state := func(e *AgentEvent) string {
			if e == nil {
				return ""
			}
			return e.State
		}
		if !full.IsZero() && state(status) != state(l.status) {
			all, soon = true, now.Add(chatSoon)
		}
		l.status = status
		every := chatFullEvery
		if now.Before(soon) {
			every = chatSoonEvery
		}
		if all || now.Sub(full) >= every {
			if err := s.lookAtTerminal(ctx, t, &l); err != nil {
				return nil, "", chatFullEvery, err
			}
			full = time.Now()
		}
		l.there = false
		if l.path != "" {
			var err error
			l.size, l.mtime, err = l.h.statFile(ctx, l.path)
			l.there = err == nil
		}
		next := chatEvery
		if l.h.remote() { // each look is a trip there
			next = chatFullEvery
			if state(status) == "working" {
				next /= 2
			}
		}
		return l, l.version(), next, nil
	}
}

func (s *server) lookAtTerminal(ctx context.Context, t string, l *chatLook) error {
	now, err := s.terminalNow(ctx, t)
	if err != nil {
		return err
	}
	l.agent, l.path = s.findTranscriptOn(ctx, l.h, now.fg)
	l.current, l.prompt = Current{}, nil
	// The screen: the model and level tego and Claude Code show, and the menu
	// of an agent that waits.
	blocked := l.status != nil && l.status.State == "blocked"
	if l.agent != "tego" && l.agent != "claude" && !blocked {
		return nil
	}
	screen, err := s.screenText(ctx, t)
	if err != nil {
		return nil
	}
	if l.h.remote() {
		l.current = screenCurrent(l.agent, screen) // its settings are on that machine
	} else {
		l.current = s.current(l.agent, now.fg.Argv, screen, l.path)
	}
	if blocked {
		l.prompt = parsePrompt(screen)
	}
	return nil
}

// chatAnswer: the answer to a request with that limit that has a version
// (have) already. The version is in two parts, the conversation's and the
// rest's: "<items>.<status, model, work, menu>". live: the request said wait.
func chatAnswer(ctx context.Context, l chatLook, limit int, have string, live bool) (answer, error) {
	res := chatResult{Agent: l.agent, Source: l.path, Items: []ChatItem{}, Limit: limit, Start: true, Status: l.status, Current: l.current}
	var keys []itemKey
	if l.there {
		ctx, cancel := context.WithTimeout(ctx, 30*time.Second)
		defer cancel()
		read, err := readChatOn(ctx, l.h, l.agent, l.path, l.size, l.mtime, limit)
		if err != nil {
			return answer{}, err
		}
		res.Items, res.Start, res.Work, keys = read.items, read.start, read.work, read.keys
	}
	if live {
		res.Prompt = l.prompt
	} else {
		l.prompt = nil
	}
	page := pageSum(l.agent, l.path, limit, res.Start, keys)
	version := page + "." + l.restSum(res.Work)
	had, _, _ := strings.Cut(have, ".")
	if live && had == page {
		rememberPage(page, keys) // (this server may have started since)
	}
	if live || l.there { // without a transcript an older app expects no version
		res.Version = version
	}
	return answer{version, func() any {
		if had == page && res.Version != "" {
			same := map[string]any{"agent": res.Agent, "source": res.Source, "version": version, "same": true,
				"status": res.Status, "start": res.Start, "limit": limit,
				"model": res.Model, "modelLabel": res.ModelLabel, "thinking": res.Thinking, "work": res.Work}
			if res.Prompt != nil {
				same["prompt"] = res.Prompt
			}
			return same
		}
		if live {
			rememberPage(page, keys)
			if before, ok := pageOf(had); ok {
				if d := deltaOf(before, keys); d != nil {
					d.Base = have
					changed := make([]ChatItem, len(d.At))
					for i, at := range d.At {
						changed[i] = res.Items[at]
					}
					res.Delta, res.Items = d, changed
				}
			}
		}
		return res
	}}, nil
}

// writeJSONGzip: a long history is hundreds of KB of JSON, a fifth of that
// compressed (the phone's HTTP client asks for gzip and unpacks it itself).
func writeJSONGzip(w http.ResponseWriter, r *http.Request, v any) {
	b, err := json.Marshal(v)
	if err != nil {
		writeErr(w, http.StatusInternalServerError, err)
		return
	}
	w.Header().Set("Content-Type", "application/json")
	if len(b) < 1<<10 || !strings.Contains(r.Header.Get("Accept-Encoding"), "gzip") {
		w.Write(append(b, '\n'))
		return
	}
	w.Header().Set("Content-Encoding", "gzip")
	w.Header().Add("Vary", "Accept-Encoding")
	z, _ := gzip.NewWriterLevel(w, gzip.BestSpeed)
	z.Write(append(b, '\n'))
	z.Close()
}

// foregroundInfo is what runs in a terminal now, per hc.
type foregroundInfo struct {
	Name string
	Argv []string
	Cwd  string
	Pid  int
}

func (s *server) foreground(r *http.Request, terminal string) (foregroundInfo, error) {
	now, err := s.terminalNow(r.Context(), terminal)
	return now.fg, err
}

// agentOf names the agent a foreground program is.
func agentOf(fg foregroundInfo) string {
	words := append([]string{fg.Name}, fg.Argv...)
	for _, w := range words {
		b := strings.ToLower(filepath.Base(w))
		switch {
		case b == "tego":
			return "tego"
		case b == "claude" || strings.Contains(b, "claude-code") || b == "claude-code":
			return "claude"
		case b == "codex":
			return "codex"
		}
	}
	return ""
}

func findTranscript(fg foregroundInfo) (agent, path string) {
	agent = agentOf(fg)
	home, _ := os.UserHomeDir()
	pids := pidTree(fg.Pid)
	switch agent {
	case "tego": // opens its session file when it starts
		return agent, openFile(pids, filepath.Join(home, ".tego", "sessions"))
	case "claude":
		for _, pid := range pids {
			if p := claudeSession(home, pid); p != "" {
				return agent, p
			}
		}
		// An older Claude Code without per-process files: the file it has open, if any.
		return agent, openFile(pids, filepath.Join(home, ".claude", "projects"))
	case "codex":
		return agent, openFile(pids, filepath.Join(home, ".codex", "sessions"))
	}
	return agent, ""
}

// findTranscriptOn: findTranscript on the terminal's machine (a remote
// foreground pid is a pid there).
func (s *server) findTranscriptOn(ctx context.Context, h host, fg foregroundInfo) (agent, path string) {
	if !h.remote() {
		return findTranscript(fg)
	}
	agent = agentOf(fg)
	if agent == "" || fg.Pid <= 0 {
		return agent, ""
	}
	key := fmt.Sprintf("%s\x00%d\x00%s", h.machine, fg.Pid, agent)
	remoteTranscripts.Lock()
	e, ok := remoteTranscripts.m[key]
	remoteTranscripts.Unlock()
	if ok && time.Since(e.at) < remoteTranscriptTTL {
		return agent, e.path
	}
	ctx, cancel := context.WithTimeout(ctx, 15*time.Second)
	defer cancel()
	home, err := h.homeDir(ctx)
	if err != nil {
		return agent, ""
	}
	path, err = locateTranscript(ctx, h, agent, home, fg.Pid)
	if err != nil {
		return agent, "" // not kept: asked again next time
	}
	remoteTranscripts.Lock()
	if len(remoteTranscripts.m) > 256 {
		clear(remoteTranscripts.m)
	}
	remoteTranscripts.m[key] = transcriptEntry{time.Now(), path}
	remoteTranscripts.Unlock()
	return agent, path
}

// Where the agents on other machines write, by machine, pid and agent: kept
// a little while (a round trip saved on each poll), short enough to follow a
// new session in the same process (/clear, /new).
const remoteTranscriptTTL = 10 * time.Second

var remoteTranscripts = struct {
	sync.Mutex
	m map[string]transcriptEntry
}{m: map[string]transcriptEntry{}}

type transcriptEntry struct {
	at   time.Time
	path string
}

// On another machine (macOS or Linux) in one round trip: the process tree
// under $1 (BFS, at most 64), Claude Code's per-process files for those
// pids (with $2 = claude; $3 the home), and the .jsonl files they hold open:
// lsof where there is one, else /proc. Lines: "T pids…", "S<pid> <json>",
// "n<path>".
const locateScript = `tree=$(ps -A -o pid=,ppid= 2>/dev/null | awk -v root="$1" '
{ kids[$2] = kids[$2] " " $1 }
END {
  out = root; q = root; n = 1
  while (q != "" && n < 64) {
    k = split(q, a, " "); q = ""
    for (i = 1; i <= k; i++) if (a[i] in kids) {
      m = split(kids[a[i]], b, " ")
      for (j = 1; j <= m && n < 64; j++) { out = out " " b[j]; q = q " " b[j]; n++ }
    }
  }
  print out
}')
[ -n "$tree" ] || tree=$1
echo "T $tree"
if [ "$2" = claude ]; then
  for p in $tree; do
    f="$3/.claude/sessions/$p.json"
    [ -f "$f" ] && { printf 'S%s ' "$p"; tr -d '\n' < "$f"; echo; }
  done
fi
l=$(command -v lsof 2>/dev/null) || l=
[ -z "$l" ] && [ -x /usr/sbin/lsof ] && l=/usr/sbin/lsof
if [ -n "$l" ]; then
  "$l" -a -p "$(echo $tree | tr ' ' ',')" -Fn 2>/dev/null | grep '^n.*\.jsonl$'
elif [ -d /proc ]; then
  for p in $tree; do
    for fd in /proc/$p/fd/*; do
      t=$(readlink "$fd" 2>/dev/null) || continue
      case "$t" in *.jsonl) echo "n$t";; esac
    done
  done
fi
exit 0`

// locateTranscript: the transcript of an agent running as pid on another
// machine, as findTranscript finds it here ("" when it has none yet).
func locateTranscript(ctx context.Context, h host, agent, home string, pid int) (string, error) {
	out, err := h.run(ctx, "", "sh", "-c", locateScript, "sh", strconv.Itoa(pid), agent, home)
	if err != nil {
		return "", err
	}
	var tree []int
	sessions := map[int][]byte{}
	var open []string
	for _, l := range strings.Split(string(out), "\n") {
		switch {
		case strings.HasPrefix(l, "T "):
			for _, f := range strings.Fields(l[2:]) {
				if p, err := strconv.Atoi(f); err == nil {
					tree = append(tree, p)
				}
			}
		case strings.HasPrefix(l, "S"):
			if p, js, ok := strings.Cut(l[1:], " "); ok {
				if n, err := strconv.Atoi(p); err == nil {
					sessions[n] = []byte(js)
				}
			}
		case strings.HasPrefix(l, "n"):
			open = append(open, l[1:])
		}
	}
	held := func(dir string) string {
		for _, f := range open {
			if strings.HasPrefix(f, dir+"/") && strings.HasSuffix(f, ".jsonl") {
				return f
			}
		}
		return ""
	}
	switch agent {
	case "tego":
		return held(path.Join(home, ".tego", "sessions")), nil
	case "claude":
		for _, p := range tree {
			if f := claudeSessionIn(home, sessions[p]); f != "" {
				return f, nil
			}
		}
		return held(path.Join(home, ".claude", "projects")), nil
	case "codex":
		return held(path.Join(home, ".codex", "sessions")), nil
	}
	return "", nil
}

// pidTree: the process and every process under it.
func pidTree(pid int) []int {
	if pid <= 0 {
		return nil
	}
	children := func(p int) []int { c, _ := childPids(p); return c }
	if first, err := childPids(pid); err != nil {
		m := psChildren()
		children = func(p int) []int { return m[p] }
	} else if len(first) == 0 {
		return []int{pid}
	}
	tree := []int{pid}
	for i := 0; i < len(tree) && len(tree) < 64; i++ {
		tree = append(tree, children(tree[i])...)
	}
	return tree
}

// psChildren: every process's children, where the system can't be asked
// directly.
func psChildren() map[int][]int {
	children := map[int][]int{}
	out, _ := exec.Command("ps", "-A", "-o", "pid=,ppid=").Output()
	for _, l := range strings.Split(string(out), "\n") {
		if f := strings.Fields(l); len(f) == 2 {
			p, err := strconv.Atoi(f[0])
			pp, err2 := strconv.Atoi(f[1])
			if err == nil && err2 == nil {
				children[pp] = append(children[pp], p)
			}
		}
	}
	return children
}

// lsofPath: macOS keeps lsof in /usr/sbin, which a LaunchAgent's PATH may
// leave out.
func lsofPath() string {
	if _, err := os.Stat("/usr/sbin/lsof"); err == nil {
		return "/usr/sbin/lsof"
	}
	return "lsof"
}

// openFile finds a .jsonl under dir that one of the processes has open.
func openFile(pids []int, dir string) string {
	if len(pids) == 0 {
		return ""
	}
	list, direct := make([]string, len(pids)), false
	for i, p := range pids {
		list[i] = strconv.Itoa(p)
		files, err := openFiles(p)
		if err != nil {
			continue // ended since, or the system can't be asked directly
		}
		direct = true
		for _, f := range files {
			if strings.HasPrefix(f, dir+"/") && strings.HasSuffix(f, ".jsonl") {
				return f
			}
		}
	}
	if direct {
		return ""
	}
	out, err := exec.Command(lsofPath(), "-a", "-p", strings.Join(list, ","), "-Fn").Output()
	if err != nil && len(out) == 0 {
		return ""
	}
	for _, l := range strings.Split(string(out), "\n") {
		if strings.HasPrefix(l, "n"+dir+"/") && strings.HasSuffix(l, ".jsonl") {
			return l[1:]
		}
	}
	return ""
}

// claudeSession: the transcript of the session Claude Code runs in that
// process, from the file it keeps per process (it names the session, and
// follows /clear and /resume). It may not exist yet: nothing said.
func claudeSession(home string, pid int) string {
	if pid <= 0 {
		return ""
	}
	b, err := os.ReadFile(filepath.Join(home, ".claude", "sessions", fmt.Sprintf("%d.json", pid)))
	if err != nil {
		return ""
	}
	return claudeSessionIn(home, b)
}

// claudeSessionIn: the transcript a per-process file of Claude Code's names.
func claudeSessionIn(home string, b []byte) string {
	if len(b) == 0 {
		return ""
	}
	var s struct{ SessionID, Cwd string }
	if json.Unmarshal(b, &s) != nil || s.SessionID == "" || strings.ContainsAny(s.SessionID, "/\\") {
		return ""
	}
	return filepath.Join(home, ".claude", "projects", claudeSlug(s.Cwd), s.SessionID+".jsonl")
}

// Claude Code: every character but a letter or digit becomes a dash.
func claudeSlug(cwd string) string {
	b := []byte(cwd)
	for i, c := range b {
		if !(c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z' || c >= '0' && c <= '9') {
			b[i] = '-'
		}
	}
	return string(b)
}

// readChat: the last limit items of the conversation in a transcript, and
// whether they begin it (nothing older to come).
func readChat(agent, path string, st os.FileInfo, limit int) ([]ChatItem, bool, error) {
	r, err := readChatOn(context.Background(), host{}, agent, path, st.Size(), st.ModTime(), limit)
	return r.items, r.start, err
}

// What a read of a transcript gave.
type chatRead struct {
	items []ChatItem
	start bool
	work  *ChatWork
	keys  []itemKey
}

// readChatOn: readChat of a transcript on a machine, of that size and mtime,
// with the work it shows.
func readChatOn(ctx context.Context, h host, agent, path string, size int64, mtime time.Time, limit int) (chatRead, error) {
	if c, ok := cachedChatOn(h.machine, path, limit, size, mtime); ok {
		return chatRead{c.items, c.start, c.work, c.keys}, nil
	}
	var items []ChatItem
	var start bool
	var work *ChatWork
	var err error
	if agent == "codex" {
		items, start, work, err = readCodex(ctx, h, path, size, limit)
	} else {
		items, start, work, err = readTree(ctx, h, agent, path, size, limit)
	}
	if err != nil {
		return chatRead{}, err
	}
	if len(items) > limit {
		items = items[len(items)-limit:]
	}
	if items == nil {
		items = []ChatItem{} // a new session: an empty list, not null
	}
	keys := itemKeys(items)
	chatCache.Lock()
	for k, c := range chatCache.m { // older reads of this file are done with
		if k.machine == h.machine && k.path == path && (c.size != size || !c.mtime.Equal(mtime)) {
			delete(chatCache.m, k)
		}
	}
	if len(chatCache.m) > 64 {
		clear(chatCache.m)
	}
	chatCache.m[chatKey{h.machine, path, limit}] = chatCacheEntry{size, mtime, items, start, work, keys}
	chatCache.Unlock()
	return chatRead{items, start, work, keys}, nil
}

// readTree reads tego's and Claude Code's transcripts through a scan kept
// per file: a grown file has only its new lines read. The scan reaches back
// further (only what is new there is read) while the branch in play goes on
// before it (a rewind to an old point) or it holds fewer items than asked.
func readTree(ctx context.Context, h host, agent, path string, size int64, limit int) ([]ChatItem, bool, *ChatWork, error) {
	readMax := h.chatReadMax()
	sc := scanOf(h.machine + "\x00" + path)
	sc.mu.Lock()
	defer sc.mu.Unlock()
	sc.host, sc.files = h, images.resolver(h)
	if sc.agent != agent || !sc.loaded || size < sc.to {
		if err := sc.load(ctx, agent, path, size-chatTail); err != nil {
			return nil, false, nil, err
		}
	} else if size > sc.to {
		if err := sc.extend(ctx, path); err != nil {
			return nil, false, nil, err
		}
	}
	for {
		items, cut := sc.build()
		read := sc.to - sc.from
		// Capped by what was asked for, not what came: a line cut at the start
		// is dropped, so the lines read always fall short of readMax (and asking
		// for that again would read the same forever).
		whole, capped := sc.from == 0 || sc.asked == 0, sc.to-sc.asked >= readMax
		if whole || capped || (!cut && len(items) >= limit) {
			return items, len(items) <= limit && (whole || capped), sc.work, nil
		}
		// Twice as far back (as asked, not as came: a picture's line can be
		// longer than all after it); for more items, as far as they should take
		// at the bytes per item so far (one read for the whole conversation).
		next := max(2*(sc.to-sc.asked), chatTail)
		if !cut && len(items) > 0 {
			next = max(next, read/int64(len(items))*int64(limit)*5/4)
		}
		if err := sc.back(ctx, path, sc.to-min(next, readMax)); err != nil {
			return nil, false, nil, err
		}
	}
}

// The most read of a transcript on another machine (a round trip per 6 MB).
const chatRemoteReadMax = 4 * remoteReadMax

func (h host) chatReadMax() int64 {
	if h.remote() {
		return chatRemoteReadMax
	}
	return chatReadMax
}

// readCodex: Codex's rollouts are a plain list; the tail is read again,
// further back while it holds fewer items than asked.
func readCodex(ctx context.Context, h host, path string, size int64, limit int) ([]ChatItem, bool, *ChatWork, error) {
	readMax := int64(chatReadMax)
	if h.remote() {
		readMax = remoteReadMax // one round trip
	}
	for n := min(int64(chatTail), readMax); ; n = min(n*2, readMax) {
		lines, err := tailLinesOn(ctx, h, path, n)
		if err != nil {
			return nil, false, nil, err
		}
		b := codexBuilder(lines, images.resolver(h)) // (its host reads nothing back)
		items := b.items
		whole, capped := n >= size, n >= readMax
		if whole || capped || len(items) >= limit {
			return items, len(items) <= limit && (whole || capped), b.work.done(time.Now()), nil
		}
	}
}

// The scans kept, one per transcript, the least recently used dropped.
const scansKept = 8

var scans = struct {
	sync.Mutex
	m map[string]*treeScan
}{m: map[string]*treeScan{}}

func scanOf(path string) *treeScan {
	scans.Lock()
	defer scans.Unlock()
	sc, ok := scans.m[path]
	if !ok {
		if len(scans.m) >= scansKept {
			var old string
			var at time.Time
			for p, s := range scans.m {
				if old == "" || s.used.Before(at) {
					old, at = p, s.used
				}
			}
			delete(scans.m, old)
		}
		sc = &treeScan{}
		scans.m[path] = sc
	}
	sc.used = time.Now()
	return sc
}

// readLines returns the whole lines between from and the file's last
// newline: a line cut by from is dropped, as is a last line still being
// written. first: where the first line returned starts; end: after the last.
func readLines(path string, from int64) (lines [][]byte, first, end int64, err error) {
	return readLinesOn(context.Background(), host{}, path, from)
}

func readLinesOn(ctx context.Context, h host, path string, from int64) (lines [][]byte, first, end int64, err error) {
	lines, _, first, end, err = readLinesAt(ctx, h, path, from)
	return
}

// readLinesAt: readLinesOn, with where each line starts in the file.
func readLinesAt(ctx context.Context, h host, path string, from int64) (lines [][]byte, offs []int64, first, end int64, err error) {
	return readLinesTo(ctx, h, path, from, math.MaxInt64)
}

// readLinesTo: readLinesAt, of what comes before the offset to.
func readLinesTo(ctx context.Context, h host, path string, from, to int64) (lines [][]byte, offs []int64, first, end int64, err error) {
	from = max(from, 0)
	at := max(from-1, 0) // one byte before: is from the start of a line?
	buf, size, err := h.readAll(ctx, path, at, to-at)
	if err != nil {
		return nil, nil, 0, 0, err
	}
	if at >= size {
		return nil, nil, from, from, nil
	}
	first = at
	if from > 0 {
		i := bytes.IndexByte(buf, '\n')
		if i < 0 {
			return nil, nil, from, from, nil
		}
		buf, first = buf[i+1:], at+int64(i)+1
	}
	last := bytes.LastIndexByte(buf, '\n')
	if last < 0 {
		return nil, nil, first, first, nil
	}
	buf, end = buf[:last+1], first+int64(last)+1
	off := first
	for _, l := range bytes.Split(buf, []byte("\n")) {
		if len(bytes.TrimSpace(l)) > 0 {
			lines, offs = append(lines, l), append(offs, off)
		}
		off += int64(len(l)) + 1
	}
	return lines, offs, first, end, nil
}

// tailLines returns the whole lines in the last n bytes of a file.
func tailLines(path string, n int64) ([][]byte, error) {
	return tailLinesOn(context.Background(), host{}, path, n)
}

func tailLinesOn(ctx context.Context, h host, path string, n int64) ([][]byte, error) {
	buf, size, err := h.readFrom(ctx, path, -n, n)
	if err != nil {
		return nil, err
	}
	if start := size - int64(len(buf)); start > 0 { // the first line is cut: drop it
		if i := bytes.IndexByte(buf, '\n'); i >= 0 {
			buf = buf[i+1:]
		}
	}
	var out [][]byte
	for _, l := range bytes.Split(buf, []byte("\n")) {
		if len(bytes.TrimSpace(l)) > 0 {
			out = append(out, l)
		}
	}
	return out, nil
}

// A content block, as tego and Claude Code write them (Anthropic's shape).
type block struct {
	Type      string          `json:"type"`
	Text      string          `json:"text"`
	Name      string          `json:"name"`
	ID        string          `json:"id"`
	Input     json.RawMessage `json:"input"`
	ToolUseID string          `json:"tool_use_id"`
	Content   json.RawMessage `json:"content"`
	IsError   bool            `json:"is_error"`
	// An image: tego writes media_type and data in the block, Anthropic's
	// shape in a source.
	MediaType string  `json:"media_type"`
	Data      string  `json:"data"`
	Images    []block `json:"images"` // a result's pictures (tego)
	Source    *struct {
		Type      string `json:"type"`
		MediaType string `json:"media_type"`
		Data      string `json:"data"`
	} `json:"source"`
	// For the work (work.go): a todo or task call's whole input; the lines
	// of a result that say how subagents ended.
	work     json.RawMessage
	workText string
	// For the pictures and videos (chatmedia.go): this block's or a result's;
	// the file a call reads; where a call or result says files are.
	media  []mediaBlock
	file   string
	places []string
	named  []string // the pictures and videos an answer names; nil: not looked yet
}

type message struct {
	Role    string          `json:"role"`
	ID      string          `json:"id"`
	Content json.RawMessage `json:"content"`
}

// One transcript line with what places it in the conversation's tree.
type treeEntry struct {
	id, parent string
	msg        *message
	note       string // compaction and the like
	at         int    // its place among the entries read
	when       time.Time
	line       lineRef // where it is in the file; n 0 when not known
	parts      []block
	decoded    bool
}

// blocks: the message's content, decoded once and kept small: a call keeps
// the line that says what it did, a result its first lines.
func (e *treeEntry) blocks() []block {
	if e.decoded || e.msg == nil {
		return e.parts
	}
	e.decoded = true
	c := e.msg.Content
	if len(c) > 0 && c[0] == '"' {
		var s string
		json.Unmarshal(c, &s)
		e.parts = []block{{Type: "text", Text: s}}
	} else {
		json.Unmarshal(c, &e.parts)
	}
	for i := range e.parts {
		bl := &e.parts[i]
		switch bl.Type {
		case "tool_use":
			bl.Text = toolDetail(bl.Input)
			bl.file = mediaArg(bl.Input)
			var in any
			var all strings.Builder
			json.Unmarshal(bl.Input, &in)
			texts(in, &all)
			bl.places = mediaPlaces(all.String(), true)
			if workTools[bl.Name] {
				bl.work = bl.Input
			}
		case "tool_result":
			full := contentText(bl.Content)
			bl.Text = firstLines(full, 3, 240)
			bl.workText = workLines(full)
			bl.places = mediaPlaces(full, false)
			pics := bl.Images
			if len(bl.Content) > 0 && bl.Content[0] == '[' {
				var in []block
				json.Unmarshal(bl.Content, &in)
				pics = append(in, pics...)
			}
			for j := range pics {
				if m, ok := e.readMedia(&pics[j]); ok {
					bl.media = append(bl.media, m)
				}
			}
		case "image", "video", "media_ref":
			if m, ok := e.readMedia(bl); ok {
				bl.media = []mediaBlock{m}
			}
		}
		bl.Input, bl.Content, bl.Source, bl.Images, bl.Data = nil, nil, nil, nil, ""
	}
	e.msg.Content = nil
	return e.parts
}

// A walk that stops this many entries after the start of what was read left
// a dead branch behind it: the branch in play goes on further back.
const chatDeadBranch = 16

// treeScan: what was read of a tego or Claude Code transcript, from a line
// at from to the end of the line before to. A grown file adds its new lines.
type treeScan struct {
	mu       sync.Mutex
	host     host                // the machine the transcript is on
	path     string              // the transcript; "" when its lines came from elsewhere
	cwd      string              // the folder the agent works in, as the transcript says
	blobs    map[string]blobAt   // tego's pictures, by hash (chatmedia.go)
	aliases  map[string]string   // a hash whose picture another blob holds now
	files    func(string) string // the id of a picture a message names (chatimage.go)
	used     time.Time           // for dropping the least recently used
	loaded   bool
	agent    string
	from, to int64
	asked    int64 // where the last load was asked to start (from: after a line cut there)
	entries  map[string]*treeEntry
	order    []*treeEntry
	last     string    // the entry the conversation goes on from
	lastSaid bool      // some line read says which (also that it is none: "")
	work     *ChatWork // what the last build found (work.go)
}

func newTreeScan(agent string) *treeScan {
	return &treeScan{agent: agent, loaded: true, entries: map[string]*treeEntry{}, blobs: map[string]blobAt{}, aliases: map[string]string{}}
}

// load reads the transcript afresh from offset from (a line cut there is dropped).
func (sc *treeScan) load(ctx context.Context, agent, path string, from int64) error {
	lines, offs, first, end, err := readLinesAt(ctx, sc.host, path, from)
	if err != nil {
		sc.loaded = false
		return err
	}
	if sc.host.remote() {
		images.prefetch(ctx, sc.host, lines)
	}
	fresh := newTreeScan(agent)
	fresh.path = path
	if first > 0 && agent == "tego" { // the folder is on the first line only
		if b, _, err := sc.host.readFrom(ctx, path, 0, 4096); err == nil {
			var head struct{ Cwd string }
			b, _, _ = bytes.Cut(b, []byte{'\n'})
			if json.Unmarshal(b, &head) == nil {
				fresh.cwd = head.Cwd
			}
		}
	}
	fresh.addAt(lines, offs)
	fresh.from, fresh.to = first, end
	sc.loaded, sc.agent, sc.from, sc.to, sc.asked = true, agent, first, end, max(from, 0)
	sc.entries, sc.order, sc.last, sc.lastSaid, sc.work = fresh.entries, fresh.order, fresh.last, fresh.lastSaid, nil
	sc.path, sc.cwd, sc.blobs, sc.aliases = path, fresh.cwd, fresh.blobs, fresh.aliases
	return nil
}

// back reads further back: the lines from offset from (one cut there is
// dropped) to where the scan starts. They go before the ones it has, which
// aren't read again.
func (sc *treeScan) back(ctx context.Context, path string, from int64) error {
	lines, offs, first, end, err := readLinesTo(ctx, sc.host, path, from, sc.from)
	if err != nil {
		sc.loaded = false
		return err
	}
	sc.asked = max(from, 0)
	if end != sc.from {
		return nil // inside one long line: no whole one more
	}
	if sc.host.remote() {
		images.prefetch(ctx, sc.host, lines)
	}
	older := newTreeScan(sc.agent)
	older.path = path
	older.addAt(lines, offs)
	for _, te := range sc.order {
		older.put(te)
	}
	if sc.lastSaid {
		older.last = sc.last
	}
	if sc.cwd != "" {
		older.cwd = sc.cwd
	}
	maps.Copy(older.blobs, sc.blobs)
	maps.Copy(older.aliases, sc.aliases)
	sc.from, sc.entries, sc.order, sc.last, sc.lastSaid, sc.work = first, older.entries, older.order, older.last, older.lastSaid || sc.lastSaid, nil
	sc.cwd, sc.blobs, sc.aliases = older.cwd, older.blobs, older.aliases
	return nil
}

// extend reads the lines written since.
func (sc *treeScan) extend(ctx context.Context, path string) error {
	lines, offs, _, end, err := readLinesAt(ctx, sc.host, path, sc.to)
	if err != nil {
		return err
	}
	if sc.host.remote() {
		images.prefetch(ctx, sc.host, lines)
	}
	sc.addAt(lines, offs)
	sc.to = max(sc.to, end)
	return nil
}

// parseTree reads tego's and Claude Code's transcripts: entries linked to
// their parent, so a rewound or branched conversation shows only the branch
// in play: the one the last entry is on, or, in tego, the one a rewind
// (a "leaf" entry) moved to.
//
// cut: the branch in play goes back past the lines given, behind entries of
// another branch (a rewind to a point older than the tail): read more.
func parseTree(agent string, lines [][]byte) (items []ChatItem, cut bool) {
	sc := newTreeScan(agent)
	sc.add(lines)
	return sc.build()
}

// add takes in lines, in the file's order.
func (sc *treeScan) add(lines [][]byte) { sc.addAt(lines, nil) }

// addAt: add, with where each line starts in the file (nil: not known).
func (sc *treeScan) addAt(lines [][]byte, offs []int64) {
	for i, l := range lines {
		var at lineRef
		if offs != nil {
			at = lineRef{path: sc.path, off: offs[i], n: int64(len(l))}
		}
		if sc.agent != "claude" { // most of tego's bytes: not worth parsing whole
			if bytes.HasPrefix(l, blobLine) {
				if sha := string(after(l, shaKey, 80)); sha != "" && offs != nil {
					b := blobAt{lineRef: at}
					b.sha = sha
					b.mime, b.w, b.h = headOf(after(l, dataKey, 4+mediaHead*4/3))
					sc.blobs[sha] = b
				}
				continue
			}
			if bytes.HasPrefix(l, aliasLine) {
				if sha, to := string(after(l, shaKey, 80)), string(after(l, toKey, 80)); sha != "" && sha != to {
					sc.aliases[sha] = to
				}
				continue
			}
		}
		var e struct {
			Cwd         string   `json:"cwd"`
			Type        string   `json:"type"`
			ID          string   `json:"id"`
			Parent      *string  `json:"parent"`
			UUID        string   `json:"uuid"`
			ParentUUID  *string  `json:"parentUuid"`
			IsSidechain bool     `json:"isSidechain"`
			IsMeta      bool     `json:"isMeta"`
			Message     *message `json:"message"`
			TS          float64  `json:"ts"`        // tego: unix seconds
			Timestamp   string   `json:"timestamp"` // Claude Code: RFC 3339
		}
		if json.Unmarshal(l, &e) != nil {
			continue
		}
		if e.Cwd != "" {
			sc.cwd = e.Cwd
		}
		te := &treeEntry{line: at}
		if e.TS > 0 {
			te.when = time.Unix(int64(e.TS), 0)
		} else if e.Timestamp != "" {
			te.when, _ = time.Parse(time.RFC3339Nano, e.Timestamp)
		}
		if sc.agent == "claude" {
			if e.UUID == "" || e.IsSidechain {
				continue
			}
			te.id = e.UUID
			if e.ParentUUID != nil {
				te.parent = *e.ParentUUID
			}
			if (e.Type == "user" || e.Type == "assistant") && !e.IsMeta {
				te.msg = e.Message
			}
		} else {
			// tego: only messages and compactions are nodes of the tree. A
			// rewind (/tree, editing an earlier message) writes
			// {"type":"leaf","id":<node>}: the id is the node the conversation
			// now continues from, not a node of its own; "" starts over.
			switch e.Type {
			case "message":
				te.msg = e.Message
			case "compaction":
				te.note = "Earlier messages were summarised to free context."
			case "leaf":
				sc.last, sc.lastSaid = e.ID, true
				continue
			default:
				continue
			}
			if e.ID == "" {
				continue
			}
			te.id = e.ID
			if e.Parent != nil {
				te.parent = *e.Parent
			}
		}
		sc.put(te)
		if te.msg != nil || te.note != "" {
			sc.last, sc.lastSaid = te.id, true
		}
	}
}

// put adds an entry after the ones there are.
func (sc *treeScan) put(te *treeEntry) {
	if old, ok := sc.entries[te.id]; ok { // written again: same place
		te.at = old.at
		*old = *te
		return
	}
	te.at = len(sc.order)
	sc.entries[te.id] = te
	sc.order = append(sc.order, te)
}

// build: the items of the branch in play, as far back as was read.
func (sc *treeScan) build() (items []ChatItem, cut bool) {
	entries, order := sc.entries, sc.order
	// The branch in play: from the last entry back to the first.
	on := map[string]bool{}
	oldest := len(order) // where the walk stopped: the entries read before it are on other branches
	for id := sc.last; id != "" && !on[id]; {
		e, ok := entries[id]
		if !ok {
			cut = true // older than the lines read
			break
		}
		on[id] = true
		oldest = e.at
		id = e.parent
	}
	if cut {
		// Only a walk that stops well after the start left another branch
		// behind; one that stops at the start is simply a long conversation.
		dead := 0
		for _, e := range order[:oldest] {
			if !on[e.id] {
				dead++
			}
		}
		cut = dead > chatDeadBranch
	}
	if sc.agent == "claude" {
		parallelResults(order, entries, on)
	}

	b := newChatBuilder()
	b.host, b.cwd, b.blobs, b.aliases = sc.host, sc.cwd, sc.blobs, sc.aliases
	if sc.files != nil {
		b.files = sc.files
	}
	b.files = lookOnce(b.files, !sc.host.remote())
	for _, e := range order { // the file's order: a parent before its children
		if !on[e.id] {
			continue
		}
		b.cur, b.work.now = e.id, e.when
		if e.note != "" {
			b.add(ChatItem{Kind: "note", Text: e.note})
			continue
		}
		if e.msg != nil {
			b.message(e.msg.Role, e.blocks())
		}
	}
	sc.work = b.work.done(time.Now())
	return b.items, cut
}

// parallelResults: Claude Code writes the calls of one answer as a chain of
// entries (one per tool_use) and each result as a child of its call, so the
// conversation goes on from only one of them and the other calls and results
// hang off the branch in play. They belong to it: an off-branch entry joins
// when its parent is on the branch and it is the same answer (same message
// id) or only results to calls on the branch. A rewind's branch starts with
// a message you wrote, so it never joins.
func parallelResults(order []*treeEntry, entries map[string]*treeEntry, on map[string]bool) {
	calls := map[string]bool{}
	callsOf := func(e *treeEntry) {
		if e.msg != nil && e.msg.Role == "assistant" {
			for _, bl := range e.blocks() {
				if bl.Type == "tool_use" && bl.ID != "" {
					calls[bl.ID] = true
				}
			}
		}
	}
	for _, e := range order {
		if on[e.id] {
			callsOf(e)
		}
	}
	for changed := true; changed; {
		changed = false
		for _, e := range order {
			p, ok := entries[e.parent]
			if on[e.id] || e.msg == nil || !ok || !on[p.id] {
				continue
			}
			join := false
			switch e.msg.Role {
			case "assistant":
				join = e.msg.ID != "" && p.msg != nil && p.msg.ID == e.msg.ID
			case "user":
				if blocks := e.blocks(); len(blocks) > 0 {
					join = true
					for _, bl := range blocks {
						if bl.Type != "tool_result" || !calls[bl.ToolUseID] {
							join = false
						}
					}
				}
			}
			if join {
				on[e.id] = true
				callsOf(e)
				changed = true
			}
		}
	}
}

type chatBuilder struct {
	files func(string) string // the id of a picture a message names by its path; "" when it isn't one
	items []ChatItem
	byID  map[string]toolCall // tool calls waiting for their result
	cur   string              // the entry being read: the id of the items it starts
	seq   map[string]int      // items started per entry
	work  *workTracker

	// For pictures and videos (chatmedia.go).
	host    host
	cwd     string            // the folder the agent works in
	blobs   map[string]blobAt // tego's pictures, by hash
	aliases map[string]string
	places  []string          // paths of pictures and videos said so far
	dirs    []string          // the folders they were in, the latest last
	found   map[string]string // the ids of paths looked up
}

// toolCall: a call without its result yet: where it went, and what it reads.
type toolCall struct {
	item, tool int
	name, file string
}

func newChatBuilder() *chatBuilder {
	return &chatBuilder{files: images.addFile, byID: map[string]toolCall{}, found: map[string]string{}, seq: map[string]int{}, work: newWorkTracker()}
}

// call adds a tool call and remembers where it went, for its result.
func (b *chatBuilder) call(id string, t ChatTool, file string) {
	b.add(ChatItem{Kind: "tools", Tools: []ChatTool{t}})
	i := len(b.items) - 1
	if id != "" {
		b.byID[id] = toolCall{i, len(b.items[i].Tools) - 1, t.Name, file}
	}
}

// result fills in a call's result (its first lines); nothing when the call isn't known.
func (b *chatBuilder) result(id, text string, isErr bool, pics []mediaBlock) {
	at, ok := b.byID[id]
	if !ok {
		return
	}
	it := &b.items[at.item]
	t := &it.Tools[at.tool]
	t.Result = text
	t.Error = isErr
	if pics != nil || at.file != "" {
		it.show(b.shown(at, pics, isErr)...)
	}
	delete(b.byID, id)
}

func (b *chatBuilder) add(it ChatItem) {
	// Consecutive tool calls fold into one row; consecutive answers join.
	if n := len(b.items); n > 0 && b.items[n-1].Kind == it.Kind && (it.Kind == "tools" || it.Kind == "assistant") {
		if it.Kind == "tools" {
			b.items[n-1].Tools = append(b.items[n-1].Tools, it.Tools...)
		} else {
			b.items[n-1].Text = strings.TrimSpace(b.items[n-1].Text + "\n\n" + it.Text)
			b.items[n-1].show(it.Media...)
		}
		return
	}
	// The id: the entry it starts at, and which of that entry's items it is.
	if b.cur != "" {
		it.ID = b.cur
		if n := b.seq[b.cur]; n > 0 {
			it.ID += "." + strconv.Itoa(n)
		}
		b.seq[b.cur]++
	}
	b.items = append(b.items, it)
}

func (b *chatBuilder) message(role string, blocks []block) {
	var userText, userImages, videos []string
	whole := map[string]bool{} // your videos that are files: shown instead of the frames they were read as
	if role == "user" {
		for i := range blocks {
			if bl := &blocks[i]; bl.Type == "text" {
				for _, m := range videoMarkRe.FindAllStringSubmatch(bl.Text, -1) {
					if id := b.files(m[2]); id != "" {
						whole[m[1]] = true
						videos = append(videos, id)
					}
				}
			}
		}
	}
	frames := false // the blocks that follow are such frames
	for i := range blocks {
		bl := &blocks[i]
		switch bl.Type {
		case "text":
			t := strings.TrimSpace(bl.Text)
			if role == "user" {
				b.work.text(t) // background reports
				frames = false
				if m := videoHeadRe.FindStringSubmatch(t); m != nil {
					frames = whole[m[1]]
					continue
				}
			}
			if t == "" || hiddenText(t) || (role == "user" && (handback(t) || fileHeadRe.MatchString(t))) {
				continue
			}
			if role == "user" {
				t = videoMarkRe.ReplaceAllStringFunc(t, func(m string) string {
					if whole[videoMarkRe.FindStringSubmatch(m)[1]] {
						return ""
					}
					return m
				})
				if len(whole) > 0 {
					t = strings.TrimSpace(spacesRe.ReplaceAllString(t, " "))
				}
				userText = append(userText, t)
			} else {
				if bl.named == nil { // searched once: a chat is built again each time it grows
					bl.named = append([]string{}, mentions(t)...)
				}
				b.add(b.answer(t, bl.named))
			}
		case "image", "video", "media_ref":
			if role != "user" || frames || len(bl.media) == 0 {
				continue
			}
			if id := b.mediaID(bl.media[0]); id != "" {
				userImages = append(userImages, id)
			} else {
				userText = append(userText, "[image]")
			}
		case "tool_use":
			b.saw(bl.places)
			b.call(bl.ID, ChatTool{Name: bl.Name, Detail: bl.Text}, bl.file)
			b.work.call(bl.ID, bl.Name, bl.work)
		case "tool_result":
			b.saw(bl.places)
			b.result(bl.ToolUseID, bl.Text, bl.IsError, bl.media)
			wt := bl.workText
			if wt == "" {
				wt = bl.Text
			}
			b.work.result(bl.ToolUseID, wt, bl.IsError)
		}
	}
	if len(userText) == 0 && len(userImages) == 0 && len(videos) == 0 {
		return
	}
	text, pics := userImagesWith(strings.Join(userText, "\n\n"), userImages, b.files)
	it := ChatItem{Kind: "user", Text: strings.TrimSpace(text)}
	for _, id := range append(pics, videos...) {
		if m, ok := images.media(id, ""); ok {
			it.show(m)
		}
	}
	for _, m := range it.Media {
		it.Images = append(it.Images, m.ID)
	}
	if it.Text != "" || len(it.Media) > 0 {
		b.add(it)
	}
}

// Text an agent adds to your message for itself, not something you wrote.
func hiddenText(t string) bool {
	for _, p := range []string{"<system-reminder>", "<context-summary>", "<command-name>", "<command-message>", "<local-command-stdout>", "<local-command-caveat>", "Caveat: The messages below", "[Request interrupted", "<task-notification>"} {
		if strings.HasPrefix(t, p) {
			return true
		}
	}
	return false
}

func contentText(raw json.RawMessage) string {
	if len(raw) == 0 {
		return ""
	}
	if raw[0] == '"' {
		var s string
		json.Unmarshal(raw, &s)
		return s
	}
	var blocks []block
	json.Unmarshal(raw, &blocks)
	var parts []string
	for _, b := range blocks {
		if b.Type == "text" {
			parts = append(parts, b.Text)
		}
	}
	return strings.Join(parts, "\n")
}

// toolDetail picks what says most about a call: its command, file or query.
func toolDetail(raw json.RawMessage) string {
	var in map[string]any
	if json.Unmarshal(raw, &in) != nil {
		return ""
	}
	for _, k := range []string{"command", "cmd", "file_path", "path", "pattern", "query", "url", "description", "prompt", "name"} {
		if v, ok := in[k].(string); ok && strings.TrimSpace(v) != "" {
			return firstLines(v, 1, 160)
		}
		if v, ok := in[k].([]any); ok && len(v) > 0 { // codex: ["bash", "-lc", "…"]
			parts := make([]string, 0, len(v))
			for _, p := range v {
				parts = append(parts, fmt.Sprint(p))
			}
			return firstLines(strings.Join(parts, " "), 1, 160)
		}
	}
	keys := make([]string, 0, len(in))
	for k := range in {
		keys = append(keys, k)
	}
	sort.Strings(keys)
	for _, k := range keys {
		if v, ok := in[k].(string); ok && v != "" {
			return firstLines(v, 1, 160)
		}
	}
	return ""
}

func firstLines(s string, n, max int) string {
	s = strings.TrimSpace(s)
	lines := strings.SplitN(s, "\n", n+1)
	if len(lines) > n {
		lines = append(lines[:n], "…")
	}
	s = strings.Join(lines, "\n")
	if r := []rune(s); len(r) > max {
		s = string(r[:max]) + "…"
	}
	return s
}

// parseCodex reads a Codex rollout: messages, function calls and their output.
func parseCodex(lines [][]byte) []ChatItem { return parseCodexWith(lines, images.addFile) }

// parseCodexWith: parseCodex, with pictures named by path found by files.
func parseCodexWith(lines [][]byte, files func(string) string) []ChatItem {
	return codexBuilder(lines, files).items
}

// codexBuilder: what parseCodexWith built, the work too.
func codexBuilder(lines [][]byte, files func(string) string) *chatBuilder {
	b := newChatBuilder()
	b.files = files
	seen := map[string]int{}
	for _, l := range lines {
		// Codex's lines have no ids: an item's is a hash of the line it starts at.
		h := fnv.New64a()
		h.Write(l)
		b.cur = fmt.Sprintf("x%016x", h.Sum64())
		if n := seen[b.cur]; n > 0 {
			seen[b.cur]++
			b.cur += "-" + strconv.Itoa(n)
		} else {
			seen[b.cur] = 1
		}
		var e struct {
			Type    string          `json:"type"`
			Payload json.RawMessage `json:"payload"`
		}
		if json.Unmarshal(l, &e) != nil {
			continue
		}
		raw := l
		if e.Type == "response_item" || e.Type == "session_meta" || e.Type == "turn_context" {
			raw = e.Payload
		}
		var it struct {
			Type    string `json:"type"`
			Role    string `json:"role"`
			Content []struct {
				Type, Text string
			} `json:"content"`
			Name      string `json:"name"`
			Arguments string `json:"arguments"`
			CallID    string `json:"call_id"`
			Output    any    `json:"output"`
			Cwd       string `json:"cwd"` // session_meta, turn_context
		}
		if json.Unmarshal(raw, &it) != nil {
			continue
		}
		if it.Cwd != "" {
			b.cwd = it.Cwd
		}
		switch it.Type {
		case "message":
			var parts []string
			for _, c := range it.Content {
				if t := strings.TrimSpace(c.Text); t != "" && !strings.HasPrefix(t, "<environment_context>") && !strings.HasPrefix(t, "<user_instructions>") {
					parts = append(parts, t)
				}
			}
			if len(parts) == 0 || it.Role == "developer" || it.Role == "system" {
				continue
			}
			kind := "assistant"
			if it.Role == "user" {
				kind = "user"
			}
			if text := strings.Join(parts, "\n\n"); kind == "assistant" {
				b.add(b.answer(text, mentions(text)))
			} else {
				b.add(ChatItem{Kind: kind, Text: text})
			}
		case "function_call", "custom_tool_call", "local_shell_call":
			b.call(it.CallID, ChatTool{Name: it.Name, Detail: toolDetail(json.RawMessage(it.Arguments))}, mediaArg(json.RawMessage(it.Arguments)))
			b.saw(mediaPlaces(it.Arguments, true))
			b.work.call(it.CallID, it.Name, json.RawMessage(it.Arguments))
		case "function_call_output", "custom_tool_call_output":
			if _, ok := b.byID[it.CallID]; ok {
				out := ""
				switch o := it.Output.(type) {
				case string:
					out = o
					var wrapped struct{ Output string }
					if json.Unmarshal([]byte(o), &wrapped) == nil && wrapped.Output != "" {
						out = wrapped.Output
					}
				default:
					bs, _ := json.Marshal(o)
					out = string(bs)
				}
				b.saw(mediaPlaces(out, false))
				b.result(it.CallID, firstLines(out, 3, 240), false, nil)
			}
		}
	}
	return b
}
