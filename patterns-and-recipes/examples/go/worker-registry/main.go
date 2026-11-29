// Distributed worker registry: liveness by heartbeat weight, dead workers filtered.
//
// Workers live in an OrderedSet: element = worker id, weight = last heartbeat
// time (epoch ms). A heartbeat is an atomic IncrementOrder that moves the
// weight to "now". Liveness is a range read [now - STALE..+inf): no heartbeat
// in the window means the worker is dead — no separate reaper is needed.
//
// Run:  go run ./worker-registry   (from patterns-and-recipes/examples/go)
// Env:  HURRICACHE_MODE=standalone|cluster (see clients/go/hc)
package main

import (
	"context"
	"fmt"
	"os"
	"sync"
	"time"

	hurricache "github.com/hurricache/hurricache-go-client"
	"google.golang.org/grpc/codes"
	"google.golang.org/grpc/status"
	"hurricache-recipes/clients/go/hc"
)

var workersKey = []byte(getEnv("WORKERS_KEY", "recipe:r14:workers"))

const staleMs = 400

func getEnv(key, fallback string) string {
	if v := os.Getenv(key); v != "" {
		return v
	}
	return fallback
}

func nowMs() uint64 { return uint64(time.Now().UnixMilli()) }

func currentWeight(ctx context.Context, c *hurricache.Client, worker string) (uint64, bool, error) {
	entries, err := c.GetElementInRangeOrderedSet(ctx, workersKey,
		hurricache.Ptr(uint64(0)), hurricache.Ptr(^uint64(0)), false, hurricache.Options{})
	if err != nil {
		return 0, false, err
	}
	for _, e := range entries {
		b, err := e.Value().Bytes()
		if err == nil && string(b) == worker && e.Order() != nil {
			return *e.Order(), true, nil
		}
	}
	return 0, false, nil
}

func register(ctx context.Context, c *hurricache.Client, worker string) error {
	at := nowMs()
	_, err := c.AddElementWithWeight(ctx, workersKey,
		[]hurricache.OrderedVariant{hurricache.Ordered(hurricache.Bytes([]byte(worker)), &at)},
		hurricache.Options{})
	return err
}

func heartbeat(ctx context.Context, c *hurricache.Client, worker string) (string, error) {
	for {
		w, found, err := currentWeight(ctx, c, worker)
		if err != nil {
			return "", err
		}
		if !found {
			return "unregistered", nil
		}
		delta := nowMs() - w
		if delta == 0 {
			return "alive", nil
		}
		_, err = c.IncrementOrder(ctx, workersKey,
			hurricache.OrderedPayload{Payload: hurricache.Payload{Data: []byte(worker)}, Order: &w},
			int64(delta), hurricache.Options{})
		if err == nil {
			return "alive", nil
		}
		if status.Code(err) != codes.NotFound {
			return "", err
		}
		// weight moved concurrently -> re-read
	}
}

func live(ctx context.Context, c *hurricache.Client) ([]string, error) {
	cutoff := nowMs() - staleMs
	entries, err := c.GetElementInRangeOrderedSet(ctx, workersKey,
		hurricache.Ptr(cutoff), hurricache.Ptr(^uint64(0)), false, hurricache.Options{})
	if err != nil {
		return nil, err
	}
	var out []string
	for _, e := range entries {
		b, err := e.Value().Bytes()
		if err == nil {
			out = append(out, string(b))
		}
	}
	return out, nil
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

	_, _ = client.Remove(ctx, workersKey, hurricache.Options{})
	at := nowMs()
	if _, err := client.CreateOrderedSet(ctx, workersKey,
		[]hurricache.OrderedVariant{hurricache.Ordered(hurricache.Bytes([]byte("worker-1")), &at)},
		hurricache.Options{}); err != nil {
		fmt.Fprintln(os.Stderr, "create:", err)
		os.Exit(1)
	}
	if err := register(ctx, client, "worker-2"); err != nil {
		fmt.Fprintln(os.Stderr, "register:", err)
		os.Exit(1)
	}

	// both workers heartbeat concurrently — distinct entries, no conflict
	var wg sync.WaitGroup
	errs := make([]error, 2)
	for i, w := range []string{"worker-1", "worker-2"} {
		wg.Add(1)
		go func(idx int, worker string) {
			defer wg.Done()
			for j := 0; j < 3 && errs[idx] == nil; j++ {
				_, errs[idx] = heartbeat(ctx, client, worker)
			}
		}(i, w)
	}
	wg.Wait()
	for _, err := range errs {
		if err != nil {
			fmt.Fprintln(os.Stderr, "heartbeat:", err)
			os.Exit(1)
		}
	}
	fmt.Println("both workers heartbeated 3 times")

	// worker-2 dies: it simply stops heartbeating
	time.Sleep(staleMs*time.Millisecond + 150*time.Millisecond)
	if _, err := heartbeat(ctx, client, "worker-1"); err != nil {
		fmt.Fprintln(os.Stderr, "heartbeat:", err)
		os.Exit(1)
	}

	alive, err := live(ctx, client)
	if err != nil {
		fmt.Fprintln(os.Stderr, "live:", err)
		os.Exit(1)
	}
	fmt.Println("live after worker-2 stopped:", alive)
	if len(alive) != 1 || alive[0] != "worker-1" {
		fmt.Fprintln(os.Stderr, "BUG: dead worker must be filtered, got", alive)
		os.Exit(1)
	}
	fmt.Println("INVARIANT OK: liveness is derived from heartbeat weights; the dead worker dropped out")
}
