package xray

import (
	"context"
	"net"
	"sync/atomic"
	"testing"
	"time"

	"avtoshield-core/pkg/engine"

	xnet "github.com/xtls/xray-core/common/net"
	"github.com/xtls/xray-core/transport/internet"
	"github.com/xtls/xray-core/transport/internet/stat"
)

type countedConn struct {
	net.Conn
	open *atomic.Int32
	done atomic.Bool
}

func (c *countedConn) Close() error {
	if c.done.CompareAndSwap(false, true) {
		c.open.Add(-1)
	}
	return c.Conn.Close()
}

func TestSparesServeBurstsOnly(t *testing.T) {
	var dials, open atomic.Int32
	const cost = 60 * time.Millisecond
	p := &warmPool{slots: map[warmKey]*warmSlot{}, dial: func(ctx context.Context, _ xnet.Destination, _ *internet.MemoryStreamConfig) (stat.Connection, error) {
		time.Sleep(cost)
		dials.Add(1)
		open.Add(1)
		c, _ := net.Pipe()
		return &countedConn{Conn: c, open: &open}, nil
	}}
	ss := &internet.MemoryStreamConfig{}
	dest := xnet.TCPDestination(xnet.LocalHostIP, 443)
	ctx := context.Background()
	get := func(ctx context.Context) time.Duration {
		start := time.Now()
		c, err := p.Dial(ctx, dest, ss)
		if err != nil {
			t.Fatal(err)
		}
		_ = c.Close()
		return time.Since(start)
	}

	get(ctx)
	time.Sleep(2 * cost)
	if dials.Load() != 1 {
		t.Fatalf("a lone connection opened %d", dials.Load())
	}
	get(ctx) // the burst starts here
	time.Sleep(2 * cost)
	for i := range 5 {
		if d := get(ctx); d > cost/2 {
			t.Fatalf("connection %d of the burst waited %v", i, d)
		}
		time.Sleep(2 * cost)
	}
	if d := get(engine.Cold(ctx)); d < cost {
		t.Fatalf("a measurement took a spare: %v", d)
	}
	if open.Load() == 0 || open.Load() > warmMax {
		t.Fatalf("%d spares", open.Load())
	}
	p.clear()
	if open.Load() != 0 {
		t.Fatalf("%d spares after a network change", open.Load())
	}
	get(ctx)
	time.Sleep(warmLife + 3*cost)
	if open.Load() != 0 {
		t.Fatalf("%d spares left after the burst", open.Load())
	}
}

func TestRealEngineUsesThePool(t *testing.T) {
	if warm.dial == nil || transportDialers["tcp"] == nil {
		t.Fatal("the pool is not in place")
	}
}
