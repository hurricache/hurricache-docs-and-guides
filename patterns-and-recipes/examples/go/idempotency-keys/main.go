// Duplicate transaction protection with idempotency keys.
//
// Every incoming charge carries a client-generated request id. The first
// thing the handler does is create-if-absent on idem:<req_id> with a TTL: the
// winner executes the charge, the loser sees AlreadyExists and answers
// "duplicate" without touching money. The TTL bounds how long the dedup
// record lives.
//
// Run:  go run ./idempotency-keys   (from patterns-and-recipes/examples/go)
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

var totalKey = []byte(getEnv("TOTAL_KEY", "recipe:r12:charged:u-1"))

const idemTTL = 5 * time.Minute

func getEnv(key, fallback string) string {
	if v := os.Getenv(key); v != "" {
		return v
	}
	return fallback
}

func idemKey(reqID string) []byte { return []byte("recipe:r12:idem:" + reqID) }

// charge executes the charge exactly once per reqID.
// Returns "charged" or "duplicate".
func charge(ctx context.Context, c *hurricache.Client, reqID string, amount int64) (string, error) {
	ttl := idemTTL
	// the idempotency record doubles as the execution ticket:
	// whoever creates it, executes the charge
	if _, err := c.Create(ctx, idemKey(reqID), hurricache.Int(amount),
		hurricache.Options{TTL: &ttl}); err != nil {
		// duplicate request: somebody already holds the ticket for this reqID
		if status.Code(err) == codes.AlreadyExists {
			return "duplicate", nil
		}
		return "", err
	}
	if _, err := c.Add(ctx, totalKey, amount, hurricache.Options{}); err != nil {
		return "", err
	}
	return "charged", nil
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

	_, _ = client.Remove(ctx, totalKey, hurricache.Options{})
	for _, rid := range []string{"req-1", "req-2"} {
		_, _ = client.Remove(ctx, idemKey(rid), hurricache.Options{})
	}
	if _, err := client.Create(ctx, totalKey, hurricache.Int(0), hurricache.Options{}); err != nil {
		fmt.Fprintln(os.Stderr, "seed:", err)
		os.Exit(1)
	}

	// Race: the same charge req-1 arrives on two connections at once,
	// plus a different charge req-2
	var wg sync.WaitGroup
	results := make([]string, 3)
	errs := make([]error, 3)
	jobs := []struct {
		idx    int
		reqID  string
		amount int64
	}{{0, "req-1", 100}, {1, "req-1", 100}, {2, "req-2", 40}}
	for _, j := range jobs {
		wg.Add(1)
		go func(idx int, reqID string, amount int64) {
			defer wg.Done()
			results[idx], errs[idx] = charge(ctx, client, reqID, amount)
		}(j.idx, j.reqID, j.amount)
	}
	wg.Wait()
	for _, err := range errs {
		if err != nil {
			fmt.Fprintln(os.Stderr, "charge:", err)
			os.Exit(1)
		}
	}
	fmt.Printf("race: req-1 -> %s, req-1 retry -> %s, req-2 -> %s\n", results[0], results[1], results[2])

	// a later client retry of req-1 must still be a duplicate
	late, err := charge(ctx, client, "req-1", 100)
	if err != nil {
		fmt.Fprintln(os.Stderr, "late retry:", err)
		os.Exit(1)
	}
	fmt.Println("late retry of req-1 ->", late)

	v, err := client.Get(ctx, totalKey, hurricache.Options{})
	if err != nil {
		fmt.Fprintln(os.Stderr, "read total:", err)
		os.Exit(1)
	}
	total, err := v.Int64()
	if err != nil {
		fmt.Fprintln(os.Stderr, "parse total:", err)
		os.Exit(1)
	}
	fmt.Println("total charged:", total)

	charged := 0
	for _, r := range results[:2] {
		if r == "charged" {
			charged++
		}
	}
	if charged != 1 {
		fmt.Fprintln(os.Stderr, "BUG: req-1 must execute exactly once, got", results[:2])
		os.Exit(1)
	}
	if results[2] != "charged" || late != "duplicate" {
		fmt.Fprintln(os.Stderr, "BUG: req-2 must charge, late retry must be duplicate, got", results[2], late)
		os.Exit(1)
	}
	if total != 140 {
		fmt.Fprintln(os.Stderr, "BUG: expected 100+40, got", total)
		os.Exit(1)
	}
	fmt.Println("INVARIANT OK: duplicate requests never re-charge; total == 100 + 40")
}
