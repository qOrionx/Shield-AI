package xray

import (
	"context"
	"sync"
	"time"
	_ "unsafe" // go:linkname

	"avtoshield-core/pkg/engine"

	xctx "github.com/xtls/xray-core/common/ctx"
	xnet "github.com/xtls/xray-core/common/net"
	"github.com/xtls/xray-core/common/session"
	"github.com/xtls/xray-core/transport/internet"
	"github.com/xtls/xray-core/transport/internet/stat"
)

// A connection to a server takes two round trips before the request can go. Sites open connections in bursts, so
// during a burst a couple of connections are opened in advance. They live for a moment only: servers drop a
// connection that stays silent for about four seconds, and outside bursts the work would be wasted.
const (
	warmBurst = 3 * time.Second
	warmLife  = 2500 * time.Millisecond
	warmMax   = 2
)

type dialFunc = func(context.Context, xnet.Destination, *internet.MemoryStreamConfig) (stat.Connection, error)

//go:linkname transportDialers github.com/xtls/xray-core/transport/internet.transportDialerCache
var transportDialers map[string]dialFunc

var warm = &warmPool{slots: map[warmKey]*warmSlot{}}

func init() {
	warm.dial = transportDialers["tcp"]
	transportDialers["tcp"] = warm.Dial
}

type warmKey struct {
	settings *internet.MemoryStreamConfig // one per loaded server
	dest     string
}

type warmConn struct {
	stat.Connection
	timer *time.Timer
}

type warmSlot struct {
	idle    []*warmConn
	opening int
	last    time.Time
}

type warmPool struct {
	dial  dialFunc
	mu    sync.Mutex
	slots map[warmKey]*warmSlot
	epoch int
}

func (p *warmPool) Dial(ctx context.Context, dest xnet.Destination, ss *internet.MemoryStreamConfig) (stat.Connection, error) {
	if engine.IsCold(ctx) || (ss.SocketSettings != nil && ss.SocketSettings.DialerProxy != "") {
		return p.dial(ctx, dest, ss)
	}
	key := warmKey{ss, dest.NetAddr()}
	now := time.Now()
	p.mu.Lock()
	s := p.slots[key]
	if s == nil {
		for k, old := range p.slots {
			if now.Sub(old.last) > time.Minute && len(old.idle)+old.opening == 0 {
				delete(p.slots, k)
			}
		}
		s = &warmSlot{}
		p.slots[key] = s
	}
	var ready stat.Connection
	if n := len(s.idle); n > 0 {
		c := s.idle[0]
		s.idle = s.idle[1:]
		c.timer.Stop()
		ready = c.Connection
	}
	if now.Sub(s.last) < warmBurst && len(s.idle)+s.opening < warmMax {
		s.opening++
		go p.open(s, p.epoch, dest, ss)
	}
	s.last = now
	p.mu.Unlock()
	if ready != nil {
		return ready, nil
	}
	return p.dial(ctx, dest, ss)
}

func (p *warmPool) open(s *warmSlot, epoch int, dest xnet.Destination, ss *internet.MemoryStreamConfig) {
	ctx, cancel := context.WithTimeout(xctx.ContextWithID(context.Background(), session.NewID()), 6*time.Second)
	defer cancel()
	conn, err := p.dial(ctx, dest, ss)
	p.mu.Lock()
	defer p.mu.Unlock()
	s.opening--
	if err != nil {
		return
	}
	if epoch != p.epoch {
		_ = conn.Close()
		return
	}
	c := &warmConn{Connection: conn}
	c.timer = time.AfterFunc(warmLife, func() { p.expire(s, c) })
	s.idle = append(s.idle, c)
}

func (p *warmPool) expire(s *warmSlot, c *warmConn) {
	p.mu.Lock()
	defer p.mu.Unlock()
	for i, x := range s.idle {
		if x == c {
			s.idle = append(s.idle[:i:i], s.idle[i+1:]...)
			_ = c.Close()
			return
		}
	}
}

func (p *warmPool) clear() {
	p.mu.Lock()
	defer p.mu.Unlock()
	p.epoch++
	for _, s := range p.slots {
		for _, c := range s.idle {
			c.timer.Stop()
			_ = c.Close()
		}
		s.idle = nil
	}
}

// DropSpares forgets connections opened in advance: after a network change they lead nowhere.
func (e *Engine) DropSpares() { warm.clear() }
