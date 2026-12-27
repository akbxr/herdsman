package main

// A heavy video, lighter while it is watched.
//
// A render at 18 Mbit/s doesn't come through a home's uplink as fast as it
// plays. The phone then asks for it as an HTTP Live Stream: a list of
// 3-second pieces, 720p at 4 Mbit/s. ffmpeg makes them as they are asked for,
// from the place being watched, so nothing waits for the whole film. Reading,
// scaling and writing all happen in the Mac's video chip (VideoToolbox), at
// twice the speed of watching at most: a few percent of one core.

import (
	"bytes"
	"context"
	"errors"
	"fmt"
	"log"
	"math"
	"net/http"
	"net/url"
	"os"
	"os/exec"
	"path/filepath"
	"strconv"
	"strings"
	"sync"
	"time"
)

const (
	playPiece    = 3                // seconds
	playSide     = 1280             // the longer side, in pixels
	playHeavyBps = 6_000_000        // more than this doesn't come as fast as it plays, from afar
	playSmall    = 12 << 20         // a file this small comes whole soon enough
	playAhead    = 6                // pieces a run may still be from the one asked for, else it starts anew there
	playIdle     = 40 * time.Second // nobody asks: the conversion stops
	playKeep     = 5 * time.Minute  // and then what it made goes
	playMost     = 2                // videos kept at once
	playWait     = 25 * time.Second
	playTurn     = 5 * time.Second // how long a run somebody waits for is left to it
)

var ffmpegBin = sync.OnceValue(func() string { return brewTool("ffmpeg") })

// playable: whether a video can be had as a stream; heavy: whether it should
// be, from afar.
func (img *chatImage) playable() bool {
	return isVideo(img.mime) && img.path != "" && !img.host.remote() && img.ms > 0 && img.w > 0 && img.h > 0 && ffmpegBin() != ""
}

func (img *chatImage) heavy() bool {
	return img.size > playSmall && img.ms > 0 && img.size*8*1000/img.ms > playHeavyBps && img.playable()
}

// pieces: how many the video is cut in; an end shorter than a quarter of a
// second is left out, as there may be no frame in it.
func pieces(ms int64) int { return max(1, int(math.Ceil(float64(ms-250)/(playPiece*1000)))) }

// playback is one video being watched: the pieces made so far, and the
// ffmpeg that makes the next ones.
type playback struct {
	img *chatImage
	dir string

	mu     sync.Mutex
	waits  map[int]int // the pieces asked for now, by how many requests
	run    *playRun
	soft   bool // the video chip can't read this one: decoded by the CPU
	last   time.Time
	closed bool
}

type playRun struct {
	from   int // its first piece
	next   int // the first it hasn't made yet
	began  time.Time
	cancel context.CancelFunc
	done   chan struct{}
	err    error // once done
}

type players struct {
	mu   sync.Mutex
	byID map[string]*playback
}

var playing = &players{byID: map[string]*playback{}}

// sweepPlays removes pieces a server that was killed left behind.
var sweepPlays = sync.OnceFunc(func() {
	old, _ := filepath.Glob(filepath.Join(os.TempDir(), "herdsman-play-*"))
	for _, d := range old {
		if fi, err := os.Stat(d); err == nil && time.Since(fi.ModTime()) > time.Hour {
			os.RemoveAll(d)
		}
	}
})

// get: the playback of a video, begun if it wasn't.
func (ps *players) get(id string, img *chatImage) (*playback, error) {
	sweepPlays()
	ps.mu.Lock()
	defer ps.mu.Unlock()
	if p := ps.byID[id]; p != nil {
		p.touch()
		return p, nil
	}
	f, err := img.open()
	if err != nil {
		return nil, err
	}
	f.Close()
	for len(ps.byID) >= playMost { // the one watched longest ago makes room
		oldest := ""
		for k, p := range ps.byID {
			if oldest == "" || p.lastUse().Before(ps.byID[oldest].lastUse()) {
				oldest = k
			}
		}
		ps.byID[oldest].close()
		delete(ps.byID, oldest)
	}
	dir, err := os.MkdirTemp("", "herdsman-play-")
	if err != nil {
		return nil, err
	}
	p := &playback{img: img, dir: dir, last: time.Now()}
	ps.byID[id] = p
	go ps.mind(id, p)
	return p, nil
}

// mind stops a conversion nobody watches, and later removes its pieces.
func (ps *players) mind(id string, p *playback) {
	for {
		time.Sleep(5 * time.Second)
		ps.mu.Lock()
		if ps.byID[id] != p {
			ps.mu.Unlock()
			return
		}
		idle := time.Since(p.lastUse())
		if idle > playKeep {
			p.close()
			delete(ps.byID, id)
			ps.mu.Unlock()
			return
		}
		ps.mu.Unlock()
		if idle > playIdle {
			p.mu.Lock()
			p.stop()
			p.mu.Unlock()
		}
	}
}

