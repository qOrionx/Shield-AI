package probe

import (
	"context"
	"crypto/tls"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/http/httptrace"
	"strings"
	"time"

	"avtoshield-core/pkg/dpi"
	"avtoshield-core/pkg/engine"
	"avtoshield-core/pkg/protect"
	"avtoshield-core/pkg/protocol"
)

var regionBlockMarkers = []string{
	"user location is not supported",
	"failed_precondition",
	"not available in your country",
	"not supported in your country",
	"unsupported region",
	"sorry/index",
	"country is not supported",
	"location is not supported",
	"gemini isn't currently supported",
	"this service is not available in your region",
}

// ProbeURL performs an HTTP(S) probe over DIRECT, DPI_BYPASS, or VPN(serverKey)
// and detects connectivity failures and geo-block indicators (e.g., Gemini region-400).
func ProbeURL(ctx context.Context, eng engine.ProxyEngine, dpiStore *dpi.StrategyStore, networkID string, req protocol.ProbeRequest) protocol.ProbeResult {
	timeout := time.Duration(req.TimeoutMs) * time.Millisecond
	if timeout <= 0 {
		timeout = 6 * time.Second
	}
	maxBytes := req.MaxBytes
	if maxBytes <= 0 {
		maxBytes = 16384
	}

	pctx, cancel := context.WithTimeout(ctx, timeout)
	defer cancel()
	start := time.Now()

	dialFunc := func(dctx context.Context, network, addr string) (net.Conn, error) {
		switch req.Mode {
		case protocol.RouteVpn:
			if eng == nil {
				return nil, fmt.Errorf("proxy engine unavailable")
			}
			return eng.Dial(engine.Cold(dctx), req.ServerKey, network, addr)
		case protocol.RouteDpiBypass:
			stratName := req.Strategy
			if stratName == "" && dpiStore != nil {
				host, _, _ := net.SplitHostPort(addr)
				if s, ok := dpiStore.Get(networkID, host); ok {
					stratName = s
				}
			}
			if stratName == "" {
				stratName = "oob-midsld"
			}
			return dpi.DialWithStrategy(dctx, addr, stratName, timeout)
		default:
			return protect.DialProtected(dctx, network, addr, timeout)
		}
	}

	transport := &http.Transport{
		DialContext:         dialFunc,
		DisableKeepAlives:   true,
		TLSHandshakeTimeout: timeout,
		TLSClientConfig: &tls.Config{
			MinVersion: tls.VersionTLS12,
		},
	}
	defer transport.CloseIdleConnections()

	client := &http.Client{
		Transport: transport,
		Timeout:   timeout,
		CheckRedirect: func(r *http.Request, via []*http.Request) error {
			if len(via) >= 5 {
				return http.ErrUseLastResponse
			}
			return nil
		},
	}

	method := "GET"
	if !req.ReadBody {
		method = "HEAD"
	}
	httpReq, err := http.NewRequestWithContext(pctx, method, req.URL, nil)
	if err != nil {
		return protocol.ProbeResult{OK: false, LatencyMs: time.Since(start).Milliseconds(), Error: err.Error()}
	}
	httpReq.Header.Set("User-Agent", "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/131.0 Mobile Safari/537.36")
	httpReq.Header.Set("Accept-Language", "en-US,en;q=0.9")
	for k, v := range req.Headers {
		httpReq.Header.Set(k, v)
	}

	var asked, answered time.Time
	httpReq = httpReq.WithContext(httptrace.WithClientTrace(httpReq.Context(), &httptrace.ClientTrace{
		WroteRequest:         func(httptrace.WroteRequestInfo) { asked = time.Now() },
		GotFirstResponseByte: func() { answered = time.Now() },
	}))
	resp, err := client.Do(httpReq)
	lat := time.Since(start).Milliseconds()
	if err != nil {
		return protocol.ProbeResult{OK: false, LatencyMs: lat, Error: err.Error()}
	}
	defer resp.Body.Close()
	rtt := int64(0)
	if d := answered.Sub(asked); !asked.IsZero() && d > 0 {
		rtt = max(d.Milliseconds(), 1)
	}

	finalURL := ""
	if resp.Request != nil && resp.Request.URL != nil {
		finalURL = resp.Request.URL.String()
	}

	var snippet string
	if req.ReadBody {
		b, _ := io.ReadAll(io.LimitReader(resp.Body, int64(maxBytes)))
		snippet = string(b)
	}

	lowBody := strings.ToLower(snippet)
	lowURL := strings.ToLower(finalURL)
	regionBlocked := false
	for _, m := range regionBlockMarkers {
		if strings.Contains(lowBody, m) || strings.Contains(lowURL, m) {
			regionBlocked = true
			break
		}
	}

	ok := resp.StatusCode > 0 && resp.StatusCode < 500 && !regionBlocked
	// Keep ordinary probes compact; allow larger bodies when callers explicitly raise maxBytes (e.g. subscription fetch fallback).
	if req.MaxBytes <= 16384 && len(snippet) > 512 {
		snippet = snippet[:512]
	}

	return protocol.ProbeResult{
		OK:            ok,
		StatusCode:    resp.StatusCode,
		LatencyMs:     lat,
		RttMs:         rtt,
		FinalURL:      finalURL,
		BodySnippet:   snippet,
		RegionBlocked: regionBlocked,
		UserInfo:      resp.Header.Get("subscription-userinfo"),
	}
}
