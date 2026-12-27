package main

import (
	"context"
	"encoding/json"
	"fmt"
	"math/rand"
	"os"
	"path/filepath"
	"reflect"
	"regexp"
	"strings"
	"testing"
	"time"
)

// phoneChat is what the phone holds, and does with an answer. ChatSync.kt does
// the same, and is tested with the answers recorded here:
//
//	HERDSMAN_FIXTURE=../android/app/src/test/resources/chat-sync.json go test -run TestChatDeltaIsTheWholeChat .
type phoneChat struct {
	version string
	all     map[string]any
	items   []any
}

func (p *phoneChat) take(t *testing.T, reply any) (kind string) {
	t.Helper()
	b, err := json.Marshal(reply)
	if err != nil {
		t.Fatal(err)
	}
	var m map[string]any
	json.Unmarshal(b, &m)
	items, _ := m["items"].([]any)
	delete(m, "items")
	delta, _ := m["delta"].(map[string]any)
	delete(m, "delta")
	switch {
	case m["same"] == true:
		delete(m, "same")
		kind = "same"
	case delta != nil:
		kind = "delta"
		if delta["base"] != p.version {
			t.Fatalf("a delta of %v for a phone that has %s", delta["base"], p.version)
		}
		skip, at := int(delta["skip"].(float64)), delta["at"].([]any)
		next := make([]any, int(delta["count"].(float64)))
		for i, a := range at {
			next[int(a.(float64))] = items[i]
		}
		for i := range next {
			if next[i] == nil {
				next[i] = p.items[i+skip]
			}
		}
		p.items = next
	default:
		kind = "whole"
		p.items = items
	}
	for k, v := range m { // "same" names empty fields a whole answer leaves out
		if v == nil || v == "" {
			delete(m, k)
		}
	}
	p.version, p.all = m["version"].(string), m
	return kind
}

// growing is a transcript being written, with everything that happens to one.
type growing struct {
	rnd   *rand.Rand
	agent string
	path  string
	media string // a folder of pictures the answers name
	n     int
	nodes []string // the entries of the branch in play
	open  []string // calls without their result, "<call> <entry>"
}

func (g *growing) id() string { g.n++; return fmt.Sprintf("e%d", g.n) }

func (g *growing) write(t *testing.T, l string) {
	f, err := os.OpenFile(g.path, os.O_APPEND|os.O_CREATE|os.O_WRONLY, 0o600)
	if err != nil {
		t.Fatal(err)
	}
	f.WriteString(l + "\n")
	f.Close()
}

func (g *growing) entry(t *testing.T, role string, content any) string {
	id := g.id()
	var parent any
	if len(g.nodes) > 0 {
		parent = g.nodes[len(g.nodes)-1]
	}
	msg := map[string]any{"role": role, "content": content}
	e := map[string]any{"type": "message", "id": id, "parent": parent, "message": msg}
	if g.agent == "claude" {
		msg["id"] = "m" + id
		e = map[string]any{"type": role, "uuid": id, "parentUuid": parent, "cwd": g.media, "message": msg}
	}
	b, _ := json.Marshal(e)
	g.write(t, string(b))
	g.nodes = append(g.nodes, id)
	return id
}

func text(s string) map[string]any { return map[string]any{"type": "text", "text": s} }

func (g *growing) picture(t *testing.T) string {
	name := fmt.Sprintf("p%d.png", g.rnd.Intn(6))
	switch g.rnd.Intn(4) {
	case 0:
		os.Remove(filepath.Join(g.media, name))
	case 1: // rendered again: another picture by the same name
		os.WriteFile(filepath.Join(g.media, name), testPNG(t, 10+g.rnd.Intn(40), 10+g.rnd.Intn(40)), 0o600)
	}
	return filepath.Join(g.media, name)
}

