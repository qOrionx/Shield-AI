package engine

import (
	"context"
	"net"
	"sync"
)

// ProxyEngine abstracts the underlying proxy core (xray-core now; sing-box / hysteria2 pluggable later).
type ProxyEngine interface {
	Name() string
	Start() error
	Stop() error
	// UpsertServer registers or updates a named outbound configuration (raw JSON outbound object).
	UpsertServer(key string, outboundJSON []byte) error
	// RemoveServer removes a server outbound when no longer needed.
	RemoveServer(key string) error
	// HasServer reports whether the given server outbound is currently loaded.
	HasServer(key string) bool
	// LoadedServers returns all loaded server keys.
	LoadedServers() []string
	// Dial opens a TCP or UDP stream through the specified server outbound.
	Dial(ctx context.Context, serverKey, network, addr string) (net.Conn, error)
}

// Factory constructs a ProxyEngine implementation by name.
type Factory func() (ProxyEngine, error)

var (
	regMu     sync.RWMutex
	factories = make(map[string]Factory)
)

// Register registers a ProxyEngine factory (e.g., "xray", later "sing-box", "hysteria2").
func Register(name string, f Factory) {
	regMu.Lock()
	factories[name] = f
	regMu.Unlock()
}

// Create instantiates a registered ProxyEngine by name.
func Create(name string) (ProxyEngine, error) {
	regMu.RLock()
	f, ok := factories[name]
	regMu.RUnlock()
	if !ok {
		return nil, ErrUnknownEngine{Name: name}
	}
	return f()
}

// RegisteredNames lists available engines.
func RegisteredNames() []string {
	regMu.RLock()
	defer regMu.RUnlock()
	out := make([]string, 0, len(factories))
	for k := range factories {
		out = append(out, k)
	}
	return out
}

// ErrUnknownEngine is returned when requesting an unregistered backend.
type ErrUnknownEngine struct {
	Name string
}

func (e ErrUnknownEngine) Error() string {
	return "unknown proxy engine: " + e.Name
}

type coldKey struct{}

// Cold asks Dial for a connection opened from nothing instead of one opened in advance, so that servers can be compared.
func Cold(ctx context.Context) context.Context { return context.WithValue(ctx, coldKey{}, true) }

// IsCold tells whether the context came from Cold.
func IsCold(ctx context.Context) bool { return ctx.Value(coldKey{}) != nil }
