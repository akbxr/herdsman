// herdsman serves a small HTTP API that lets a phone drive the Herdr
// app on this Mac. It runs the herdr-app and hc command-line tools (never a
// shell) and needs a bearer token on every /api request.
//
// Anyone holding the token can type into your terminals: listen on your
// Tailscale address (or localhost behind an SSH tunnel), not the internet.
package main

import (
	"bytes"
	"context"
	"crypto/rand"
	"crypto/subtle"
	"encoding/hex"
	"encoding/json"
	"errors"
	"flag"
	"fmt"
	"io"
	"log"
	"net"
	"net/http"
	"os"
	"os/exec"
	"os/signal"
	"path/filepath"
	"regexp"
	"runtime/debug"
	"strconv"
	"strings"
	"syscall"
	"time"
	"unicode"
)

// version is bumped by release-please; release builds also set it with -ldflags "-X main.version=…".
var version = "0.4.0" // x-release-please-version

var (
	terminalRe = regexp.MustCompile(`^[A-Za-z0-9_.-]{1,64}(/[A-Za-z0-9_.-]{1,64})?$`)
	commandRe  = regexp.MustCompile(`^[a-z][a-z0-9_-]*(\.[a-z0-9_-]+)+$`)
	keyRe      = regexp.MustCompile(`^[A-Za-z0-9+_-]{1,24}$`)
)

type server struct {
	token     []byte
	tokenFile string
	events    *eventHub  // agents' status changes, for the phone's notifications
	awake     *keepAwake // nil with -awake=false
	herdr     string     // herdr-app binary
	hc        string     // hc binary
	herdrSock string     // the herdr CLI's default session's API socket; "": none
	shotDir   string
	uploadDir string // where uploads for herdr CLI panes go ("": ~/Library/Application Support/herdsman/uploads)

	// For tests; empty or nil: the real ones.
	home         string                 // where recent folders and projects are looked for
	programsFile string                 // Herdr's programs.json
	hasTool      func(name string) bool // whether a program is installed
	// The transcript the agent in a terminal has open (sessions.go).
	transcriptOf func(ctx context.Context, terminal string) string

	follows follows // what the phone waits on for changes (follow.go)

	appSock string // the Herdr app's socket: nobody listening there, it isn't asked ("": it always is)

	titles titleCache // the session titles of the agents' terminals (titles.go)

	routes routeSource // the ways a phone reaches this server (routes.go)
}

func usage() {
	fmt.Fprintf(os.Stderr, `herdsman: look after the coding agents in Herdr (the app and the CLI) on this Mac from a phone.

Usage:
  herdsman install     run at login (launchd), and show a QR code to pair a phone
  herdsman pair        show the QR code and a fresh pairing code
  herdsman status      whether it runs, where, and if it answers
  herdsman tunnel <hostname>
                       reach this Mac from anywhere through a Cloudflare tunnel,
                       e.g. herdsman tunnel herdsman.example.com (a domain on
                       your Cloudflare account); herdsman tunnel off stops it
  herdsman uninstall   stop running at login (keeps the token)
  herdsman [serve]     serve in this terminal

Flags (install passes them on to the server):
`)
	flag.PrintDefaults()
}

