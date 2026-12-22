package tun

import (
	"context"
	"encoding/binary"
	"errors"
	"net"
	"sync"
	"sync/atomic"
	"time"

	"avtoshield-core/pkg/protocol"
)

const (
	raceTimeout  = 12 * time.Second
	stallAfter   = 8 * time.Second
	failWindow   = 20 * time.Second
	demoteFor    = 30 * time.Second
	demoteAfter  = 2
	maxRacers    = 3
	hedgeUnknown = 2 * time.Second
	silenceAfter = 3 * time.Second
	silencePause = 20 * time.Second
)

// ---- Server health as seen by real traffic ----

type pathState struct {
	firstByte    time.Duration // smoothed time to the first answer byte
	fails        int
	lastFail     time.Time
	demotedUntil time.Time
	lastOK       time.Time
	pulse        *pulse
}

// pulse notices a server that went silent under connections that are already open: something was sent and for
// silenceAfter nothing has come back through this server in any connection. One timer serves all of them.
type pulse struct {
	waiting atomic.Int64 // when the oldest unanswered data was sent, 0 - all is answered
	armed   atomic.Bool
	silent  func()
	after   time.Duration
	pause   time.Duration
}

func (p *pulse) sent() {
	if p == nil {
		return
	}
	if p.waiting.Load() == 0 {
		p.waiting.CompareAndSwap(0, time.Now().UnixNano())
	}
	if !p.armed.Load() && p.armed.CompareAndSwap(false, true) {
		time.AfterFunc(p.after, p.check)
	}
}

func (p *pulse) got() {
	if p != nil && p.waiting.Load() != 0 {
		p.waiting.Store(0)
	}
}

func (p *pulse) check() {
	since := p.waiting.Load()
	if since == 0 {
		p.armed.Store(false)
		if p.waiting.Load() != 0 && p.armed.CompareAndSwap(false, true) {
			time.AfterFunc(p.after, p.check)
		}
		return
	}
	if left := p.after - time.Duration(time.Now().UnixNano()-since); left > 0 {
		time.AfterFunc(left, p.check)
		return
	}
	p.silent()
	// A connection may wait for news for hours: ask for the next check only after a pause.
	time.AfterFunc(p.pause, func() {
		p.waiting.Store(0)
		p.armed.Store(false)
	})
}

// pulseOf returns the shared pulse of the server; nil for traffic outside the tunnel.
func (st *Stack) pulseOf(key string) *pulse {
	if key == "" {
		return nil
	}
	st.paths.mu.Lock()
	defer st.paths.mu.Unlock()
	s := st.paths.of(key)
	if s.pulse == nil {
		s.pulse = &pulse{after: silenceAfter, pause: silencePause, silent: func() {
			// Only a suspicion: the application checks the server and closes its connections if it is dead.
			st.emit(protocol.TelemetryEvent{Proto: "tcp", Route: "VPN:" + key, Outcome: "stall"})
		}}
	}
	return s.pulse
}

type paths struct {
	mu sync.Mutex
	m  map[string]*pathState
}

func (p *paths) of(key string) *pathState {
	s := p.m[key]
	if s == nil {
		s = &pathState{}
		p.m[key] = s
	}
	return s
}

func (p *paths) clear() {
	p.mu.Lock()
	clear(p.m)
	p.mu.Unlock()
}

// noteOK records an answer from the server; took is 0 when only the fact matters.
func (st *Stack) noteOK(key string, took time.Duration) {
	st.paths.mu.Lock()
	defer st.paths.mu.Unlock()
	s := st.paths.of(key)
	s.fails = 0
	s.demotedUntil = time.Time{}
	s.lastOK = time.Now()
	if took > 0 {
		if s.firstByte == 0 {
			s.firstByte = took
		} else {
			s.firstByte = (s.firstByte*7 + took) / 8
		}
	}
}

