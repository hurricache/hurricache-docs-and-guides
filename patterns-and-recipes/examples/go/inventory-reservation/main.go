// Concurrent inventory reservation: the last items must never go negative.
//
// Stock is a scalar counter changed only via CAS (write the new value only if
// it still equals the value we checked against). A successful reservation also
// writes a reservation record with a TTL — unpaid reservations expire by
// themselves.
//
// Run:  go run ./inventory-reservation   (from patterns-and-recipes/examples/go)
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

var stockKey = []byte(getEnv("STOCK_KEY", "recipe:r5:stock:sku-1"))

const reservationTTL = 60 * time.Second

func getEnv(key, fallback string) string {
	if v := os.Getenv(key); v != "" {
		return v
	}
	return fallback
}

func readStock(ctx context.Context, c *hurricache.Client) (int64, error) {
	v, err := c.Get(ctx, stockKey, hurricache.Options{})
	if err != nil {
		return 0, err
	}
	return v.Int64()
}

func reserve(ctx context.Context, c *hurricache.Client, resvID string, qty int64) (string, error) {
	resvKey := []byte("recipe:r5:resv:" + resvID)

	// idempotency: a retried request with the same resv_id sees the existing
	// reservation record — it is a duplicate, not a new reservation
	if _, err := c.Get(ctx, resvKey, hurricache.Options{}); err == nil {
		return "duplicate", nil
	} else if status.Code(err) != codes.NotFound {
		return "", err
	}

	outcome := "contention"
	var stock int64
	read := false
	_, err := hc.CASRetry(func() (bool, error) {
		if !read {
			// exactly one read per retry loop; conflicts reuse the observed value
			var err error
			stock, err = readStock(ctx, c)
			if err != nil {
				return false, err
			}
			read = true
		}
		if stock < qty {
			outcome = "soldout"
			return true, nil
		}
		res, err := c.CompareAndSet(ctx, stockKey, stock, stock-qty, hurricache.Options{})
		if err != nil {
			return false, err
		}
		if !res.Swapped {
			if res.Expected != nil {
				// CAS returns the observed old value: next round needs no extra Get
				if v, verr := res.Expected.Int64(); verr == nil {
					stock = v
				}
			} else {
				// CAS saw no current value (e.g. the key vanished): re-read
				read = false
			}
			return false, nil
		}
		// reservation record with TTL: an unpaid reservation expires by itself
		ttl := reservationTTL
		if _, err := c.Create(ctx, resvKey, hurricache.Int(qty),
			hurricache.Options{TTL: &ttl}); err != nil {
			// a concurrent request with the same resv_id created the record first
			if status.Code(err) == codes.AlreadyExists {
				outcome = "duplicate"
				return true, nil
			}
			return false, err
		}
		outcome = "reserved"
		return true, nil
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

	_, _ = client.Remove(ctx, stockKey, hurricache.Options{})
	for _, rid := range []string{"buyer-1", "buyer-2"} {
		_, _ = client.Remove(ctx, []byte("recipe:r5:resv:"+rid), hurricache.Options{})
	}
	if _, err := client.Create(ctx, stockKey, hurricache.Int(5), hurricache.Options{}); err != nil {
		fmt.Fprintln(os.Stderr, "seed:", err)
		os.Exit(1)
	}
	fmt.Println("seed: stock = 5")

	// Race: two buyers each try to reserve 4 of the 5 items
	var wg sync.WaitGroup
	results := make([]string, 2)
	for i, id := range []string{"buyer-1", "buyer-2"} {
		wg.Add(1)
		go func(idx int, resvID string) {
			defer wg.Done()
			out, err := reserve(ctx, client, resvID, 4)
			if err != nil {
				fmt.Fprintln(os.Stderr, "reserve:", err)
				out = "error"
			}
			results[idx] = out
		}(i, id)
	}
	wg.Wait()
	fmt.Printf("race: buyer-1 -> %s, buyer-2 -> %s\n", results[0], results[1])

	// a client retry with the same resv_id is a duplicate, not a second reservation
	winner := "buyer-2"
	if results[0] == "reserved" {
		winner = "buyer-1"
	}
	dup, err := reserve(ctx, client, winner, 4)
	if err != nil {
		fmt.Fprintln(os.Stderr, "retry:", err)
		os.Exit(1)
	}
	fmt.Printf("retry of %s -> %s\n", winner, dup)

	stock, err := readStock(ctx, client)
	if err != nil {
		fmt.Fprintln(os.Stderr, "read stock:", err)
		os.Exit(1)
	}
	fmt.Println("final: stock =", stock)
	if stock < 0 {
		fmt.Fprintln(os.Stderr, "BUG: stock went negative")
		os.Exit(1)
	}
	won := 0
	for _, r := range results {
		if r == "reserved" {
			won++
		}
	}
	if won != 1 || dup != "duplicate" || stock != 1 {
		fmt.Fprintln(os.Stderr, "BUG: expected one reserved, duplicate retry and stock=1, got", results, dup, stock)
		os.Exit(1)
	}
	fmt.Println("INVARIANT OK: stock never went below 0, exactly one reservation applied")
}