func (g *growing) step(t *testing.T) {
	switch k := g.rnd.Intn(20); {
	case k < 3:
		g.entry(t, "user", []any{text(fmt.Sprintf("please do thing %d", g.n))})
	case k < 7:
		s := fmt.Sprintf("answer %d", g.n)
		if g.rnd.Intn(3) == 0 {
			s += " is at " + g.picture(t)
		}
		g.entry(t, "assistant", []any{text(s)})
	case k < 12: // one to three calls
		var calls []any
		for i := 0; i <= g.rnd.Intn(3); i++ {
			c := fmt.Sprintf("c%d.%d", g.n, i)
			calls = append(calls, map[string]any{"type": "tool_use", "id": c, "name": "bash", "input": map[string]any{"command": "run " + c}})
			g.open = append(g.open, c)
		}
		g.entry(t, "assistant", calls)
	case k < 17: // some of the results, in any order
		if len(g.open) == 0 {
			return
		}
		g.rnd.Shuffle(len(g.open), func(i, j int) { g.open[i], g.open[j] = g.open[j], g.open[i] })
		n := 1 + g.rnd.Intn(len(g.open))
		var results []any
		for _, c := range g.open[:n] {
			results = append(results, map[string]any{"type": "tool_result", "tool_use_id": c, "content": "said " + c, "is_error": g.rnd.Intn(5) == 0})
		}
		g.open = g.open[n:]
		g.entry(t, "user", results)
	case k == 17: // summarised
		if g.agent == "tego" {
			id := g.id()
			parent := ""
			if len(g.nodes) > 0 {
				parent = g.nodes[len(g.nodes)-1]
			}
			g.write(t, fmt.Sprintf(`{"type":"compaction","id":%q,"parent":%q}`, id, parent))
			g.nodes = append(g.nodes, id)
		}
	case k == 18: // rewound
		if len(g.nodes) > 2 {
			g.nodes = g.nodes[:len(g.nodes)-1-g.rnd.Intn(min(8, len(g.nodes)-1))]
			if g.agent == "tego" {
				g.write(t, fmt.Sprintf(`{"type":"leaf","id":%q}`, g.nodes[len(g.nodes)-1]))
			}
		}
	default: // nothing the phone sees
		g.write(t, `{"type":"title","title":"t","ts":1}`)
	}
}

func lookAtFile(t *testing.T, agent, path string, status *AgentEvent) chatLook {
	t.Helper()
	l := chatLook{agent: agent, path: path, status: status}
	if st, err := os.Stat(path); err == nil {
		l.there, l.size, l.mtime = true, st.Size(), st.ModTime()
	}
	return l
}

func forgetReads(scansToo bool) {
	chatCache.Lock()
	clear(chatCache.m)
	chatCache.Unlock()
	if scansToo {
		scans.Lock()
		clear(scans.m)
		scans.Unlock()
	}
}

