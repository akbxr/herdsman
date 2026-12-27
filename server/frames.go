package main

// Single frames of a video, for going through it one by one on the phone.
//
// A phone's player can't do it over the network: it seeks to about there, in
// a second or so, and a heavy video comes re-made (play.go). Here a frame is
// cut from the file itself, as a JPEG near the original's quality.
//
// Which frame is number n, and when it shows, is in an MP4's or MOV's header:
// the times of its pictures (stts), what sets those shown in another order
// right (ctts), and the part of it that is played (elst). So a video whose
// frames aren't evenly spaced (a screen recording) goes by its real times too.
//
// Finding a frame means decoding from the key frame before it, up to 250
// pictures: about as much work for one as for a dozen. The phone asks for a
// few at a time, in the direction it goes, and they are sent as they come.

import (
	"bufio"
	"bytes"
	"context"
	"encoding/binary"
	"errors"
	"fmt"
	"io"
	"math"
	"net/http"
	"net/textproto"
	"os/exec"
	"slices"
	"strconv"
	"strings"
	"time"
)

const (
	frameSide     = 1920             // the longer side, in pixels, at most
	frameBatch    = 16               // the most in one request
	frameMaxBytes = 16 << 20         // of one JPEG
	frameTimeout  = 20 * time.Second // one ffmpeg
	framesKnown   = 2_000_000        // a header that says more is broken (nine hours at 60 a second)
)

// Frames being cut at once: each is an ffmpeg.
var frameSlots = make(chan struct{}, 2)

// frameTimes: the frames of a video in the order they show.
type frameTimes struct {
	scale  int64   // ticks in a second
	at     []int64 // when each shows, in ticks
	fps    float64 // on average
	matrix int     // its colours' matrix (colr: 1 BT.709, 6 BT.601, 9 BT.2020), 0 when it doesn't say
}

// frameInfo: the frames of an MP4 or MOV, from its header; nil when it
// doesn't say (another kind, a video in fragments, one cut together by an
// edit list).
func frameInfo(f io.ReaderAt, size int64) *frameTimes {
	var movie int64 // the movie's ticks in a second, which edits are counted in
	var out *frameTimes
	moov := readMoov(f, size)
	eachBox(moov, func(kind string, b []byte) {
		if kind == "mvhd" {
			movie = timescale(b)
		}
	})
	eachBox(moov, func(kind string, b []byte) {
		if kind == "trak" && out == nil {
			out = trackFrames(b, movie)
		}
	})
	if out == nil || len(out.at) == 0 {
		return nil
	}
	return out
}

// timescale: the ticks in a second an mvhd or mdhd says.
func timescale(b []byte) int64 {
	if len(b) >= 16 && b[0] == 0 {
		return int64(binary.BigEndian.Uint32(b[12:]))
	}
	if len(b) >= 24 && b[0] == 1 {
		return int64(binary.BigEndian.Uint32(b[20:]))
	}
	return 0
}

// inBox: the body of the box at a path of kinds inside b.
func inBox(b []byte, kinds ...string) (out []byte) {
	eachBox(b, func(kind string, body []byte) {
		if out == nil && kind == kinds[0] {
			out = body
			if len(kinds) > 1 {
				out = inBox(body, kinds[1:]...)
			}
		}
	})
	return out
}

// entries: the numbers of a table (stts, ctts), two in each entry.
func entries(b []byte) [][2]uint32 {
	if len(b) < 8 {
		return nil
	}
	n := min(int64(binary.BigEndian.Uint32(b[4:])), int64(len(b)-8)/8)
	out := make([][2]uint32, n)
	for i := range out {
		out[i] = [2]uint32{binary.BigEndian.Uint32(b[8+8*i:]), binary.BigEndian.Uint32(b[12+8*i:])}
	}
	return out
}