func (p *playback) touch() {
	p.mu.Lock()
	p.last = time.Now()
	p.mu.Unlock()
}

func (p *playback) lastUse() time.Time {
	p.mu.Lock()
	defer p.mu.Unlock()
	return p.last
}

func (p *playback) close() {
	p.mu.Lock()
	defer p.mu.Unlock()
	p.closed = true
	p.stop()
	os.RemoveAll(p.dir)
}

// stop ends the run, if one goes on. p.mu held.
func (p *playback) stop() {
	if p.run != nil {
		p.run.cancel()
		<-p.run.done
		p.run = nil
	}
}

func (p *playback) file(n int) string { return filepath.Join(p.dir, strconv.Itoa(n)+".ts") }

func isFile(p string) bool { _, err := os.Stat(p); return err == nil }

// piece: the file of piece n, once it is there.
func (p *playback) piece(ctx context.Context, n int) (string, error) {
	ctx, cancel := context.WithTimeout(ctx, playWait)
	defer cancel()
	p.waiting(n, 1)
	defer p.waiting(n, -1)
	for {
		ok, err := p.want(n)
		if err != nil {
			return "", err
		}
		if ok {
			return p.file(n), nil
		}
		select {
		case <-ctx.Done():
			return "", ctx.Err()
		case <-time.After(30 * time.Millisecond):
		}
	}
}

// want: whether piece n is there; if not, sees to it that it comes.
func (p *playback) want(n int) (bool, error) {
	p.mu.Lock()
	defer p.mu.Unlock()
	p.last = time.Now()
	if p.closed {
		return false, errors.New("another video plays now")
	}
	ended := false
	if p.run != nil {
		select {
		case <-p.run.done:
			ended = true
		default:
		}
	}
	if isFile(p.file(n)) { // looked at after the run: its last piece counts
		return true, nil
	}
	if r := p.run; r != nil {
		for p.madeBy(r, r.next) {
			r.next++
		}
		switch {
		case !ended && r.makes(n):
			return false, nil // it comes
		case !ended && time.Since(r.began) < playTurn && p.waitedFor(r):
			return false, nil // another place is watched too: in turn, or neither gets anything
		case ended && r.err != nil && r.next == r.from: // it made nothing
			if p.soft {
				return false, fmt.Errorf("ffmpeg can't convert it: %w", r.err)
			}
			p.soft = true
		case ended && r.err == nil && n >= r.from:
			return false, errors.New("past the end of the video")
		}
	}
	p.stop()
	return false, p.start(n)
}

// waiting counts the requests for piece n.
func (p *playback) waiting(n, by int) {
	p.mu.Lock()
	defer p.mu.Unlock()
	if p.waits == nil {
		p.waits = map[int]int{}
	}
	if p.waits[n] += by; p.waits[n] <= 0 {
		delete(p.waits, n)
	}
}

// makes: whether piece n comes soon from a run.
func (r *playRun) makes(n int) bool { return n >= r.from && n <= r.next+playAhead }

// madeBy: whether a run made piece n (one an earlier run left there doesn't
// say how far this one is).
func (p *playback) madeBy(r *playRun, n int) bool {
	fi, err := os.Stat(p.file(n))
	return err == nil && !fi.ModTime().Before(r.began)
}

// waitedFor: whether a request waits for a piece the run is about to make. A
// place seeked away from isn't: its request has ended. p.mu held.
func (p *playback) waitedFor(r *playRun) bool {
	for n := range p.waits {
		if r.makes(n) && !isFile(p.file(n)) {
			return true
		}
	}
	return false
}

// start converts from piece n on. p.mu held.
func (p *playback) start(n int) error {
	ctx, cancel := context.WithCancel(context.Background())
	args := playArgs(p.img, p.dir, n, p.soft)
	// At the usual priority: it needs little, but it needs it now. Set lower
	// ("utility"), it began up to 17 s late on a Mac busy rendering.
	cmd := exec.CommandContext(ctx, ffmpegBin(), args...)
	var said bytes.Buffer
	cmd.Stderr = &said
	began := time.Now()
	if err := cmd.Start(); err != nil {
		cancel()
		return err
	}
	r := &playRun{from: n, next: n, began: began, cancel: cancel, done: make(chan struct{})}
	p.run = r
	go func() {
		err := cmd.Wait()
		if err != nil && ctx.Err() == nil {
			line, _, _ := strings.Cut(strings.TrimSpace(said.String()), "\n")
			r.err = fmt.Errorf("%w: %s", err, line)
			log.Printf("play %s: %v", filepath.Base(p.img.path), r.err)
		}
		cancel()
		close(r.done)
	}()
	return nil
}

