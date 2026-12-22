package tun

import (
	"context"
	"encoding/binary"
	"io"
	"net"
	"slices"
	"sync"
	"time"

	"avtoshield-core/pkg/protect"
	"avtoshield-core/pkg/protocol"
	"avtoshield-core/pkg/sniff"

	"github.com/sagernet/gvisor/pkg/tcpip/adapters/gonet"
)

const (
	dnsTimeout     = 4 * time.Second
	dnsRepeat      = 400 * time.Millisecond  // a lost packet is sent again without waiting for a timeout
	dnsHedge       = 1000 * time.Millisecond // then ask a standby server, or answer with an expired record
	dnsSessionIdle = 30 * time.Second
	dnsMinTTL      = 30 * time.Second
	dnsMaxTTL      = time.Hour
	dnsStaleFor    = 6 * time.Hour
	dnsCacheSize   = 2048
)

// ---- Cache ----

type dnsEntry struct {
	msg    []byte
	ttls   []int // offsets of TTL fields, rewritten in every answer
	stored time.Time
	ttl    time.Duration
}

type dnsCall struct {
	done chan struct{}
	resp []byte
}

type dnsCache struct {
	mu    sync.Mutex
	items map[string]*dnsEntry
	calls map[string]*dnsCall
}

func newDNSCache() *dnsCache {
	return &dnsCache{items: map[string]*dnsEntry{}, calls: map[string]*dnsCall{}}
}

// get returns an answer for the query and whether it has not expired yet.
func (c *dnsCache) get(key string, query []byte, now time.Time) (resp []byte, fresh bool) {
	c.mu.Lock()
	e := c.items[key]
	c.mu.Unlock()
	if e == nil {
		return nil, false
	}
	age := now.Sub(e.stored)
	if age > e.ttl+dnsStaleFor {
		return nil, false
	}
	left := uint32(5)
	if age < e.ttl {
		fresh = true
		left = max(uint32((e.ttl-age)/time.Second), 1)
	}
	resp = append([]byte(nil), e.msg...)
	copy(resp[:2], query[:2])
	for _, off := range e.ttls {
		if binary.BigEndian.Uint32(resp[off:]) > left {
			binary.BigEndian.PutUint32(resp[off:], left)
		}
	}
	return resp, fresh
}

func (c *dnsCache) put(key string, msg []byte, now time.Time) {
	ttl, offs, ok := dnsLifetime(msg)
	if !ok {
		return
	}
	c.mu.Lock()
	defer c.mu.Unlock()
	if len(c.items) >= dnsCacheSize {
		drop := dnsCacheSize / 8
		for k := range c.items { // random order is good enough here
			delete(c.items, k)
			if drop--; drop == 0 {
				break
			}
		}
	}
	c.items[key] = &dnsEntry{msg: append([]byte(nil), msg...), ttls: offs, stored: now, ttl: ttl}
}

func (c *dnsCache) clear() {
	c.mu.Lock()
	clear(c.items)
	c.mu.Unlock()
}

// dnsLifetime tells how long a reply may be cached. Errors and truncated replies are not cacheable.
func dnsLifetime(msg []byte) (ttl time.Duration, offs []int, ok bool) {
	if len(msg) < 12 || msg[2]&0x80 == 0 || msg[2]&0x02 != 0 {
		return 0, nil, false
	}
	rcode := msg[3] & 0x0F
	if rcode != 0 && rcode != 3 {
		return 0, nil, false
	}
	pos := 12
	for range int(binary.BigEndian.Uint16(msg[4:])) {
		if pos = skipDNSName(msg, pos); pos < 0 || pos+4 > len(msg) {
			return 0, nil, false
		}
		pos += 4
	}
	answers := int(binary.BigEndian.Uint16(msg[6:]))
	total := answers + int(binary.BigEndian.Uint16(msg[8:])) + int(binary.BigEndian.Uint16(msg[10:]))
	ttl = dnsMaxTTL
	for i := range total {
		if pos = skipDNSName(msg, pos); pos < 0 || pos+10 > len(msg) {
			return 0, nil, false
		}
		if binary.BigEndian.Uint16(msg[pos:]) != 41 { // OPT keeps flags in place of TTL
			offs = append(offs, pos+4)
			if i < answers {
				ttl = min(ttl, time.Duration(binary.BigEndian.Uint32(msg[pos+4:]))*time.Second)
			}
		}
		pos += 10 + int(binary.BigEndian.Uint16(msg[pos+8:]))
		if pos > len(msg) {
			return 0, nil, false
		}
	}
	if answers == 0 {
		return dnsMinTTL, offs, true
	}
	return max(ttl, dnsMinTTL), offs, true
}

func skipDNSName(msg []byte, pos int) int {
	for pos < len(msg) {
		l := int(msg[pos])
		switch {
		case l == 0:
			return pos + 1
		case l&0xC0 == 0xC0:
			return pos + 2
		default:
			pos += 1 + l
		}
	}
	return -1
}

