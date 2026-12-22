package tun

import (
	"context"
	"encoding/binary"
	"net"
	"net/netip"
	"strings"
	"time"

	"avtoshield-core/pkg/protect"
	"avtoshield-core/pkg/protocol"
)

var (
	directHedge = 2500 * time.Millisecond // a site silent for that long is asked through a server too
	directDead  = 10 * time.Minute        // then it goes through a server at once
)

// directOK tells that the site is not known to be unreachable without a server.
func (st *Stack) directOK(host string) bool {
	v, ok := st.deadDirect.Load(host)
	if !ok {
		return true
	}
	if time.Now().Before(v.(time.Time)) {
		return false
	}
	st.deadDirect.Delete(host)
	return true
}

// directAddr replaces an IPv6 address on a network without IPv6. Such addresses stay in the memory of the system
// and of applications after a change of network.
func (st *Stack) directAddr(dstAddr, dstIP, domain string, cfg Config) string {
	ip, err := netip.ParseAddr(dstIP)
	if err != nil || cfg.HasIPv6 || domain == "" || ip.Is4() || ip.Unmap().Is4() {
		return dstAddr
	}
	if v4 := st.lookupA(domain); v4 != "" {
		_, port, _ := net.SplitHostPort(dstAddr)
		return net.JoinHostPort(v4, port)
	}
	return dstAddr
}

func (st *Stack) lookupA(domain string) string {
	q := []byte{0x5a, 0x17, 1, 0, 0, 1, 0, 0, 0, 0, 0, 0}
	for _, label := range strings.Split(strings.TrimSuffix(domain, "."), ".") {
		if label == "" || len(label) > 63 {
			return ""
		}
		q = append(append(q, byte(len(label))), label...)
	}
	q = append(q, 0, 0, 1, 0, 1)
	return firstA(st.resolveDNS(q))
}

func firstA(resp []byte) string {
	if len(resp) < 12 {
		return ""
	}
	pos := 12
	for range binary.BigEndian.Uint16(resp[4:]) {
		if pos = skipDNSName(resp, pos); pos < 0 {
			return ""
		}
		pos += 4
	}
	for range binary.BigEndian.Uint16(resp[6:]) {
		if pos = skipDNSName(resp, pos); pos < 0 || pos+10 > len(resp) {
			return ""
		}
		typ, size := binary.BigEndian.Uint16(resp[pos:]), int(binary.BigEndian.Uint16(resp[pos+8:]))
		pos += 10
		if pos+size > len(resp) {
			return ""
		}
		if typ == 1 && size == 4 {
			return netip.AddrFrom4([4]byte(resp[pos : pos+4])).String()
		}
		pos += size
	}
	return ""
}

// openDirect sends the request without a server and, when the site is silent or refuses, repeats it through one.
// Only a complete ClientHello is repeated: the site has not acted on it yet, so the application sees one
// connection. The key of the result is empty when the direct way has won.
func (st *Stack) openDirect(addr, host, target string, initial []byte, keys []string) (*opened, error) {
	type result struct {
		o   *opened
		err error
	}
	ask := func(ctx context.Context, cancel context.CancelFunc) (*opened, error) {
		conn, err := protect.DialProtected(ctx, "tcp", addr, 8*time.Second)
		if err != nil {
			return nil, err
		}
		stop := context.AfterFunc(ctx, func() { conn.Close() })
		buf := make([]byte, 16*1024)
		n := 0
		if _, err = conn.Write(initial); err == nil {
			n, err = conn.Read(buf)
		}
		if n == 0 || !stop() {
			conn.Close()
			if err == nil {
				err = context.Canceled
			}
			return nil, err
		}
		return &opened{conn: conn, cancel: cancel, first: buf[:n]}, nil
	}

	var direct, server chan result
	var directErr, serverErr error
	dctx, dcancel := context.WithTimeout(st.ctx, 12*time.Second)
	askServer := func() {
		server = make(chan result, 1)
		go func(ch chan result) {
			o, err := st.openRaced(keys, target, initial)
			ch <- result{o, err}
		}(server)
	}
	if st.directOK(host) {
		direct = make(chan result, 1)
		go func() {
			o, err := ask(dctx, func() {})
			direct <- result{o, err}
		}()
	} else {
		askServer()
	}
	hedge := time.NewTimer(directHedge)
	defer hedge.Stop()
	for direct != nil || server != nil {
		select {
		case r := <-direct:
			direct = nil
			if r.err == nil {
				if server != nil {
					go func(ch chan result) {
						if s := <-ch; s.o != nil {
							s.o.conn.Close()
							s.o.cancel()
						}
					}(server)
				}
				r.o.cancel = dcancel
				return r.o, nil
			}
			directErr = r.err
			if server == nil && serverErr == nil {
				askServer()
			}
		case r := <-server:
			server = nil
			if r.err == nil {
				dcancel() // also closes the direct connection that is still waiting
				if direct != nil {
					go func(ch chan result) {
						if d := <-ch; d.o != nil {
							d.o.conn.Close()
						}
					}(direct)
				}
				st.deadDirect.Store(host, time.Now().Add(directDead))
				return r.o, nil
			}
			serverErr = r.err
			if direct == nil && directErr == nil {
				// Servers are silent as well: the direct way may have come back.
				st.deadDirect.Delete(host)
				direct = make(chan result, 1)
				go func() {
					o, err := ask(dctx, func() {})
					direct <- result{o, err}
				}()
			}
		case <-hedge.C:
			if server == nil && serverErr == nil {
				askServer()
			}
		}
	}
	dcancel()
	if directErr == nil {
		directErr = serverErr
	}
	return nil, directErr
}

// mayHedgeDirect: a rule of the user "only direct" and local networks are never sent through a server.
func (st *Stack) mayHedgeDirect(route protocol.RouteDecision, cfg Config, initial []byte) []string {
	if route.Pinned || len(cfg.GuestKeys) > 0 || st.eng == nil || !completeClientHello(initial) {
		return nil
	}
	_, key := st.snapshotConfig()
	if key == "" || key == "direct" || key == "block" {
		return nil
	}
	return st.candidates(key, false)
}
