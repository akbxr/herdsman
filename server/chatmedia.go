package main

// Pictures and videos the agent shows, for the phone's chat: what its tools
// looked at (a screenshot read, a frame rendered) and the files it names in
// its answers ("the render is at out/final.mp4").
//
// Where they come from:
//   tego         writes a picture once, as a blob line of its own, and refers to
//                it by its hash (media_ref); a line may say another blob holds it now
//   Claude Code  writes them inline, as base64 in the message's line
//   a file       named by an answer, or by the call of a tool that reads files
//
// Transcripts hold hundreds of MB of pictures, so what is kept of one is where
// its line is, its kind and its size in pixels (from its first bytes). The
// line is read again when the phone asks for the picture. A video is served
// with ranges, from its file, so it plays while it loads.

import (
	"bytes"
	"context"
	"encoding/base64"
	"encoding/binary"
	"encoding/json"
	"errors"
	"image"
	"io"
	"net/http"
	"net/url"
	"os"
	"os/exec"
	"path"
	"path/filepath"
	"regexp"
	"strconv"
	"strings"
	"syscall"
	"time"
)

// ChatMedia is a picture or a video in the conversation.
type ChatMedia struct {
	ID   string `json:"id"`             // for /api/image (a video: a still of it) and /api/media
	Kind string `json:"kind"`           // image, video
	Name string `json:"name,omitempty"` // the file's name, when it has one
	W    int    `json:"w,omitempty"`    // in pixels, 0 unknown
	H    int    `json:"h,omitempty"`
	MS   int64  `json:"ms,omitempty"`   // a video's length
	Size int64  `json:"size,omitempty"` // a file's bytes
	// A video that doesn't come as fast as it plays, from afar: better played
	// from /api/play.m3u8 (play.go).
	Heavy bool `json:"heavy,omitempty"`
	// A video whose frames can be gone through one by one (frames.go): how many
	// there are, and in a second on average.
	FPS    float64 `json:"fps,omitempty"`
	Frames int     `json:"frames,omitempty"`
	Path   string  `json:"path,omitempty"` // the file as the agent wrote it, when that is more than its name
}

const (
	videoMaxBytes = 4 << 30 // the largest video served (streamed from its file)
	mediaPerItem  = 60      // the most shown for one item
	mediaHead     = 96 << 10
)

var videoExts = map[string]bool{".mp4": true, ".mov": true, ".m4v": true, ".webm": true, ".mkv": true}

// mediaExt: whether a path ends as a picture or a video does.
func mediaExt(p string) bool {
	e := strings.ToLower(path.Ext(p))
	return imageExts[e] || videoExts[e]
}

// mediaType: the Content-Type of a picture or a video, from its first
// bytes; "" when it is neither.
func mediaType(head []byte) string {
	if t := imageType(head); t != "" {
		return t
	}
	if len(head) >= 12 && string(head[4:8]) == "ftyp" {
		switch string(head[8:12]) {
		case "qt  ":
			return "video/quicktime"
		case "heic", "heix", "mif1", "msf1", "avif", "avis", "M4A ", "M4B ":
			return "" // a still, or sound only
		}
		return "video/mp4"
	}
	if bytes.HasPrefix(head, []byte{0x1a, 0x45, 0xdf, 0xa3}) {
		if bytes.Contains(head, []byte("webm")) {
			return "video/webm"
		}
		return "video/x-matroska"
	}
	return ""
}

func isVideo(mime string) bool { return strings.HasPrefix(mime, "video/") }

// lineRef: where a picture is in a transcript: the line it is written on.
type lineRef struct {
	path   string
	off, n int64
	sha    string // a blob's hash; "" for one written in a message
}

// A picture or video block, as the transcript has it.
type mediaBlock struct {
	mime, data string // inline; data is dropped once at says where it is
	sha        string // a reference to a blob
	at         *lineRef
	w, h       int
}

// blobAt is a blob line read: where, and what its first bytes say.
type blobAt struct {
	lineRef
	mime string
	w, h int
}

// The start of a blob or alias line, as tego writes them.
var (
	blobLine  = []byte(`{"type":"blob"`)
	aliasLine = []byte(`{"type":"alias"`)
	shaKey    = []byte(`"sha":"`)
	toKey     = []byte(`"to":"`)
	dataKey   = []byte(`"data":"`)
)