// ---- Upstream sessions ----

// dnsSession carries many queries over one tunnelled UDP stream. Opening a stream per query costs a full
// handshake with the server every time, which is slow and is the main reason DNS over a proxy burns CPU.
type dnsSession struct {
	conn   net.Conn
	cancel context.CancelFunc
	idle   *time.Timer

	mu      sync.Mutex
	pending map[uint16]chan []byte
	next    uint16
	closed  chan struct{}
	dead    bool
}

func (s *dnsSession) close() {
	s.mu.Lock()
	if s.dead {
		s.mu.Unlock()
		return
	}
	s.dead = true
	close(s.closed)
	s.mu.Unlock()
	s.idle.Stop()
	s.cancel()
	_ = s.conn.Close()
}

func (s *dnsSession) readLoop() {
	defer s.close()
	buf := make([]byte, 4096)
	for {
		n, err := s.conn.Read(buf)
		if err != nil {
			return
		}
		if n < 12 {
			continue
		}
		id := binary.BigEndian.Uint16(buf)
		s.mu.Lock()
		ch := s.pending[id]
		delete(s.pending, id)
		s.mu.Unlock()
		if ch != nil {
			ch <- append([]byte(nil), buf[:n]...)
		}
	}
}

func (s *dnsSession) exchange(ctx context.Context, query []byte) []byte {
	ch := make(chan []byte, 1)
	s.mu.Lock()
	if s.dead {
		s.mu.Unlock()
		return nil
	}
	for s.next++; s.pending[s.next] != nil; s.next++ {
	}
	id := s.next
	s.pending[id] = ch
	s.idle.Reset(dnsSessionIdle)
	s.mu.Unlock()
	defer func() {
		s.mu.Lock()
		delete(s.pending, id)
		s.mu.Unlock()
	}()
	out := append([]byte(nil), query...)
	binary.BigEndian.PutUint16(out, id)
	if _, err := s.conn.Write(out); err != nil {
		s.close()
		return nil
	}
	again := time.NewTicker(dnsRepeat)
	defer again.Stop()
	for repeats := 0; ; {
		select {
		case resp := <-ch:
			copy(resp[:2], query[:2])
			return resp
		case <-again.C:
			if repeats++; repeats <= 3 {
				_, _ = s.conn.Write(out)
			}
		case <-s.closed:
			return nil
		case <-ctx.Done():
			return nil
		}
	}
}

func (st *Stack) dnsSessionFor(server, remote string) (s *dnsSession, reused bool) {
	key := server + "|" + remote
	st.dnsMu.Lock()
	defer st.dnsMu.Unlock()
	if s = st.dnsSessions[key]; s != nil {
		select {
		case <-s.closed:
		default:
			return s, true
		}
	}
	ctx, cancel := context.WithCancel(st.ctx)
	conn, err := st.eng.Dial(ctx, server, "udp", net.JoinHostPort(remote, "53"))
	if err != nil {
		cancel()
		return nil, false
	}
	s = &dnsSession{conn: conn, cancel: cancel, pending: map[uint16]chan []byte{}, closed: make(chan struct{})}
	s.idle = time.AfterFunc(dnsSessionIdle, s.close)
	st.dnsSessions[key] = s
	go s.readLoop()
	return s, false
}

func (st *Stack) closeDNSSessions() {
	st.dnsMu.Lock()
	old := st.dnsSessions
	st.dnsSessions = map[string]*dnsSession{}
	st.dnsMu.Unlock()
	for _, s := range old {
		s.close()
	}
}

func (st *Stack) queryServer(ctx context.Context, server, remote string, query []byte) []byte {
	start := time.Now()
	for range 2 {
		s, reused := st.dnsSessionFor(server, remote)
		if s == nil {
			return nil
		}
		if resp := s.exchange(ctx, query); resp != nil {
			if !reused {
				st.noteOK(server, time.Since(start))
			} else {
				st.noteOK(server, 0)
			}
			return resp
		}
		if ctx.Err() != nil {
			// Do not keep using a stream that has gone silent.
			if ctx.Err() == context.DeadlineExceeded {
				s.close()
			}
			return nil
		}
		if !reused {
			return nil
		}
	}
	return nil
}

// ---- Resolver ----

