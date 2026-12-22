package probe

import (
	"context"
	"net"
	"strconv"
	"sync"
	"time"

	"avtoshield-core/pkg/protect"
)

// OpenPorts connects to all addresses at once and returns for each the milliseconds it took, or -1 without an answer.
// It is a cheap filter before a real check through the tunnel, and tells near servers from far ones.
func OpenPorts(hosts []string, ports []int, timeout time.Duration) []int64 {
	if timeout <= 0 {
		timeout = 2500 * time.Millisecond
	}
	took := make([]int64, len(hosts))
	var wg sync.WaitGroup
	for i := range hosts {
		took[i] = -1
		wg.Go(func() {
			ctx, cancel := context.WithTimeout(context.Background(), timeout)
			defer cancel()
			start := time.Now()
			c, err := protect.DialProtected(ctx, "tcp", net.JoinHostPort(hosts[i], strconv.Itoa(ports[i])), timeout)
			if err == nil {
				took[i] = max(time.Since(start).Milliseconds(), 1)
				_ = c.Close()
			}
		})
	}
	wg.Wait()
	return took
}
