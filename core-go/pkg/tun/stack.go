package tun

import (
	"context"
	"encoding/binary"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"os"
	"slices"
	"strings"
	"sync"
	"sync/atomic"
	"syscall"
	"time"

	"avtoshield-core/pkg/dpi"
	"avtoshield-core/pkg/engine"
	"avtoshield-core/pkg/protect"
	"avtoshield-core/pkg/protocol"
	"avtoshield-core/pkg/sniff"

	"github.com/sagernet/gvisor/pkg/buffer"
	"github.com/sagernet/gvisor/pkg/tcpip"
	"github.com/sagernet/gvisor/pkg/tcpip/adapters/gonet"
	"github.com/sagernet/gvisor/pkg/tcpip/header"
	"github.com/sagernet/gvisor/pkg/tcpip/link/channel"
	"github.com/sagernet/gvisor/pkg/tcpip/network/ipv4"
	"github.com/sagernet/gvisor/pkg/tcpip/network/ipv6"
	"github.com/sagernet/gvisor/pkg/tcpip/stack"
	"github.com/sagernet/gvisor/pkg/tcpip/transport/tcp"
	"github.com/sagernet/gvisor/pkg/tcpip/transport/udp"
	"github.com/sagernet/gvisor/pkg/waiter"
	"golang.org/x/sys/unix"
)

// Config configures the TUN netstack router.
type Config struct {
	TunFD       int
	MTU         uint32
	LocalDNS    string // e.g. carrier/Wi-Fi DNS "192.168.1.1" or "77.88.8.8"
	RemoteDNS   string // e.g. "1.1.1.1:53" sent via active VPN/WL tunnel
	NetworkID   string
	NetworkMode protocol.NetworkMode
	HasIPv6     bool
	SplitDNS    bool
	DefaultKey  string
	StandbyKeys []string // verified spare servers, best first
	OwnHosts    []string // subscription sites: they must be found even when every server is silent
	GuestKeys   []string
	RootMode    bool // the interface was made by the root helper, Android itself knows nothing about it
}

// Stack wraps a gVisor netstack connected to the Android VpnService TUN fd.
type Stack struct {
	mu             sync.RWMutex
	cfg            Config
	tunFile        *os.File
	ipStack        *stack.Stack
	linkEP         *channel.Endpoint
	eng            engine.ProxyEngine
	dpiStore       *dpi.StrategyStore
	ctx            context.Context
	cancel         context.CancelFunc
	ipDomains      sync.Map // string(ip) -> string(domain)
	deadDirect     sync.Map // string(host) -> time.Time until which the site is reached through a server
	defaultVpn     string   // fallback VPN server key for foreign DNS during whitelist mode
	telemetryCh    chan protocol.TelemetryEvent
	wg             sync.WaitGroup
	sent, received atomic.Uint64
	guestFailures  int
	standby        []string
	paths          paths
	flows          sync.Map // *flow -> struct{}
	quicRefused    sync.Map // "src:port>dst" -> time.Time
	quicCount      atomic.Int32
	domainCount    atomic.Int32
	dns            *dnsCache
	dnsMu          sync.Mutex
	dnsSessions    map[string]*dnsSession
	tunRaw         int
	ioWG           sync.WaitGroup
}

