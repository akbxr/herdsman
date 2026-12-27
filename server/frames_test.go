package main

import (
	"bytes"
	"context"
	"encoding/binary"
	"encoding/json"
	"image"
	"image/jpeg"
	"math"
	"net/http"
	"net/http/httptest"
	"os"
	"os/exec"
	"path/filepath"
	"reflect"
	"strconv"
	"strings"
	"testing"
	"time"
)

// A clip whose every picture says which one it is: its number in twelve
// blocks, light for a 1.
const countedClip = "geq=lum='if(bitand(N,pow(2,floor(X/20))),235,16)':cb=128:cr=128"

func makeClip(t *testing.T, name string, args ...string) string {
	t.Helper()
	if ffmpegBin() == "" || brewTool("ffprobe") == "" {
		t.Skip("no ffmpeg")
	}
	p := filepath.Join(t.TempDir(), name)
	if out, err := exec.Command(ffmpegBin(), append(append([]string{"-v", "error", "-nostdin", "-y"}, args...), p)...).CombinedOutput(); err != nil {
		t.Skipf("ffmpeg: %v %s", err, out)
	}
	return p
}

// numberIn: the number a picture of such a clip shows.
func numberIn(t *testing.T, pic image.Image) (n int) {
	t.Helper()
	for i := range 12 {
		y := pic.(*image.YCbCr).YCbCrAt(i*20+10, 32).Y
		if y > 90 && y < 160 {
			t.Fatalf("block %d is neither light nor dark: %d", i, y)
		}
		if y > 128 {
			n |= 1 << i
		}
	}
	return n
}

func getFrames(ctx context.Context, q string) *httptest.ResponseRecorder {
	rec := httptest.NewRecorder()
	(&server{}).frames(rec, httptest.NewRequest(http.MethodGet, "/api/frames?"+q, nil).WithContext(ctx))
	return rec
}

func framesIn(t *testing.T, rec *httptest.ResponseRecorder) (out []image.Image) {
	t.Helper()
	if rec.Code != http.StatusOK {
		t.Fatalf("%d %s", rec.Code, rec.Body)
	}
	for b := rec.Body.Bytes(); len(b) > 0; {
		n := int(binary.BigEndian.Uint32(b))
		pic, err := jpeg.Decode(bytes.NewReader(b[4 : 4+n]))
		if err != nil {
			t.Fatal(err)
		}
		out = append(out, pic)
		b = b[4+n:]
	}
	return out
}