// after: the string value that follows key in a line of plain JSON (hashes
// and base64 have nothing to unescape), at most n bytes of it.
func after(l, key []byte, n int) []byte {
	i := bytes.Index(l, key)
	if i < 0 {
		return nil
	}
	v := l[i+len(key):]
	cut := v[:min(len(v), n)]
	if j := bytes.IndexByte(cut, '"'); j >= 0 {
		return cut[:j]
	}
	return cut
}

// headOf: what the first bytes of base64 text are, without decoding the rest.
func headOf(b64 []byte) (mime string, w, h int) {
	n := min(len(b64), base64.StdEncoding.EncodedLen(mediaHead)) / 4 * 4
	head := make([]byte, base64.StdEncoding.DecodedLen(n))
	k, err := base64.StdEncoding.Decode(head, b64[:n])
	if err != nil || k == 0 {
		return "", 0, 0
	}
	mime = mediaType(head[:k])
	if mime != "" && !isVideo(mime) {
		w, h = imageDims(head[:k])
	}
	return mime, w, h
}

// imageDims: a picture's size in pixels, from its first bytes; 0, 0 unknown.
func imageDims(head []byte) (int, int) {
	if cfg, _, err := image.DecodeConfig(bytes.NewReader(head)); err == nil {
		return cfg.Width, cfg.Height
	}
	// WebP: no decoder in the standard library, but its header is plain.
	if len(head) < 30 || string(head[:4]) != "RIFF" || string(head[8:12]) != "WEBP" {
		return 0, 0
	}
	switch string(head[12:16]) {
	case "VP8 ":
		return int(binary.LittleEndian.Uint16(head[26:]) & 0x3fff), int(binary.LittleEndian.Uint16(head[28:]) & 0x3fff)
	case "VP8L":
		b := binary.LittleEndian.Uint32(head[21:])
		return int(b&0x3fff) + 1, int(b>>14&0x3fff) + 1
	case "VP8X":
		return int(uint32(head[24])|uint32(head[25])<<8|uint32(head[26])<<16) + 1, int(uint32(head[27])|uint32(head[28])<<8|uint32(head[29])<<16) + 1
	}
	return 0, 0
}

// videoInfo: the size and length an MP4 or MOV says in its header; zeros
// for another kind or a header it doesn't find.
func videoInfo(f io.ReaderAt, size int64) (w, h int, ms int64) {
	eachBox(readMoov(f, size), func(kind string, b []byte) {
		switch kind {
		case "mvhd":
			var scale, dur uint64
			if len(b) >= 20 && b[0] == 0 {
				scale, dur = uint64(binary.BigEndian.Uint32(b[12:])), uint64(binary.BigEndian.Uint32(b[16:]))
			} else if len(b) >= 32 && b[0] == 1 {
				scale, dur = uint64(binary.BigEndian.Uint32(b[20:])), binary.BigEndian.Uint64(b[24:])
			}
			if scale > 0 && dur < 1<<50 {
				ms = int64(dur * 1000 / scale)
			}
		case "trak":
			eachBox(b, func(kind string, b []byte) {
				m := 40 // where the matrix is
				if len(b) > 0 && b[0] == 1 {
					m = 52
				}
				if kind != "tkhd" || len(b) < m+44 {
					return
				}
				tw, th := int(binary.BigEndian.Uint32(b[m+36:])>>16), int(binary.BigEndian.Uint32(b[m+40:])>>16)
				if tw == 0 || th == 0 || w > 0 {
					return // a sound track, or not the first picture
				}
				if binary.BigEndian.Uint32(b[m:]) == 0 { // turned a quarter: filmed upright
					tw, th = th, tw
				}
				w, h = tw, th
			})
		}
	})
	return
}

// readMoov: the header of an MP4 or MOV; nil when it isn't found.
func readMoov(f io.ReaderAt, size int64) []byte {
	for at, n := int64(0), 0; at+8 <= size && n < 64; n++ {
		var hd [16]byte
		if k, _ := f.ReadAt(hd[:], at); k < 8 {
			return nil
		}
		box, head := int64(binary.BigEndian.Uint32(hd[:])), int64(8)
		if box == 1 {
			box, head = int64(binary.BigEndian.Uint64(hd[8:])), 16
		} else if box == 0 {
			box = size - at
		}
		if box < head {
			return nil
		}
		if string(hd[4:8]) == "moov" {
			if box > 32<<20 {
				return nil
			}
			moov := make([]byte, box-head)
			if k, _ := f.ReadAt(moov, at+head); k < len(moov) {
				return nil
			}
			return moov
		}
		at += box
	}
	return nil
}

