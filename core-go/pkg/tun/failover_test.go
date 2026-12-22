package tun

import (
	"bytes"
	"context"
	"encoding/binary"
	"errors"
	"io"
	"net"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"avtoshield-core/pkg/protocol"
)

// fakeEngine imitates the real one: Dial succeeds at once, whether or not the server is alive.
type fakeEngine struct {
	mu    sync.Mutex
	mode  map[string]string // "ok", "silent", "refuse"
	dials map[string]int
	delay time.Duration
}

func (e *fakeEngine) Name() string                      { return "fake" }
func (e *fakeEngine) Start() error                      { return nil }
func (e *fakeEngine) Stop() error                       { return nil }
func (e *fakeEngine) UpsertServer(string, []byte) error { return nil }
func (e *fakeEngine) RemoveServer(string) error         { return nil }
func (e *fakeEngine) HasServer(k string) bool           { return e.get(k) != "" }
func (e *fakeEngine) LoadedServers() []string           { return nil }
func (e *fakeEngine) get(k string) string               { e.mu.Lock(); defer e.mu.Unlock(); return e.mode[k] }
func (e *fakeEngine) set(k, m string)                   { e.mu.Lock(); e.mode[k] = m; e.mu.Unlock() }
func (e *fakeEngine) count(k string) int                { e.mu.Lock(); defer e.mu.Unlock(); return e.dials[k] }

func (e *fakeEngine) Dial(ctx context.Context, key, network, addr string) (net.Conn, error) {
	e.mu.Lock()
	e.dials[key]++
	mode := e.mode[key]
	e.mu.Unlock()
	client, server := net.Pipe()
	context.AfterFunc(ctx, func() { client.Close() })
	go func() {
		defer server.Close()
		if mode == "refuse" {
			return
		}
		buf := make([]byte, 4096)
		for {
			n, err := server.Read(buf)
			if err != nil {
				return
			}
			if m := e.get(key); m != "ok" {
				if m == "lossy" { // only the first packet is lost
					e.set(key, "ok")
				}
				continue
			}
			time.Sleep(e.delay)
			if network == "udp" {
				if _, err := server.Write(dnsReply(buf[:n], 300)); err != nil {
					return
				}
			} else if _, err := server.Write([]byte("hello from " + key)); err != nil {
				return
			}
		}
	}()
	return client, nil
}

func dnsQuery(id uint16, name string) []byte {
	q := binary.BigEndian.AppendUint16(nil, id)
	q = append(q, 1, 0, 0, 1, 0, 0, 0, 0, 0, 0)
	for _, l := range bytes.Split([]byte(name), []byte(".")) {
		q = append(append(q, byte(len(l))), l...)
	}
	return append(q, 0, 0, 1, 0, 1)
}

func dnsReply(q []byte, ttl uint32) []byte {
	r := bytes.Clone(q)
	r[2] |= 0x80
	r[7] = 1
	r = append(r, 0xC0, 12, 0, 1, 0, 1)
	r = binary.BigEndian.AppendUint32(r, ttl)
	return append(r, 0, 4, 1, 2, 3, 4)
}

func newTestStack(t *testing.T, modes map[string]string, standby ...string) (*Stack, *fakeEngine) {
	t.Helper()
	eng := &fakeEngine{mode: modes, dials: map[string]int{}, delay: 5 * time.Millisecond}
	ctx, cancel := context.WithCancel(context.Background())
	t.Cleanup(cancel)
	return &Stack{cfg: Config{NetworkMode: protocol.ModeWhitelist, RemoteDNS: "1.1.1.1", SplitDNS: true},
		defaultVpn: "A", standby: standby, eng: eng, ctx: ctx, cancel: cancel,
		telemetryCh: make(chan protocol.TelemetryEvent, 512), paths: paths{m: map[string]*pathState{}},
		dns: newDNSCache(), dnsSessions: map[string]*dnsSession{}}, eng
}

