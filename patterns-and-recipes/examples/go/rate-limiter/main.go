// Distributed rate limiter: one global limit shared by all gateway nodes.
//
// A counter key per fixed time window (created with a TTL, so the window
// resets itself). The admission decision is made solely by the atomic Add
// return value (pre-increment): anything at or above the limit is rejected —
// no check-then-act window.
//
// Run:  go run ./rate-limiter   (from patterns-and-recipes/examples/go)
// Env:  HURRICACHE_MODE=standalone|cluster (see clients/go/hc)
package main

import (
	"context"
	"fmt"
	"os"
	"sync"
	"time"

	hurricache "github.com/hurricache/hurricache-go-client"
	"hurricache-recipes/clients/go/hc"
	"google.golang.org/grpc/codes"
	"google.golang.org/grpc/status"
)

const (
	limit   = 10
	windowS = 2
)

var counterKey = []byte(getEnv("COUNTER_KEY", "recipe:r4:ratelimit"))

func getEnv(key, fallback string) string {
	if v := os.Getenv(key); v != "" {
		return v
	}
	return fallback
}

func acquire(ctx context.Context, c *hurricache.Client) (bool, error) {
	// Add returns the pre-increment value: values 0..limit-1 are admitted.
	prev, err := c.Add(ctx, counterKey, 1, hurricache.Options{})
	if err == nil {
		n, cerr := toInt64(prev)
		return cerr == nil && n < limit, cerr
	}
	if status.Code(err) != codes.NotFound {
		return false, err
	}
	// first request in the window: create the counter with the window TTL
	ttl := time.Duration(windowS) * time.Second
	if _, cerr := c.Create(ctx, counterKey, hurricache.Int(1),
		hurricache.Options{TTL: &ttl}); cerr == nil {
		return true, nil
	} else if status.Code(cerr) != codes.AlreadyExists {
		return false, cerr
	}
	// somebody else created it first -> atomic add instead
	prev, err = c.Add(ctx, counterKey, 1, hurricache.Options{})
	if err != nil {
		return false, err
	}
	n, cerr := toInt64(prev)
	return cerr == nil && n < limit, cerr
}

func toInt64(v any) (int64, error) {
	switch value := v.(type) {
	case int64:
		return value, nil
	case hurricache.Variant:
		return value.Int64()
	default:
		return 0, fmt.Errorf("unexpected add result type %T", v)
	}
}

func main() {
	ctx, cancel := context.WithTimeout(context.Background(), 30*time.Second)
	defer cancel()

	client, err := hc.Connect()
	if err != nil {
		fmt.Fprintln(os.Stderr, "connect:", err)
		os.Exit(1)
	}
	defer client.Close()

	_, _ = client.Remove(ctx, counterKey, hurricache.Options{})

	// Two gateway nodes, 8 concurrent requests each, limit is 10
	var wg sync.WaitGroup
	passes := make([]int, 2)
	errs := make([]error, 2)
	for i := range passes {
		wg.Add(1)
		go func(idx int) {
			defer wg.Done()
			for j := 0; j < 8 && errs[idx] == nil; j++ {
				var ok bool
				ok, errs[idx] = acquire(ctx, client)
				if errs[idx] != nil {
					break
				}
				if ok {
					passes[idx]++
				}
			}
		}(i)
	}
	wg.Wait()
	for _, err := range errs {
		if err != nil {
			fmt.Fprintln(os.Stderr, "acquire:", err)
			os.Exit(1)
		}
	}

	passed := passes[0] + passes[1]
	fmt.Printf("gw-1: %d pass / %d reject\n", passes[0], 8-passes[0])
	fmt.Printf("gw-2: %d pass / %d reject\n", passes[1], 8-passes[1])
	fmt.Printf("total: %d pass / %d reject (limit %d)\n", passed, 16-passed, limit)
	if passed != limit {
		fmt.Fprintln(os.Stderr, "BUG: expected exactly", limit, "admitted, got", passed)
		os.Exit(1)
	}

	// The window expires by TTL — the next window starts clean
	time.Sleep(time.Duration(windowS)*time.Second + 200*time.Millisecond)
	ok, err := acquire(ctx, client)
	if err != nil || !ok {
		fmt.Fprintln(os.Stderr, "BUG: new window should admit requests again:", ok, err)
		os.Exit(1)
	}
	fmt.Println("after window TTL: acquire ->", ok)
	fmt.Println("INVARIANT OK: at most LIMIT requests passed per window")
}