// NewStack builds and starts a TUN gVisor netstack router bound to cfg.TunFD.
func NewStack(cfg Config, eng engine.ProxyEngine, dpiStore *dpi.StrategyStore) (*Stack, error) {
	if cfg.TunFD < 0 {
		return nil, fmt.Errorf("invalid tun fd: %d", cfg.TunFD)
	}
	if cfg.MTU == 0 {
		cfg.MTU = 1500
	}
	if cfg.LocalDNS == "" {
		cfg.LocalDNS = "77.88.8.8"
	}
	if cfg.RemoteDNS == "" {
		cfg.RemoteDNS = "1.1.1.1"
	}
	if cfg.NetworkMode == "" {
		cfg.NetworkMode = protocol.ModeNormal
	}

	dupFD, err := syscall.Dup(cfg.TunFD)
	if err != nil {
		return nil, fmt.Errorf("dup tun fd: %w", err)
	}
	if err := syscall.SetNonblock(dupFD, true); err != nil {
		_ = syscall.Close(dupFD)
		return nil, fmt.Errorf("set nonblock: %w", err)
	}
	tunFile := os.NewFile(uintptr(dupFD), "avtoshield-tun")

	s := stack.New(stack.Options{
		NetworkProtocols:   []stack.NetworkProtocolFactory{ipv4.NewProtocol, ipv6.NewProtocol},
		TransportProtocols: []stack.TransportProtocolFactory{tcp.NewProtocol, udp.NewProtocol},
	})

	linkEP := channel.New(512, cfg.MTU, "")
	// Packets come from the local kernel, nothing could have damaged them on the way.
	linkEP.LinkEPCapabilities = stack.CapabilityRXChecksumOffload
	sack := tcpip.TCPSACKEnabled(true)
	s.SetTransportProtocolOption(tcp.ProtocolNumber, &sack)
	if err := s.CreateNIC(1, linkEP); err != nil {
		_ = tunFile.Close()
		s.Close()
		return nil, fmt.Errorf("create NIC: %v", err)
	}
	_ = s.SetPromiscuousMode(1, true)
	_ = s.SetSpoofing(1, true)

	// Catch-all routes so gVisor accepts packets destined for any IP.
	s.SetRouteTable([]tcpip.Route{
		{Destination: header.IPv4EmptySubnet, NIC: 1},
		{Destination: header.IPv6EmptySubnet, NIC: 1},
	})

	ctx, cancel := context.WithCancel(context.Background())
	st := &Stack{
		cfg: cfg, defaultVpn: cfg.DefaultKey,
		tunFile:     tunFile,
		ipStack:     s,
		linkEP:      linkEP,
		eng:         eng,
		dpiStore:    dpiStore,
		ctx:         ctx,
		cancel:      cancel,
		telemetryCh: make(chan protocol.TelemetryEvent, 512),
		standby:     cfg.StandbyKeys,
		paths:       paths{m: map[string]*pathState{}},
		dns:         newDNSCache(),
		dnsSessions: map[string]*dnsSession{},
		tunRaw:      dupFD,
	}

	tcpFwd := tcp.NewForwarder(s, 0, 1024, st.handleTCP)
	s.SetTransportProtocolHandler(tcp.ProtocolNumber, tcpFwd.HandlePacket)

	udpFwd := udp.NewForwarder(s, st.handleUDP)
	s.SetTransportProtocolHandler(udp.ProtocolNumber, udpFwd.HandlePacket)

	st.wg.Add(2)
	st.ioWG.Add(1)
	go st.readLoop()
	go st.writeLoop()
	go st.telemetryLoop()
	return st, nil
}

// UpdateConfig dynamically updates mode, DNS servers, network ID, IPv6 capability, or default WL/remote-DNS VPN key.
// SetOwnHosts replaces the list of names that are always looked up directly.
func (st *Stack) SetOwnHosts(hosts []string) {
	st.mu.Lock()
	st.cfg.OwnHosts = hosts
	st.mu.Unlock()
}

// OwnResolver looks names up for the core itself. Without the Android VPN the system resolver would bring our own
// questions back into the tunnel, and the address of a server would be asked through that very server.
func (st *Stack) OwnResolver() *net.Resolver {
	return &net.Resolver{PreferGo: true, Dial: func(ctx context.Context, network, _ string) (net.Conn, error) {
		cfg, _ := st.snapshotConfig()
		return protect.DialProtected(ctx, network, net.JoinHostPort(cfg.LocalDNS, "53"), 3*time.Second)
	}}
}

func (st *Stack) UpdateConfig(mode protocol.NetworkMode, networkID, localDNS, remoteDNS, defaultVpnKey string, hasIPv6 *bool, split bool, standby, dropped []string) {
	st.mu.Lock()
	netChanged := networkID != "" && st.cfg.NetworkID != networkID
	st.standby = standby
	if mode != "" {
		st.cfg.NetworkMode = mode
	}
	if netChanged {
		st.ipDomains.Clear()
		st.deadDirect.Clear()
		st.domainCount.Store(0)
		st.cfg.NetworkID = networkID
	}
	if localDNS != "" {
		st.cfg.LocalDNS = localDNS
	}
	if remoteDNS != "" {
		st.cfg.RemoteDNS = remoteDNS
	}
	if hasIPv6 != nil {
		st.cfg.HasIPv6 = *hasIPv6
	}
	st.cfg.SplitDNS = split
	st.defaultVpn = defaultVpnKey
	st.mu.Unlock()
	if netChanged {
		// Sockets of the previous network are dead, but nobody will tell the applications.
		st.dns.clear()
		st.paths.clear()
		if e, ok := st.eng.(interface{ DropSpares() }); ok {
			e.DropSpares()
		}
		st.closeDNSSessions()
		st.dropFlows(func(string) bool { return true })
	} else if len(dropped) > 0 {
		st.dropFlows(func(key string) bool { return key != "" && slices.Contains(dropped, key) })
	}
}

