// Real-time bidding state: only a strictly higher bid displaces the leader.
//
// The auction's best bid lives in one INT value packed as amount*1000 + bidder
// (ties break deterministically by bidder id). A bid is placed via CAS: it is
// accepted only while it beats the currently stored packed value; a CAS
// conflict hands back the observed value, so the retry needs no extra read.
//
// Run:  go run ./bidding-state   (from patterns-and-recipes/examples/go)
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

var bestKey = []byte(getEnv("AUCTION_KEY", "recipe:r17:auction:slot-1"))

func getEnv(key, fallback string) string {
	if v := os.Getenv(key); v != "" {
		return v
	}
	return fallback
}

func pack(amount, bidder int64) int64   { return amount*1000 + bidder }
func unpack(packed int64) (int64, int64) { return packed / 1000, packed % 1000 }

func readBest(ctx context.Context, c *hurricache.Client) (int64, bool, error) {
	v, err := c.Get(ctx, bestKey, hurricache.Options{})
	if err != nil {
		if status.Code(err) == codes.NotFound {
			return 0, false, nil
		}
		return 0, false, err
	}
	if v.IsNone() {
		return 0, false, nil
	}
	packed, err := v.Int64()
	return packed, err == nil, err
}

// placeBid places a bid. Returns "accepted", "outbid" or "contention".
func placeBid(ctx context.Context, c *hurricache.Client, bidder, amount int64) (string, error) {
	outcome := "contention"
	var best int64
	var exists, read bool
	_, err := hc.CASRetry(func() (bool, error) {
		if !read {
			// exactly one read per retry loop; conflicts reuse the observed value
			var err error
			best, exists, err = readBest(ctx, c)
			if err != nil {
				return false, err
			}
			read = true
		}
		offer := pack(amount, bidder)
		if exists && offer <= best {
			outcome = "outbid"
			return true, nil
		}
		if !exists {
			if _, err := c.Create(ctx, bestKey, hurricache.Int(offer), hurricache.Options{}); err == nil {
				outcome = "accepted"
				return true, nil
			} else if status.Code(err) != codes.AlreadyExists {
				return false, err
			}
			// somebody created first -> re-read the state
			read = false
			return false, nil
		}
		res, err := c.CompareAndSet(ctx, bestKey, best, offer, hurricache.Options{})
		if err != nil {
			return false, err
		}
		if res.Swapped {
			outcome = "accepted"
			return true, nil
		}
		if res.Expected == nil {
			// CAS saw no current value (e.g. the key vanished): re-read
			read = false
		} else if v, verr := res.Expected.Int64(); verr == nil {
			// CAS returns the observed old value: retry without an extra Get
			best = v
			exists = true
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

	_, _ = client.Remove(ctx, bestKey, hurricache.Options{})
	if _, err := client.Create(ctx, bestKey, hurricache.Int(pack(100, 1)), hurricache.Options{}); err != nil {
		fmt.Fprintln(os.Stderr, "seed:", err)
		os.Exit(1)
	}
	fmt.Println("open: bidder=1 amount=100")

	// Race: bidder 2 raises to 150, bidder 1 counters with 140
	var wg sync.WaitGroup
	results := make([]string, 2)
	errs := make([]error, 2)
	wg.Add(2)
	go func() { defer wg.Done(); results[0], errs[0] = placeBid(ctx, client, 2, 150) }()
	go func() { defer wg.Done(); results[1], errs[1] = placeBid(ctx, client, 1, 140) }()
	wg.Wait()
	for _, err := range errs {
		if err != nil {
			fmt.Fprintln(os.Stderr, "bid:", err)
			os.Exit(1)
		}
	}
	fmt.Printf("race: bidder2/150 -> %s, bidder1/140 -> %s\n", results[0], results[1])

	// a late lower bid must not displace the leader
	late, err := placeBid(ctx, client, 1, 120)
	if err != nil {
		fmt.Fprintln(os.Stderr, "late bid:", err)
		os.Exit(1)
	}
	fmt.Println("late bidder1/120 ->", late)

	final, exists, err := readBest(ctx, client)
	if err != nil || !exists {
		fmt.Fprintln(os.Stderr, "read final:", err, exists)
		os.Exit(1)
	}
	amount, winner := unpack(final)
	fmt.Printf("final: winner=bidder%d amount=%d\n", winner, amount)
	if amount != 150 || winner != 2 {
		fmt.Fprintln(os.Stderr, "BUG: expected bidder2/150, got", final)
		os.Exit(1)
	}
	if late != "outbid" {
		fmt.Fprintln(os.Stderr, "BUG: lower late bid must be rejected, got", late)
		os.Exit(1)
	}
	fmt.Println("INVARIANT OK: only strictly higher bids displaced the leader; the lower one lost")
}