// eachBox: the boxes in an MP4 box's body.
func eachBox(b []byte, f func(kind string, body []byte)) {
	for len(b) >= 8 {
		n := int(binary.BigEndian.Uint32(b))
		if n < 8 || n > len(b) {
			return
		}
		f(string(b[4:8]), b[8:n])
		b = b[n:]
	}
}

// addLine keeps where a picture in a transcript is, and returns its id.
func (s *imageStore) addLine(h host, at lineRef, mime, key string, w, hh int) string {
	id := imageID("t", h.machine, key)
	s.mu.Lock()
	defer s.mu.Unlock()
	if v, ok := s.files.get(id); ok {
		if old := v.(*chatImage); old.line != nil && *old.line == at {
			return id
		}
	}
	s.files.add(id, &chatImage{mime: mime, line: &at, key: key, host: h, w: w, h: hh}, 1)
	return id
}

// media: what the phone is told of a picture or video by its id.
func (s *imageStore) media(id, name string) (ChatMedia, bool) {
	img, ok := s.get(id)
	if !ok {
		return ChatMedia{}, false
	}
	m := ChatMedia{ID: id, Kind: "image", Name: name, W: img.w, H: img.h, MS: img.ms}
	if isVideo(img.mime) {
		m.Kind = "video"
	}
	if img.path != "" {
		m.Name, m.Size = path.Base(img.path), img.size
		m.Heavy = isVideo(img.mime) && img.heavy()
		m.FPS, m.Frames = img.steps()
	}
	return m, true
}

// fresh: whether what an id names can still be served: a file here that was
// rendered again, or deleted, has to be looked up again.
func (s *imageStore) fresh(id string) bool {
	img, ok := s.get(id)
	if !ok {
		return false
	}
	if img.path == "" || img.host.remote() {
		return true
	}
	fi, err := os.Lstat(img.path)
	return err == nil && fi.Size() == img.size && fi.ModTime().Equal(img.mtime)
}

// lineBytes: the bytes of a picture in a transcript, its line read again.
func (img *chatImage) lineBytes() ([]byte, error) {
	id := imageID("t", img.host.machine, img.key)
	images.mu.Lock()
	v, ok := images.blocks.get(id)
	images.mu.Unlock()
	if ok {
		return v.(*chatImage).data, nil
	}
	ctx, cancel := context.WithTimeout(context.Background(), 30*time.Second)
	defer cancel()
	l, _, err := img.host.readAll(ctx, img.line.path, img.line.off, img.line.n)
	if err != nil {
		return nil, err
	}
	if int64(len(l)) > img.line.n {
		l = l[:img.line.n]
	}
	b64 := ""
	if img.line.sha != "" {
		var e struct{ SHA, Data string }
		if json.Unmarshal(l, &e) == nil && e.SHA == img.line.sha {
			b64 = e.Data
		}
	} else {
		var v any
		if json.Unmarshal(l, &v) == nil {
			b64 = dataIn(v, img.key)
		}
	}
	if b64 == "" {
		return nil, errors.New("the transcript changed")
	}
	data, err := base64.StdEncoding.DecodeString(b64)
	if err != nil {
		return nil, err
	}
	switch t := mediaType(data); {
	case t == "":
		return nil, errors.New("not a picture")
	case isVideo(t): // asked for in ranges, many times; a picture's sizes are kept as thumbs
		images.mu.Lock()
		images.blocks.add(id, &chatImage{data: data}, int64(len(data)))
		images.mu.Unlock()
	}
	return data, nil
}

// inlineKey names a picture written in a message by its base64 text.
func inlineKey(b64 string) string { return imageID("i", b64) }

// dataIn finds the base64 text of that key among a line's values.
func dataIn(v any, key string) string {
	switch v := v.(type) {
	case []any:
		for _, x := range v {
			if d := dataIn(x, key); d != "" {
				return d
			}
		}
	case map[string]any:
		if d, ok := v["data"].(string); ok && inlineKey(d) == key {
			return d
		}
		for _, x := range v {
			if d := dataIn(x, key); d != "" {
				return d
			}
		}
	}
	return ""
}

