// Multi-tenant resource allocation: per-tenant caps over a shared pool.
//
// Tenants reserve chunks of a shared resource pool. Two guards, both CAS:
// (1) the tenant's own usage counter must stay within the tenant cap,
// (2) the shared pool must stay non-negative. If the pool is short, the tenant
// counter is compensated back with an atomic sub. Tenant key prefixes isolate
// per-tenant accounting.
//
// Run:  go run ./tenant-resource-allocation   (from patterns-and-recipes/examples/go)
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

var poolKey = []byte(getEnv("POOL_KEY", "recipe:r20:pool"))

const poolSize = 1500

var caps = map[string]int64{"tenant-a": 1000, "tenant-b": 800}

func getEnv(key, fallback string) string {
	if v := os.Getenv(key); v != "" {
		return v
	}
	return fallback
}

func usageKey(tenant string) []byte { return []byte("recipe:r20:usage:" + tenant) }

func readInt(ctx context.Context, c *hurricache.Client, key []byte) (int64, error) {
	v, err := c.Get(ctx, key, hurricache.Options{})
	if err != nil {
		return 0, err
	}
	return v.Int64()
}

// allocate reserves `amount` for a tenant.
// Returns "allocated", "cap exceeded", "pool exhausted" or "contention".
func allocate(ctx context.Context, c *hurricache.Client, tenant string, amount int64) (string, error) {
	outcome := "contention"
	ukey := usageKey(tenant)
	var usage int64
	read := false

	// Guard 1: tenant usage + amount <= tenant cap, via CAS.
	_, err := hc.CASRetry(func() (bool, error) {
		if !read {
			// exactly one read per retry loop; conflicts reuse the observed value
			var err error
			usage, err = readInt(ctx, c, ukey)
			if err != nil {
				return false, err
			}
			read = true
		}
		if usage+amount > caps[tenant] {
			outcome = "cap exceeded"
			return true, nil
		}
		res, err := c.CompareAndSet(ctx, ukey, usage, usage+amount, hurricache.Options{})
		if err != nil {
			return false, err
		}
		if res.Swapped {
			return true, nil
		}
		if res.Expected == nil {
			read = false
		} else if v, verr := res.Expected.Int64(); verr == nil {
			usage = v
		}
		return false, nil
	}, 100)
	if err != nil {
		return "", err
	}
	if outcome != "contention" {
		return outcome, nil
	}

	// Guard 2: pool - amount >= 0, via CAS; compensate the tenant on shortage.
	var pool int64
	read = false
	_, err = hc.CASRetry(func() (bool, error) {
		if !read {
			var err error
			pool, err = readInt(ctx, c, poolKey)
			if err != nil {
				return false, err
			}
			read = true
		}
		if pool < amount {
			if _, err := c.Sub(ctx, ukey, amount, hurricache.Options{}); err != nil {
				return false, err
			}
			outcome = "pool exhausted"
			return true, nil
		}
		res, err := c.CompareAndSet(ctx, poolKey, pool, pool-amount, hurricache.Options{})
		if err != nil {
			return false, err
		}
		if res.Swapped {
			outcome = "allocated"
			return true, nil
		}
		if res.Expected == nil {
			read = false
		} else if v, verr := res.Expected.Int64(); verr == nil {
			pool = v
		}
		return false, nil
	}, 100)
	return outcome, err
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

	keys := [][]byte{poolKey, usageKey("tenant-a"), usageKey("tenant-b")}
	for _, key := range keys {
		_, _ = client.Remove(ctx, key, hurricache.Options{})
	}
	if _, err := client.Create(ctx, poolKey, hurricache.Int(poolSize), hurricache.Options{}); err != nil {
		fmt.Fprintln(os.Stderr, "seed:", err)
		os.Exit(1)
	}
	for tenant := range caps {
		if _, err := client.Create(ctx, usageKey(tenant), hurricache.Int(0), hurricache.Options{}); err != nil {
			fmt.Fprintln(os.Stderr, "seed:", err)
			os.Exit(1)
		}
	}

	// Race: both tenants reserve 700 concurrently — pool has room for both
	var wg sync.WaitGroup
	results := make([]string, 2)
	errs := make([]error, 2)
	wg.Add(2)
	go func() { defer wg.Done(); results[0], errs[0] = allocate(ctx, client, "tenant-a", 700) }()
	go func() { defer wg.Done(); results[1], errs[1] = allocate(ctx, client, "tenant-b", 700) }()
	wg.Wait()
	for _, err := range errs {
		if err != nil {
			fmt.Fprintln(os.Stderr, "allocate:", err)
			os.Exit(1)
		}
	}
	fmt.Printf("race: tenant-a/700 -> %s, tenant-b/700 -> %s\n", results[0], results[1])

	// tenant-a asks 200 more: cap allows, pool does not (1500-1400=100 < 200)
	r3, err := allocate(ctx, client, "tenant-a", 200)
	if err != nil {
		fmt.Fprintln(os.Stderr, "allocate:", err)
		os.Exit(1)
	}
	// tenant-b asks 200 more: over its own cap (700+200 > 800)
	r4, err := allocate(ctx, client, "tenant-b", 200)
	if err != nil {
		fmt.Fprintln(os.Stderr, "allocate:", err)
		os.Exit(1)
	}
	fmt.Printf("tenant-a/200 -> %s; tenant-b/200 -> %s\n", r3, r4)

	poolLeft, err := readInt(ctx, client, poolKey)
	if err != nil {
		fmt.Fprintln(os.Stderr, "read pool:", err)
		os.Exit(1)
	}
	usageA, _ := readInt(ctx, client, usageKey("tenant-a"))
	usageB, _ := readInt(ctx, client, usageKey("tenant-b"))
	fmt.Printf("final: pool=%d, usage={tenant-a:%d tenant-b:%d}\n", poolLeft, usageA, usageB)
	if results[0] != "allocated" || results[1] != "allocated" {
		fmt.Fprintln(os.Stderr, "BUG: both 700-reservations must land, got", results)
		os.Exit(1)
	}
	if r3 != "pool exhausted" {
		fmt.Fprintln(os.Stderr, "BUG: pool shortage must compensate, got", r3)
		os.Exit(1)
	}
	if r4 != "cap exceeded" {
		fmt.Fprintln(os.Stderr, "BUG: tenant cap must hold, got", r4)
		os.Exit(1)
	}
	if poolLeft != 100 || usageA != 700 || usageB != 700 || poolLeft+usageA+usageB != poolSize {
		fmt.Fprintln(os.Stderr, "BUG: conservation broken:", poolLeft, usageA, usageB)
		os.Exit(1)
	}
	fmt.Println("INVARIANT OK: pool never negative, tenant caps hold, units conserved")
}
