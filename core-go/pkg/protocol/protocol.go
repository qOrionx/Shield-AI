package protocol

import "encoding/json"

// RouteKind defines how traffic for an (app, domain) pair should be forwarded.
type RouteKind string

const (
	RouteDirect    RouteKind = "DIRECT"
	RouteDpiBypass RouteKind = "DPI_BYPASS"
	RouteVpn       RouteKind = "VPN"
	RouteBlock     RouteKind = "BLOCK"
)

// NetworkMode reflects whitelist detection state.
type NetworkMode string

const (
	ModeNormal    NetworkMode = "NORMAL"
	ModeWhitelist NetworkMode = "WHITELIST"
)

// RouteDecision is returned by the Brain to the TUN router for each new flow.
type RouteDecision struct {
	Kind        RouteKind `json:"kind"`
	ServerKey   string    `json:"serverKey,omitempty"`
	DpiStrategy string    `json:"dpiStrategy,omitempty"`
	DropQuic    bool      `json:"dropQuic,omitempty"`
	Pinned      bool      `json:"pinned,omitempty"` // chosen by the user: never replace the server
}

// TelemetryEvent reports connection outcomes from the Go TUN router to the Kotlin Brain.
type TelemetryEvent struct {
	Package   string `json:"pkg"`
	Domain    string `json:"domain"`
	DstIP     string `json:"dstIp"`
	DstPort   int    `json:"dstPort"`
	Proto     string `json:"proto"` // "tcp" | "udp"
	Route     string `json:"route"` // "DIRECT" | "DPI_BYPASS" | "VPN:<key>" | "BLOCK"
	Strategy  string `json:"strategy,omitempty"`
	Outcome   string `json:"outcome"` // "ok" | "connect_fail" | "rst" | "timeout" | "blackhole" | "tls_ok" | "tls_fail"
	TxBytes   int64  `json:"txBytes"`
	RxBytes   int64  `json:"rxBytes"`
	LatencyMs int64  `json:"latencyMs"`
	Error     string `json:"error,omitempty"`
	Timestamp int64  `json:"ts"`
}

// ProbeRequest asks Go core to execute an HTTP/TLS probe via a chosen route.
type ProbeRequest struct {
	Mode      RouteKind         `json:"mode"`                // DIRECT | DPI_BYPASS | VPN
	ServerKey string            `json:"serverKey,omitempty"` // required if Mode == VPN
	Strategy  string            `json:"strategy,omitempty"`  // optional for DPI_BYPASS
	URL       string            `json:"url"`
	TimeoutMs int               `json:"timeoutMs"`
	ReadBody  bool              `json:"readBody"`
	MaxBytes  int               `json:"maxBytes,omitempty"`
	Headers   map[string]string `json:"headers,omitempty"`
}

// ProbeResult is returned from ProbeURL.
type ProbeResult struct {
	OK            bool   `json:"ok"`
	StatusCode    int    `json:"statusCode"`
	LatencyMs     int64  `json:"latencyMs"`       // everything: connection, handshakes, request
	RttMs         int64  `json:"rttMs,omitempty"` // only the request and its answer on a ready connection
	FinalURL      string `json:"finalUrl,omitempty"`
	BodySnippet   string `json:"bodySnippet,omitempty"`
	RegionBlocked bool   `json:"regionBlocked,omitempty"`
	UserInfo      string `json:"userInfo,omitempty"` // subscription-userinfo header: traffic and expiry
	Error         string `json:"error,omitempty"`
}

// AutoTuneRequest asks the DPI AutoTuner to find the best strategy for a domain.
type AutoTuneRequest struct {
	NetworkID string `json:"networkId"`
	Domain    string `json:"domain"`
	Port      int    `json:"port"`
	TimeoutMs int    `json:"timeoutMs"`
}

// AutoTuneResult reports the winning DPI strategy and all tested scores.
type AutoTuneResult struct {
	Domain       string             `json:"domain"`
	BestStrategy string             `json:"bestStrategy"`
	BestLatency  int64              `json:"bestLatencyMs"`
	OK           bool               `json:"ok"`
	Candidates   []StrategyTestInfo `json:"candidates"`
}

// StrategyTestInfo summarizes one tested DPI strategy.
type StrategyTestInfo struct {
	Strategy  string `json:"strategy"`
	OK        bool   `json:"ok"`
	LatencyMs int64  `json:"latencyMs"`
	Error     string `json:"error,omitempty"`
}

// Command is the JSON envelope passed from Kotlin to Go via AvtoShieldCommand.
type Command struct {
	Cmd     string          `json:"cmd"`
	Payload json.RawMessage `json:"payload,omitempty"`
}

// Response is the JSON envelope returned from AvtoShieldCommand.
type Response struct {
	OK    bool            `json:"ok"`
	Data  json.RawMessage `json:"data,omitempty"`
	Error string          `json:"error,omitempty"`
}