func main() {
	announceMigration(homeDir()) // before the token is read from its folder
	args := os.Args[1:]
	cmd := "serve"
	if len(args) > 0 && !strings.HasPrefix(args[0], "-") {
		cmd, args = args[0], args[1:]
	}
	addr := flag.String("addr", "", "listen only there (default: 127.0.0.1 and this Mac's Tailscale IP, port 7710)")
	lan := flag.Bool("lan", false, "also listen on the local network, so a phone on the same Wi-Fi connects directly (plain HTTP: only on networks you trust)")
	tokenFile := flag.String("token-file", defaultTokenFile(), "file holding the access token (created if missing)")
	newToken := flag.Bool("new-token", false, "replace the token (phones paired before must pair again)")
	awake := flag.Bool("awake", true, "keep the Mac from sleeping on its own while agents work (-awake=false to let it)")
	flag.Usage = usage
	flag.CommandLine.Parse(args)
	log.SetFlags(log.LstdFlags)

	switch cmd {
	case "serve":
	case "pair", "status", "install", "tunnel":
		token, err := loadToken(*tokenFile, *newToken)
		if err != nil {
			log.Fatalf("token: %v", err)
		}
		var run func() error
		switch cmd {
		case "pair":
			run = func() error { return pairNow(localRoutes(*addr, *lan), string(token), *tokenFile) }
		case "status":
			run = func() error { return status(*addr, localRoutes(*addr, *lan), string(token)) }
		case "install":
			run = func() error { return install(*addr, *lan, string(token), *tokenFile, *awake) }
		case "tunnel":
			run = func() error {
				switch a := flag.Args(); {
				case len(a) == 0:
					tunnelStatus(string(token))
					return nil
				case a[0] == "off":
					return tunnelOff()
				default:
					return tunnelSetup(a[0], string(token))
				}
			}
		}
		if err := run(); err != nil {
			fmt.Fprintln(os.Stderr, "herdsman:", err)
			os.Exit(1)
		}
		return
	case "uninstall":
		if err := uninstall(); err != nil {
			fmt.Fprintln(os.Stderr, "herdsman:", err)
			os.Exit(1)
		}
		return
	case "help":
		usage()
		return
	default:
		fmt.Fprintf(os.Stderr, "herdsman: unknown command %q\n\n", cmd)
		usage()
		os.Exit(2)
	}

	// Reading a long transcript or a dozen screenshots makes garbage by the
	// hundred MB: past this the collector works harder instead of growing.
	if os.Getenv("GOMEMLIMIT") == "" {
		debug.SetMemoryLimit(384 << 20)
	}

	token, err := loadToken(*tokenFile, *newToken)
	if err != nil {
		log.Fatalf("token: %v", err)
	}
	// Started in a terminal of hc's, the server still speaks for the phone:
	// with that terminal's address hc would sign what it types as from there
	// (<hc from="t7">…</hc>) and make what it starts its children.
	os.Unsetenv("HC_TERMINAL_ID")
	os.Unsetenv("HC_TERMINAL_SOCKET")
	host, _ := os.Hostname()

	s := &server{token: token, tokenFile: *tokenFile, herdr: findTool("herdr-app"), hc: findTool("hc"), herdrSock: defaultHerdrSock(),
		appSock: filepath.Join(homeDir(), ".config", "herdr-app", "herdr-app.sock"),
		routes:  localRoutes(*addr, *lan)}
	if s.shotDir, err = os.MkdirTemp("", "herdsman-"); err != nil {
		log.Fatal(err)
	}
	// Stopped (launchd says SIGTERM), it takes along what it started and made:
	// hc events would stay behind until the next event.
	ctx, _ := signal.NotifyContext(context.Background(), syscall.SIGTERM, os.Interrupt)
	defer os.RemoveAll(s.shotDir)

	mux := http.NewServeMux()
	mux.HandleFunc("POST /api/pair", s.pair) // trades a pairing code for the token
	mux.HandleFunc("GET /api/ping", s.auth(s.ping))
	mux.HandleFunc("GET /api/state", s.auth(s.state))
	mux.HandleFunc("GET /api/shot", s.auth(s.shot))
	mux.HandleFunc("POST /api/do", s.auth(s.do))
	mux.HandleFunc("GET /api/read", s.auth(s.read))
	mux.HandleFunc("POST /api/send", s.auth(s.send))
	mux.HandleFunc("POST /api/keys", s.auth(s.keys))
	mux.HandleFunc("POST /api/interrupt", s.auth(s.interrupt))
	mux.HandleFunc("GET /api/attach", s.authQuery(s.attach))   // WebSocket: a live terminal
	mux.HandleFunc("POST /api/upload", s.auth(s.upload))       // an attachment, placed beside a terminal
	mux.HandleFunc("GET /api/events", s.auth(s.eventsHandler)) // long poll: agents' status changes
	mux.HandleFunc("POST /api/answer", s.auth(s.answer))       // allow, deny or reply to a waiting agent
	mux.HandleFunc("GET /api/chat", s.auth(s.chat))            // the agent's conversation, from its transcript
	mux.HandleFunc("GET /api/image", s.auth(s.image))          // a picture in the conversation (chatimage.go)
	mux.HandleFunc("GET /api/play.m3u8", s.auth(s.playList))   // a heavy video, lighter while it is watched (play.go)
	mux.HandleFunc("GET /api/play.ts", s.auth(s.playPiece))
	mux.HandleFunc("GET /api/frames", s.auth(s.frames))        // frames of a video, one by one (frames.go)
	mux.HandleFunc("GET /api/media", s.auth(s.media))          // a picture or video whole, with ranges (chatmedia.go)
	mux.HandleFunc("GET /api/prompt", s.auth(s.promptHandler)) // the menu a waiting agent shows
	mux.HandleFunc("GET /api/changes", s.auth(s.changes))      // git status and diff of the agent's folder
	mux.HandleFunc("GET /api/commands", s.auth(s.commands))    // "/" in the message box
	mux.HandleFunc("GET /api/files", s.auth(s.files))          // "@" in the message box
	mux.HandleFunc("GET /api/folders", s.auth(s.folders))      // where a new task can start
	mux.HandleFunc("GET /api/agents", s.auth(s.agentsHandler)) // what a new task can run
	mux.HandleFunc("POST /api/task", s.auth(s.task))           // a new tab running an agent on a task
	mux.HandleFunc("GET /api/sessions", s.auth(s.sessions))    // earlier sessions an agent can resume
	mux.HandleFunc("POST /api/resume", s.auth(s.resume))       // a new tab resuming one
	mux.HandleFunc("GET /api/models", s.auth(s.modelsHandler)) // the models and thinking levels an agent offers
	mux.HandleFunc("POST /api/session", s.auth(s.session))     // switch a running agent's model or thinking level

	// The machines tasks run on (machines.go).
	mux.HandleFunc("GET /api/machines", s.auth(s.machinesHandler))         // this Mac and hc's machines
	mux.HandleFunc("POST /api/machines", s.auth(s.machineAdd))             // hc machine add
	mux.HandleFunc("POST /api/machines/remove", s.auth(s.machineRemove))   // hc machine rm
	mux.HandleFunc("POST /api/machines/connect", s.auth(s.machineConnect)) // dial one now

	// The Changes view's actions (commit.go).
	mux.HandleFunc("POST /api/commit", s.auth(s.commit))               // commit the files picked
	mux.HandleFunc("GET /api/commit/suggest", s.auth(s.commitSuggest)) // a message from the changed files' names
	mux.HandleFunc("POST /api/discard", s.auth(s.discard))             // one file back as the last commit has it

	// The herdr CLI's tabs and panes (herdrcontrol.go).
	mux.HandleFunc("POST /api/herdr", s.auth(s.herdrControl))

	s.events = newEventHub(s.hc)
	go s.events.run(ctx)
	go s.herdrEvents(ctx) // the herdr CLI's agents, into the same hub
	if *awake {
		s.awake = &keepAwake{hub: s.events, bin: "/usr/bin/caffeinate", linger: awakeLinger}
		go s.awake.run(ctx)
	}

	srv := &http.Server{Handler: logRequests(mux), ReadHeaderTimeout: 10 * time.Second,
		IdleTimeout: 3 * time.Minute} // a connection nobody uses goes, and its goroutine
	// The QR code is for a person at a terminal, not for launchd's log.
	if isTerminal(os.Stdout) {
		go func() {
			time.Sleep(300 * time.Millisecond) // after the listening lines
			if routes := s.routes.routes(); len(routes) > 0 {
				if err := printPairing(os.Stdout, routes, string(token), host, *tokenFile); err != nil {
					log.Printf("pairing code: %v", err)
				}
			}
		}()
	}
	ended := make(chan error, 1)
	go func() { ended <- listenPlan{fixed: *addr, lan: *lan}.serve(srv) }()
	select {
	case err := <-ended:
		os.RemoveAll(s.shotDir)
		log.Fatal(err)
	case <-ctx.Done():
		time.Sleep(200 * time.Millisecond) // for what ctx ends to be gone
	}
}