// trackFrames: the frames of a track; nil when it isn't a video's. Empty: a
// video's, but its frames can't be told.
func trackFrames(trak []byte, movie int64) *frameTimes {
	mdia := inBox(trak, "mdia")
	if h := inBox(mdia, "hdlr"); len(h) < 12 || string(h[8:12]) != "vide" {
		return nil
	}
	t := &frameTimes{scale: timescale(inBox(mdia, "mdhd"))}
	table := inBox(mdia, "minf", "stbl")
	var n, long int64
	steps := entries(inBox(table, "stts"))
	for _, e := range steps {
		n += int64(e[0])
		long += int64(e[0]) * int64(e[1])
	}
	if t.scale <= 0 || n == 0 || n > framesKnown || long <= 0 {
		return t
	}
	at := make([]int64, 0, n)
	var clock int64
	for _, e := range steps {
		for range e[0] {
			at = append(at, clock)
			clock += int64(e[1])
		}
	}
	i := 0
	for _, e := range entries(inBox(table, "ctts")) {
		for k := uint32(0); k < e[0] && i < len(at); k++ {
			at[i] += int64(int32(e[1]))
			i++
		}
	}
	slices.Sort(at)
	from, to, shift, ok := edit(inBox(trak, "edts", "elst"), t.scale, movie)
	if !ok {
		return t
	}
	for _, v := range at {
		if v >= from && v < to {
			t.at = append(t.at, v-from+shift)
		}
	}
	t.fps = math.Round(float64(n)*float64(t.scale)/float64(long)*1000) / 1000
	t.matrix = colours(inBox(table, "stsd"))
	return t
}

// edit: the part of a track that is played, and how long after the movie
// begins, in the track's ticks. Not ok: several parts.
func edit(b []byte, scale, movie int64) (from, to, shift int64, ok bool) {
	to = math.MaxInt64
	if len(b) < 8 {
		return from, to, 0, true
	}
	n, b, long := int64(binary.BigEndian.Uint32(b[4:])), b[8:], b[0] == 1
	media := false
	for ; n > 0; n-- {
		var dur, start int64
		switch {
		case long && len(b) >= 20:
			dur, start, b = int64(binary.BigEndian.Uint64(b)), int64(binary.BigEndian.Uint64(b[8:])), b[20:]
		case !long && len(b) >= 12:
			dur, start, b = int64(binary.BigEndian.Uint32(b)), int64(int32(binary.BigEndian.Uint32(b[4:]))), b[12:]
		default:
			return from, to, shift, media
		}
		if movie <= 0 || dur < 0 || dur > 1<<40 {
			return 0, 0, 0, false
		}
		ticks := int64(math.Round(float64(dur) * float64(scale) / float64(movie)))
		switch {
		case media:
			return 0, 0, 0, false
		case start == -1: // nothing yet
			shift += ticks
		default:
			media, from = true, start
			if dur > 0 {
				to = start + ticks
			}
		}
	}
	return from, to, shift, true
}

// colours: the matrix a video's description names (colr), 0 when it doesn't.
func colours(stsd []byte) int {
	i := bytes.Index(stsd, []byte("colrncl")) // nclx in an MP4, nclc in a MOV
	if i < 0 || len(stsd) < i+14 {
		return 0
	}
	return int(binary.BigEndian.Uint16(stsd[i+12:]))
}

// seek: where ffmpeg has to begin for frame n to be the first it shows:
// halfway from the one before, as times are rounded on the way.
func (t *frameTimes) seek(n int) float64 {
	if n == 0 {
		return 0
	}
	return float64(t.at[n-1]+t.at[n]) / 2 / float64(t.scale)
}

// runs: the times as [how many, ticks apart], which is one pair for an even
// frame rate.
func (t *frameTimes) runs() [][2]int64 {
	out := [][2]int64{}
	for i := 1; i < len(t.at); i++ {
		d := t.at[i] - t.at[i-1]
		if k := len(out); k > 0 && out[k-1][1] == d {
			out[k-1][0]++
		} else {
			out = append(out, [2]int64{1, d})
		}
	}
	return out
}

// steps: the frame rate and the number of frames, when they can be gone
// through one by one; else zeros.
func (img *chatImage) steps() (float64, int) {
	if img.frames == 0 || img.path == "" || img.host.remote() || ffmpegBin() == "" {
		return 0, 0
	}
	return img.fps, img.frames
}