// What a phone makes of the changes it is sent is, at every point, the chat a
// phone that opens it then gets: with a transcript that grows, is summarised,
// rewound and left for another, pictures drawn again, other limits (older
// messages, search) and a server started anew.
func TestChatDeltaIsTheWholeChat(t *testing.T) {
	kinds := map[string]int{}
	type recorded struct {
		Reply any   `json:"reply"`
		Want  []any `json:"want"`
	}
	var fixture []recorded
	for seed := int64(0); seed < 12; seed++ {
		rnd := rand.New(rand.NewSource(seed))
		agent := []string{"tego", "claude"}[seed%2]
		dir := mustEval(t, t.TempDir())
		g := &growing{rnd: rnd, agent: agent, media: dir, path: filepath.Join(dir, "s0.jsonl")}
		var phone phoneChat
		limit := 12
		for step := 0; step < 100; step++ {
			for i := 0; i <= rnd.Intn(4); i++ {
				g.step(t)
			}
			switch rnd.Intn(40) {
			case 0: // /clear
				g = &growing{rnd: rnd, agent: agent, media: dir, path: filepath.Join(dir, fmt.Sprintf("s%d.jsonl", step)), n: g.n}
			case 1, 2: // scrolled back, or searched
				limit = []int{5, 12, 40, chatAllItems}[rnd.Intn(4)]
			case 3: // the server started again
				past.Lock()
				past.pages = newLRU(pastItems)
				past.Unlock()
				forgetReads(true)
			}
			var status *AgentEvent
			if rnd.Intn(3) > 0 {
				status = &AgentEvent{Seq: int64(step), State: []string{"working", "idle"}[rnd.Intn(2)]}
			}
			l := lookAtFile(t, agent, g.path, status)
			a, err := chatAnswer(context.Background(), l, limit, phone.version, true)
			if err != nil {
				t.Fatal(err)
			}
			if a.version == phone.version {
				kinds["held"]++
			} else {
				reply := a.reply()
				kinds[phone.take(t, reply)]++
				if seed == 0 && step < 60 {
					fixture = append(fixture, recorded{reply, phone.items})
				}
			}
			if a.version != phone.version {
				t.Fatalf("seed %d step %d: the phone has version %s, not %s", seed, step, phone.version, a.version)
			}

			forgetReads(rnd.Intn(2) == 0)
			whole, err := chatAnswer(context.Background(), l, limit, "", true)
			if err != nil {
				t.Fatal(err)
			}
			var opened phoneChat
			if k := opened.take(t, whole.reply()); k != "whole" {
				t.Fatalf("a phone without a version got %s", k)
			}
			if phone.version != opened.version {
				t.Fatalf("seed %d step %d: version %s, opened now %s", seed, step, phone.version, opened.version)
			}
			if len(phone.items)+len(opened.items) > 0 && !reflect.DeepEqual(phone.items, opened.items) {
				t.Fatalf("seed %d step %d:\nphone %v\nwhole %v", seed, step, phone.items, opened.items)
			}
			// (A status reported again as it was isn't sent: its number and time differ.)
			for _, m := range []map[string]any{phone.all, opened.all} {
				if st, ok := m["status"].(map[string]any); ok {
					delete(st, "seq")
				}
			}
			if !reflect.DeepEqual(phone.all, opened.all) {
				t.Fatalf("seed %d step %d:\nphone %v\nwhole %v", seed, step, phone.all, opened.all)
			}
		}
	}
	t.Logf("answers: %v", kinds)
	if kinds["delta"] < 300 || kinds["whole"] < 10 || kinds["same"] < 10 || kinds["held"] < 10 {
		t.Errorf("not all kinds of answers were tried: %v", kinds)
	}
	if p := os.Getenv("HERDSMAN_FIXTURE"); p != "" {
		b, _ := json.Marshal(fixture)
		b = regexp.MustCompile(`/[^"\s]*TestChatDeltaIsTheWholeChat\d+/\d+`).ReplaceAll(b, []byte("/w"))
		if err := os.WriteFile(p, append(b, '\n'), 0o644); err != nil {
			t.Fatal(err)
		}
	}
}

// The same with the transcripts on this Mac, written again line by line in a
// temporary folder: HERDSMAN_TRANSCRIPTS=a.jsonl:b.jsonl go test -run TestChatDeltaReal.
// It prints sizes, nothing that is in them.
func TestChatDeltaReal(t *testing.T) {
	list := os.Getenv("HERDSMAN_TRANSCRIPTS")
	if list == "" {
		t.Skip("set HERDSMAN_TRANSCRIPTS")
	}
	for _, p := range strings.Split(list, ":") {
		b, err := os.ReadFile(p)
		if err != nil {
			t.Fatal(err)
		}
		agent := agentOfTranscript(p)
		all := strings.SplitAfter(string(b), "\n")
		to := filepath.Join(t.TempDir(), "s.jsonl")
		f, err := os.Create(to)
		if err != nil {
			t.Fatal(err)
		}
		at := max(0, len(all)-1500)
		f.WriteString(strings.Join(all[:at], ""))
		var phone phoneChat
		var sent, whole, answers int
		for at < len(all) {
			for n := 1 + rand.Intn(3); n > 0 && at < len(all); n-- {
				f.WriteString(all[at])
				at++
			}
			l := lookAtFile(t, agent, to, nil)
			a, err := chatAnswer(context.Background(), l, chatMaxItems, phone.version, true)
			if err != nil {
				t.Fatal(err)
			}
			if a.version != phone.version {
				r := a.reply()
				j, _ := json.Marshal(r)
				sent += len(j)
				answers++
				phone.take(t, r)
			}
			full, err := chatAnswer(context.Background(), l, chatMaxItems, "", true)
			if err != nil {
				t.Fatal(err)
			}
			var opened phoneChat
			r := full.reply()
			opened.take(t, r)
			j, _ := json.Marshal(r)
			whole += len(j)
			if phone.version != opened.version || !reflect.DeepEqual(phone.items, opened.items) || !reflect.DeepEqual(phone.all, opened.all) {
				t.Fatalf("line %d of %d: the phone's chat isn't the whole one", at, len(all))
			}
		}
		f.Close()
		os.Remove(to)
		t.Logf("%s, %d MB: %d answers of %d bytes on average, whole pages %d", agent, len(b)>>20, answers, sent/max(answers, 1), whole/max(answers, 1))
	}
}