func defaultTokenFile() string {
	home, _ := os.UserHomeDir()
	return filepath.Join(home, ".config", "herdsman", "token")
}

// loadToken reads the token, making a random one when the file is missing
// (or when asked for a new one).
func loadToken(path string, fresh bool) ([]byte, error) {
	if !fresh {
		if b, err := os.ReadFile(path); err == nil {
			if t := strings.TrimSpace(string(b)); len(t) >= 32 {
				return []byte(t), nil
			}
		}
	}
	raw := make([]byte, 24)
	if _, err := rand.Read(raw); err != nil {
		return nil, err
	}
	t := hex.EncodeToString(raw)
	if err := os.MkdirAll(filepath.Dir(path), 0o700); err != nil {
		return nil, err
	}
	if err := os.WriteFile(path, []byte(t+"\n"), 0o600); err != nil {
		return nil, err
	}
	return []byte(t), nil
}

// findTool looks on PATH, then in ~/.local/bin (launchd and ssh sessions
// often have a short PATH).
func findTool(name string) string {
	if p, err := exec.LookPath(name); err == nil {
		return p
	}
	home, _ := os.UserHomeDir()
	p := filepath.Join(home, ".local", "bin", name)
	if _, err := os.Stat(p); err == nil {
		return p
	}
	return name
}