// playSize: the size it is played at: within playSide, even, never larger.
func playSize(w, h int) (int, int) {
	s := min(1, float64(playSide)/float64(max(w, h)))
	even := func(v int) int { return max(2, int(math.Round(float64(v)*s/2))*2) }
	return even(w), even(h)
}

func playArgs(img *chatImage, dir string, n int, soft bool) []string {
	w, h := playSize(img.w, img.h)
	at := strconv.Itoa(n * playPiece)
	args := []string{"-v", "error", "-nostdin"}
	scale := fmt.Sprintf("scale=w=%d:h=%d,format=yuv420p", w, h)
	if !soft { // frames stay in the video chip from end to end
		args = append(args, "-hwaccel", "videotoolbox", "-hwaccel_output_format", "videotoolbox_vld")
		scale = fmt.Sprintf("scale_vt=w=%d:h=%d", w, h)
	}
	return append(args,
		"-readrate", "2", "-readrate_initial_burst", "12", // a bit ahead of watching, not all at once
		"-ss", at, "-i", img.path, "-map", "0:v:0", "-map", "0:a:0?", "-sn", "-dn",
		"-vf", scale, "-c:v", "h264_videotoolbox", "-b:v", "4000k", "-maxrate", "6000k", "-bufsize", "8000k",
		"-g", "600", "-force_key_frames", fmt.Sprintf("expr:gte(t,n_forced*%d)", playPiece),
		"-c:a", "aac", "-b:a", "128k", "-ac", "2",
		"-output_ts_offset", at, "-f", "hls", "-hls_time", strconv.Itoa(playPiece), "-hls_list_size", "0",
		"-hls_segment_type", "mpegts", "-hls_flags", "temp_file+independent_segments", // a piece has its name once it is whole
		"-start_number", strconv.Itoa(n), "-hls_segment_filename", filepath.Join(dir, "%d.ts"), filepath.Join(dir, "made.m3u8"))
}

// playImage: the video a play request names; answers itself when there is none.
func playImage(w http.ResponseWriter, r *http.Request) (string, *playback) {
	id := r.URL.Query().Get("id")
	if !imageIDRe.MatchString(id) {
		writeErr(w, http.StatusBadRequest, errors.New("bad id"))
		return "", nil
	}
	img, ok := images.get(id)
	if !ok || !img.playable() {
		writeErr(w, http.StatusNotFound, errors.New("no such video, or it can't be converted"))
		return "", nil
	}
	p, err := playing.get(id, img)
	if err != nil {
		writeErr(w, http.StatusNotFound, err)
		return "", nil
	}
	return id, p
}

// GET /api/play.m3u8?id=…: a video as a stream, lighter than its file.
func (s *server) playList(w http.ResponseWriter, r *http.Request) {
	id, p := playImage(w, r)
	if p == nil {
		return
	}
	go p.want(0) // asked for next: a round trip saved
	var b strings.Builder
	fmt.Fprintf(&b, "#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:%d\n#EXT-X-MEDIA-SEQUENCE:0\n#EXT-X-PLAYLIST-TYPE:VOD\n#EXT-X-INDEPENDENT-SEGMENTS\n", playPiece+1)
	n := pieces(p.img.ms)
	for i := range n {
		long := float64(playPiece)
		if i == n-1 {
			long = float64(p.img.ms)/1000 - float64(i*playPiece)
		}
		fmt.Fprintf(&b, "#EXTINF:%.3f,\nplay.ts?id=%s&n=%d\n", long, url.QueryEscape(id), i)
	}
	b.WriteString("#EXT-X-ENDLIST\n")
	w.Header().Set("Content-Type", "application/vnd.apple.mpegurl")
	w.Header().Set("Cache-Control", "no-store")
	w.Write([]byte(b.String()))
}

// GET /api/play.ts?id=…&n=…: a piece of it.
func (s *server) playPiece(w http.ResponseWriter, r *http.Request) {
	n, err := strconv.Atoi(r.URL.Query().Get("n"))
	if err != nil || n < 0 {
		writeErr(w, http.StatusBadRequest, errors.New("bad n"))
		return
	}
	_, p := playImage(w, r)
	if p == nil {
		return
	}
	if n >= pieces(p.img.ms) {
		writeErr(w, http.StatusNotFound, errors.New("past the end of the video"))
		return
	}
	file, err := p.piece(r.Context(), n)
	if err != nil {
		if r.Context().Err() == nil {
			writeErr(w, http.StatusBadGateway, err)
		}
		return
	}
	f, err := os.Open(file)
	if err != nil {
		writeErr(w, http.StatusNotFound, err)
		return
	}
	defer f.Close()
	w.Header().Set("Content-Type", "video/mp2t")
	w.Header().Set("Cache-Control", "no-store")
	http.ServeContent(w, r, "", time.Time{}, f)
}
