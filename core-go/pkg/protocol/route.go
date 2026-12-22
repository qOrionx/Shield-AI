package protocol

import "strings"

// ParseRoute reads "KIND|server|strategy|flags" sent by the Brain for every connection; flags are q (drop QUIC)
// and p (server pinned by the user). Anything unexpected blocks the flow instead of leaking it past the rules.
func ParseRoute(raw string) RouteDecision {
	f := strings.Split(raw, "|")
	if len(f) != 4 {
		return RouteDecision{Kind: RouteBlock}
	}
	kind := RouteKind(f[0])
	switch kind {
	case RouteDirect, RouteDpiBypass, RouteVpn:
	default:
		return RouteDecision{Kind: RouteBlock}
	}
	return RouteDecision{Kind: kind, ServerKey: f[1], DpiStrategy: f[2],
		DropQuic: strings.Contains(f[3], "q"), Pinned: strings.Contains(f[3], "p")}
}