// tailscaleIP returns this machine's Tailscale IPv4, or "" while Tailscale
// is off. It asks the tailscale CLI: other VPNs use the same 100.64.0.0/10
// range (Cloudflare WARP takes 100.96.x.x), so an interface with such an
// address isn't necessarily Tailscale's.
func tailscaleIP() string {
	for _, name := range []string{"tailscale", "/usr/local/bin/tailscale", "/opt/homebrew/bin/tailscale",
		"/Applications/Tailscale.app/Contents/MacOS/Tailscale"} {
		bin, err := exec.LookPath(name)
		if err != nil {
			continue
		}
		ctx, cancel := context.WithTimeout(context.Background(), 3*time.Second)
		out, err := exec.CommandContext(ctx, bin, "ip", "-4").Output()
		cancel()
		if err != nil {
			return "" // installed but not running
		}
		ip := strings.TrimSpace(strings.SplitN(string(out), "\n", 2)[0])
		if net.ParseIP(ip) != nil {
			return ip
		}
		return ""
	}
	return cgnatIP() // no CLI: best guess from the interfaces
}

// cgnatIP returns the first interface address in 100.64.0.0/10.
func cgnatIP() string {
	if ips := cgnatIPs(); len(ips) > 0 {
		return ips[0]
	}
	return ""
}

// cgnatIPs returns this Mac's addresses in 100.64.0.0/10.
func cgnatIPs() (out []string) {
	addrs, err := net.InterfaceAddrs()
	if err != nil {
		return nil
	}
	for _, a := range addrs {
		if n, ok := a.(*net.IPNet); ok && n.IP.To4() != nil && cgnat.Contains(n.IP) {
			out = append(out, n.IP.String())
		}
	}
	return out
}

func (s *server) auth(h http.HandlerFunc) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		got := []byte(strings.TrimPrefix(r.Header.Get("Authorization"), "Bearer "))
		if subtle.ConstantTimeCompare(got, s.token) != 1 {
			time.Sleep(500 * time.Millisecond) // slow down guessing
			writeErr(w, http.StatusUnauthorized, errors.New("wrong or missing token"))
			return
		}
		h(w, r)
		if r.Method != http.MethodGet {
			s.lookAgain() // what the phone did, it wants to see
		}
	}
}

// authQuery also takes the token from ?token=, for the WebSocket (a WebView
// can't set its headers). Request logs print the path only, never the query.
func (s *server) authQuery(h http.HandlerFunc) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		if t := r.URL.Query().Get("token"); t != "" && r.Header.Get("Authorization") == "" {
			r.Header.Set("Authorization", "Bearer "+t)
		}
		s.auth(h)(w, r)
	}
}

// statusWriter remembers the status code a handler sent.
type statusWriter struct {
	http.ResponseWriter
	code int
}

func (w *statusWriter) WriteHeader(code int) { w.code = code; w.ResponseWriter.WriteHeader(code) }