func (st *Stack) snapshotConfig() (Config, string) {
	st.mu.RLock()
	defer st.mu.RUnlock()
	return st.cfg, st.defaultVpn
}

// Close shuts down the TUN stack and goroutines cleanly.
func (st *Stack) Close() error {
	st.cancel()
	st.closeDNSSessions()
	st.ioWG.Wait() // the writer uses the raw descriptor
	st.linkEP.Close()
	st.ipStack.Close()
	err := st.tunFile.Close()
	st.wg.Wait()
	return err
}

func (st *Stack) Traffic() map[string]uint64 {
	return map[string]uint64{"tx": st.sent.Load(), "rx": st.received.Load()}
}

func (st *Stack) readLoop() {
	defer st.wg.Done()
	buf := make([]byte, st.cfg.MTU+64)
	for {
		n, err := st.tunFile.Read(buf)
		if err != nil {
			if st.ctx.Err() != nil {
				return
			}
			// EAGAIN/EINTR on non-blocking fd are transient.
			if err == io.EOF {
				return
			}
			time.Sleep(5 * time.Millisecond)
			continue
		}
		if n < 20 {
			continue
		}
		st.sent.Add(uint64(n))
		var proto tcpip.NetworkProtocolNumber
		switch buf[0] >> 4 {
		case 4:
			proto = header.IPv4ProtocolNumber
		case 6:
			proto = header.IPv6ProtocolNumber
		default:
			continue
		}
		pkt := stack.NewPacketBuffer(stack.PacketBufferOptions{
			Payload: buffer.MakeWithData(buf[:n]),
		})
		st.linkEP.InjectInbound(proto, pkt)
		pkt.DecRef()
	}
}

func (st *Stack) writeLoop() {
	defer st.ioWG.Done()
	for {
		pkt := st.linkEP.ReadContext(st.ctx)
		if pkt == nil {
			return
		}
		n := writePacket(st.tunRaw, pkt.AsSlices())
		st.received.Add(uint64(n))
		pkt.DecRef()
	}
}

func (st *Stack) telemetryLoop() {
	defer st.wg.Done()
	// The timer runs only while something is waiting to be sent: an idle phone must not be woken up.
	timer := time.NewTimer(time.Hour)
	timer.Stop()
	defer timer.Stop()
	batch := make([]protocol.TelemetryEvent, 0, 32)
	urgent := false
	flush := func() {
		timer.Stop()
		urgent = false
		if len(batch) == 0 {
			return
		}
		if b, err := json.Marshal(batch); err == nil {
			protect.EmitTelemetry(string(b))
		}
		batch = batch[:0]
	}
	for {
		select {
		case <-st.ctx.Done():
			flush()
			return
		case ev := <-st.telemetryCh:
			batch = append(batch, ev)
			switch bad := ev.Outcome != "ok"; {
			case len(batch) >= 64:
				flush()
			case bad && !urgent:
				urgent = true
				timer.Reset(150 * time.Millisecond)
			case len(batch) == 1:
				timer.Reset(3 * time.Second)
			}
		case <-timer.C:
			flush()
		}
	}
}

func (st *Stack) emit(ev protocol.TelemetryEvent) {
	if len(st.cfg.GuestKeys) > 0 {
		st.mu.Lock()
		defer st.mu.Unlock()
		if ev.Route != "VPN:"+st.defaultVpn {
			return
		}
		if ev.Outcome == "ok" && ev.RxBytes > 0 {
			st.guestFailures = 0
			return
		}
		if ev.Outcome == "connect_fail" || ev.Outcome == "timeout" || (ev.Outcome == "blackhole" && ev.Proto == "tcp") {
			st.guestFailures++
			if st.guestFailures >= 3 {
				keys := st.cfg.GuestKeys
				for i, key := range keys {
					if key == st.defaultVpn {
						st.defaultVpn = keys[(i+1)%len(keys)]
						break
					}
				}
				st.guestFailures = 0
			}
		}
		return
	}
	if ev.Timestamp == 0 {
		ev.Timestamp = time.Now().UnixMilli()
	}
	select {
	case st.telemetryCh <- ev:
	default:
	}
}