// readMedia: a picture or video block of an entry, kept small: with the
// entry's line known, where it is instead of its data.
func (e *treeEntry) readMedia(bl *block) (mediaBlock, bool) {
	if bl.Source != nil && bl.Data == "" && bl.Source.Type == "base64" {
		bl.MediaType, bl.Data = bl.Source.MediaType, bl.Source.Data
	}
	switch bl.Type {
	case "media_ref":
		sha, ok := strings.CutPrefix(bl.Data, "sha256:")
		return mediaBlock{sha: sha}, ok
	case "image", "video":
		m := mediaBlock{mime: bl.MediaType, data: bl.Data}
		if e.line.n > 0 {
			if m.mime, m.w, m.h = headOf([]byte(bl.Data)); m.mime != "" {
				at := e.line
				m.at, m.data, m.sha = &at, "", inlineKey(bl.Data)
			}
		}
		return m, true
	}
	return mediaBlock{}, false
}

// mediaID: the id of a block's picture; "" when it isn't one, or its blob
// is on a line that wasn't read.
func (b *chatBuilder) mediaID(m mediaBlock) string {
	if m.at != nil {
		return images.addLine(b.host, *m.at, m.mime, m.sha, m.w, m.h)
	}
	if m.sha == "" {
		return images.addBlock(m.mime, m.data)
	}
	sha := m.sha
	for i := 0; i < 8 && b.aliases[sha] != ""; i++ {
		sha = b.aliases[sha]
	}
	blob, ok := b.blobs[sha]
	if !ok || blob.mime == "" {
		return ""
	}
	return images.addLine(b.host, blob.lineRef, blob.mime, sha, blob.w, blob.h)
}

// show adds pictures and videos to an item, each once.
func (it *ChatItem) show(ms ...ChatMedia) {
next:
	for _, m := range ms {
		if len(it.Media) >= mediaPerItem {
			return
		}
		for _, old := range it.Media {
			if old.ID == m.ID {
				continue next
			}
		}
		it.Media = append(it.Media, m)
	}
}

// The tools whose argument is a file they look at.
var viewTools = map[string]bool{"read": true, "_read": true, "view_image": true, "view": true}

// mediaArg: the picture or video file a call names as its argument.
func mediaArg(raw json.RawMessage) string {
	var in map[string]any
	if json.Unmarshal(raw, &in) != nil {
		return ""
	}
	for _, k := range []string{"path", "file_path", "image_path", "filename", "file"} {
		if v, ok := in[k].(string); ok && mediaExt(v) && !strings.Contains(v, "://") {
			return v
		}
	}
	return ""
}

// texts: every string in a call's input, a line each.
func texts(v any, out *strings.Builder) {
	switch v := v.(type) {
	case string:
		out.WriteString(v)
		out.WriteByte('\n')
	case []any:
		for _, x := range v {
			texts(x, out)
		}
	case map[string]any:
		for _, x := range v {
			texts(x, out)
		}
	}
}

const mediaExtAlt = `(?:png|jpe?g|gif|webp|mp4|m4v|mov|webm|mkv)`

var (
	// A path to a picture or a video in running text: no spaces.
	mediaWordRe = regexp.MustCompile("(?i)[^\\s\"'<>()\\[\\]{}`|*=,;:]+\\." + mediaExtAlt + `\b`)
	// `like this.png`: a code span may have spaces.
	mediaCodeRe = regexp.MustCompile("(?i)`([^`\\n]+\\." + mediaExtAlt + ")`")
	// [text](path.png) and ![alt](path.png "title").
	mediaLinkRe = regexp.MustCompile(`(?i)(!?)\[([^\]\n]*)\]\(<?([^)\n>"]+?\.` + mediaExtAlt + `)>?(?:\s+"[^"\n]*")?\)`)
	fenceRe     = regexp.MustCompile("(?ms)^[ \t]*```.*?(?:^[ \t]*```[ \t]*$|\\z)")
	cdRe        = regexp.MustCompile(`(?m)(?:^|[;&|(]\s*)cd\s+("[^"\n]+"|'[^'\n]+'|[^\s;&|)]+)`)
)

// hasMediaExt: a quick look, before the slower search.
func hasMediaExt(s string) bool {
	for _, e := range []string{".png", ".jp", ".gif", ".webp", ".mp4", ".m4v", ".mov", ".webm", ".mkv", ".PNG", ".JP", ".MP4", ".MOV"} {
		if strings.Contains(s, e) {
			return true
		}
	}
	return false
}