// Unwrap lets the WebSocket upgrade reach the real connection.
func (w *statusWriter) Unwrap() http.ResponseWriter { return w.ResponseWriter }

func logRequests(h http.Handler) http.Handler {
	// The phone polls these all the time; log them only when they fail.
	quiet := map[string]bool{"/api/state": true, "/api/events": true, "/api/read": true, "/api/shot": true, "/api/chat": true, "/api/image": true, "/api/media": true, "/api/play.m3u8": true, "/api/play.ts": true, "/api/frames": true, "/api/commands": true, "/api/files": true, "/api/prompt": true, "/api/changes": true}
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		start := time.Now()
		sw := &statusWriter{ResponseWriter: w, code: http.StatusOK}
		h.ServeHTTP(sw, r)
		if quiet[r.URL.Path] && sw.code < 400 {
			return
		}
		log.Printf("%s %s %s %d (%s)", clientIP(r), r.Method, r.URL.Path, sw.code, time.Since(start).Round(time.Millisecond))
	})
}

// run executes a tool with argv (no shell) and returns its stdout.
func run(ctx context.Context, timeout time.Duration, bin string, args ...string) ([]byte, error) {
	ctx, cancel := context.WithTimeout(ctx, timeout)
	defer cancel()
	cmd := exec.CommandContext(ctx, bin, args...)
	var stderr strings.Builder
	cmd.Stderr = &stderr
	out, err := cmd.Output()
	if err != nil {
		msg := strings.TrimSpace(stderr.String())
		if msg == "" {
			msg = strings.TrimSpace(string(out))
		}
		if msg == "" {
			msg = err.Error()
		}
		return out, errors.New(msg)
	}
	return out, nil
}

func writeJSON(w http.ResponseWriter, v any) {
	w.Header().Set("Content-Type", "application/json")
	json.NewEncoder(w).Encode(v)
}

func writeRaw(w http.ResponseWriter, raw []byte) {
	if !json.Valid(raw) {
		writeJSON(w, map[string]string{"text": string(raw)})
		return
	}
	w.Header().Set("Content-Type", "application/json")
	w.Write(raw)
}

func writeErr(w http.ResponseWriter, code int, err error) {
	w.Header().Set("Content-Type", "application/json")
	w.WriteHeader(code)
	json.NewEncoder(w).Encode(map[string]string{"error": err.Error()})
}

func decode(r *http.Request, v any) error {
	return json.NewDecoder(io.LimitReader(r.Body, 64<<10)).Decode(v)
}

func (s *server) ping(w http.ResponseWriter, r *http.Request) {
	host, _ := os.Hostname()
	writeJSON(w, map[string]any{"ok": "true", "version": version, "host": host, "awake": s.awake != nil && s.awake.on(), "routes": s.routes.routes()})
}

// state is what the phone shows first: the window (status) and its spaces,
// tabs and terminals (ls), in one request; with the herdr CLI running, its
// session too (herdr: session.snapshot's snapshot). Either one alone is
// enough: it fails only when neither the Herdr app nor the herdr CLI answers.
// With ?wait= it is held until something in it changes (follow.go), and holds
// only what the phone shows.
func (s *server) state(w http.ResponseWriter, r *http.Request) {
	if wait, ok := waitOf(r); ok {
		s.held(w, r, wait, "state", s.lookAtState, 0, func(val any) (answer, error) {
			v := val.(map[string]any)
			return answer{v["version"].(string), func() any { return v }}, nil
		})
		return
	}
	reply, err := s.stateNow(r.Context(), s.machinesRaw)
	if err != nil {
		writeErr(w, http.StatusBadGateway, err)
		return
	}
	writeJSONGzip(w, r, reply)
}

const (
	stateEvery    = 2 * time.Second // how often the herd is looked at besides when an agent or a pane changes
	machinesEvery = 6 * time.Second // the machines, while there are none but this Mac
)

