package main

import (
	"bytes"
	"crypto/sha256"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"image"
	"net/http"
	"net/http/httptest"
	"os"
	"os/exec"
	"path/filepath"
	"reflect"
	"strings"
	"testing"
	"time"
)

// mediaChat writes a transcript and reads its conversation as the server does.
func mediaChat(t *testing.T, agent, transcript string) []ChatItem {
	t.Helper()
	p := filepath.Join(t.TempDir(), "s.jsonl")
	if err := os.WriteFile(p, []byte(transcript), 0o644); err != nil {
		t.Fatal(err)
	}
	st, _ := os.Stat(p)
	items, _, err := readChat(agent, p, st, chatMaxItems)
	if err != nil {
		t.Fatal(err)
	}
	return items
}

func getMedia(query string, header ...string) *httptest.ResponseRecorder {
	r := httptest.NewRequest(http.MethodGet, "/api/media?"+query, nil)
	for i := 0; i+1 < len(header); i += 2 {
		r.Header.Set(header[i], header[i+1])
	}
	rec := httptest.NewRecorder()
	(&server{}).media(rec, r)
	return rec
}

func blobOf(b []byte) (line, ref string) {
	b64 := base64.StdEncoding.EncodeToString(b)
	sum := sha256.Sum256([]byte(b64))
	sha := hex.EncodeToString(sum[:])
	return `{"type":"blob","sha":"` + sha + `","data":"` + b64 + `"}`, sha
}

func js(s string) string { b, _ := json.Marshal(s); return string(b) }

// tego keeps pictures as blob lines and refers to them, in your messages and
// in tool results; an alias says another blob holds one now.
func TestChatMediaBlobs(t *testing.T) {
	mine, seen, slim := testPNG(t, 40, 30), testPNG(t, 64, 20), testPNG(t, 50, 50)
	l1, s1 := blobOf(mine)
	l2, s2 := blobOf(seen)
	l3, s3 := blobOf(slim)
	gone := strings.Repeat("ab", 32)
	ref := func(sha string) string {
		return `{"type":"media_ref","name":"image","media_type":"image/png","data":"sha256:` + sha + `"}`
	}
	items := mediaChat(t, "tego", strings.Join([]string{
		`{"type":"header","id":"s","cwd":"/tmp"}`,
		l1,
		`{"type":"message","id":"u1","message":{"role":"user","content":[{"type":"text","text":"look [Image #1: /gone/x.png]"},` + ref(s1) + `]}}`,
		`{"type":"message","id":"a1","parent":"u1","message":{"role":"assistant","content":[{"type":"tool_use","id":"c1","name":"read","input":{"path":"out/shot.png"}},{"type":"tool_use","id":"c2","name":"screenshot","input":{}}]}}`,
		l2, l3,
		`{"type":"alias","sha":"` + gone + `","to":"` + s3 + `","media_type":"image/png"}`,
		`{"type":"message","id":"u2","parent":"a1","message":{"role":"user","content":[{"type":"tool_result","tool_use_id":"c1","content":"Image out/shot.png (64x20)","images":[` + ref(s2) + `]},{"type":"tool_result","tool_use_id":"c2","content":"ok","images":[` + ref(gone) + `,` + ref(strings.Repeat("0", 64)) + `]}]}}`,
	}, "\n")+"\n")
	if len(items) != 2 || items[0].Text != "look" || len(items[0].Media) != 1 || len(items[1].Media) != 2 {
		t.Fatalf("got %+v", items)
	}
	if m := items[0].Media[0]; m.W != 40 || m.H != 30 || m.Kind != "image" || !reflect.DeepEqual(items[0].Images, []string{m.ID}) {
		t.Errorf("mine: %+v %v", m, items[0].Images)
	}
	if m := items[1].Media[0]; m.Name != "shot.png" || m.W != 64 || m.H != 20 {
		t.Errorf("seen: %+v", m)
	}
	for i, want := range map[string][]byte{items[0].Media[0].ID: mine, items[1].Media[0].ID: seen, items[1].Media[1].ID: slim} {
		if rec := getImage(t, "id="+i); rec.Code != 200 || !bytes.Equal(rec.Body.Bytes(), want) {
			t.Errorf("%s: %d, %d bytes", i, rec.Code, rec.Body.Len())
		}
		if rec := getMedia("id=" + i); rec.Code != 200 || !bytes.Equal(rec.Body.Bytes(), want) || rec.Header().Get("Content-Type") != "image/png" {
			t.Errorf("media %s: %d, %d bytes", i, rec.Code, rec.Body.Len())
		}
	}
}