// mediaPlaces: what a call or its result says of where files are: full
// paths of pictures and videos, and the folders it went to.
func mediaPlaces(s string, call bool) (out []string) {
	if len(s) > 256<<10 {
		s = s[:256<<10]
	}
	if call && strings.Contains(s, "cd ") {
		for _, m := range cdRe.FindAllStringSubmatch(s, 8) {
			if d := strings.Trim(m[1], `"'`); strings.HasPrefix(d, "/") || strings.HasPrefix(d, "~/") {
				out = append(out, strings.TrimRight(d, "/")+"/")
			}
		}
	}
	if hasMediaExt(s) {
		for _, p := range mediaWordRe.FindAllString(s, 40) {
			if strings.HasPrefix(p, "/") && !strings.HasPrefix(p, "//") || strings.HasPrefix(p, "~/") {
				out = append(out, p)
			}
		}
	}
	return out
}

// mentions: the pictures and videos an answer names, in order: the path as
// written, and whether it is shown there as a markdown image.
func mentions(text string) []string {
	if !hasMediaExt(text) {
		return nil
	}
	// Blanked, not cut, so that places stay comparable.
	blank := func(m string) string { return strings.Repeat(" ", len(m)) }
	text = fenceRe.ReplaceAllStringFunc(text, blank)
	type found struct {
		at int
		p  string
	}
	var all []found
	take := func(re *regexp.Regexp, group int) {
		for _, m := range re.FindAllStringSubmatchIndex(text, -1) {
			all = append(all, found{m[0], text[m[2*group]:m[2*group+1]]})
		}
		text = re.ReplaceAllStringFunc(text, blank)
	}
	take(mediaLinkRe, 3)
	take(mediaCodeRe, 1)
	take(mediaWordRe, 0)
	// Three passes, each in order: merged by place.
	for i := 1; i < len(all); i++ {
		for j := i; j > 0 && all[j].at < all[j-1].at; j-- {
			all[j], all[j-1] = all[j-1], all[j]
		}
	}
	var out []string
	seen := map[string]bool{}
	for _, f := range all {
		p := f.p
		if strings.HasPrefix(p, "file://") {
			p = strings.TrimPrefix(p, "file://")
		}
		if strings.Contains(p, "://") || strings.HasPrefix(p, "//") || seen[p] {
			continue // on the web: the answer's link opens it
		}
		seen[p] = true
		out = append(out, p)
	}
	return out
}

// saw remembers where files are, for names an answer gives without their
// folder; the latest last.
func (b *chatBuilder) saw(places []string) {
	for _, p := range places {
		b.places = append(b.places, p)
		dir := p
		if !strings.HasSuffix(p, "/") {
			dir = path.Dir(p) + "/"
		}
		for i, d := range b.dirs {
			if d == dir {
				b.dirs = append(b.dirs[:i], b.dirs[i+1:]...)
				break
			}
		}
		b.dirs = append(b.dirs, dir)
	}
	if n := len(b.places); n > 2000 {
		b.places = append([]string(nil), b.places[n-1000:]...)
	}
	if n := len(b.dirs); n > 24 {
		b.dirs = append([]string(nil), b.dirs[n-24:]...)
	}
}

// find: the id of the picture or video a path names: as it is, in the
// folder the agent works in, or where the conversation had that name last.
func (b *chatBuilder) find(p string) string {
	if id, ok := b.found[p]; ok && id != "" {
		return id
	}
	id := b.look(p)
	if id == "" {
		if q, err := url.PathUnescape(p); err == nil && q != p {
			id = b.look(q)
		}
	}
	b.found[p] = id
	return id
}

func (b *chatBuilder) look(p string) string {
	if strings.HasPrefix(p, "/") || strings.HasPrefix(p, "~/") {
		return b.files(p)
	}
	p = strings.TrimPrefix(p, "./")
	if b.cwd != "" {
		if id := b.files(path.Join(b.cwd, p)); id != "" {
			return id
		}
	}
	for i := len(b.places) - 1; i >= 0; i-- {
		if strings.HasSuffix(b.places[i], "/"+p) {
			if id := b.files(b.places[i]); id != "" {
				return id
			}
		}
	}
	for i := len(b.dirs) - 1; i >= 0; i-- {
		d := b.dirs[i]
		if strings.HasPrefix(d, "~/") {
			if strings.HasPrefix(p, "../") {
				continue // path.Join would climb out of "~"
			}
			d = "~/" + path.Join(d[2:], p)
		} else {
			d = path.Join(d, p)
		}
		if id := b.files(d); id != "" {
			return id
		}
	}
	return ""
}