// stateShape: the parts of the state the phone reads. The rest (how far a
// pane is scrolled, sizes, revisions) changes all the time for nothing.
var stateShape = shape{
	"status": {"layout": nil},
	"ls": {"spaces": {"id": nil, "name": nil, "active": nil, "machine": nil,
		"tabs": {"id": nil, "name": nil, "active": nil,
			"terminals": {"terminal": nil, "pane": nil, "app": nil, "name": nil, "status": nil}}}},
	"herdr": {"focused_workspace_id": nil, "focused_tab_id": nil,
		"workspaces": {"workspace_id": nil, "label": nil, "number": nil, "focused": nil},
		"tabs":       {"tab_id": nil, "label": nil, "number": nil, "focused": nil},
		"panes":      {"pane_id": nil, "tab_id": nil, "workspace_id": nil, "agent_status": nil, "terminal_title": nil, "cwd": nil, "foreground_cwd": nil},
		"agents":     {"pane_id": nil, "tab_id": nil, "workspace_id": nil, "agent": nil, "agent_status": nil, "terminal_title": nil}},
	"machines": nil,
	"titles":   nil,
}

func (s *server) lookAtState() look {
	var machines json.RawMessage
	var asked time.Time
	list := func(ctx context.Context) (json.RawMessage, error) {
		if string(machines) == "[]" && time.Since(asked) < machinesEvery {
			return machines, nil
		}
		raw, err := s.machinesRaw(ctx)
		machines, asked = bytes.TrimSpace(raw), time.Now()
		return raw, err
	}
	return func(ctx context.Context, _ bool) (any, string, time.Duration, error) {
		reply, err := s.stateNow(ctx, list)
		if err != nil {
			return nil, "", stateEvery, err
		}
		var whole any
		b, _ := json.Marshal(reply)
		if err := json.Unmarshal(b, &whole); err != nil {
			return nil, "", stateEvery, err
		}
		slim := stateShape.only(whole).(map[string]any)
		if h, ok := slim["herdr"].(map[string]any); ok {
			stillTitles(h["panes"])
			stillTitles(h["agents"])
		}
		version := sumOf(slim)
		slim["version"] = version
		return slim, version, stateEvery, nil
	}
}

// stillTitles drops the marks before terminals' titles: programs spin them
// while they work, and the phone doesn't show them.
func stillTitles(list any) {
	l, _ := list.([]any)
	for _, x := range l {
		if o, ok := x.(map[string]any); ok {
			if t, ok := o["terminal_title"].(string); ok {
				o["terminal_title"] = strings.TrimLeftFunc(t, func(r rune) bool {
					return !unicode.IsLetter(r) && !unicode.IsDigit(r) && !strings.ContainsRune("~/.", r)
				})
			}
		}
	}
}

func (s *server) stateNow(ctx context.Context, machinesRaw func(context.Context) (json.RawMessage, error)) (map[string]json.RawMessage, error) {
	machines := make(chan json.RawMessage, 1) // hc's machines, meanwhile; left out when hc can't say
	go func() {
		ctx, cancel := context.WithTimeout(ctx, 3*time.Second)
		defer cancel()
		raw, _ := machinesRaw(ctx)
		machines <- raw
	}()
	herdrSnap := make(chan json.RawMessage, 1) // the herdr CLI's session; left out when it doesn't answer
	go func() {
		ctx, cancel := context.WithTimeout(ctx, 2*time.Second)
		defer cancel()
		raw, _ := s.herdrSnapshotRaw(ctx)
		herdrSnap <- raw
	}()
	reply := map[string]json.RawMessage{}
	appErr := func() error {
		if s.appSock != "" && socketDead(s.appSock) {
			return fmt.Errorf("no Herdr window at %s (is the Herdr window open?)", s.appSock)
		}
		status, err := run(ctx, 10*time.Second, s.herdr, "status")
		if err != nil {
			return fmt.Errorf("herdr-app status: %w (is the Herdr window open?)", err)
		}
		ls, err := run(ctx, 10*time.Second, s.herdr, "ls")
		if err != nil {
			return fmt.Errorf("herdr-app ls: %w", err)
		}
		reply["status"], reply["ls"] = status, ls
		return nil
	}()
	h, m := <-herdrSnap, <-machines
	if h != nil {
		reply["herdr"] = h
	} else if appErr != nil {
		return nil, appErr
	}
	if m != nil {
		reply["machines"] = m
	}
	// terminal -> the title of the session its agent works in ("herdr:wF:p2": "Fix the nav")
	if t := s.sessionTitles(ctx); len(t) > 0 {
		if raw, err := json.Marshal(t); err == nil {
			reply["titles"] = raw
		}
	}
	return reply, nil
}

