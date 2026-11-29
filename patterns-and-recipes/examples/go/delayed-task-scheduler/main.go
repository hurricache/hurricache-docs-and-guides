// Delayed task scheduler: tasks execute at a given time, claimed exactly once.
//
// An OrderedSet holds tasks with weight = executeAt (epoch ms). Workers
// atomically pop due tasks with GetAndDeleteElementInRangeOrderedSet([0..now]) —
// an entry claimed by one worker is gone for the others.
//
// Run:  go run ./delayed-task-scheduler   (from patterns-and-recipes/examples/go)
// Env:  HURRICACHE_MODE=standalone|cluster (see clients/go/hc)
package main

import (
	"context"
	"fmt"
	"os"
	"sort"
	"sync"
	"time"

	hurricache "github.com/hurricache/hurricache-go-client"
	"hurricache-recipes/clients/go/hc"
)

var tasksKey = []byte(getEnv("TASKS_KEY", "recipe:r6:tasks"))

func getEnv(key, fallback string) string {
	if v := os.Getenv(key); v != "" {
		return v
	}
	return fallback
}

func nowMs() uint64 { return uint64(time.Now().UnixMilli()) }

func schedule(ctx context.Context, c *hurricache.Client, task string, delayMs uint64) error {
	at := nowMs() + delayMs
	_, err := c.AddElementWithWeight(ctx, tasksKey,
		[]hurricache.OrderedVariant{hurricache.Ordered(hurricache.Bytes([]byte(task)), &at)},
		hurricache.Options{})
	return err
}

func worker(ctx context.Context, c *hurricache.Client, name string, rounds int) []string {
	var done []string
	for i := 0; i < rounds; i++ {
		due, err := c.GetAndDeleteElementInRangeOrderedSet(ctx, tasksKey,
			hurricache.Ptr(uint64(0)), hurricache.Ptr(nowMs()), false, hurricache.Options{})
		if err != nil {
			// a pop failure is not an empty queue: fail loudly instead of returning partial work
			fmt.Fprintln(os.Stderr, name, "pop:", err)
			os.Exit(1)
		}
		for _, item := range due {
			if b, err := item.Value().Bytes(); err == nil {
				done = append(done, string(b))
			}
		}
		if len(due) == 0 {
			break
		}
	}
	sort.Strings(done)
	fmt.Printf("%s: executed %v\n", name, done)
	return done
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

	_, _ = client.Remove(ctx, tasksKey, hurricache.Options{})
	// first entry creates the ordered set (add_element_* requires an existing container)
	at := nowMs()
	if _, err := client.CreateOrderedSet(ctx, tasksKey,
		[]hurricache.OrderedVariant{hurricache.Ordered(hurricache.Bytes([]byte("task-1")), &at)},
		hurricache.Options{}); err != nil {
		fmt.Fprintln(os.Stderr, "create:", err)
		os.Exit(1)
	}
	for i := 2; i <= 5; i++ {
		delay := uint64(300)
		if i <= 2 {
			delay = 0
		}
		if err := schedule(ctx, client, fmt.Sprintf("task-%d", i), delay); err != nil {
			fmt.Fprintln(os.Stderr, "schedule:", err)
			os.Exit(1)
		}
	}

	// first pass: only the due-now tasks are claimed
	first := worker(ctx, client, "worker-early", 1)
	if len(first) != 2 {
		fmt.Fprintln(os.Stderr, "BUG: early pass got", first)
		os.Exit(1)
	}
	time.Sleep(350 * time.Millisecond)

	// two workers race for the rest — each task is executed exactly once
	var wg sync.WaitGroup
	results := make([][]string, 2)
	for i := range results {
		wg.Add(1)
		go func(idx int) {
			defer wg.Done()
			results[idx] = worker(ctx, client, fmt.Sprintf("worker-%d", idx+1), 5)
		}(i)
	}
	wg.Wait()

	total := append(append(first, results[0]...), results[1]...)
	seen := map[string]int{}
	for _, t := range total {
		seen[t]++
	}
	for i := 1; i <= 5; i++ {
		if seen[fmt.Sprintf("task-%d", i)] != 1 {
			fmt.Fprintln(os.Stderr, "BUG: tasks lost or duplicated:", total)
			os.Exit(1)
		}
	}
	left, err := client.GetAndDeleteElementInRangeOrderedSet(ctx, tasksKey,
		hurricache.Ptr(uint64(0)), hurricache.Ptr(nowMs()+10000), false, hurricache.Options{})
	if err != nil {
		fmt.Fprintln(os.Stderr, "final drain:", err)
		os.Exit(1)
	}
	if len(left) != 0 {
		fmt.Fprintln(os.Stderr, "BUG: tasks left in the set:", left)
		os.Exit(1)
	}
	fmt.Println("INVARIANT OK: every due task was executed exactly once, by exactly one worker")
}