func (st *Stack) lookupIPDomain(ip string) string {
	if v, ok := st.ipDomains.Load(ip); ok {
		return v.(string)
	}
	return ""
}

func (st *Stack) rememberDomain(ip, domain string) {
	if old, known := st.ipDomains.Swap(ip, domain); !known {
		if st.domainCount.Add(1) > 8192 {
			st.domainCount.Store(0)
			st.ipDomains.Clear()
		}
	} else if old == domain {
		return
	}
}

func (st *Stack) recordDNSAnswer(msg []byte) {
	dom, ips := sniff.ExtractDNSAnswerIPs(msg)
	if dom == "" {
		return
	}
	for _, ip := range ips {
		st.rememberDomain(ip, dom)
	}
}

// Address given to applications as their DNS server (see AvtoShieldVpnService).
var tunDNS = tcpip.AddrFrom4([4]byte{10, 111, 0, 2})

func (st *Stack) handleTCP(r *tcp.ForwarderRequest) {
	id := r.ID()
	if id.LocalPort == 853 && id.LocalAddress == tunDNS {
		r.Complete(true) // there is no DNS over TLS here: say so at once
		return
	}
	var wq waiter.Queue
	ep, err := r.CreateEndpoint(&wq)
	if err != nil {
		r.Complete(true)
		return
	}
	r.Complete(false)
	clientConn := gonet.NewTCPConn(&wq, ep)
	go st.serveTCP(clientConn, id)
}

// dialVPN invokes xray-core Dial with a session-scoped context (no 10s/45s hard kill)
// because xray-core ties the entire proxied stream lifetime to the context passed into core.Dial.
func (st *Stack) dialVPN(serverKey, network, target string, dialTimeout time.Duration) (net.Conn, context.CancelFunc, error) {
	sessCtx, sessCancel := context.WithCancel(st.ctx)
	type dialRes struct {
		conn net.Conn
		err  error
	}
	ch := make(chan dialRes, 1)
	go func() {
		c, e := st.eng.Dial(sessCtx, serverKey, network, target)
		ch <- dialRes{c, e}
	}()
	timer := time.NewTimer(dialTimeout)
	defer timer.Stop()
	select {
	case res := <-ch:
		if res.err != nil {
			sessCancel()
			return nil, nil, res.err
		}
		return res.conn, sessCancel, nil
	case <-timer.C:
		sessCancel()
		go func() {
			if res := <-ch; res.conn != nil {
				_ = res.conn.Close()
			}
		}()
		return nil, nil, fmt.Errorf("vpn dial timeout after %s", dialTimeout)
	case <-st.ctx.Done():
		sessCancel()
		go func() {
			if res := <-ch; res.conn != nil {
				_ = res.conn.Close()
			}
		}()
		return nil, nil, st.ctx.Err()
	}
}

func (st *Stack) owner(proto int, src string, sp int, dst string, dp int) string {
	if len(st.cfg.GuestKeys) > 0 {
		return "guest"
	}
	return protect.ResolveApp(proto, src, sp, dst, dp)
}
func (st *Stack) selectRoute(pkg, domain, dst string, port int, proto string) protocol.RouteDecision {
	if len(st.cfg.GuestKeys) == 0 {
		return protect.SelectRoute(pkg, domain, dst, port, proto)
	}
	_, key := st.snapshotConfig()
	if key == "" || key == "direct" || key == "block" {
		return protocol.RouteDecision{Kind: protocol.RouteBlock}
	}
	return protocol.RouteDecision{Kind: protocol.RouteVpn, ServerKey: key}
}