// Claude Code writes a tool's pictures inline, in the result's content.
func TestChatMediaInline(t *testing.T) {
	pic := testPNG(t, 30, 60)
	src := `{"type":"image","source":{"type":"base64","media_type":"image/png","data":"` + base64.StdEncoding.EncodeToString(pic) + `"}}`
	items := mediaChat(t, "claude", strings.Join([]string{
		`{"type":"assistant","uuid":"1","parentUuid":null,"cwd":"/tmp","message":{"role":"assistant","content":[{"type":"tool_use","id":"c1","name":"Read","input":{"file_path":"/gone/a.png"}}]}}`,
		`{"type":"user","uuid":"2","parentUuid":"1","message":{"role":"user","content":[{"type":"tool_result","tool_use_id":"c1","content":[{"type":"text","text":"here"},` + src + `]}]}}`,
	}, "\n")+"\n")
	if len(items) != 1 || len(items[0].Media) != 1 || items[0].Tools[0].Result != "here" {
		t.Fatalf("got %+v", items)
	}
	m := items[0].Media[0]
	if m.Name != "a.png" || m.W != 30 || m.H != 60 {
		t.Errorf("%+v", m)
	}
	if rec := getImage(t, "id="+m.ID); rec.Code != 200 || !bytes.Equal(rec.Body.Bytes(), pic) {
		t.Errorf("serve: %d, %d bytes", rec.Code, rec.Body.Len())
	}
}

// An answer's files: full paths, paths from the folder it works in, and bare
// names of files the conversation had before; nothing for what isn't there.
func TestChatMediaMentions(t *testing.T) {
	dir := t.TempDir()
	pic := testPNG(t, 20, 10)
	for _, p := range []string{"work/out/a.png", "work/b c.png", "renders/final.png", "renders/other.png", "made/new.png"} {
		os.MkdirAll(filepath.Dir(filepath.Join(dir, p)), 0o755)
		os.WriteFile(filepath.Join(dir, p), pic, 0o644)
	}
	names := func(answer string) []string {
		items := mediaChat(t, "tego", strings.Join([]string{
			`{"type":"header","id":"s","cwd":` + js(filepath.Join(dir, "work")) + `}`,
			`{"type":"message","id":"a1","message":{"role":"assistant","content":[{"type":"tool_use","id":"c1","name":"bash","input":{"command":` + js("cd "+dir+"/made && make new") + `}}]}}`,
			`{"type":"message","id":"u1","parent":"a1","message":{"role":"user","content":[{"type":"tool_result","tool_use_id":"c1","content":` + js("wrote "+dir+"/renders/final.png") + `}]}}`,
			`{"type":"message","id":"a2","parent":"u1","message":{"role":"assistant","content":[{"type":"text","text":` + js(answer) + `}]}}`,
		}, "\n")+"\n")
		var out []string
		for _, m := range items[len(items)-1].Media {
			out = append(out, m.Name)
		}
		return append(out, items[len(items)-1].Text)
	}
	for _, c := range []struct {
		answer string
		want   []string
	}{
		{"See `out/a.png` and " + dir + "/renders/final.png.", []string{"a.png", "final.png", "See `out/a.png` and " + dir + "/renders/final.png."}},
		{"The render is final.png, beside other.png.", []string{"final.png", "other.png", "The render is final.png, beside other.png."}},
		{"`b c.png`", []string{"b c.png", "`b c.png`"}},
		{"new.png is done", []string{"new.png", "new.png is done"}},
		{"Before:\n\n![before](out/a.png)\n\nAfter: ![](b%20c.png)", []string{"a.png", "b c.png", "Before:\n\nAfter:"}},
		{"[the shot](out/a.png), again out/a.png", []string{"a.png", "[the shot](out/a.png), again out/a.png"}},
		{"![x](https://example.com/a.png) and nothing.png *.png", []string{"![x](https://example.com/a.png) and nothing.png *.png"}},
		{"```\ncp out/a.png x\n```\ndone", []string{"```\ncp out/a.png x\n```\ndone"}},
	} {
		if got := names(c.answer); !reflect.DeepEqual(got, c.want) {
			t.Errorf("%q:\n got %q\nwant %q", c.answer, got, c.want)
		}
	}
}