// An older app, which says no wait, gets what it always did.
func TestChatOldApp(t *testing.T) {
	dir := t.TempDir()
	g := &growing{rnd: rand.New(rand.NewSource(1)), agent: "tego", media: dir, path: filepath.Join(dir, "s.jsonl")}
	g.entry(t, "user", []any{text("one")})
	l := lookAtFile(t, "tego", g.path, nil)
	l.prompt = &prompt{Options: []string{"Yes"}}
	ask := func(have string) map[string]any {
		t.Helper()
		a, err := chatAnswer(context.Background(), l, 120, have, false)
		if err != nil {
			t.Fatal(err)
		}
		b, _ := json.Marshal(a.reply())
		var m map[string]any
		json.Unmarshal(b, &m)
		return m
	}
	first := ask("")
	if first["version"] == "" || len(first["items"].([]any)) != 1 || first["prompt"] != nil {
		t.Fatalf("first: %v", first)
	}
	v := first["version"].(string)
	if m := ask(v); m["same"] != true || m["items"] != nil {
		t.Errorf("unchanged: %v", m)
	}
	l.status = &AgentEvent{State: "blocked"}
	if m := ask(v); m["same"] != true || m["status"].(map[string]any)["state"] != "blocked" {
		t.Errorf("another status: %v", m)
	}
	time.Sleep(2 * time.Millisecond)
	g.entry(t, "assistant", []any{text("two")})
	l = lookAtFile(t, "tego", g.path, nil)
	if m := ask(v); m["delta"] != nil || len(m["items"].([]any)) != 2 {
		t.Errorf("changed: %v", m)
	}
}

// Reading further back piece by piece gives what one read from there does.
func TestReadBackIsReadWhole(t *testing.T) {
	ctx := context.Background()
	check := func(t *testing.T, agent, path string, from []int64) {
		t.Helper()
		piece, whole := &treeScan{}, &treeScan{}
		if err := piece.load(ctx, agent, path, from[0]); err != nil {
			t.Fatal(err)
		}
		for _, at := range from[1:] {
			piece.build() // (as readTree does in between)
			if err := piece.back(ctx, path, at); err != nil {
				t.Fatal(err)
			}
		}
		if err := whole.load(ctx, agent, path, from[len(from)-1]); err != nil {
			t.Fatal(err)
		}
		a, cutA := piece.build()
		b, cutB := whole.build()
		if cutA != cutB || piece.last != whole.last || piece.from != whole.from || piece.to != whole.to || piece.cwd != whole.cwd ||
			!reflect.DeepEqual(a, b) || !reflect.DeepEqual(piece.work, whole.work) {
			t.Fatalf("%s from %v: %d items (cut %v, last %q, from %d), whole %d (cut %v, last %q, from %d)",
				agent, from, len(a), cutA, piece.last, piece.from, len(b), cutB, whole.last, whole.from)
		}
	}
	for seed := int64(0); seed < 40; seed++ {
		rnd := rand.New(rand.NewSource(seed))
		dir := mustEval(t, t.TempDir())
		g := &growing{rnd: rnd, agent: []string{"tego", "claude"}[seed%2], media: dir, path: filepath.Join(dir, "s.jsonl")}
		for range 120 {
			g.step(t)
		}
		st, _ := os.Stat(g.path)
		from := []int64{st.Size()}
		for from[len(from)-1] > 0 {
			from = append(from, max(0, from[len(from)-1]-1-rnd.Int63n(st.Size()/3)))
			check(t, g.agent, g.path, from)
		}
	}
	if list := os.Getenv("HERDSMAN_TRANSCRIPTS"); list != "" {
		for _, p := range strings.Split(list, ":") {
			st, err := os.Stat(p)
			if err != nil {
				t.Fatal(err)
			}
			n := st.Size()
			check(t, agentOfTranscript(p), p, []int64{n - 1<<20, n - 3<<20, n - 6<<20, n - 12<<20, n - 24<<20, n - 48<<20})
		}
	}
}