func (st *Stack) serveTCP(clientConn net.Conn, id stack.TransportEndpointID) {
	defer clientConn.Close()
	if id.LocalPort == 53 && (id.LocalAddress == tunDNS || st.cfg.RootMode) {
		st.serveDNSOverTCP(clientConn)
		return
	}
	srcIP := id.RemoteAddress.String()
	srcPort := int(id.RemotePort)
	dstIP := id.LocalAddress.String()
	dstPort := int(id.LocalPort)
	dstAddr := net.JoinHostPort(dstIP, fmt.Sprintf("%d", dstPort))

	// Resolve owning Android package via ConnectivityManager.getConnectionOwnerUid.
	pkg := st.owner(6, srcIP, srcPort, dstIP, dstPort)

	// Peek initial payload. BoringSSL/curl/Chrome often write the 5-byte TLS record header
	// separately before the handshake body, so reassemble the full TLS record before SNI parsing & desync.
	var initial []byte
	_ = clientConn.SetReadDeadline(time.Now().Add(1500 * time.Millisecond))
	peekBuf := make([]byte, 2048)
	n, _ := clientConn.Read(peekBuf)
	if n > 0 {
		initial = append(initial, peekBuf[:n]...)
		if initial[0] == 0x16 {
			_ = clientConn.SetReadDeadline(time.Now().Add(300 * time.Millisecond))
			for len(initial) < 5 {
				m, err := clientConn.Read(peekBuf)
				if m > 0 {
					initial = append(initial, peekBuf[:m]...)
				}
				if err != nil {
					break
				}
			}
			if len(initial) >= 5 && initial[1] == 0x03 {
				needed := 5 + int(binary.BigEndian.Uint16(initial[3:5]))
				if needed > 4096 {
					needed = 4096
				}
				for len(initial) < needed {
					m, err := clientConn.Read(peekBuf)
					if m > 0 {
						initial = append(initial, peekBuf[:m]...)
					}
					if err != nil {
						break
					}
				}
			}
		}
	}
	_ = clientConn.SetReadDeadline(time.Time{})

	domain := ""
	if info, ok := sniff.ParseTLSClientHello(initial); ok {
		domain = info.ServerName
		st.rememberDomain(dstIP, domain)
	} else if host, ok := sniff.ParseHTTPHost(initial); ok {
		domain = host
		st.rememberDomain(dstIP, domain)
	} else {
		domain = st.lookupIPDomain(dstIP)
	}

	route := st.selectRoute(pkg, domain, dstIP, dstPort, "tcp")
	kind, serverKey, dpiStrategy := route.Kind, route.ServerKey, route.DpiStrategy
	cfg, _ := st.snapshotConfig()

	// Safety invariant: during WHITELIST mode, never use DPI_BYPASS.
	if cfg.NetworkMode == protocol.ModeWhitelist && kind == protocol.RouteDpiBypass {
		if serverKey != "" {
			kind = protocol.RouteVpn
		} else {
			kind = protocol.RouteDirect
		}
	}

	routeLabel := string(kind)
	if kind == protocol.RouteVpn && serverKey != "" {
		routeLabel = "VPN:" + serverKey
	}

	if kind == protocol.RouteBlock {
		return
	}

	start := time.Now()
	var remote net.Conn
	var vpnCancel context.CancelFunc
	var dialErr error
	var first []byte // beginning of the answer, already read while choosing a server
	target := dstAddr
	if domain != "" && len(cfg.GuestKeys) == 0 {
		// Pass domain name to Xray/VPN so remote server resolves cleanly without local DNS leak.
		target = net.JoinHostPort(domain, fmt.Sprintf("%d", dstPort))
	}

	switch kind {
	case protocol.RouteVpn:
		if st.eng == nil || serverKey == "" {
			dialErr = fmt.Errorf("no vpn server selected")
		} else {
			keys := st.candidates(serverKey, route.Pinned)
			if completeClientHello(initial) {
				var o *opened
				if o, dialErr = st.openRaced(keys, target, initial); dialErr == nil {
					remote, vpnCancel, first, serverKey = o.conn, o.cancel, o.first, o.key
				}
			} else {
				serverKey = keys[0]
				remote, vpnCancel, dialErr = st.dialVPN(serverKey, "tcp", target, 10*time.Second)
			}
			routeLabel = "VPN:" + serverKey
		}
	case protocol.RouteDpiBypass:
		stratName := dpiStrategy
		if stratName == "" && st.dpiStore != nil && domain != "" {
			if s, ok := st.dpiStore.Get(cfg.NetworkID, domain); ok {
				stratName = s
			}
		}
		if stratName == "" {
			stratName = "oob-midsld"
		}
		dpiStrategy = stratName
		dialCtx, cancel := context.WithTimeout(st.ctx, 8*time.Second)
		remote, dialErr = dpi.DialWithStrategy(dialCtx, dstAddr, stratName, 8*time.Second)
		cancel()
	default:
		if kind != protocol.RouteDirect {
			return
		}
		addr := st.directAddr(dstAddr, dstIP, domain, cfg)
		if keys := st.mayHedgeDirect(route, cfg, initial); keys != nil {
			host := domain
			if host == "" {
				host = dstIP
			}
			var o *opened
			if o, dialErr = st.openDirect(addr, host, target, initial, keys); dialErr == nil {
				remote, vpnCancel, first = o.conn, o.cancel, o.first
				if o.key != "" {
					kind, serverKey, routeLabel = protocol.RouteVpn, o.key, "VPN:"+o.key
				}
			}
			break
		}
		dialCtx, cancel := context.WithTimeout(st.ctx, 8*time.Second)
		remote, dialErr = protect.DialProtected(dialCtx, "tcp", addr, 8*time.Second)
		cancel()
	}

	lat := time.Since(start).Milliseconds()
	if dialErr != nil {
		if vpnCancel != nil {
			vpnCancel()
		}
		outcome := "connect_fail"
		if strings.Contains(strings.ToLower(dialErr.Error()), "timeout") {
			outcome = "timeout"
		} else if strings.Contains(strings.ToLower(dialErr.Error()), "reset") {
			outcome = "rst"
		}
		st.emit(protocol.TelemetryEvent{
			Package: pkg, Domain: domain, DstIP: dstIP, DstPort: dstPort,
			Proto: "tcp", Route: routeLabel, Strategy: dpiStrategy,
			Outcome: outcome, LatencyMs: lat, Error: dialErr.Error(),
		})
		return
	}
	if vpnCancel != nil {
		defer vpnCancel()
	}
	defer remote.Close()
	flowKey := ""
	if kind == protocol.RouteVpn {
		flowKey = serverKey
	}
	closeBoth := func() { remote.Close(); clientConn.Close() }
	defer st.track(&flow{key: flowKey, close: closeBoth})()
	stopClose := context.AfterFunc(st.ctx, closeBoth)
	defer stopClose()

	var txBytes, rxBytes atomic.Int64
	if len(first) > 0 {
		// The request has already been sent and answered.
		txBytes.Add(int64(len(initial)))
		w, err := clientConn.Write(first)
		rxBytes.Add(int64(w))
		if err != nil {
			return
		}
	} else if len(initial) > 0 {
		w, err := remote.Write(initial)
		txBytes.Add(int64(w))
		if err != nil {
			st.emit(protocol.TelemetryEvent{
				Package: pkg, Domain: domain, DstIP: dstIP, DstPort: dstPort,
				Proto: "tcp", Route: routeLabel, Strategy: dpiStrategy,
				Outcome: "rst", TxBytes: txBytes.Load(), LatencyMs: lat, Error: err.Error(),
			})
			return
		}
	}
	first = nil
	if flowKey != "" && rxBytes.Load() == 0 && len(initial) > 0 {
		// Protocols that cannot be safely repeated still tell us that the server is silent.
		stall := time.AfterFunc(stallAfter, func() {
			if rxBytes.Load() == 0 {
				st.noteFail(flowKey, "tcp")
			} else {
				st.noteOK(flowKey, 0)
			}
		})
		defer stall.Stop()
	}

	// Bidirectional pump with live byte counting (tx > 0 && rx == 0 means a blackhole).
	// When clientConn finishes, bound the remote read so we don't leak goroutines on silently dropped flows.
	// The engine ignores deadlines, so tunnelled flows are ended by cancelling them.
	beat := st.pulseOf(flowKey)
	remoteDone := make(chan struct{})
	var wg sync.WaitGroup
	wg.Add(2)
	go func() {
		defer wg.Done()
		pump(remote, clientConn, &txBytes, beat.sent)
		if cw, ok := remote.(interface{ CloseWrite() error }); ok {
			_ = cw.CloseWrite()
		}
		for {
			before := rxBytes.Load()
			wait := 5 * time.Second
			if before == 0 {
				wait = 3 * time.Second
			}
			t := time.NewTimer(wait)
			select {
			case <-remoteDone:
				t.Stop()
				return
			case <-t.C:
			}
			if rxBytes.Load() == before {
				remote.Close()
				if vpnCancel != nil {
					vpnCancel()
				}
				return
			}
		}
	}()
	go func() {
		defer wg.Done()
		defer close(remoteDone)
		pump(clientConn, remote, &rxBytes, beat.got)
		if cw, ok := clientConn.(interface{ CloseWrite() error }); ok {
			_ = cw.CloseWrite()
		}
	}()
	wg.Wait()

	finalTx := txBytes.Load()
	finalRx := rxBytes.Load()
	outcome := "ok"
	if finalTx > 0 && finalRx == 0 {
		outcome = "blackhole"
	}
	st.emit(protocol.TelemetryEvent{
		Package: pkg, Domain: domain, DstIP: dstIP, DstPort: dstPort,
		Proto: "tcp", Route: routeLabel, Strategy: dpiStrategy,
		Outcome: outcome, TxBytes: finalTx, RxBytes: finalRx, LatencyMs: lat,
		Error: fmt.Sprintf("init=%d", len(initial)),
	})
}