func TestSilentServerIsReplacedBeforeTheAppNotices(t *testing.T) {
	st, eng := newTestStack(t, map[string]string{"A": "silent", "B": "ok"}, "B")
	for i := range 2 {
		start := time.Now()
		o, err := st.openRaced(st.candidates("A", false), "example.org:443", []byte("hello"))
		if err != nil || o.key != "B" {
			t.Fatalf("attempt %d: %+v %v", i, o, err)
		}
		if d := time.Since(start); d > 2600*time.Millisecond {
			t.Fatalf("switching took %v", d)
		}
		o.close()
	}
	// After two failures new connections must not wait at all.
	before := eng.count("A")
	start := time.Now()
	o, err := st.openRaced(st.candidates("A", false), "example.org:443", []byte("hello"))
	if err != nil || o.key != "B" || time.Since(start) > 200*time.Millisecond || eng.count("A") != before {
		t.Fatalf("demoted server is still used first: %+v %v %v", o, err, time.Since(start))
	}
	if ev := <-st.telemetryCh; ev.Route != "VPN:A" || ev.Outcome != "timeout" {
		t.Fatalf("the Brain was not told: %+v", ev)
	}
}

func TestRefusedServerIsReplacedAtOnce(t *testing.T) {
	st, _ := newTestStack(t, map[string]string{"A": "refuse", "B": "ok"}, "B")
	start := time.Now()
	o, err := st.openRaced(st.candidates("A", false), "x:443", []byte("hello"))
	if err != nil || o.key != "B" || time.Since(start) > 300*time.Millisecond {
		t.Fatalf("%+v %v %v", o, err, time.Since(start))
	}
}

func TestHealthyAndPinnedServersAreNotReplaced(t *testing.T) {
	st, eng := newTestStack(t, map[string]string{"A": "ok", "B": "ok"}, "B")
	for range 20 {
		o, err := st.openRaced(st.candidates("A", false), "x:443", []byte("hello"))
		if err != nil || o.key != "A" {
			t.Fatalf("%+v %v", o, err)
		}
		o.close()
	}
	if eng.count("B") != 0 {
		t.Fatal("spare server used without need")
	}
	if c := st.candidates("P", true); len(c) != 1 || c[0] != "P" {
		t.Fatalf("pinned server got replacements: %v", c)
	}
}

func TestDNSReusesOneStreamAndCaches(t *testing.T) {
	st, eng := newTestStack(t, map[string]string{"A": "ok"})
	var wg sync.WaitGroup
	for i := range 40 {
		wg.Go(func() {
			name := "site" + string(rune('a'+i%20)) + ".org"
			r := st.resolveDNS(dnsQuery(uint16(1000+i), name))
			if len(r) < 12 || binary.BigEndian.Uint16(r) != uint16(1000+i) || r[7] != 1 {
				t.Errorf("bad answer for %s: %v", name, r)
			}
		})
	}
	wg.Wait()
	if n := eng.count("A"); n != 1 {
		t.Fatalf("%d streams opened for 40 queries", n)
	}
	eng.set("A", "silent")
	start := time.Now()
	if r := st.resolveDNS(dnsQuery(7, "sitea.org")); r == nil || time.Since(start) > 50*time.Millisecond {
		t.Fatal("answer is not cached")
	}
	// An expired record is still better than no answer when the server is silent.
	for _, e := range st.dns.items {
		e.stored = time.Now().Add(-time.Hour)
	}
	start = time.Now()
	if r := st.resolveDNS(dnsQuery(8, "sitea.org")); r == nil || r[7] != 1 || time.Since(start) > 1500*time.Millisecond {
		t.Fatalf("stale record not used: %v", time.Since(start))
	}
}

func TestDNSSwitchesToStandby(t *testing.T) {
	st, _ := newTestStack(t, map[string]string{"A": "silent", "B": "ok"}, "B")
	start := time.Now()
	r := st.resolveDNS(dnsQuery(9, "example.org"))
	if len(r) < 12 || r[7] != 1 || time.Since(start) > 1500*time.Millisecond {
		t.Fatalf("%v %v", r, time.Since(start))
	}
}

func TestLostDNSPacketIsRepeated(t *testing.T) {
	st, eng := newTestStack(t, map[string]string{"A": "lossy"})
	start := time.Now()
	r := st.resolveDNS(dnsQuery(7, "example.org"))
	if len(r) < 12 || r[3]&0x0F != 0 || r[1] != 7 {
		t.Fatalf("no answer: %v", r)
	}
	if d := time.Since(start); d > dnsRepeat+300*time.Millisecond || eng.count("A") != 1 {
		t.Fatalf("took %v, streams %d", d, eng.count("A"))
	}
}

