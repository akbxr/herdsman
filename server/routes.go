package main

// The ways a phone reaches this Mac, fastest first: the local network (with
// -lan), Tailscale, and a Cloudflare tunnel (tunnel.go). The phone gets them
// all in the QR code and from /api/ping, and uses the first that answers.
//
// Without -addr the server listens on 127.0.0.1 (where the tunnel's
// cloudflared reaches it) and on the Tailscale address while Tailscale is up;
// with -lan on every interface instead.

import (
	"context"
	"errors"
	"log"
	"net"
	"net/http"
	"slices"
	"strings"
	"sync"
	"time"

	"github.com/coder/websocket"
)

const port = "7710"

// listenPlan says where to listen: fixed (-addr), every interface (-lan), or
// loopback plus Tailscale.
type listenPlan struct {
	fixed string
	lan   bool
}

// serve listens as planned and serves until a listener it can't do without
// fails. Tailscale's address is followed as it comes, goes and changes.
func (p listenPlan) serve(srv *http.Server) error {
	if p.fixed != "" || p.lan {
		addr := p.fixed
		if addr == "" {
			addr = ":" + port
		}
		ln, err := net.Listen("tcp", addr)
		if err != nil {
			return err
		}
		log.Printf("herdsman %s listening on %s", version, addr)
		return srv.Serve(ln)
	}
	ln, err := net.Listen("tcp", net.JoinHostPort("127.0.0.1", port))
	if err != nil {
		return err
	}
	log.Printf("herdsman %s listening on 127.0.0.1:%s", version, port)
	go followTailscale(srv)
	return srv.Serve(ln)
}

// followTailscale keeps a listener on the Tailscale address while there is one.
func followTailscale(srv *http.Server) {
	t := &tailnetListener{ip: tailscale.now, listen: func(ip string) (net.Listener, error) {
		return net.Listen("tcp", net.JoinHostPort(ip, port))
	}, serve: func(l net.Listener) {
		if err := srv.Serve(l); err != nil && !errors.Is(err, http.ErrServerClosed) && !errors.Is(err, net.ErrClosed) {
			log.Printf("serve on Tailscale: %v", err)
		}
	}}
	for {
		t.step(time.Now())
		time.Sleep(5 * time.Second) // (this Mac's addresses are read: microseconds)
	}
}

// How long after a failure it is tried again, at first and at most: twice as
// long each time.
const (
	tailnetRetryMin = 5 * time.Second
	tailnetRetryMax = 10 * time.Minute
)

type tailnetListener struct {
	ip     func(time.Time) string // the address now, "" while there is none
	listen func(ip string) (net.Listener, error)
	serve  func(net.Listener)

	on     string // the address listened on
	ln     net.Listener
	failed string // the address that couldn't be listened on, until it can
	again  time.Time
	pause  time.Duration
}

func (t *tailnetListener) step(now time.Time) {
	ip := t.ip(now)
	if t.ln != nil && ip != t.on {
		t.ln.Close()
		log.Printf("stopped listening on %s (Tailscale went away)", t.on)
		t.ln, t.on = nil, ""
	}
	if ip != t.failed {
		t.failed = ""
	}
	if ip == "" || t.ln != nil || (t.failed != "" && now.Before(t.again)) {
		return
	}
	l, err := t.listen(ip)
	if err != nil {
		if t.failed == "" { // said once, not at every try
			log.Printf("listen on Tailscale %s: %v; trying again, less and less often", ip, err)
			t.failed, t.pause = ip, tailnetRetryMin
		} else {
			t.pause = min(2*t.pause, tailnetRetryMax)
		}
		t.again = now.Add(t.pause)
		return
	}
	t.failed, t.on, t.ln = "", ip, l
	log.Printf("listening on %s:%s (Tailscale)", ip, port)
	go t.serve(l)
}

// tailnetIP is this Mac's Tailscale address. The CLI knows it but takes a
// process to ask, so it is asked when this Mac's addresses in Tailscale's
// range change; while it names none (another VPN has that range, or Tailscale
// is just starting) again after a pause that grows.
type tailnetIP struct {
	addrs func() []string // this Mac's addresses in 100.64.0.0/10
	ask   func() string   // the CLI's answer

	mu    sync.Mutex
	asked bool
	set   string // the addresses when it was asked
	ip    string
	again time.Time
	pause time.Duration
}

var tailscale = &tailnetIP{addrs: cgnatIPs, ask: tailscaleIP}

