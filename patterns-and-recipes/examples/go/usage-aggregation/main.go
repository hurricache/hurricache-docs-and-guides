// Usage aggregation: many sources meter usage into shared counters.
//
// Per-subscriber usage (traffic, minutes, messages) lives in typed scalar
// counters mutated only by atomic Add / Sub. Parallel metering sources can
// never lose an update: every bump is applied atomically on the server, and
// Sub applies corrections without a read-modify-write window.
//
// Run:  go run ./usage-aggregation   (from patterns-and-recipes/examples/go)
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
)

var (
	subscriber  = getEnv("SUB_KEY", "recipe:r11:usage:u-1")
	trafficKey  = []byte(subscriber + ":traffic")
	minutesKey  = []byte(subscriber + ":minutes")
	messagesKey = []byte(subscriber + ":messages")
)

const eventsPerSource = 50

func getEnv(key, fallback string) string {
	if v := os.Getenv(key); v != "" {
		return v
	}
	return fallback
}

func meter(ctx context.Context, c *hurricache.Client, source string) error {
	// per event: 3 MB traffic, 2 minutes of calls, 1 message
	for i := 0; i < eventsPerSource; i++ {
		for _, kv := range []struct {
			key   []byte
			delta int64
		}{{trafficKey, 3}, {minutesKey, 2}, {messagesKey, 1}} {
			if _, err := c.Add(ctx, kv.key, kv.delta, hurricache.Options{}); err != nil {
				return fmt.Errorf("%s add: %w", source, err)
			}
		}
	}
	return nil
}

func readInt(ctx context.Context, c *hurricache.Client, key []byte) (int64, error) {
	v, err := c.Get(ctx, key, hurricache.Options{})
	if err != nil {
		return 0, err
	}
	return v.Int64()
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

	keys := [][]byte{trafficKey, minutesKey, messagesKey}
	for _, key := range keys {
		_, _ = client.Remove(ctx, key, hurricache.Options{})
		if _, err := client.Create(ctx, key, hurricache.Int(0), hurricache.Options{}); err != nil {
			fmt.Fprintln(os.Stderr, "seed:", err)
			os.Exit(1)
		}
	}

	// Race: two metering sources report concurrently into the same counters
	var wg sync.WaitGroup
	errs := make([]error, 2)
	for i, src := range []string{"src-1", "src-2"} {
		wg.Add(1)
		go func(idx int, s string) {
			defer wg.Done()
			errs[idx] = meter(ctx, client, s)
		}(i, src)
	}
	wg.Wait()
	for _, err := range errs {
		if err != nil {
			fmt.Fprintln(os.Stderr, "meter:", err)
			os.Exit(1)
		}
	}
	fmt.Println("two sources metered", eventsPerSource, "events each")

	// Billing correction: 30 traffic units were metered by mistake.
	// atomic Sub applies it without a read-modify-write race.
	if _, err := client.Sub(ctx, trafficKey, 30, hurricache.Options{}); err != nil {
		fmt.Fprintln(os.Stderr, "correction:", err)
		os.Exit(1)
	}

	want := map[string]int64{
		"traffic":  2*eventsPerSource*3 - 30,
		"minutes":  2 * eventsPerSource * 2,
		"messages": 2 * eventsPerSource * 1,
	}
	totals := map[string]int64{}
	for name, key := range map[string][]byte{"traffic": trafficKey, "minutes": minutesKey, "messages": messagesKey} {
		v, err := readInt(ctx, client, key)
		if err != nil {
			fmt.Fprintln(os.Stderr, "read:", err)
			os.Exit(1)
		}
		totals[name] = v
	}
	fmt.Println("totals:", totals)
	for name, w := range want {
		if totals[name] != w {
			fmt.Fprintf(os.Stderr, "BUG: %s drift: want %d, got %d\n", name, w, totals[name])
			os.Exit(1)
		}
	}
	fmt.Println("INVARIANT OK: no metered event lost, correction applied exactly once")
}