func TestDNSLifetime(t *testing.T) {
	if ttl, offs, ok := dnsLifetime(dnsReply(dnsQuery(1, "a.org"), 120)); !ok || ttl != 2*time.Minute || len(offs) != 1 {
		t.Fatal(ttl, offs, ok)
	}
	fail := dnsReply(dnsQuery(1, "a.org"), 120)
	fail[3] = 2
	if _, _, ok := dnsLifetime(fail); ok {
		t.Fatal("SERVFAIL must not be cached")
	}
	for n := range len(fail) { // truncated messages must not crash
		dnsLifetime(dnsReply(dnsQuery(1, "a.org"), 1)[:n])
	}
}

func TestNetworkChangeDropsOldConnections(t *testing.T) {
	st, _ := newTestStack(t, map[string]string{"A": "ok"})
	var vpn, direct atomic.Bool
	st.track(&flow{key: "A", close: func() { vpn.Store(true) }})
	st.track(&flow{close: func() { direct.Store(true) }})
	st.UpdateConfig("", "", "", "", "B", nil, true, nil, []string{"A"})
	time.Sleep(50 * time.Millisecond)
	if !vpn.Load() || direct.Load() {
		t.Fatal("only connections of the dropped server must be closed")
	}
	st.UpdateConfig("", "wifi:wlan0", "", "", "B", nil, true, nil, nil)
	time.Sleep(50 * time.Millisecond)
	if !direct.Load() {
		t.Fatal("connections of the old network stay open")
	}
}

func TestCompleteClientHello(t *testing.T) {
	h := append([]byte{0x16, 3, 1, 0, 8, 1, 0, 0, 4}, 1, 2, 3, 4)
	if !completeClientHello(h) || completeClientHello(h[:len(h)-1]) || completeClientHello([]byte("GET / HTTP/1.1")) {
		t.Fatal("wrong detection")
	}
}

func TestPumpCopiesEverything(t *testing.T) {
	a, b := net.Pipe()
	c, d := net.Pipe()
	data := bytes.Repeat([]byte("0123456789abcdef"), 40_000)
	var n atomic.Int64
	go func() { _, _ = a.Write(data); a.Close() }()
	go func() { pump(c, b, &n, func() {}); c.Close() }()
	got, err := io.ReadAll(d)
	if err != nil && !errors.Is(err, io.EOF) || !bytes.Equal(got, data) || n.Load() != int64(len(data)) {
		t.Fatal(err, len(got), n.Load())
	}
}

func TestParseRoute(t *testing.T) {
	if r := protocol.ParseRoute("VPN|key|s|qp"); r.Kind != protocol.RouteVpn || r.ServerKey != "key" || !r.DropQuic || !r.Pinned {
		t.Fatalf("%+v", r)
	}
	for _, bad := range []string{"", "VPN", "NOPE|||", "VPN|a|b|c|d"} {
		if protocol.ParseRoute(bad).Kind != protocol.RouteBlock {
			t.Fatalf("%q must block", bad)
		}
	}
}

func TestPulseReportsSilenceOnlyWhenNothingAnswers(t *testing.T) {
	var n atomic.Int64
	p := &pulse{after: 60 * time.Millisecond, pause: 100 * time.Millisecond, silent: func() { n.Add(1) }}
	for range 10 { // an answered exchange
		p.sent()
		time.Sleep(15 * time.Millisecond)
		p.got()
	}
	time.Sleep(150 * time.Millisecond)
	if n.Load() != 0 {
		t.Fatal("answered traffic was reported as silence")
	}
	p.sent()
	time.Sleep(110 * time.Millisecond)
	if n.Load() != 1 {
		t.Fatalf("silence reported %d times, want 1", n.Load())
	}
	time.Sleep(150 * time.Millisecond) // after the pause it works again
	p.sent()
	time.Sleep(110 * time.Millisecond)
	if n.Load() != 2 {
		t.Fatalf("second silence: %d", n.Load())
	}
	time.Sleep(130 * time.Millisecond)
	(*pulse)(nil).sent()
	(*pulse)(nil).got()
}
