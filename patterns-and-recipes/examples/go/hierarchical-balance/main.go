// Hierarchical balance: every debit must keep all levels non-negative.
//
// Balances live in one MAP (subscriber -> group -> corporate). A WRITE lock on
// the map serializes read-check-update rounds; each level is debited by an
// atomic SubInContainer. The lock is taken with an explicit client ID — only
// the owner may access the key while holding the lock.
//
// Run:  go run ./hierarchical-balance   (from patterns-and-recipes/examples/go)
// Env:  HURRICACHE_MODE=standalone|cluster (see clients/go/hc)
package main

import (
	"context"
	"fmt"
	"os"
	"sync"
	"sync/atomic"
	"time"

	hurricache "github.com/hurricache/hurricache-go-client"
	"hurricache-recipes/clients/go/hc"
)

var balancesKey = []byte(getEnv("BALANCES_KEY", "recipe:r2:balances"))

var (
	subscriber = []byte("subscriber:alice")
	group      = []byte("group:g1")
	corporate  = []byte("corporate")
	levels     = [][]byte{subscriber, group, corporate}
)

const lockDuration = 10 * time.Second

func getEnv(key, fallback string) string {
	if v := os.Getenv(key); v != "" {
		return v
	}
	return fallback
}

var nextOwner int64 = 100

func ownerOpts() hurricache.Options {
	id := uint32(atomic.AddInt64(&nextOwner, 1))
	return hurricache.Options{ClientID: &id}
}

func readAll(ctx context.Context, c *hurricache.Client, o hurricache.Options) (map[string]int64, error) {
	entries, err := c.GetMap(ctx, balancesKey, o)
	if err != nil {
		return nil, err
	}
	out := make(map[string]int64, len(entries))
	for _, e := range entries {
		v, err := e.Value.Int64()
		if err != nil {
			return nil, err
		}
		out[string(e.Key.Data)] = v
	}
	return out, nil
}

func acquireWriteLock(ctx context.Context, c *hurricache.Client, o hurricache.Options) error {
	for {
		res, err := c.LockObject(ctx, balancesKey, hurricache.WriteLock, lockDuration, o)
		if err != nil {
			return err
		}
		if res.Status == hurricache.LockOK {
			return nil
		}
		time.Sleep(5 * time.Millisecond)
	}
}

func debit(ctx context.Context, c *hurricache.Client, amount int64) (string, error) {
	owner := ownerOpts()
	if err := acquireWriteLock(ctx, c, owner); err != nil {
		return "", err
	}
	defer func() { _, _ = c.Unlock(ctx, balancesKey, owner) }()

	state, err := readAll(ctx, c, owner)
	if err != nil {
		return "", err
	}
	for _, level := range levels {
		if state[string(level)]-amount < 0 {
			return "insufficient", nil
		}
	}
	for _, level := range levels {
		if _, err := c.SubInContainer(ctx, balancesKey, level, amount, owner); err != nil {
			return "", err
		}
	}
	return "debited", nil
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

	_, _ = client.Remove(ctx, balancesKey, hurricache.Options{})
	seed := map[string]int64{"subscriber:alice": 1000, "group:g1": 5000, "corporate": 20000}
	data := make([]hurricache.Entry, 0, len(seed))
	for k, v := range seed {
		data = append(data, hurricache.Entry{
			Key:   hurricache.Payload{Data: []byte(k)},
			Value: hurricache.Int(v),
		})
	}
	if _, err := client.CreateMap(ctx, balancesKey, data, hurricache.Options{}); err != nil {
		fmt.Fprintln(os.Stderr, "seed:", err)
		os.Exit(1)
	}
	state, err := readAll(ctx, client, hurricache.Options{})
	if err != nil {
		fmt.Fprintln(os.Stderr, "read seed:", err)
		os.Exit(1)
	}
	fmt.Println("seed:", state)

	// Race: two debits of 700 — only one can pass without going negative
	var wg sync.WaitGroup
	results := make([]string, 2)
	for i := range results {
		wg.Add(1)
		go func(idx int) {
			defer wg.Done()
			out, err := debit(ctx, client, 700)
			if err != nil {
				fmt.Fprintln(os.Stderr, "debit:", err)
				out = "error"
			}
			results[idx] = out
		}(i)
	}
	wg.Wait()
	fmt.Printf("race: debit(700) -> %s, debit(700) -> %s\n", results[0], results[1])

	final, err := readAll(ctx, client, hurricache.Options{})
	if err != nil {
		fmt.Fprintln(os.Stderr, "read final:", err)
		os.Exit(1)
	}
	fmt.Println("final:", final)
	for _, level := range levels {
		if final[string(level)] < 0 {
			fmt.Fprintln(os.Stderr, "BUG: level below zero")
			os.Exit(1)
		}
	}
	got := map[string]bool{results[0]: true, results[1]: true}
	if !got["debited"] || !got["insufficient"] {
		fmt.Fprintln(os.Stderr, "BUG: expected exactly one debited and one insufficient, got", results)
		os.Exit(1)
	}
	fmt.Println("INVARIANT OK: no level ever went below 0, and exactly one debit applied")
}