func (st *Stack) resolveDNS(query []byte) []byte {
	if len(query) < 12 {
		return nil
	}
	domain, qtype, _ := sniff.ParseDNSQueryName(query)
	cfg, defaultVpn := st.snapshotConfig()
	useRemote, allowLocal := dnsPolicy(cfg, defaultVpn, domain)
	useRemote = useRemote && st.eng != nil
	if qtype == 28 && !cfg.HasIPv6 && !useRemote {
		return buildEmptyDNSResponse(query)
	}
	scope := "l"
	if useRemote {
		scope = "r"
	}
	key := scope + string(query[2:])
	cached, fresh := st.dns.get(key, query, time.Now())
	if fresh {
		return cached
	}

	st.dns.mu.Lock()
	call := st.dns.calls[key]
	if call == nil {
		call = &dnsCall{done: make(chan struct{})}
		st.dns.calls[key] = call
		q := append([]byte(nil), query...)
		go func() {
			call.resp = st.lookup(q, cfg, defaultVpn, useRemote, allowLocal)
			if call.resp != nil {
				st.dns.put(key, call.resp, time.Now())
				st.recordDNSAnswer(call.resp)
			}
			st.dns.mu.Lock()
			delete(st.dns.calls, key)
			st.dns.mu.Unlock()
			close(call.done)
		}()
	}
	st.dns.mu.Unlock()

	var stale <-chan time.Time
	if cached != nil {
		t := time.NewTimer(dnsHedge)
		defer t.Stop()
		stale = t.C
	}
	select {
	case <-call.done:
		if call.resp != nil {
			resp := append([]byte(nil), call.resp...)
			copy(resp[:2], query[:2])
			return resp
		}
	case <-stale:
	case <-st.ctx.Done():
		return nil
	}
	if cached != nil {
		return cached
	}
	fail := append([]byte(nil), query...)
	fail[2] |= 0x80
	fail[3] = 2
	return fail
}

func (st *Stack) lookup(query []byte, cfg Config, defaultVpn string, useRemote, allowLocal bool) []byte {
	ctx, cancel := context.WithTimeout(st.ctx, dnsTimeout)
	defer cancel()
	if useRemote {
		servers := st.candidates(defaultVpn, false)
		type answer struct {
			i    int
			resp []byte
		}
		ch := make(chan answer, len(servers))
		launched, failed := 0, 0
		launch := func() {
			i := launched
			launched++
			go func() { ch <- answer{i, st.queryServer(ctx, servers[i], cfg.RemoteDNS, query)} }()
		}
		launch()
		hedge := time.NewTimer(dnsHedge)
		defer hedge.Stop()
		for failed < launched {
			select {
			case a := <-ch:
				if a.resp != nil {
					for i := range a.i {
						st.noteFail(servers[i], "dns")
					}
					return a.resp
				}
				if failed++; launched < len(servers) {
					launch()
				}
			case <-hedge.C:
				if launched < len(servers) {
					launch()
					hedge.Reset(dnsHedge)
				}
			}
		}
		if st.ctx.Err() == nil {
			st.noteFail(servers[0], "dns")
		}
	}
	if !allowLocal || st.ctx.Err() != nil {
		return nil
	}
	lctx, lcancel := context.WithTimeout(st.ctx, 3*time.Second)
	defer lcancel()
	conn, err := protect.DialProtected(lctx, "udp", net.JoinHostPort(cfg.LocalDNS, "53"), 3*time.Second)
	if err != nil {
		return nil
	}
	defer conn.Close()
	buf := make([]byte, 4096)
	for range 2 { // UDP may lose a packet: ask once more
		if _, err := conn.Write(query); err != nil {
			return nil
		}
		_ = conn.SetReadDeadline(time.Now().Add(1500 * time.Millisecond))
		if n, err := conn.Read(buf); err == nil && n >= 12 && buf[0] == query[0] && buf[1] == query[1] {
			return append([]byte(nil), buf[:n]...)
		}
	}
	return nil
}

func (st *Stack) serveDNS(clientConn *gonet.UDPConn) {
	buf := make([]byte, 1500)
	for {
		_ = clientConn.SetReadDeadline(time.Now().Add(5 * time.Second))
		n, err := clientConn.Read(buf)
		if err != nil {
			return
		}
		if resp := st.resolveDNS(buf[:n]); resp != nil {
			_, _ = clientConn.Write(resp)
		}
	}
}

func (st *Stack) serveDNSOverTCP(conn net.Conn) {
	for {
		_ = conn.SetReadDeadline(time.Now().Add(10 * time.Second))
		var size [2]byte
		if _, err := io.ReadFull(conn, size[:]); err != nil {
			return
		}
		query := make([]byte, binary.BigEndian.Uint16(size[:]))
		if _, err := io.ReadFull(conn, query); err != nil {
			return
		}
		resp := st.resolveDNS(query)
		if resp == nil {
			return
		}
		if _, err := conn.Write(append(binary.BigEndian.AppendUint16(nil, uint16(len(resp))), resp...)); err != nil {
			return
		}
	}
}

// With split DNS disabled all queries use the tunnel when configured.
func dnsPolicy(cfg Config, key, domain string) (remote, local bool) {
	if len(cfg.GuestKeys) > 0 {
		return key != "", false
	}
	if slices.Contains(cfg.OwnHosts, domain) {
		return false, true
	}
	localDomain := cfg.SplitDNS && sniff.IsRussianDomain(domain)
	return key != "" && !localDomain, localDomain || (cfg.NetworkMode == protocol.ModeNormal && (cfg.SplitDNS || key == ""))
}
