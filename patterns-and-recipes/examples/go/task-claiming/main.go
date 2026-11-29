// Concurrent task claiming from a shared queue: every task taken exactly once.
//
// Tasks live in a QUEUE container. Workers claim with PopHead — an atomic
// "return and remove the head": a claimed task is gone for the other workers.
// Producers append with PushTail. An empty queue is a normal outcome, not an
// error.
//
// Run:  go run ./task-claiming   (from patterns-and-recipes/examples/go)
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
	"google.golang.org/grpc/codes"
	"google.golang.org/grpc/status"
	"hurricache-recipes/clients/go/hc"
)

var tasksKey = []byte(getEnv("TASKS_KEY", "recipe:r15:tasks"))

const taskCount = 6

func getEnv(key, fallback string) string {
	if v := os.Getenv(key); v != "" {
		return v
	}
	return fallback
}

func worker(ctx context.Context, c *hurricache.Client, name string, idleRounds int) ([]string, error) {
	var done []string
	idle := 0
	for idle < idleRounds {
		task, err := c.PopHead(ctx, tasksKey, hurricache.Options{})
		if err != nil {
			if status.Code(err) == codes.NotFound {
				idle++
				time.Sleep(50 * time.Millisecond)
				continue
			}
			return nil, fmt.Errorf("%s pop: %w", name, err)
		}
		if task.IsNone() {
			idle++ // empty queue is a normal outcome, not an error
			time.Sleep(50 * time.Millisecond)
			continue
		}
		idle = 0
		b, err := task.Bytes()
		if err != nil {
			return nil, fmt.Errorf("%s payload: %w", name, err)
		}
		done = append(done, string(b))
	}
	sort.Strings(done)
	fmt.Printf("%s: processed %v\n", name, done)
	return done, nil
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
	seed := []hurricache.Variant{
		hurricache.Bytes([]byte("task-1")),
		hurricache.Bytes([]byte("task-2")),
		hurricache.Bytes([]byte("task-3")),
	}
	if _, err := client.CreateQueue(ctx, tasksKey, seed, hurricache.Options{}); err != nil {
		fmt.Fprintln(os.Stderr, "create:", err)
		os.Exit(1)
	}

	var wg sync.WaitGroup
	results := make([][]string, 2)
	errs := make([]error, 2)
	for i := range results {
		wg.Add(1)
		go func(idx int) {
			defer wg.Done()
			results[idx], errs[idx] = worker(ctx, client, fmt.Sprintf("worker-%d", idx+1), 2)
		}(i)
	}
	time.Sleep(50 * time.Millisecond)
	// producer appends more tasks mid-run
	more := []hurricache.Variant{}
	for i := 4; i <= taskCount; i++ {
		more = append(more, hurricache.Bytes([]byte(fmt.Sprintf("task-%d", i))))
	}
	if _, err := client.PushTail(ctx, tasksKey, more, hurricache.Options{}); err != nil {
		fmt.Fprintln(os.Stderr, "push:", err)
		os.Exit(1)
	}
	wg.Wait()
	for _, err := range errs {
		if err != nil {
			fmt.Fprintln(os.Stderr, "worker:", err)
			os.Exit(1)
		}
	}

	done := append(results[0], results[1]...)
	sort.Strings(done)
	fmt.Println("total processed:", done)
	if len(done) != taskCount {
		fmt.Fprintln(os.Stderr, "BUG: tasks lost/duplicated:", done)
		os.Exit(1)
	}
	for i := range done {
		if done[i] != fmt.Sprintf("task-%d", i+1) {
			fmt.Fprintln(os.Stderr, "BUG: tasks lost/duplicated:", done)
			os.Exit(1)
		}
	}
	if left, err := client.PopHead(ctx, tasksKey, hurricache.Options{}); err != nil {
		if status.Code(err) != codes.NotFound {
			fmt.Fprintln(os.Stderr, "drain check:", err)
			os.Exit(1)
		}
	} else if !left.IsNone() {
		fmt.Fprintln(os.Stderr, "BUG: queue must be drained, got", left)
		os.Exit(1)
	}
	fmt.Println("INVARIANT OK: every task was claimed by exactly one worker; the queue is drained")
}
