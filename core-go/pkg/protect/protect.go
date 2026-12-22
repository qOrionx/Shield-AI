package protect

import (
	"context"
	"net"
	"sync"
	"syscall"
	"time"

	"avtoshield-core/pkg/protocol"
)

// Hooks holds platform callbacks registered by Android (VpnService.protect + UID resolution).
// On desktop/unit-tests they remain nil and safely no-op.
var (
	mu            sync.RWMutex
	protectFn     func(fd int) bool
	resolveAppFn  func(proto int, srcIP string, srcPort int, dstIP string, dstPort int) string
	routeFn       func(pkg, domain, dstIP string, dstPort int, proto string) protocol.RouteDecision
	telemetrySink func(jsonEvent string)
)

// SetProtect installs the Android VpnService.protect(fd) hook.
func SetProtect(fn func(fd int) bool) {
	mu.Lock()
	protectFn = fn
	mu.Unlock()
}

// SetResolveApp installs the Android ConnectivityManager.getConnectionOwnerUid resolver.
func SetResolveApp(fn func(proto int, srcIP string, srcPort int, dstIP string, dstPort int) string) {
	mu.Lock()
	resolveAppFn = fn
	mu.Unlock()
}

// SetRouteFunc installs the Brain route decision callback.
func SetRouteFunc(fn func(pkg, domain, dstIP string, dstPort int, proto string) protocol.RouteDecision) {
	mu.Lock()
	routeFn = fn
	mu.Unlock()
}

// SetTelemetrySink installs the callback that receives JSON telemetry batches.
func SetTelemetrySink(fn func(jsonEvent string)) {
	mu.Lock()
	telemetrySink = fn
	mu.Unlock()
}

// ProtectFd calls VpnService.protect(fd) if registered.
func ProtectFd(fd int) bool {
	mu.RLock()
	fn := protectFn
	mu.RUnlock()
	if fn == nil {
		return true
	}
	return fn(fd)
}

// ResolveApp returns the Android package name owning the socket, or "" if unknown.
func ResolveApp(proto int, srcIP string, srcPort int, dstIP string, dstPort int) string {
	mu.RLock()
	fn := resolveAppFn
	mu.RUnlock()
	if fn == nil {
		return ""
	}
	return fn(proto, srcIP, srcPort, dstIP, dstPort)
}

// SelectRoute asks the Brain how to forward a connection.
func SelectRoute(pkg, domain, dstIP string, dstPort int, proto string) protocol.RouteDecision {
	mu.RLock()
	fn := routeFn
	mu.RUnlock()
	if fn == nil {
		return protocol.RouteDecision{Kind: protocol.RouteBlock}
	}
	return fn(pkg, domain, dstIP, dstPort, proto)
}

// EmitTelemetry sends a serialized JSON telemetry batch to Kotlin.
func EmitTelemetry(jsonEvent string) {
	mu.RLock()
	fn := telemetrySink
	mu.RUnlock()
	if fn != nil {
		fn(jsonEvent)
	}
}

// DialerControl is compatible with net.Dialer.Control and xray-core's RegisterDialerController.
func DialerControl(network, address string, c syscall.RawConn) error {
	var ok = true
	err := c.Control(func(fd uintptr) {
		ok = ProtectFd(int(fd))
	})
	if err != nil {
		return err
	}
	if !ok {
		return syscall.EPERM
	}
	return nil
}

// NewProtectedDialer creates a net.Dialer whose sockets bypass the Android TUN.
func NewProtectedDialer(timeout time.Duration) *net.Dialer {
	return &net.Dialer{
		Timeout:   timeout,
		KeepAlive: 30 * time.Second,
		Control:   DialerControl,
	}
}

// DialProtected opens a protected TCP or UDP connection bypassing TUN.
func DialProtected(ctx context.Context, network, addr string, timeout time.Duration) (net.Conn, error) {
	return NewProtectedDialer(timeout).DialContext(ctx, network, addr)
}

// ListenProtectedUDP opens a protected unconnected UDP socket for direct forwarding / DNS.
func ListenProtectedUDP() (net.PacketConn, error) {
	lc := net.ListenConfig{
		Control: DialerControl,
	}
	return lc.ListenPacket(context.Background(), "udp", ":0")
}
