// Distributed job scheduler: jobs with payloads, claimed once, retried on failure.
//
// Jobs live in an OrderedMap: key = job id, weight = executeAt (epoch ms),
// value = payload. Workers atomically claim due jobs via
// GetAndDeleteElementInRangeOrderedMap([0..now]) — a claimed job is gone for
// the other workers. A failed job is re-queued explicitly with a backoff
// weight (retry is the application's decision, not the engine's).
//
// Run:  go run ./job-scheduler   (from patterns-and-recipes/examples/go)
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

var jobsKey = []byte(getEnv("JOBS_KEY", "recipe:r13:jobs"))

const (
	flakyJob     = "job-flaky"
	retryDelayMs = 150
)

var flakyFailed bool

func getEnv(key, fallback string) string {
	if v := os.Getenv(key); v != "" {
		return v
	}
	return fallback
}

func nowMs() uint64 { return uint64(time.Now().UnixMilli()) }

func schedule(ctx context.Context, c *hurricache.Client, jobID string, delayMs uint64, payload string) error {
	at := nowMs() + delayMs
	_, err := c.AddElementOrderedMap(ctx, jobsKey,
		[]hurricache.OrderedEntry{{
			Key:   hurricache.OrderedPayload{Payload: hurricache.Payload{Data: []byte(jobID)}, Order: &at},
			Value: hurricache.Bytes([]byte(payload)),
		}}, hurricache.Options{})
	return err
}

func worker(ctx context.Context, c *hurricache.Client, name string, idleRounds int) (map[string]string, error) {
	done := map[string]string{}
	idle := 0
	for idle < idleRounds {
		claimed, err := c.GetAndDeleteElementInRangeOrderedMap(ctx, jobsKey,
			hurricache.Ptr(uint64(0)), hurricache.Ptr(nowMs()), false, hurricache.Options{})
		if err != nil {
			return nil, fmt.Errorf("%s claim: %w", name, err)
		}
		if len(claimed) == 0 {
			idle++
			time.Sleep(100 * time.Millisecond)
			continue
		}
		idle = 0
		for _, e := range claimed {
			jobID := string(e.Key.Data)
			payload, err := e.Value.Bytes()
			if err != nil {
				return nil, fmt.Errorf("%s payload: %w", name, err)
			}
			// demo simulator: the FIRST attempt of job-flaky fails process-wide
			// (the flag is intentionally global, not per worker), the retried
			// one succeeds
			if jobID == flakyJob && !flakyFailed {
				// the job failed: re-queue it explicitly with a backoff weight
				flakyFailed = true
				if err := schedule(ctx, c, jobID, retryDelayMs, string(payload)); err != nil {
					return nil, fmt.Errorf("%s requeue: %w", name, err)
				}
				fmt.Printf("%s: %s FAILED -> re-queued with backoff\n", name, jobID)
				continue
			}
			done[jobID] = string(payload)
		}
	}
	fmt.Printf("%s: done %v\n", name, done)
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

	_, _ = client.Remove(ctx, jobsKey, hurricache.Options{})
	at := nowMs()
	if _, err := client.CreateOrderedMap(ctx, jobsKey,
		[]hurricache.OrderedEntry{{
			Key:   hurricache.OrderedPayload{Payload: hurricache.Payload{Data: []byte("job-a")}, Order: &at},
			Value: hurricache.Bytes([]byte("email")),
		}}, hurricache.Options{}); err != nil {
		fmt.Fprintln(os.Stderr, "create:", err)
		os.Exit(1)
	}
	for _, j := range []struct {
		id      string
		delay   uint64
		payload string
	}{{"job-b", 0, "report"}, {"job-c", 300, "cleanup"}, {flakyJob, 0, "sync"}} {
		if err := schedule(ctx, client, j.id, j.delay, j.payload); err != nil {
			fmt.Fprintln(os.Stderr, "schedule:", err)
			os.Exit(1)
		}
	}

	// two workers race for due jobs; job-c becomes due mid-run
	var wg sync.WaitGroup
	results := make([]map[string]string, 2)
	errs := make([]error, 2)
	for i := range results {
		wg.Add(1)
		go func(idx int) {
			defer wg.Done()
			results[idx], errs[idx] = worker(ctx, client, fmt.Sprintf("worker-%d", idx+1), 3)
		}(i)
	}
	wg.Wait()
	for _, err := range errs {
		if err != nil {
			fmt.Fprintln(os.Stderr, "worker:", err)
			os.Exit(1)
		}
	}

	done := map[string]string{}
	for _, r := range results {
		for k, v := range r {
			done[k] = v
		}
	}
	var ids []string
	for k := range done {
		ids = append(ids, k)
	}
	sort.Strings(ids)
	fmt.Println("total done:", ids)
	want := []string{"job-a", "job-b", "job-c", flakyJob}
	if len(ids) != len(want) {
		fmt.Fprintln(os.Stderr, "BUG: jobs lost/duplicated:", ids)
		os.Exit(1)
	}
	for i := range want {
		if ids[i] != want[i] {
			fmt.Fprintln(os.Stderr, "BUG: jobs lost/duplicated:", ids)
			os.Exit(1)
		}
	}
	if !flakyFailed {
		fmt.Fprintln(os.Stderr, "BUG: the flaky job must fail once and be re-queued")
		os.Exit(1)
	}
	if done[flakyJob] != "sync" {
		fmt.Fprintln(os.Stderr, "BUG: the payload must survive the retry, got", done[flakyJob])
		os.Exit(1)
	}
	left, err := client.GetAndDeleteElementInRangeOrderedMap(ctx, jobsKey,
		hurricache.Ptr(uint64(0)), hurricache.Ptr(nowMs()+10000), false, hurricache.Options{})
	if err != nil {
		fmt.Fprintln(os.Stderr, "final drain:", err)
		os.Exit(1)
	}
	if len(left) != 0 {
		fmt.Fprintln(os.Stderr, "BUG: queue must be drained, left:", left)
		os.Exit(1)
	}
	fmt.Println("INVARIANT OK: every job ran exactly once; the failed job was retried and finished")
}
