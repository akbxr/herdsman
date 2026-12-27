package main

import (
	"net/http"
	"net/http/httptest"
	"os"
	"os/exec"
	"path/filepath"
	"strconv"
	"strings"
	"testing"
	"time"
)

func TestPlayNumbers(t *testing.T) {
	for ms, want := range map[int64]int{100: 1, 2999: 1, 3000: 1, 3200: 1, 3300: 2, 157539: 53} {
		if got := pieces(ms); got != want {
			t.Errorf("pieces(%d) = %d, want %d", ms, got, want)
		}
	}
	for _, c := range [][4]int{{1920, 1080, 1280, 720}, {1080, 1920, 720, 1280}, {640, 360, 640, 360}, {1440, 622, 1280, 552}, {3, 1, 4, 2}} {
		if w, h := playSize(c[0], c[1]); w != c[2] || h != c[3] {
			t.Errorf("playSize(%d, %d) = %d, %d", c[0], c[1], w, h)
		}
	}
	heavy := &chatImage{mime: "video/mp4", path: "/x.mp4", w: 1920, h: 1080}
	for _, c := range []struct {
		mb, ms int64
		want   bool
	}{{366, 157539, true}, {5, 13200, false}, {27, 65000, false}, {10, 5000, false}, {50, 0, false}} {
		heavy.size, heavy.ms = c.mb<<20, c.ms
		if got := heavy.heavy(); got != c.want && ffmpegBin() != "" {
			t.Errorf("%d MB, %d ms: heavy %v", c.mb, c.ms, got)
		}
	}
}

// startOf: when a piece's first video frame shows, as ffprobe reads it.
func startOf(t *testing.T, body []byte) float64 {
	t.Helper()
	p := filepath.Join(t.TempDir(), "p.ts")
	os.WriteFile(p, body, 0o644)
	out, err := exec.Command(brewTool("ffprobe"), "-v", "error", "-select_streams", "v:0", "-show_entries", "packet=pts_time", "-of", "csv=p=0", p).Output()
	if err != nil {
		t.Fatal(err)
	}
	first, _, _ := strings.Cut(string(out), "\n")
	v, err := strconv.ParseFloat(strings.Trim(first, ", "), 64)
	if err != nil {
		t.Fatal(err)
	}
	return v
}

// A video as a stream: its list, pieces from the start and from the middle
// at their times, nothing past its end.
func TestPlay(t *testing.T) {
	if brewTool("ffprobe") == "" || ffmpegBin() == "" {
		t.Skip("no ffmpeg")
	}
	clip := filepath.Join(t.TempDir(), "long.mp4")
	if out, err := exec.Command(ffmpegBin(), "-v", "error", "-y", "-f", "lavfi", "-i", "testsrc=size=640x360:rate=30:duration=40", "-f", "lavfi", "-i", "sine=duration=40",
		"-pix_fmt", "yuv420p", clip).CombinedOutput(); err != nil {
		t.Skipf("ffmpeg: %v %s", err, out)
	}
	id := images.addFile(clip)
	get := func(h http.HandlerFunc, q string) *httptest.ResponseRecorder {
		rec := httptest.NewRecorder()
		h(rec, httptest.NewRequest(http.MethodGet, "/api/play?"+q, nil))
		return rec
	}
	s := &server{}
	list := get(s.playList, "id="+id)
	if list.Code != 200 || strings.Count(list.Body.String(), "#EXTINF") != 14 || !strings.Contains(list.Body.String(), "play.ts?id="+id+"&n=13\n#EXT-X-ENDLIST") {
		t.Fatalf("list: %d\n%s", list.Code, list.Body)
	}
	first := get(s.playPiece, "id="+id+"&n=0")
	if first.Code != 200 {
		t.Skipf("this Mac can't convert (no video chip here?): %s", first.Body)
	}
	zero := startOf(t, first.Body.Bytes())
	for _, n := range []int{1, 12, 13, 5} { // on, ahead, the short last one, back
		rec := get(s.playPiece, "id="+id+"&n="+strconv.Itoa(n))
		if rec.Code != 200 {
			t.Fatalf("piece %d: %d %s", n, rec.Code, rec.Body)
		}
		if at := startOf(t, rec.Body.Bytes()) - zero; at < float64(n*playPiece)-0.05 || at > float64(n*playPiece)+0.05 {
			t.Errorf("piece %d starts at %.3f", n, at)
		}
	}
	if rec := get(s.playPiece, "id="+id+"&n=14"); rec.Code != http.StatusNotFound {
		t.Errorf("past the end: %d", rec.Code)
	}
	for q, want := range map[string]int{"id=../x&n=0": 400, "id=" + id + "&n=-1": 400, "id=f" + strings.Repeat("0", 24) + "&n=0": 404} {
		if rec := get(s.playPiece, q); rec.Code != want {
			t.Errorf("%s: %d", q, rec.Code)
		}
	}
	// Watched at two places at once, both go on (they used to stop each
	// other's conversion for ever). From a clean start, so that none is there.
	playing.mu.Lock()
	playing.byID[id].close()
	delete(playing.byID, id)
	playing.mu.Unlock()
	both := make(chan string, 2)
	for _, from := range []int{0, 9} {
		go func() {
			for n := from; n < from+4; n++ {
				if rec := get(s.playPiece, "id="+id+"&n="+strconv.Itoa(n)); rec.Code != 200 {
					both <- "piece " + strconv.Itoa(n) + ": " + rec.Body.String()
					return
				}
			}
			both <- ""
		}()
	}
	for range 2 {
		if bad := <-both; bad != "" {
			t.Error(bad)
		}
	}
	// Closed: its ffmpeg and its pieces are gone.
	playing.mu.Lock()
	p := playing.byID[id]
	delete(playing.byID, id)
	playing.mu.Unlock()
	p.want(3) // whatever goes on
	p.close()
	time.Sleep(50 * time.Millisecond)
	if _, err := os.Stat(p.dir); !os.IsNotExist(err) || p.run != nil {
		t.Errorf("left behind: %v, run %v", err, p.run)
	}
	if _, err := p.want(0); err == nil {
		t.Error("a closed one goes on")
	}
}