// lookOnce: files, asked once per path and build. An answer's names are looked
// for in every folder the conversation went to, mostly in vain and the same
// ones again and again; a folder that is gone (here) is asked about once too.
func lookOnce(files func(string) string, here bool) func(string) string {
	ids, dirs := map[string]string{}, map[string]bool{}
	return func(p string) string {
		id, ok := ids[p]
		if ok {
			return id
		}
		if dir := path.Dir(p); here && strings.HasPrefix(dir, "/") {
			there, known := dirs[dir]
			if !known {
				_, err := os.Stat(dir)
				there = err == nil
				dirs[dir] = there
			}
			if !there {
				ids[p] = ""
				return ""
			}
		}
		id = files(p)
		ids[p] = id
		return id
	}
}

// answer: an answer's text with the pictures and videos it names (see
// mentions). A markdown image that is shown leaves the text: it would be
// there twice.
func (b *chatBuilder) answer(text string, named []string) ChatItem {
	it := ChatItem{Kind: "assistant", Text: text}
	for _, p := range named {
		if len(it.Media) >= mediaPerItem {
			break
		}
		if id := b.find(p); id != "" {
			if m, ok := images.media(id, path.Base(p)); ok {
				it.show(m.as(p))
			}
			b.saw([]string{b.pathOf(id)})
		}
	}
	if len(it.Media) > 0 && strings.Contains(text, "![") {
		fences := fenceRe.FindAllStringIndex(text, -1)
		var out strings.Builder
		at := 0
	links:
		for _, m := range mediaLinkRe.FindAllStringSubmatchIndex(text, -1) {
			if m[2] == m[3] || b.found[strings.TrimPrefix(text[m[6]:m[7]], "file://")] == "" {
				continue
			}
			for _, f := range fences {
				if m[0] >= f[0] && m[0] < f[1] {
					continue links
				}
			}
			out.WriteString(text[at:m[0]])
			at = m[1]
		}
		out.WriteString(text[at:])
		it.Text = strings.TrimSpace(blankLinesRe.ReplaceAllString(out.String(), "\n\n"))
	}
	return it
}

var blankLinesRe = regexp.MustCompile(`\n[ \t]*\n(?:[ \t]*\n)+`)

func (b *chatBuilder) pathOf(id string) string {
	if img, ok := images.get(id); ok && img.path != "" {
		return img.path
	}
	return "/"
}

// shown: what a tool call showed the agent, once its result is there. A
// video read as a row of frames is shown as the video, when it is a file.
func (b *chatBuilder) shown(call toolCall, pics []mediaBlock, failed bool) (out []ChatMedia) {
	name := ""
	if call.file != "" {
		name = path.Base(call.file)
		if !failed && (videoExts[strings.ToLower(path.Ext(name))] || len(pics) == 0 && viewTools[strings.ToLower(call.name)]) {
			if id := b.find(call.file); id != "" {
				if m, ok := images.media(id, name); ok {
					return []ChatMedia{m.as(call.file)}
				}
			}
		}
	}
	for _, p := range pics {
		if id := b.mediaID(p); id != "" {
			if m, ok := images.media(id, name); ok {
				out = append(out, m.as(call.file))
			}
		}
	}
	return out
}

// "[Video #1: /path/x.mp4]" in your message to tego, "[Video #1] 12 frames
// in order…" before the frames it was read as.
var (
	videoMarkRe = regexp.MustCompile(`\[Video #(\d+):\s*([^\]\n]+?)\s*\]`)
	videoHeadRe = regexp.MustCompile(`^\[Video #(\d+)\] `)
	fileHeadRe  = regexp.MustCompile(`^<file path="[^"]*" type="(?:image|video)">`)
)