// socketDead: a socket is there but nobody listens on it: the program that
// made it is gone. Cheaper to find out than to start a program that says so.
func socketDead(path string) bool {
	c, err := net.DialTimeout("unix", path, time.Second)
	if err != nil {
		return errors.Is(err, syscall.ECONNREFUSED)
	}
	c.Close()
	return false
}

// shot sends the window's last frame as a JPEG, scaled down for a phone; its
// version in X-Version. With ?wait= (and the version the phone has) it is
// held until the window shows something else; when it doesn't, 204.
func (s *server) shot(w http.ResponseWriter, r *http.Request) {
	maxSide, _ := strconv.Atoi(r.URL.Query().Get("max"))
	if maxSide < 200 || maxSide > 4000 {
		maxSide = 1600
	}
	wait, ok := waitOf(r)
	if !ok {
		jpg, _, err := s.takeShot(r.Context(), maxSide, "")
		if err != nil {
			writeErr(w, http.StatusBadGateway, err)
			return
		}
		writeShot(w, jpg, "")
		return
	}
	have := r.URL.Query().Get("version")
	w.Header().Set(waitsHeader, "1")
	f, leave := s.follow(fmt.Sprintf("shot:%d", maxSide), func() look {
		var jpg []byte
		var version string
		return func(ctx context.Context, _ bool) (any, string, time.Duration, error) {
			j, v, err := s.takeShot(ctx, maxSide, version)
			if err != nil {
				return nil, "", shotEvery, err
			}
			if j != nil {
				jpg, version = j, v
			}
			return shotTaken{jpg, version}, version, shotEvery, nil
		}
	})
	defer leave()
	over := time.NewTimer(wait)
	defer over.Stop()
	for {
		val, changed, err := f.now(r.Context(), have == "")
		if r.Context().Err() != nil {
			return
		}
		if err != nil {
			writeErr(w, http.StatusBadGateway, err)
			return
		}
		if t := val.(shotTaken); t.version != have {
			writeShot(w, t.jpg, t.version)
			return
		}
		if !waitFor(r.Context(), changed, over.C, 0) {
			w.Header().Set("X-Version", have)
			w.WriteHeader(http.StatusNoContent)
			return
		}
	}
}

const shotEvery = 3 * time.Second // while the phone shows it

type shotTaken struct {
	jpg     []byte
	version string
}

func writeShot(w http.ResponseWriter, jpg []byte, version string) {
	w.Header().Set("Content-Type", "image/jpeg")
	w.Header().Set("Cache-Control", "no-store")
	if version != "" {
		w.Header().Set("X-Version", version)
	}
	w.Write(jpg)
}

// takeShot: the window's last frame and its version; no picture when that is
// the one had.
func (s *server) takeShot(ctx context.Context, maxSide int, had string) (jpg []byte, version string, err error) {
	png := filepath.Join(s.shotDir, fmt.Sprintf("shot-%d.png", time.Now().UnixNano()))
	out := strings.TrimSuffix(png, ".png") + ".jpg"
	defer os.Remove(png)
	defer os.Remove(out)
	if _, err := run(ctx, 10*time.Second, s.herdr, "shot", png); err != nil {
		return nil, "", fmt.Errorf("herdr-app shot: %w", err)
	}
	frame, err := os.ReadFile(png)
	if err != nil {
		return nil, "", err
	}
	if version = sumBytes(frame); version == had {
		return nil, version, nil
	}
	if _, err := run(ctx, 10*time.Second, "/usr/bin/sips", "-s", "format", "jpeg", "-s", "formatOptions", "75",
		"-Z", strconv.Itoa(maxSide), png, "--out", out); err != nil {
		return nil, "", fmt.Errorf("sips: %w", err)
	}
	jpg, err = os.ReadFile(out)
	return jpg, version, err
}

