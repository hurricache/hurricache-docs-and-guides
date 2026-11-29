// Distributed configuration state: a version guard keeps stale writers out.
//
// The config lives in two keys: cfg:version (an INT guarded by CAS) and
// cfg:data (the payload). A writer bumps the version via CAS and only then
// publishes the payload — a stale writer's CAS simply never lands. Readers do
// a consistent read without locks: version → payload → version again,
// retrying if the version moved in between.
//
// Run:  go run ./configuration-state   (from patterns-and-recipes/examples/go)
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
	versionKey = []byte(getEnv("CFG_KEY", "recipe:r19:config:app") + ":version")
	dataKey    = []byte(getEnv("CFG_KEY", "recipe:r19:config:app") + ":data")
)

func getEnv(key, fallback string) string {
	if v := os.Getenv(key); v != "" {
		return v
	}
	return fallback
}

func readInt(ctx context.Context, c *hurricache.Client, key []byte) (int64, error) {
	v, err := c.Get(ctx, key, hurricache.Options{})
	if err != nil {
		return 0, err
	}
	return v.Int64()
}

// readConfig does a consistent read without locks: version → payload → version again.
func readConfig(ctx context.Context, c *hurricache.Client) (int64, string, error) {
	for {
		v1, err := readInt(ctx, c, versionKey)
		if err != nil {
			return 0, "", err
		}
		d, err := c.Get(ctx, dataKey, hurricache.Options{})
		if err != nil {
			return 0, "", err
		}
		payload, err := d.Bytes()
		if err != nil {
			return 0, "", err
		}
		v2, err := readInt(ctx, c, versionKey)
		if err != nil {
			return 0, "", err
		}
		if v1 == v2 {
			return v1, string(payload), nil
		}
		// version moved mid-read: retry for a consistent pair
	}
}

// updateConfig publishes a new config version. Returns "published" or "contention".
func updateConfig(ctx context.Context, c *hurricache.Client, payload string) (string, error) {
	outcome := "contention"
	var version int64
	read := false
	_, err := hc.CASRetry(func() (bool, error) {
		if !read {
			// exactly one read per retry loop; conflicts reuse the observed value
			var err error
			version, err = readInt(ctx, c, versionKey)
			if err != nil {
				return false, err
			}
			read = true
		}
		res, err := c.CompareAndSet(ctx, versionKey, version, version+1, hurricache.Options{})
		if err != nil {
			return false, err
		}
		if res.Swapped {
			// version guard passed: publish the payload for the new version
			if _, err := c.Replace(ctx, dataKey, hurricache.Bytes([]byte(payload)), hurricache.Options{}); err != nil {
				return false, err
			}
			outcome = "published"
			return true, nil
		}
		if res.Expected == nil {
			// CAS saw no current value (e.g. the key vanished): re-read
			read = false
		} else if v, verr := res.Expected.Int64(); verr == nil {
			// CAS returns the observed old value: retry without an extra Get
			version = v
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

	for _, key := range [][]byte{versionKey, dataKey} {
		_, _ = client.Remove(ctx, key, hurricache.Options{})
	}
	if _, err := client.Create(ctx, versionKey, hurricache.Int(1), hurricache.Options{}); err != nil {
		fmt.Fprintln(os.Stderr, "seed:", err)
		os.Exit(1)
	}
	if _, err := client.Create(ctx, dataKey, hurricache.Bytes([]byte("feature_x=off")), hurricache.Options{}); err != nil {
		fmt.Fprintln(os.Stderr, "seed:", err)
		os.Exit(1)
	}

	// Race: two admins push different configs concurrently — both land, in some order
	var wg sync.WaitGroup
	results := make([]string, 2)
	errs := make([]error, 2)
	wg.Add(2)
	go func() { defer wg.Done(); results[0], errs[0] = updateConfig(ctx, client, "feature_x=on") }()
	go func() { defer wg.Done(); results[1], errs[1] = updateConfig(ctx, client, "feature_y=on") }()
	wg.Wait()
	for _, err := range errs {
		if err != nil {
			fmt.Fprintln(os.Stderr, "update:", err)
			os.Exit(1)
		}
	}
	fmt.Printf("race: admin-A -> %s, admin-B -> %s\n", results[0], results[1])

	version, payload, err := readConfig(ctx, client)
	if err != nil {
		fmt.Fprintln(os.Stderr, "read final:", err)
		os.Exit(1)
	}
	fmt.Printf("final: version=%d payload=%s\n", version, payload)
	if results[0] != "published" || results[1] != "published" {
		fmt.Fprintln(os.Stderr, "BUG: both updates must land via retry, got", results)
		os.Exit(1)
	}
	if version != 3 {
		fmt.Fprintln(os.Stderr, "BUG: two updates from v1 must give v3, got", version)
		os.Exit(1)
	}

	// a stale writer with an old version must not overwrite anything
	stale, err := client.CompareAndSet(ctx, versionKey, 2, 99, hurricache.Options{})
	if err != nil {
		fmt.Fprintln(os.Stderr, "stale cas:", err)
		os.Exit(1)
	}
	if stale.Swapped {
		fmt.Fprintln(os.Stderr, "BUG: stale CAS must fail")
		os.Exit(1)
	}
	v2, p2, err := readConfig(ctx, client)
	if err != nil {
		fmt.Fprintln(os.Stderr, "read final:", err)
		os.Exit(1)
	}
	if v2 != version || p2 != payload {
		fmt.Fprintln(os.Stderr, "BUG: stale write changed something:", v2, p2)
		os.Exit(1)
	}
	fmt.Println("INVARIANT OK: versions only increase; a stale writer changed nothing")
}
