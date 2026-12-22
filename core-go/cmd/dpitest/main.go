// dpitest checks from a computer which connection methods open the given sites.
package main

import (
	"context"
	"fmt"
	"net"
	"os"
	"syscall"
	"time"

	"avtoshield-core/pkg/dpi"
	"avtoshield-core/pkg/probe"
	"avtoshield-core/pkg/protect"
	"avtoshield-core/pkg/protocol"
)

func main() {
	if name := os.Getenv("IFACE"); name != "" { // go around the computer's own VPN
		ifi, err := net.InterfaceByName(name)
		if err != nil {
			panic(err)
		}
		protect.SetProtect(func(fd int) bool {
			return syscall.SetsockoptInt(fd, syscall.IPPROTO_IP, 25 /* IP_BOUND_IF */, ifi.Index) == nil
		})
	}
	for _, host := range os.Args[1:] {
		r := probe.ProbeURL(context.Background(), nil, nil, "t", protocol.ProbeRequest{Mode: protocol.RouteDirect, URL: "https://" + host + "/generate_204", TimeoutMs: 5000})
		fmt.Printf("%-34s direct ok=%v %dms %.60s\n", host, r.OK, r.LatencyMs, r.Error)
		ctx, c := context.WithTimeout(context.Background(), 40*time.Second)
		t := dpi.AutoTuneDomain(ctx, dpi.NewStrategyStore(), protocol.AutoTuneRequest{NetworkID: "t", Domain: host, Port: 443, TimeoutMs: 3500})
		c()
		fmt.Printf("%-34s best=%s ok=%v %dms\n", "", t.BestStrategy, t.OK, t.BestLatency)
		for _, x := range t.Candidates {
			fmt.Printf("      %-26s ok=%v %dms %.50s\n", x.Strategy, x.OK, x.LatencyMs, x.Error)
		}
	}
}