// Frame n is frame n: at the start, in the middle and at the end, both ways,
// with B-frames, whatever the rate, even or not, and wherever the video
// begins; and it shows when ffprobe says it does.
func TestFramesExact(t *testing.T) {
	src := func(rate string, frames int) []string {
		return []string{"-f", "lavfi", "-i", "color=black:s=256x64:r=" + rate + ",trim=end_frame=" + strconv.Itoa(frames) + "," + countedClip}
	}
	x264 := []string{"-c:v", "libx264", "-preset", "medium", "-bf", "3", "-g", "250", "-pix_fmt", "yuv420p"}
	uneven := "color=black:s=256x64:r=30,trim=end_frame=500," + countedClip + ",settb=1/90000,setpts='(N+floor(N/7)*2+mod(N,3)*0.4)*3000'"
	for _, c := range []struct {
		name, file string
		args       []string
		fps        float64
		n          int
	}{
		{"30", "a.mp4", append(src("30", 700), x264...), 30, 700},
		{"60", "a.mp4", append(src("60", 900), x264...), 60, 900},
		{"29.97", "a.mp4", append(src("30000/1001", 700), x264...), 29.97, 700},
		{"slow", "a.mp4", append(src("8", 300), x264...), 8, 300},
		{"mov", "a.mov", append(src("24", 300), x264...), 24, 300},
		{"open groups", "a.mp4", append(append(src("60", 700), x264...), "-x264-params", "open-gop=1:keyint=48:bframes=4"), 60, 700},
		{"no edit list", "a.mp4", append(append(src("30", 300), x264...), "-use_editlist", "0"), 30, 300},
		{"with sound", "a.mp4", append(append(append([]string{"-f", "lavfi", "-i", "sine=duration=12"}, src("60", 600)...), x264...), "-c:a", "aac", "-map", "1:v", "-map", "0:a"), 60, 600},
		{"begins late", "a.mp4", append(append(append([]string{"-f", "lavfi", "-i", "sine=duration=12", "-itsoffset", "0.7"}, src("30", 300)...), x264...), "-c:a", "aac", "-map", "0:a", "-map", "1:v"), 30, 300},
		{"uneven", "a.mp4", append(append([]string{"-f", "lavfi", "-i", uneven}, x264...), "-fps_mode", "passthrough", "-enc_time_base", "1:90000", "-video_track_timescale", "90000"), 0, 500},
	} {
		t.Run(c.name, func(t *testing.T) {
			t.Parallel()
			clip := makeClip(t, c.file, c.args...)
			id := images.addFile(clip)
			m, _ := images.media(id, "")
			if m.Frames != c.n || c.fps > 0 && m.FPS != c.fps {
				t.Fatalf("%d frames at %v", m.Frames, m.FPS)
			}

			var line struct {
				Frames       int
				Scale, Start int64
				Runs         [][2]int64
			}
			rec := getFrames(context.Background(), "id="+id)
			if err := json.Unmarshal(rec.Body.Bytes(), &line); err != nil || line.Frames != c.n {
				t.Fatalf("%v %s", err, rec.Body)
			}
			if c.fps > 0 && len(line.Runs) != 1 {
				t.Errorf("an even rate in %d runs", len(line.Runs))
			}
			at := []float64{float64(line.Start) / float64(line.Scale)}
			tick := line.Start
			for _, r := range line.Runs {
				for range r[0] {
					tick += r[1]
					at = append(at, float64(tick)/float64(line.Scale))
				}
			}
			out, err := exec.Command(brewTool("ffprobe"), "-v", "error", "-select_streams", "v:0", "-show_entries", "frame=pts_time", "-of", "csv=p=0", clip).Output()
			if err != nil {
				t.Fatal(err)
			}
			probed := strings.Fields(strings.ReplaceAll(string(out), ",", " "))
			if len(probed) != len(at) {
				t.Fatalf("%d times, ffprobe has %d", len(at), len(probed))
			}
			for i, p := range probed {
				if v, _ := strconv.ParseFloat(p, 64); math.Abs(v-at[i]) > 0.00002 {
					t.Fatalf("frame %d at %f, ffprobe says %s", i, at[i], p)
				}
			}

			check := func(q string, want ...int) {
				t.Helper()
				var got []int
				for _, p := range framesIn(t, getFrames(context.Background(), "id="+id+"&"+q)) {
					got = append(got, numberIn(t, p))
				}
				if !reflect.DeepEqual(got, want) {
					t.Errorf("%s: %v, want %v", q, got, want)
				}
			}
			mid, last := c.n/2, c.n-1
			check("n=0", 0)
			check("n=1&count=3", 1, 2, 3)
			check("n=2&count=8&back=1", 2, 1, 0)
			for _, n := range []int{5, 47, 48, 49, mid - 1, mid, 249, 250, 251, last - 1} { // around key frames too
				check("n="+strconv.Itoa(n), n)
			}
			check("n="+strconv.Itoa(mid)+"&count=4&back=1", mid, mid-1, mid-2, mid-3)
			check("n="+strconv.Itoa(mid)+"&count=4&ahead=1", mid, mid+1, mid+2, mid+3)
			check("n="+strconv.Itoa(last-1)+"&count=12", last-1, last)
			check("n="+strconv.Itoa(last), last)
		})
	}
}

// Its colours are the video's: a JPEG's are counted another way than an HD
// video's.
func TestFramesColours(t *testing.T) {
	for _, c := range []struct{ size, matrix, say string }{
		{"1280x720", "bt709", "bt709"}, {"1280x720", "bt709", ""}, {"320x180", "bt601", ""}, {"2560x1440", "bt709", ""},
	} {
		args := []string{"-f", "lavfi", "-i", "color=0x20C040:s=" + c.size + ":r=30:d=0.2,format=rgb24,scale=out_color_matrix=" + c.matrix + ":out_range=tv,format=yuv420p"}
		if c.say != "" {
			args = append(args, "-colorspace", c.say, "-color_primaries", c.say, "-color_trc", c.say, "-movflags", "+write_colr")
		}
		id := images.addFile(makeClip(t, "c.mp4", args...))
		pic := framesIn(t, getFrames(context.Background(), "id="+id+"&n=2"))[0]
		if b := pic.Bounds(); max(b.Dx(), b.Dy()) > frameSide {
			t.Errorf("%v: too large, %v", c, b)
		}
		r, g, b, _ := pic.At(50, 50).RGBA()
		for i, v := range [][2]int{{int(r >> 8), 0x20}, {int(g >> 8), 0xC0}, {int(b >> 8), 0x40}} {
			if d := v[0] - v[1]; d < -5 || d > 5 {
				t.Errorf("%v: colour %d is %d, want %d", c, i, v[0], v[1])
			}
		}
	}
}

