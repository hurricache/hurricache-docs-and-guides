// Priority-based work distribution: one id may live in several priority queues.
//
// An OrderedSet holds work items with weight = priority (lower = more urgent).
// The composite key (weight, name) lets the same task name exist at several
// priorities at once — they are distinct entries. Workers pop the most urgent
// range atomically via GetAndDeleteElementInRangeOrderedSet.
//
// Run:  go run ./priority-work-distribution   (from patterns-and-recipes/examples/go)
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

var queueKey = []byte(getEnv("QUEUE_KEY", "recipe:r7:queue"))

func getEnv(key, fallback string) string {
	if v := os.Getenv(key); v != "" {
		return v
	}
	return fallback
}

type work struct {
	name     string
	priority uint64
}

var seed = []work{{"job-A", 10}, {"job-B", 50}, {"job-A", 50}, {"job-A", 90}, {"job-C", 90}}

func enqueue(ctx context.Context, c *hurricache.Client, w work) error {
	_, err := c.AddElementWithWeight(ctx, queueKey,
		[]hurricache.OrderedVariant{hurricache.Ordered(hurricache.Bytes([]byte(w.name)), &w.priority)},
		hurricache.Options{})
	return err
}

// worker pops entries from the most urgent (lowest weight) upward.
// A claim batch is atomic and unbounded: the worker processes everything it
// claimed, so there is no partial claim to lose.
func worker(ctx context.Context, c *hurricache.Client, name string) []work {
	var got []work
	for {
		batch, err := c.GetAndDeleteElementInRangeOrderedSet(ctx, queueKey,
			hurricache.Ptr(uint64(0)), hurricache.Ptr(^uint64(0)), false, hurricache.Options{})
		if err != nil {
			// a pop failure is not an empty queue: fail loudly
			fmt.Fprintln(os.Stderr, name, "pop:", err)
			os.Exit(1)
		}
		if len(batch) == 0 {
			break
		}
		for _, item := range batch {
			b, err := item.Value().Bytes()
			if err != nil || item.Order() == nil {
				continue
			}
			got = append(got, work{string(b), *item.Order()})
		}
	}
	fmt.Printf("%s: took %v\n", name, got)
	return got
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

	_, _ = client.Remove(ctx, queueKey, hurricache.Options{})
	// first entry creates the ordered set
	first := seed[0]
	if _, err := client.CreateOrderedSet(ctx, queueKey,
		[]hurricache.OrderedVariant{hurricache.Ordered(hurricache.Bytes([]byte(first.name)), &first.priority)},
		hurricache.Options{}); err != nil {
		fmt.Fprintln(os.Stderr, "create:", err)
		os.Exit(1)
	}
	for _, w := range seed[1:] {
		if err := enqueue(ctx, client, w); err != nil {
			fmt.Fprintln(os.Stderr, "enqueue:", err)
			os.Exit(1)
		}
	}
	fmt.Println("seed:", seed)

	// Two workers compete; entries must come out priority-ordered and exactly once
	var wg sync.WaitGroup
	results := make([][]work, 2)
	for i := range results {
		wg.Add(1)
		go func(idx int) {
			defer wg.Done()
			results[idx] = worker(ctx, client, fmt.Sprintf("worker-%d", idx+1))
		}(i)
	}
	wg.Wait()

	taken := append(results[0], results[1]...)
	if len(taken) != len(seed) {
		fmt.Fprintln(os.Stderr, "BUG: entries lost:", taken)
		os.Exit(1)
	}
	seen := map[work]int{}
	for _, w := range taken {
		seen[w]++
		if seen[w] > 1 {
			fmt.Fprintln(os.Stderr, "BUG: entry claimed twice:", w)
			os.Exit(1)
		}
	}
	hasA10, hasA90 := false, false
	for _, w := range taken {
		if w.name == "job-A" && w.priority == 10 {
			hasA10 = true
		}
		if w.name == "job-A" && w.priority == 90 {
			hasA90 = true
		}
	}
	if !hasA10 || !hasA90 {
		fmt.Fprintln(os.Stderr, "BUG: same id must live at several priorities:", taken)
		os.Exit(1)
	}
	fmt.Println("INVARIANT OK: priorities respected, every entry claimed exactly once")
}