// frameRate: the frame rate and the number of frames, zeros when unknown.
func frameRate(f io.ReaderAt, size int64) (float64, int) {
	t := frameInfo(f, size)
	if t == nil {
		return 0, 0
	}
	return t.fps, len(t.at)
}

// as: what the agent wrote for its file, when that says more than its name.
func (m ChatMedia) as(p string) ChatMedia {
	if p = strings.TrimPrefix(p, "file://"); p != m.Name {
		m.Path = p
	}
	return m
}

// frameArgs: ffmpeg's, for count frames from n on, written as an HTTP
// multipart that gives each one's length. The CPU finds the first one a third
// of a second sooner; the video chip takes a third of the work, which is
// better for those nobody waits for yet (ahead).
func frameArgs(img *chatImage, t *frameTimes, n, count int, ahead bool) []string {
	args := []string{"-v", "error", "-nostdin"}
	if ahead {
		args = append(args, "-hwaccel", "videotoolbox")
	}
	if n > 0 {
		args = append(args, "-seek_timestamp", "1", "-ss", strconv.FormatFloat(t.seek(n), 'f', 6, 64))
	}
	var vf []string
	if max(img.w, img.h) > frameSide {
		vf = append(vf, fmt.Sprintf("scale=w=%d:h=%d:force_original_aspect_ratio=decrease:force_divisible_by=2", frameSide, frameSide))
	}
	// A JPEG's colours are BT.601's, an HD video's BT.709's: taken as they are
	// its greens and reds are off. A video that doesn't say which it has is
	// taken as Android's player takes it: by its size.
	switch {
	case t.matrix == 1 || t.matrix == 0 && max(img.w, img.h) > 720:
		vf = append(vf, "colorspace=ispace=bt709:iprimaries=bt709:itrc=bt709:space=smpte170m:primaries=bt709:trc=bt709:range=pc:format=yuv420p")
	case t.matrix == 9:
		vf = append(vf, "colorspace=ispace=bt2020ncl:iprimaries=bt709:itrc=bt709:space=smpte170m:primaries=bt709:trc=bt709:range=pc:format=yuv420p")
	default:
		vf = append(vf, "scale=out_range=pc", "format=yuvj420p")
	}
	// The pictures' own times don't matter any more, only their order: a second
	// apart, so that two close ones of an uneven video aren't rounded to one
	// time, which the encoder refuses.
	vf = append(vf, "settb=1/1000", "setpts=N*1000")
	return append(args, "-i", img.path, "-map", "0:v:0", "-an", "-sn", "-dn", "-frames:v", strconv.Itoa(count), "-fps_mode", "passthrough",
		"-vf", strings.Join(vf, ","), "-c:v", "mjpeg", "-q:v", "3", "-flush_packets", "1", "-f", "mpjpeg", "-")
}

// cut sends count frames from n on, as they come; at its end the channel is
// closed and the error is there.
func (img *chatImage) cut(ctx context.Context, t *frameTimes, n, count int, ahead bool) (<-chan []byte, *error) {
	out, failed := make(chan []byte, count), new(error) // room for all: ffmpeg doesn't wait for the phone
	go func() {
		defer close(out)
		select {
		case frameSlots <- struct{}{}:
			defer func() { <-frameSlots }()
		case <-ctx.Done():
			*failed = ctx.Err()
			return
		}
		ctx, cancel := context.WithTimeout(ctx, frameTimeout)
		defer cancel()
		cmd := exec.CommandContext(ctx, ffmpegBin(), frameArgs(img, t, n, count, ahead)...)
		var said bytes.Buffer
		cmd.Stderr = &said
		pipe, err := cmd.StdoutPipe()
		if err == nil {
			err = cmd.Start()
		}
		if err != nil {
			*failed = err
			return
		}
		got := 0
		r := bufio.NewReaderSize(pipe, 64<<10)
		for ; got < count; got++ {
			pic, err := nextJPEG(r)
			if err != nil {
				break
			}
			out <- pic
		}
		if got == count {
			io.Copy(io.Discard, r)
		} else {
			cancel() // it ended, or sent something else
		}
		if cmd.Wait(); got < count {
			line, _, _ := strings.Cut(strings.TrimSpace(said.String()), "\n")
			*failed = errors.New(strings.TrimSpace("ffmpeg couldn't cut this frame: " + line))
		}
	}()
	return out, failed
}