func (st *Stack) handleUDP(r *udp.ForwarderRequest) bool {
	id := r.ID()
	if id.LocalPort == 443 && st.isQUICRefused(id) {
		return false // answered with "port unreachable", so the application switches to TCP at once
	}
	var wq waiter.Queue
	ep, err := r.CreateEndpoint(&wq)
	if err != nil {
		return false
	}
	clientConn := gonet.NewUDPConn(&wq, ep)
	go st.serveUDP(clientConn, id)
	return true
}

func (st *Stack) serveUDP(clientConn *gonet.UDPConn, id stack.TransportEndpointID) {
	defer clientConn.Close()
	srcIP := id.RemoteAddress.String()
	srcPort := int(id.RemotePort)
	dstIP := id.LocalAddress.String()
	dstPort := int(id.LocalPort)
	dstAddr := net.JoinHostPort(dstIP, fmt.Sprintf("%d", dstPort))

	// Intercept DNS queries (port 53) for smart Split-DNS + IP->domain caching.
	if dstPort == 53 {
		st.serveDNS(clientConn)
		return
	}

	pkg := st.owner(17, srcIP, srcPort, dstIP, dstPort)
	domain := st.lookupIPDomain(dstIP)
	route := st.selectRoute(pkg, domain, dstIP, dstPort, "udp")
	kind, serverKey := route.Kind, route.ServerKey
	cfg, _ := st.snapshotConfig()

	// Suppress QUIC (UDP 443) when requested (e.g. YouTube/ReVanced on DPI or VLESS TCP VPN)
	// so players use reliable TCP HTTP/2 without stalling on seek/resume.
	// QUIC inside a TCP tunnel encrypts and acknowledges everything twice, and VLESS Vision servers refuse it.
	if dstPort == 443 && (route.DropQuic || kind == protocol.RouteVpn ||
		(cfg.NetworkMode == protocol.ModeNormal && kind == protocol.RouteDpiBypass)) {
		st.refuseQUIC(id)
		return
	}
	if kind == protocol.RouteBlock {
		return
	}
	if kind == protocol.RouteDirect && dstPort == 443 && !route.Pinned {
		// The request comes again over TCP, where a dead address or an unreachable site is replaced.
		host := domain
		if host == "" {
			host = dstIP
		}
		if !st.directOK(host) || (!cfg.HasIPv6 && id.LocalAddress.Len() == 16) {
			st.refuseQUIC(id)
			return
		}
	}
	if kind == protocol.RouteDpiBypass {
		// Userspace TCP desync doesn't apply to non-443 UDP: forward DIRECT in normal mode or VPN in WL.
		if cfg.NetworkMode == protocol.ModeWhitelist && serverKey != "" {
			kind = protocol.RouteVpn
		} else {
			kind = protocol.RouteDirect
		}
	}

	routeLabel := string(kind)
	if kind == protocol.RouteVpn && serverKey != "" {
		routeLabel = "VPN:" + serverKey
	}

	var remote net.Conn
	var vpnCancel context.CancelFunc
	var err error
	if kind != protocol.RouteDirect && kind != protocol.RouteVpn {
		return
	}
	if kind == protocol.RouteVpn {
		if st.eng == nil || serverKey == "" {
			return
		}
		serverKey = st.candidates(serverKey, route.Pinned)[0]
		routeLabel = "VPN:" + serverKey
		remote, vpnCancel, err = st.dialVPN(serverKey, "udp", dstAddr, 8*time.Second)
	} else {
		dialCtx, cancel := context.WithTimeout(st.ctx, 6*time.Second)
		remote, err = protect.DialProtected(dialCtx, "udp", dstAddr, 6*time.Second)
		cancel()
	}
	if err != nil {
		if vpnCancel != nil {
			vpnCancel()
		}
		st.emit(protocol.TelemetryEvent{
			Package: pkg, Domain: domain, DstIP: dstIP, DstPort: dstPort,
			Proto: "udp", Route: routeLabel, Outcome: "connect_fail", Error: err.Error(),
		})
		return
	}
	if vpnCancel != nil {
		defer vpnCancel()
	}
	defer remote.Close()
	flowKey := ""
	if kind == protocol.RouteVpn {
		flowKey = serverKey
	}
	closeBoth := func() { remote.Close(); clientConn.Close() }
	defer st.track(&flow{key: flowKey, close: closeBoth})()
	stopClose := context.AfterFunc(st.ctx, closeBoth)
	defer stopClose()

	const idle = 60 * time.Second
	var txBytes, rxBytes, lastSeen atomic.Int64
	lastSeen.Store(time.Now().UnixNano())
	var wg sync.WaitGroup
	wg.Add(2)
	go func() {
		defer wg.Done()
		defer func() {
			remote.Close()
			if vpnCancel != nil {
				vpnCancel()
			}
		}()
		bp := smallPool.Get().(*[]byte)
		defer smallPool.Put(bp)
		for {
			_ = clientConn.SetReadDeadline(time.Now().Add(idle))
			n, err := clientConn.Read(*bp)
			if err != nil {
				var ne net.Error
				if errors.As(err, &ne) && ne.Timeout() && time.Since(time.Unix(0, lastSeen.Load())) < idle {
					continue // the answer side is still alive
				}
				return
			}
			w, err := remote.Write((*bp)[:n])
			txBytes.Add(int64(w))
			lastSeen.Store(time.Now().UnixNano())
			if err != nil {
				return
			}
		}
	}()
	go func() {
		defer wg.Done()
		defer clientConn.Close()
		bp := largePool.Get().(*[]byte)
		defer largePool.Put(bp)
		for {
			n, err := remote.Read(*bp)
			if err != nil {
				return
			}
			w, err := clientConn.Write((*bp)[:n])
			rxBytes.Add(int64(w))
			lastSeen.Store(time.Now().UnixNano())
			if err != nil {
				return
			}
		}
	}()
	wg.Wait()

	finalTx := txBytes.Load()
	finalRx := rxBytes.Load()
	outcome := "ok"
	if finalTx > 0 && finalRx == 0 {
		outcome = "blackhole"
	}
	st.emit(protocol.TelemetryEvent{
		Package: pkg, Domain: domain, DstIP: dstIP, DstPort: dstPort,
		Proto: "udp", Route: routeLabel, Outcome: outcome, TxBytes: finalTx, RxBytes: finalRx,
	})
}

