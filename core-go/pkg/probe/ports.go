package probe

import (
	"context"
	"net"
	"strconv"
	"sync"
	"time"

	"avtoshield-core/pkg/protect"
)

// OpenPorts connects to all addresses at once and returns indexes of those that answered. It is a cheap filter
// before a real check through the tunnel.
func OpenPorts(hosts []string, ports []int, timeout time.Duration) []int {
	if timeout <= 0 {
		timeout = 2500 * time.Millisecond
	}
	open := make([]bool, len(hosts))
	var wg sync.WaitGroup
	for i := range hosts {
		wg.Go(func() {
			ctx, cancel := context.WithTimeout(context.Background(), timeout)
			defer cancel()
			c, err := protect.DialProtected(ctx, "tcp", net.JoinHostPort(hosts[i], strconv.Itoa(ports[i])), timeout)
			if err == nil {
				open[i] = true
				_ = c.Close()
			}
		})
	}
	wg.Wait()
	res := []int{}
	for i, ok := range open {
		if ok {
			res = append(res, i)
		}
	}
	return res
}
