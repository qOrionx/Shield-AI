package tun

import (
	"net"
	"testing"
	"time"

	"avtoshield-core/pkg/protocol"
)

// site answers every connection, or stays silent.
func site(t *testing.T, answer bool) string {
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { ln.Close() })
	go func() {
		for {
			c, err := ln.Accept()
			if err != nil {
				return
			}
			go func() {
				defer c.Close()
				buf := make([]byte, 4096)
				for {
					if _, err := c.Read(buf); err != nil {
						return
					}
					if answer {
						_, _ = c.Write([]byte("direct"))
					}
				}
			}()
		}
	}()
	return ln.Addr().String()
}

func TestUnreachableSiteGoesThroughServer(t *testing.T) {
	old := directHedge
	directHedge = 80 * time.Millisecond
	defer func() { directHedge = old }()
	st, eng := newTestStack(t, map[string]string{"a": "ok"})

	addr := site(t, false)
	o, err := st.openDirect(addr, "bank.ru", "bank.ru:443", []byte("hello"), []string{"a"})
	if err != nil || o.key != "a" {
		t.Fatalf("silent site: %+v, %v", o, err)
	}
	o.cancel()
	start := time.Now()
	o, err = st.openDirect(addr, "bank.ru", "bank.ru:443", []byte("hello"), []string{"a"})
	if err != nil || o.key != "a" || time.Since(start) > 60*time.Millisecond {
		t.Fatalf("known site must not wait again: %+v, %v, %v", o, err, time.Since(start))
	}
	o.cancel()

	was := eng.count("a")
	o, err = st.openDirect(site(t, true), "shop.ru", "shop.ru:443", []byte("hello"), []string{"a"})
	if err != nil || o.key != "" || string(o.first) != "direct" || eng.count("a") != was {
		t.Fatalf("working site must stay direct: %+v, %v", o, err)
	}
	o.conn.Close()
	o.cancel()

	// Nothing listens there: refused at once, no waiting for the hedge.
	ln, _ := net.Listen("tcp", "127.0.0.1:0")
	closed := ln.Addr().String()
	ln.Close()
	if o, err = st.openDirect(closed, "gone.ru", "gone.ru:443", []byte("hello"), []string{"a"}); err != nil || o.key != "a" {
		t.Fatalf("refused site: %+v, %v", o, err)
	}
	o.cancel()

	// The server died later: the direct way is tried again instead of failing.
	eng.set("a", "refuse")
	st.deadDirect.Store("back.ru", time.Now().Add(time.Hour))
	if o, err = st.openDirect(site(t, true), "back.ru", "back.ru:443", []byte("hello"), []string{"a"}); err != nil || o.key != "" {
		t.Fatalf("recovered site: %+v, %v", o, err)
	}
	o.conn.Close()
	o.cancel()
}

func TestDirectRuleOfTheUserIsRespected(t *testing.T) {
	st, _ := newTestStack(t, map[string]string{"a": "ok"})
	if st.mayHedgeDirect(protocol.RouteDecision{Kind: protocol.RouteDirect, Pinned: true}, Config{}, nil) != nil {
		t.Fatal("pinned direct route must never use a server")
	}
}

func TestFirstA(t *testing.T) {
	if got := firstA(dnsReply(dnsQuery(1, "ya.ru"), 60)); net.ParseIP(got) == nil {
		t.Fatalf("no address in the answer: %q", got)
	}
	if firstA([]byte("short")) != "" {
		t.Fatal("garbage accepted")
	}
}