// LastAnswerMs tells how long ago real traffic came back through the server; -1 when it never did.
func (st *Stack) LastAnswerMs(key string) int64 {
	st.paths.mu.Lock()
	defer st.paths.mu.Unlock()
	if s := st.paths.m[key]; s != nil && !s.lastOK.IsZero() && s.lastOK.After(s.lastFail) {
		return time.Since(s.lastOK).Milliseconds()
	}
	return -1
}

// noteFail records silence of a server. New connections avoid it after two failures in a row, long before
// applications give up, and the Brain is told so that it verifies the server and picks another default.
func (st *Stack) noteFail(key, what string) {
	now := time.Now()
	st.paths.mu.Lock()
	s := st.paths.of(key)
	if now.Sub(s.lastFail) > failWindow {
		s.fails = 0
	}
	s.fails++
	s.lastFail = now
	if s.fails >= demoteAfter {
		s.demotedUntil = now.Add(demoteFor)
	}
	st.paths.mu.Unlock()
	st.emit(protocol.TelemetryEvent{Proto: what, Route: "VPN:" + key, Outcome: "timeout"})
}

func (st *Stack) hedgeDelay(key string) time.Duration {
	st.paths.mu.Lock()
	defer st.paths.mu.Unlock()
	if s := st.paths.m[key]; s != nil && s.firstByte > 0 {
		return min(max(s.firstByte*5/2+300*time.Millisecond, 900*time.Millisecond), 2500*time.Millisecond)
	}
	return hedgeUnknown
}

// candidates lists servers to try for a flow: the chosen one, then verified standbys. Servers that have just
// failed go last.
func (st *Stack) candidates(key string, pinned bool) []string {
	if pinned {
		return []string{key}
	}
	st.mu.RLock()
	standby, def := st.standby, st.defaultVpn
	guest := len(st.cfg.GuestKeys) > 0
	st.mu.RUnlock()
	if guest {
		return []string{key}
	}
	now := time.Now()
	good := make([]string, 0, maxRacers+1)
	var bad []string
	add := func(k string) {
		if k == "" {
			return
		}
		for _, x := range good {
			if x == k {
				return
			}
		}
		for _, x := range bad {
			if x == k {
				return
			}
		}
		if k != key && !st.eng.HasServer(k) {
			return
		}
		st.paths.mu.Lock()
		s := st.paths.m[k]
		demoted := s != nil && now.Before(s.demotedUntil)
		st.paths.mu.Unlock()
		if demoted {
			bad = append(bad, k)
		} else {
			good = append(good, k)
		}
	}
	add(key)
	for _, k := range standby {
		add(k)
	}
	add(def)
	good = append(good, bad...)
	return good[:min(len(good), maxRacers)]
}

// ---- Connection race ----

type opened struct {
	index  int
	key    string
	conn   net.Conn
	cancel context.CancelFunc
	first  []byte
	took   time.Duration
	err    error
}

func (o *opened) close() {
	if o.cancel != nil {
		o.cancel()
	}
	if o.conn != nil {
		_ = o.conn.Close()
	}
}