func (t *tailnetIP) now(now time.Time) string {
	set := t.addrs()
	key := strings.Join(set, " ")
	t.mu.Lock()
	defer t.mu.Unlock()
	switch {
	case !t.asked || key != t.set:
		t.pause = tailnetRetryMin
	case t.ip != "" || now.Before(t.again):
		return t.ip
	default:
		t.pause = min(2*t.pause, tailnetRetryMax)
	}
	t.asked, t.set, t.ip, t.again = true, key, "", now.Add(t.pause)
	if len(set) > 0 {
		// Down, the CLI still names the address this Mac had: only one that is
		// on an interface now can be listened on, or reached.
		if ip := t.ask(); slices.Contains(set, ip) {
			t.ip = ip
		}
	}
	return t.ip
}

// lanIPs returns this Mac's private IPv4 addresses on the local network
// (not loopback, Tailscale or other VPNs in 100.64.0.0/10).
func lanIPs() []string {
	ifs, err := net.Interfaces()
	if err != nil {
		return nil
	}
	var out []string
	for _, i := range ifs {
		if i.Flags&net.FlagUp == 0 || i.Flags&net.FlagLoopback != 0 || strings.HasPrefix(i.Name, "utun") {
			continue
		}
		addrs, _ := i.Addrs()
		for _, a := range addrs {
			n, ok := a.(*net.IPNet)
			if ok && n.IP.To4() != nil && n.IP.IsPrivate() {
				out = append(out, n.IP.String())
			}
		}
	}
	return out
}

// routes lists the addresses a phone can reach this server at, fastest first.
type routeSource struct {
	fixed     string
	lan       bool
	tailscale func() string
	lanIPs    func() []string
	tunnel    func() string // the tunnel's hostname, "" without one
}

func (rs routeSource) routes() []string {
	if rs.fixed != "" {
		return []string{"http://" + hostPort(rs.fixed)}
	}
	out := []string{} // JSON [] when there is none
	if rs.lan && rs.lanIPs != nil {
		for _, ip := range rs.lanIPs() {
			out = append(out, "http://"+net.JoinHostPort(ip, port))
		}
	}
	if rs.tailscale != nil {
		if ip := rs.tailscale(); ip != "" {
			out = append(out, "http://"+net.JoinHostPort(ip, port))
		}
	}
	if rs.tunnel != nil {
		if h := rs.tunnel(); h != "" {
			out = append(out, "https://"+h)
		}
	}
	return out
}

// hostPort fills in an -addr's missing host (":7710") with loopback.
func hostPort(addr string) string {
	if strings.HasPrefix(addr, ":") {
		return "127.0.0.1" + addr
	}
	return addr
}

// localRoutes is where this process's server is reachable, as configured.
func localRoutes(fixed string, lan bool) routeSource {
	return routeSource{fixed: fixed, lan: lan, tailscale: func() string { return tailscale.now(time.Now()) }, lanIPs: lanIPs, tunnel: tunnelHostname}
}

// preferredForOldApps is the one address an app from before routes reads
// (the QR code's url=): Tailscale's, else the first.
func preferredForOldApps(routes []string) string {
	for _, r := range routes {
		if h := strings.TrimPrefix(r, "http://"); h != r {
			if ip := net.ParseIP(strings.Split(h, ":")[0]); ip != nil && cgnat.Contains(ip) {
				return r
			}
		}
	}
	if len(routes) > 0 {
		return routes[0]
	}
	return ""
}

var cgnat = func() *net.IPNet { _, n, _ := net.ParseCIDR("100.64.0.0/10"); return n }()

// clientIP is who sent a request: behind the tunnel (from loopback), the
// address Cloudflare saw.
func clientIP(r *http.Request) string {
	host, _, _ := net.SplitHostPort(r.RemoteAddr)
	if ip := net.ParseIP(host); ip != nil && ip.IsLoopback() {
		if cf := r.Header.Get("Cf-Connecting-Ip"); cf != "" {
			return cf + " (tunnel)"
		}
	}
	return r.RemoteAddr
}

// wsKeepAlive pings a WebSocket every 30 s until ctx ends: Cloudflare closes
// one that stays quiet for 100 s (a terminal nobody types in, showing nothing new).
var wsPingEvery = 30 * time.Second

func wsKeepAlive(ctx context.Context, conn *websocket.Conn) {
	t := time.NewTicker(wsPingEvery)
	defer t.Stop()
	for {
		select {
		case <-ctx.Done():
			return
		case <-t.C:
			pctx, cancel := context.WithTimeout(ctx, 20*time.Second)
			conn.Ping(pctx)
			cancel()
		}
	}
}