func testMP4(t *testing.T, p string) {
	t.Helper()
	bin := brewTool("ffmpeg")
	if bin == "" {
		t.Skip("no ffmpeg")
	}
	if out, err := exec.Command(bin, "-v", "error", "-y", "-f", "lavfi", "-i", "testsrc=size=320x180:rate=10:duration=2", "-pix_fmt", "yuv420p", p).CombinedOutput(); err != nil {
		t.Skipf("ffmpeg: %v %s", err, out)
	}
}

// A video: named by an answer or read as frames, it is the file, with its
// size and length, a still, and ranges for playing it.
func TestChatMediaVideo(t *testing.T) {
	dir := t.TempDir()
	clip := filepath.Join(dir, "clip.mp4")
	testMP4(t, clip)
	data, _ := os.ReadFile(clip)
	l, sha := blobOf(testPNG(t, 9, 9))
	ref := `{"type":"media_ref","name":"image","media_type":"image/png","data":"sha256:` + sha + `"}`
	items := mediaChat(t, "tego", strings.Join([]string{
		`{"type":"header","id":"s","cwd":` + js(dir) + `}`, l,
		`{"type":"message","id":"u0","message":{"role":"user","content":[{"type":"text","text":` + js("watch [Video #1: "+clip+"] please") + `},{"type":"text","text":"[Video #1] 2 frames in order, at 0:00"},` + ref + `,` + ref + `]}}`,
		`{"type":"message","id":"a1","parent":"u0","message":{"role":"assistant","content":[{"type":"tool_use","id":"c1","name":"read","input":{"path":"clip.mp4","frames":2}}]}}`,
		`{"type":"message","id":"u1","parent":"a1","message":{"role":"user","content":[{"type":"tool_result","tool_use_id":"c1","content":"Video clip.mp4: 2 frames","images":[` + ref + `]}]}}`,
		`{"type":"message","id":"a2","parent":"u1","message":{"role":"assistant","content":[{"type":"text","text":"It is in clip.mp4."}]}}`,
	}, "\n")+"\n")
	if len(items) != 3 {
		t.Fatalf("got %+v", items)
	}
	if items[0].Text != "watch please" {
		t.Errorf("text %q", items[0].Text)
	}
	var id string
	for _, it := range items {
		if len(it.Media) != 1 {
			t.Fatalf("%s: %+v", it.Kind, it.Media)
		}
		m := it.Media[0]
		if m.Kind != "video" || m.Name != "clip.mp4" || m.W != 320 || m.H != 180 || m.MS < 1900 || m.MS > 2100 || m.Size != int64(len(data)) {
			t.Errorf("%s: %+v", it.Kind, m)
		}
		id = m.ID
	}
	rec := getMedia("id="+id, "Range", "bytes=100-199")
	if rec.Code != http.StatusPartialContent || !bytes.Equal(rec.Body.Bytes(), data[100:200]) || rec.Header().Get("Content-Type") != "video/mp4" ||
		rec.Header().Get("Content-Range") != fmt.Sprintf("bytes 100-199/%d", len(data)) {
		t.Errorf("range: %d %v %d bytes", rec.Code, rec.Header(), rec.Body.Len())
	}
	rec = getImage(t, "id="+id+"&w=160")
	cfg, _, err := image.DecodeConfig(rec.Body)
	if rec.Code != 200 || err != nil || cfg.Width != 160 || cfg.Height != 90 {
		t.Errorf("still: %d %v %dx%d", rec.Code, err, cfg.Width, cfg.Height)
	}
	// Rendered again: what was named is gone, and the chat is read afresh.
	os.Chtimes(clip, time.Now().Add(time.Hour), time.Now().Add(time.Hour))
	if rec := getMedia("id=" + id); rec.Code != http.StatusNotFound || images.fresh(id) {
		t.Errorf("rendered again: %d, fresh %v", rec.Code, images.fresh(id))
	}
}

func TestMediaRefusesTricks(t *testing.T) {
	for _, q := range []string{"id=../../etc/passwd", "id=", "id=t/etc/hosts"} {
		if rec := getMedia(q); rec.Code != http.StatusBadRequest {
			t.Errorf("%s: %d", q, rec.Code)
		}
	}
	dir := t.TempDir()
	os.WriteFile(filepath.Join(dir, "notes.mp4"), []byte("secret text, not a video"), 0o644)
	os.WriteFile(filepath.Join(dir, "a.mp4"), testPNG(t, 4, 4), 0o644) // a picture named as a video
	for _, n := range []string{"notes.mp4", "a.mp4"} {
		if id := images.addFile(filepath.Join(dir, n)); id != "" {
			t.Errorf("%s accepted", n)
		}
	}
}