// openRaced opens a TLS flow. The engine reports a connection as open before the server has answered, so the
// only real proof is the first byte of ServerHello. A complete ClientHello can be safely sent again over another
// connection, therefore a silent server is replaced before the application notices.
func (st *Stack) openRaced(keys []string, target string, hello []byte) (*opened, error) {
	ch := make(chan *opened, len(keys))
	cancels := make([]context.CancelFunc, 0, len(keys))
	launch := func() {
		i := len(cancels)
		ctx, cancel := context.WithCancel(st.ctx)
		cancels = append(cancels, cancel)
		go func() {
			o := &opened{index: i, key: keys[i], cancel: cancel}
			start := time.Now()
			if o.conn, o.err = st.eng.Dial(ctx, o.key, "tcp", target); o.err == nil {
				conn := o.conn
				context.AfterFunc(ctx, func() { _ = conn.Close() }) // the engine ignores deadlines
				if _, o.err = o.conn.Write(hello); o.err == nil {
					buf := make([]byte, 16*1024)
					n := 0
					if n, o.err = o.conn.Read(buf); n > 0 {
						o.first, o.err = buf[:n], nil
					} else if o.err == nil {
						o.err = errors.New("closed without an answer")
					}
				}
			}
			o.took = time.Since(start)
			ch <- o
		}()
	}
	launch()
	received := 0
	finish := func(winner int) {
		for i, c := range cancels {
			if i != winner {
				c()
			}
		}
		left := len(cancels) - received
		go func() {
			for range left {
				(<-ch).close()
			}
		}()
	}
	total := time.NewTimer(raceTimeout)
	defer total.Stop()
	hedge := time.NewTimer(st.hedgeDelay(keys[0]))
	defer hedge.Stop()
	for {
		select {
		case o := <-ch:
			received++
			if o.err == nil {
				finish(o.index)
				st.noteOK(o.key, o.took)
				for i := range o.index {
					st.noteFail(keys[i], "tcp")
				}
				return o, nil
			}
			o.close()
			if len(cancels) < len(keys) {
				launch()
				hedge.Reset(st.hedgeDelay(keys[len(cancels)-1]))
			} else if received == len(cancels) {
				return nil, o.err
			}
		case <-hedge.C:
			if len(cancels) < len(keys) {
				launch()
				hedge.Reset(st.hedgeDelay(keys[len(cancels)-1]))
			}
		case <-total.C:
			finish(-1)
			return nil, errors.New("timeout: no answer through the tunnel")
		case <-st.ctx.Done():
			finish(-1)
			return nil, st.ctx.Err()
		}
	}
}

// completeClientHello reports whether buf holds a whole ClientHello and nothing is missing for the server.
func completeClientHello(buf []byte) bool {
	if len(buf) < 9 || buf[0] != 0x16 || buf[1] != 3 || buf[5] != 1 {
		return false
	}
	record := int(binary.BigEndian.Uint16(buf[3:]))
	body := int(buf[6])<<16 | int(buf[7])<<8 | int(buf[8])
	return len(buf) >= 5+record && record >= 4+body
}

// ---- Active flows ----

type flow struct {
	key   string // VPN server or "" for direct flows
	close func()
}

func (st *Stack) track(f *flow) func() {
	st.flows.Store(f, struct{}{})
	return func() { st.flows.Delete(f) }
}

// dropFlows closes matching connections so that applications reconnect now instead of waiting for a timeout.
func (st *Stack) dropFlows(match func(key string) bool) {
	st.flows.Range(func(k, _ any) bool {
		if f := k.(*flow); match(f.key) {
			go f.close()
		}
		return true
	})
}

// ---- Copying ----

const (
	smallBuf = 4 * 1024
	largeBuf = 64 * 1024
)

var (
	smallPool = sync.Pool{New: func() any { b := make([]byte, smallBuf); return &b }}
	largePool = sync.Pool{New: func() any { b := make([]byte, largeBuf); return &b }}
)

// pump copies src to dst. Idle connections hold a small buffer, busy ones move to a large one.
func pump(dst net.Conn, src net.Conn, n *atomic.Int64, moved func()) {
	pool := &smallPool
	bp := pool.Get().(*[]byte)
	defer func() { pool.Put(bp) }()
	short := 0
	for {
		r, err := src.Read(*bp)
		if r > 0 {
			w, werr := dst.Write((*bp)[:r])
			n.Add(int64(w))
			moved()
			if werr != nil {
				return
			}
		}
		if err != nil {
			return
		}
		if pool == &smallPool {
			if r == smallBuf {
				pool.Put(bp)
				pool = &largePool
				bp = pool.Get().(*[]byte)
				short = 0
			}
		} else if r > smallBuf/2 {
			short = 0
		} else if short++; short >= 8 {
			pool.Put(bp)
			pool = &smallPool
			bp = pool.Get().(*[]byte)
		}
	}
}