func quicKey(id stack.TransportEndpointID) string {
	return string(id.LocalAddress.AsSlice()) + "|" + string(id.RemoteAddress.AsSlice()) +
		string([]byte{byte(id.RemotePort >> 8), byte(id.RemotePort)})
}

func (st *Stack) refuseQUIC(id stack.TransportEndpointID) {
	if st.quicCount.Add(1) > 2048 {
		st.quicCount.Store(0)
		st.quicRefused.Clear()
	}
	st.quicRefused.Store(quicKey(id), time.Now())
}

func (st *Stack) isQUICRefused(id stack.TransportEndpointID) bool {
	key := quicKey(id)
	at, ok := st.quicRefused.Load(key)
	if ok && time.Since(at.(time.Time)) > time.Minute {
		st.quicRefused.Delete(key)
		return false
	}
	return ok
}

// writePacket sends one packet to the TUN without joining its parts first.
func writePacket(fd int, parts [][]byte) int {
	for {
		n, err := unix.Writev(fd, parts)
		switch err {
		case nil:
			return n
		case unix.EINTR:
		case unix.EAGAIN:
			_, _ = unix.Poll([]unix.PollFd{{Fd: int32(fd), Events: unix.POLLOUT}}, 100)
		default:
			return 0
		}
	}
}

func buildEmptyDNSResponse(query []byte) []byte {
	if len(query) < 12 {
		return nil
	}
	// Walk past the question section (QDCOUNT=1)
	pos := 12
	for pos < len(query) && query[pos] != 0 {
		l := int(query[pos])
		if l&0xC0 != 0 {
			pos += 2
			goto doneName
		}
		pos += 1 + l
	}
	pos++ // terminating zero label
doneName:
	if pos+4 > len(query) {
		return nil
	}
	qEnd := pos + 4
	resp := make([]byte, qEnd)
	copy(resp, query[:qEnd])
	resp[2] = 0x81 // QR=1, RD=1
	resp[3] = 0x80 // RA=1, RCODE=0 (NOERROR)
	resp[6], resp[7] = 0, 0
	resp[8], resp[9] = 0, 0
	resp[10], resp[11] = 0, 0
	return resp
}