func TestFramesRefuses(t *testing.T) {
	clip := makeClip(t, "a.mp4", "-f", "lavfi", "-i", "testsrc=size=320x180:rate=30:duration=2", "-pix_fmt", "yuv420p")
	webm := makeClip(t, "a.webm", "-f", "lavfi", "-i", "testsrc=size=320x180:rate=30:duration=1", "-c:v", "libvpx", "-pix_fmt", "yuv420p")
	pieces := makeClip(t, "b.mp4", "-f", "lavfi", "-i", "testsrc=size=320x180:rate=30:duration=2", "-pix_fmt", "yuv420p", "-movflags", "frag_keyframe+empty_moov")
	id, other, frag := images.addFile(clip), images.addFile(webm), images.addFile(pieces)
	for q, want := range map[string]int{
		"id=../../etc/passwd&n=1": 400, "id=" + id + "&n=-1": 400, "id=" + id + "&n=x": 400, "id=" + id + "&n=1&count=-2": 400,
		"id=f" + strings.Repeat("0", 24) + "&n=0": 404, "id=" + id + "&n=60": 404, "id=" + id + "&n=59": 200,
		"id=" + other + "&n=1": 404, "id=" + frag + "&n=1": 404, "id=" + frag: 404,
	} {
		if rec := getFrames(context.Background(), q); rec.Code != want {
			t.Errorf("%s: %d %s", q, rec.Code, rec.Body)
		}
	}
	if m, _ := images.media(other, ""); m.FPS != 0 || m.Frames != 0 {
		t.Errorf("a webm's frames: %+v", m)
	}
	if n := len(framesIn(t, getFrames(context.Background(), "id="+id+"&n=0&count=500"))); n != frameBatch {
		t.Errorf("%d at once", n)
	}

	// Given up by the phone: nothing goes on, and nobody waits for a place.
	ctx, cancel := context.WithCancel(context.Background())
	for range cap(frameSlots) {
		frameSlots <- struct{}{}
	}
	done := make(chan struct{})
	go func() { getFrames(ctx, "id="+id+"&n=5"); close(done) }()
	time.Sleep(20 * time.Millisecond)
	cancel()
	select {
	case <-done:
	case <-time.After(time.Second):
		t.Error("still waits for a place")
	}
	for range cap(frameSlots) {
		<-frameSlots
	}

	// Rendered again: its frames are others now.
	os.Chtimes(clip, time.Now().Add(time.Hour), time.Now().Add(time.Hour))
	if rec := getFrames(context.Background(), "id="+id+"&n=1"); rec.Code != http.StatusNotFound {
		t.Errorf("rendered again: %d", rec.Code)
	}
}

// A header that says anything doesn't take the server down.
func TestFrameHeaders(t *testing.T) {
	box := func(kind string, parts ...[]byte) []byte {
		b := bytes.Join(parts, nil)
		return append(binary.BigEndian.AppendUint32(nil, uint32(len(b)+8)), append([]byte(kind), b...)...)
	}
	nums := func(v ...uint32) (b []byte) {
		for _, n := range v {
			b = binary.BigEndian.AppendUint32(b, n)
		}
		return b
	}
	file := func(stts, ctts, elst []byte) []byte {
		return box("moov", box("mvhd", nums(0, 0, 0, 1000, 1000)), box("trak", box("edts", box("elst", elst)),
			box("mdia", box("mdhd", nums(0, 0, 0, 3000, 3000)), box("hdlr", nums(0, 0), []byte("vide")),
				box("minf", box("stbl", box("stts", stts), box("ctts", ctts))))))
	}
	for name, c := range map[string]struct {
		file []byte
		at   []int64
	}{
		"even":               {file(nums(0, 1, 3, 100), nil, nil), []int64{0, 100, 200}},
		"turned round":       {file(nums(0, 1, 4, 100), nums(0, 4, 1, 200, 1, 300, 1, 100, 1, 200), nums(0, 1, 100, 200, 1<<16)), []int64{0, 100, 200}},
		"begins late":        {file(nums(0, 1, 2, 100), nil, nums(0, 2, 500, 1<<32-1, 1<<16, 1000, 0, 1<<16)), []int64{1500, 1600}},
		"two parts":          {file(nums(0, 1, 3, 100), nil, nums(0, 2, 10, 0, 1<<16, 10, 100, 1<<16)), nil},
		"billions":           {file(nums(0, 2, 1<<32-1, 1<<32-1, 1<<32-1, 1), nil, nil), nil},
		"more than there is": {file(nums(0, 1<<32-1, 2, 100), nums(0, 1<<32-1), nil), []int64{0, 100}},
		"no time":            {file(nums(0, 1, 3, 0), nil, nil), nil},
		"cut short":          {file(nums(0), nums(0), nums(0)), nil},
	} {
		got := frameInfo(bytes.NewReader(c.file), int64(len(c.file)))
		if got == nil && c.at != nil || got != nil && !reflect.DeepEqual(got.at, c.at) {
			t.Errorf("%s: %+v, want %v", name, got, c.at)
		}
	}
}

func TestMediaAs(t *testing.T) {
	m := ChatMedia{Name: "a.mp4"}
	for p, want := range map[string]string{"a.mp4": "", "out/a.mp4": "out/a.mp4", "file:///x/a.mp4": "/x/a.mp4", "~/a.mp4": "~/a.mp4"} {
		if got := m.as(p).Path; got != want {
			t.Errorf("%s: %q", p, got)
		}
	}
}
