// Distributed quota & escrow: children reserve chunks of a shared limit and
// consume them locally, without hitting the parent on every operation.
//
// The parent pool is a scalar counter guarded by CAS; a child takes an escrow
// chunk (CAS on the pool), spends it locally with atomic Sub, and returns the
// leftover to the pool when done.
//
// Run:  go run ./quota-escrow   (from patterns-and-recipes/examples/go)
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

var poolKey = []byte(getEnv("POOL_KEY", "recipe:r3:pool"))

const chunk = 1000

func getEnv(key, fallback string) string {
	if v := os.Getenv(key); v != "" {
		return v
	}
	return fallback
}

func escrowKey(node string) []byte {
	return []byte("recipe:r3:escrow:" + node)
}

func readInt(ctx context.Context, c *hurricache.Client, key []byte) (int64, error) {
	v, err := c.Get(ctx, key, hurricache.Options{})
	if err != nil {
		return 0, err
	}
	return v.Int64()
}

func takeEscrow(ctx context.Context, c *hurricache.Client, node string) (bool, error) {
	key := escrowKey(node)
	won := false
	var pool int64
	read := false
	_, err := hc.CASRetry(func() (bool, error) {
		if !read {
			// exactly one read per retry loop; conflicts reuse the observed value
			var err error
			pool, err = readInt(ctx, c, poolKey)
			if err != nil {
				return false, err
			}
			read = true
		}
		if pool < chunk {
			return true, nil // decision: pool exhausted
		}
		res, err := c.CompareAndSet(ctx, poolKey, pool, pool-chunk, hurricache.Options{})
		if err != nil {
			return false, err
		}
		if !res.Swapped {
			if res.Expected != nil {
				// CAS returns the observed old value: next round needs no extra Get
				if v, verr := res.Expected.Int64(); verr == nil {
					pool = v
				}
			} else {
				// CAS saw no current value (e.g. the key vanished): re-read
				read = false
			}
			return false, nil
		}
		if _, err := c.Add(ctx, key, chunk, hurricache.Options{}); err != nil {
			return false, err
		}
		won = true
		return true, nil
	}, 100)
	if err != nil {
		return false, err
	}
	return won, nil
}

func consumeLocal(ctx context.Context, c *hurricache.Client, node string, ops int64) string {
	key := escrowKey(node)
	var spent int64
	for spent < ops {
		escrow, err := readInt(ctx, c, key)
		if err != nil {
			return fmt.Sprintf("%s: read escrow: %v", node, err)
		}
		if escrow <= 0 {
			won, err := takeEscrow(ctx, c, node)
			if err != nil || !won {
				break
			}
		}
		if _, err := c.Sub(ctx, key, 1, hurricache.Options{}); err != nil {
			return fmt.Sprintf("%s: sub: %v", node, err)
		}
		spent++
	}
	return fmt.Sprintf("%s: consumed=%d", node, spent)
}

func release(ctx context.Context, c *hurricache.Client, node string) int64 {
	key := escrowKey(node)
	leftover, err := readInt(ctx, c, key)
	if err != nil || leftover <= 0 {
		return 0
	}
	if _, err := c.Add(ctx, poolKey, leftover, hurricache.Options{}); err == nil {
		_, _ = c.Exchange(ctx, key, int64(0), hurricache.Options{})
	}
	return leftover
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

	for _, key := range [][]byte{poolKey, escrowKey("node-1"), escrowKey("node-2")} {
		_, _ = client.Remove(ctx, key, hurricache.Options{})
	}
	if _, err := client.Create(ctx, poolKey, hurricache.Int(1500), hurricache.Options{}); err != nil {
		fmt.Fprintln(os.Stderr, "seed pool:", err)
		os.Exit(1)
	}
	for _, node := range []string{"node-1", "node-2"} {
		if _, err := client.Create(ctx, escrowKey(node), hurricache.Int(0), hurricache.Options{}); err != nil {
			fmt.Fprintln(os.Stderr, "seed escrow:", err)
			os.Exit(1)
		}
	}

	// Race: two children each try to reserve CHUNK=1000 from a pool of 1500
	var wg sync.WaitGroup
	results := make([]bool, 2)
	errs := make([]error, 2)
	for i, node := range []string{"node-1", "node-2"} {
		wg.Add(1)
		go func(idx int, n string) {
			defer wg.Done()
			won, err := takeEscrow(ctx, client, n)
			results[idx] = won
			errs[idx] = err
		}(i, node)
	}
	wg.Wait()
	for _, err := range errs {
		if err != nil {
			fmt.Fprintln(os.Stderr, "takeEscrow:", err)
			os.Exit(1)
		}
	}
	pool, err := readInt(ctx, client, poolKey)
	if err != nil {
		fmt.Fprintln(os.Stderr, "read pool:", err)
		os.Exit(1)
	}
	fmt.Printf("escrow race: node-1 -> %v, node-2 -> %v, pool=%d\n", results[0], results[1], pool)
	if results[0] == results[1] {
		fmt.Fprintln(os.Stderr, "BUG: expected exactly one winner, got", results)
		os.Exit(1)
	}

	winner := "node-1"
	if !results[0] {
		winner = "node-2"
	}
	fmt.Println(consumeLocal(ctx, client, winner, 250))
	returned := release(ctx, client, winner)
	pool, err = readInt(ctx, client, poolKey)
	if err != nil {
		fmt.Fprintln(os.Stderr, "read pool:", err)
		os.Exit(1)
	}
	fmt.Printf("released %d back to pool, pool=%d\n", returned, pool)

	if pool != 1500-250 {
		fmt.Fprintln(os.Stderr, "BUG: pool drift, expected 1250, got", pool)
		os.Exit(1)
	}
	fmt.Println("INVARIANT OK: pool - spent == initial pool, no double reservation")
}