// do runs one app command: {"command": "tab.select", "args": {"id": "tb…"}}.
func (s *server) do(w http.ResponseWriter, r *http.Request) {
	var req struct {
		Command string          `json:"command"`
		Args    json.RawMessage `json:"args"`
	}
	if err := decode(r, &req); err != nil || !commandRe.MatchString(req.Command) {
		writeErr(w, http.StatusBadRequest, errors.New("need {command: \"area.name\", args?: {…}}"))
		return
	}
	args := []string{"do", req.Command}
	if len(req.Args) > 0 && string(req.Args) != "null" {
		var obj map[string]any
		if err := json.Unmarshal(req.Args, &obj); err != nil {
			writeErr(w, http.StatusBadRequest, errors.New("args must be a JSON object"))
			return
		}
		args = append(args, string(req.Args))
	}
	out, err := run(r.Context(), 15*time.Second, s.herdr, args...)
	if err != nil {
		writeErr(w, http.StatusBadGateway, err)
		return
	}
	writeRaw(w, out)
}

// validTerminal: hc's "t12" or "machine/t12", or a herdr CLI pane "herdr:wF:p2".
func validTerminal(t string) bool {
	if _, ok := herdrPane(t); ok {
		return true
	}
	return terminalRe.MatchString(t)
}

// read returns a terminal's screen and some history.
func (s *server) read(w http.ResponseWriter, r *http.Request) {
	t := r.URL.Query().Get("terminal")
	if !validTerminal(t) {
		writeErr(w, http.StatusBadRequest, errors.New("bad terminal"))
		return
	}
	lines, _ := strconv.Atoi(r.URL.Query().Get("lines"))
	if lines < 0 || lines > 2000 {
		lines = 200
	}
	out, err := s.backend(t).read(r.Context(), t, lines)
	if err != nil {
		writeErr(w, http.StatusBadGateway, err)
		return
	}
	writeRaw(w, out)
}

// send pastes text into a terminal and presses Enter.
func (s *server) send(w http.ResponseWriter, r *http.Request) {
	var req struct {
		Terminal string `json:"terminal"`
		Text     string `json:"text"`
		Force    bool   `json:"force"`
	}
	if err := decode(r, &req); err != nil || !validTerminal(req.Terminal) || strings.TrimSpace(req.Text) == "" {
		writeErr(w, http.StatusBadRequest, errors.New("need {terminal, text}"))
		return
	}
	out, err := s.backend(req.Terminal).send(r.Context(), req.Terminal, req.Text, req.Force)
	if err != nil {
		writeErr(w, http.StatusBadGateway, err)
		return
	}
	writeRaw(w, out)
}

// keys presses named keys: {"terminal": "t7", "keys": ["esc"]}.
func (s *server) keys(w http.ResponseWriter, r *http.Request) {
	var req struct {
		Terminal string   `json:"terminal"`
		Keys     []string `json:"keys"`
	}
	if err := decode(r, &req); err != nil || !validTerminal(req.Terminal) || len(req.Keys) == 0 || len(req.Keys) > 32 {
		writeErr(w, http.StatusBadRequest, errors.New("need {terminal, keys: [...]}"))
		return
	}
	for _, k := range req.Keys {
		if !keyRe.MatchString(k) {
			writeErr(w, http.StatusBadRequest, fmt.Errorf("bad key %q", k))
			return
		}
	}
	out, err := s.backend(req.Terminal).keys(r.Context(), req.Terminal, req.Keys, 10*time.Second)
	if herdrCode(err) == "invalid_key" {
		writeErr(w, http.StatusBadRequest, err)
		return
	}
	if err != nil {
		writeErr(w, http.StatusBadGateway, err)
		return
	}
	writeRaw(w, out)
}

func (s *server) interrupt(w http.ResponseWriter, r *http.Request) {
	var req struct {
		Terminal string `json:"terminal"`
	}
	if err := decode(r, &req); err != nil || !validTerminal(req.Terminal) {
		writeErr(w, http.StatusBadRequest, errors.New("need {terminal}"))
		return
	}
	out, err := s.backend(req.Terminal).interrupt(r.Context(), req.Terminal)
	if err != nil {
		writeErr(w, http.StatusBadGateway, err)
		return
	}
	writeRaw(w, out)
}