// GET /api/media?id=…: a picture or video of the chat whole, a video with
// ranges.
func (s *server) media(w http.ResponseWriter, r *http.Request) {
	id := r.URL.Query().Get("id")
	if !imageIDRe.MatchString(id) {
		writeErr(w, http.StatusBadRequest, errors.New("bad id"))
		return
	}
	img, ok := images.get(id)
	if !ok {
		writeErr(w, http.StatusNotFound, errors.New("no such picture or video (any more)"))
		return
	}
	w.Header().Set("Cache-Control", "private, max-age=86400")
	w.Header().Set("X-Content-Type-Options", "nosniff")
	if img.path != "" && !img.host.remote() {
		f, err := img.open()
		if err != nil {
			w.Header().Del("Cache-Control")
			writeErr(w, http.StatusNotFound, err)
			return
		}
		defer f.Close()
		w.Header().Set("Content-Type", img.mime)
		http.ServeContent(w, r, "", img.mtime, f)
		return
	}
	data, err := img.bytes()
	if err != nil {
		w.Header().Del("Cache-Control")
		writeErr(w, http.StatusNotFound, err)
		return
	}
	w.Header().Set("Content-Type", mediaType(data))
	http.ServeContent(w, r, "", time.Time{}, bytes.NewReader(data))
}

// open: a file here, if it is still the one that was named.
func (img *chatImage) open() (*os.File, error) {
	f, err := os.OpenFile(img.path, os.O_RDONLY|syscall.O_NOFOLLOW, 0)
	if err != nil {
		return nil, err
	}
	fi, err := f.Stat()
	if err == nil && (!fi.Mode().IsRegular() || fi.Size() != img.size || !fi.ModTime().Equal(img.mtime)) {
		err = errors.New("the file changed")
	}
	if err != nil {
		f.Close()
		return nil, err
	}
	return f, nil
}

// Stills made at once: each is an ffmpeg.
var stillSlots = make(chan struct{}, 2)

// still: a frame of a video as a picture, by ffmpeg, else by macOS's Quick
// Look. A second in (a tenth of a short one): the first frame is often black.
func (img *chatImage) still(ctx context.Context) ([]byte, error) {
	select {
	case stillSlots <- struct{}{}:
		defer func() { <-stillSlots }()
	case <-ctx.Done():
		return nil, ctx.Err()
	}
	ctx, cancel := context.WithTimeout(ctx, 20*time.Second)
	defer cancel()
	file := img.path
	if file == "" || img.host.remote() {
		data, err := img.bytes()
		if err != nil {
			return nil, err
		}
		tmp, err := os.CreateTemp("", "herdsman-still-*.mp4")
		if err != nil {
			return nil, err
		}
		defer os.Remove(tmp.Name())
		_, err = tmp.Write(data)
		if cerr := tmp.Close(); err == nil {
			err = cerr
		}
		if err != nil {
			return nil, err
		}
		file = tmp.Name()
	} else if f, err := img.open(); err != nil {
		return nil, err
	} else {
		f.Close()
	}
	at := time.Second
	if img.ms > 0 {
		at = min(at, time.Duration(img.ms)*time.Millisecond/10)
	}
	if bin := ffmpegBin(); bin != "" {
		for _, ss := range []time.Duration{at, 0} { // past the end of a very short one: nothing comes
			out, err := exec.CommandContext(ctx, bin, "-v", "error", "-nostdin", "-ss", strconv.FormatFloat(ss.Seconds(), 'f', 3, 64), "-i", file,
				"-frames:v", "1", "-an", "-vf", "scale=w=960:h=960:force_original_aspect_ratio=decrease:force_divisible_by=2",
				"-c:v", "png", "-f", "image2pipe", "-").Output()
			if err == nil && imageType(out) != "" {
				return out, nil
			}
		}
	}
	dir, err := os.MkdirTemp("", "herdsman-still-")
	if err != nil {
		return nil, err
	}
	defer os.RemoveAll(dir)
	if err := exec.CommandContext(ctx, "/usr/bin/qlmanage", "-t", "-s", "960", "-o", dir, file).Run(); err != nil {
		return nil, errors.New("no still of this video: ffmpeg isn't installed, and Quick Look can't read it")
	}
	return os.ReadFile(filepath.Join(dir, filepath.Base(file)+".png"))
}

// brewTool: a program on PATH or in Homebrew's folders (launchd's PATH is
// short); "" when it isn't there.
func brewTool(name string) string {
	for _, n := range []string{name, "/opt/homebrew/bin/" + name, "/usr/local/bin/" + name} {
		if p, err := exec.LookPath(n); err == nil {
			return p
		}
	}
	return ""
}