// nextJPEG: the next part of ffmpeg's multipart.
func nextJPEG(r *bufio.Reader) ([]byte, error) {
	line := ""
	for line == "" { // the end of the one before
		var err error
		if line, err = textproto.NewReader(r).ReadLine(); err != nil {
			return nil, err
		}
	}
	if !strings.HasPrefix(line, "--") {
		return nil, errors.New("not a part")
	}
	head, err := textproto.NewReader(r).ReadMIMEHeader()
	if err != nil {
		return nil, err
	}
	n, err := strconv.Atoi(head.Get("Content-Length"))
	if err != nil || n <= 0 || n > frameMaxBytes {
		return nil, errors.New("a part without its length")
	}
	pic := make([]byte, n)
	_, err = io.ReadFull(r, pic)
	return pic, err
}

// GET /api/frames?id=…: when each frame of a video shows.
// GET /api/frames?id=…&n=…&count=…: frames from number n (from 0) on, each a
// JPEG with its length before it (4 bytes, the first the highest); with back=1
// from n backwards; with ahead=1 nobody waits for them yet.
func (s *server) frames(w http.ResponseWriter, r *http.Request) {
	q := r.URL.Query()
	id := q.Get("id")
	if !imageIDRe.MatchString(id) {
		writeErr(w, http.StatusBadRequest, errors.New("bad id"))
		return
	}
	n, count := -1, 1
	for _, a := range []struct {
		name string
		to   *int
	}{{"n", &n}, {"count", &count}} {
		if v := q.Get(a.name); v != "" {
			i, err := strconv.Atoi(v)
			if err != nil || i < 0 {
				writeErr(w, http.StatusBadRequest, errors.New("bad "+a.name))
				return
			}
			*a.to = i
		}
	}
	img, ok := images.get(id)
	if ok {
		_, k := img.steps()
		ok = k > 0
	}
	if !ok {
		writeErr(w, http.StatusNotFound, errors.New("no such video (any more), or its frames can't be told apart"))
		return
	}
	f, err := img.open()
	if err != nil {
		writeErr(w, http.StatusNotFound, err)
		return
	}
	t := frameInfo(f, img.size)
	f.Close()
	if t == nil || n >= len(t.at) {
		writeErr(w, http.StatusNotFound, errors.New("past the end of the video"))
		return
	}
	w.Header().Set("Cache-Control", "no-store")
	if n < 0 {
		writeJSON(w, map[string]any{"frames": len(t.at), "fps": t.fps, "scale": t.scale, "start": t.at[0], "runs": t.runs()})
		return
	}
	back := q.Get("back") == "1"
	count = min(max(count, 1), frameBatch)
	from := n
	if back {
		from = max(0, n-count+1)
		count = n - from + 1
	}
	count = min(count, len(t.at)-from)
	pics, failed := img.cut(r.Context(), t, from, count, q.Get("ahead") == "1")
	if back { // the one asked for comes last: once all are there, it goes first
		var all [][]byte
		for p := range pics {
			all = append(all, p)
		}
		turned := make(chan []byte, len(all))
		if len(all) == count { // else none of them is surely the one asked for
			slices.Reverse(all)
			for _, p := range all {
				turned <- p
			}
		}
		close(turned)
		pics = turned
	}
	sent := false
	for p := range pics {
		if !sent {
			w.Header().Set("Content-Type", "application/octet-stream")
			sent = true
		}
		var head [4]byte
		binary.BigEndian.PutUint32(head[:], uint32(len(p)))
		if _, err := w.Write(append(head[:], p...)); err != nil {
			return
		}
		http.NewResponseController(w).Flush()
	}
	if !sent && r.Context().Err() == nil {
		w.Header().Del("Cache-Control")
		writeErr(w, http.StatusBadGateway, *failed)
	}
}
