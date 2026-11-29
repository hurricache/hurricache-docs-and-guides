// Payment state machine: late events must not resurrect a terminal state.
//
// Run:  go run ./payment-state-machine        (from patterns-and-recipes/examples/go)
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

var paymentKey = []byte(getEnv("PAYMENT_KEY", "recipe:r1:payment:0001"))

const (
	stateNew = iota + 1
	stateAuthorized
	statePaid
	stateRefunded
	stateCancelled
)

var stateNames = map[int64]string{
	stateNew: "NEW", stateAuthorized: "AUTHORIZED", statePaid: "PAID",
	stateRefunded: "REFUNDED", stateCancelled: "CANCELLED",
}

// allowed transitions; REFUNDED and CANCELLED are terminal
var transitions = map[int64]map[int64]bool{
	stateNew:        {stateAuthorized: true, stateCancelled: true},
	stateAuthorized: {statePaid: true, stateRefunded: true, stateCancelled: true},
	statePaid:       {stateRefunded: true},
	stateRefunded:   {},
	stateCancelled:  {},
}

func getEnv(key, fallback string) string {
	if v := os.Getenv(key); v != "" {
		return v
	}
	return fallback
}

// readState returns (0, nil) when the key is absent.
func readState(ctx context.Context, c *hurricache.Client) (int64, error) {
	v, err := c.Get(ctx, paymentKey, hurricache.Options{})
	if err != nil {
		if status.Code(err) == codes.NotFound {
			return 0, nil
		}
		return 0, err
	}
	if v.IsNone() {
		return 0, nil
	}
	return v.Int64()
}

func applyEvent(ctx context.Context, c *hurricache.Client, event int64) (string, error) {
	outcome := "contention"
	var current int64
	read := false
	_, err := hc.CASRetry(func() (bool, error) {
		if !read {
			// exactly one read per retry loop; conflicts reuse the observed value
			var err error
			current, err = readState(ctx, c)
			if err != nil {
				return false, err
			}
			read = true
		}
		if current == 0 {
			// key missing: first event creates the machine straight from NEW
			if !transitions[stateNew][event] {
				outcome = "rejected"
				return true, nil
			}
			_, cerr := c.Create(ctx, paymentKey, hurricache.Int(event), hurricache.Options{})
			if cerr == nil {
				outcome = "applied"
				return true, nil
			}
			// duplicate create means somebody created first -> re-read the state
			if status.Code(cerr) != codes.AlreadyExists {
				return false, cerr
			}
			read = false
			return false, nil
		}
		if !transitions[current][event] {
			outcome = "rejected" // late event or illegal transition
			return true, nil
		}
		res, err := c.CompareAndSet(ctx, paymentKey, current, event, hurricache.Options{})
		if err != nil {
			return false, err
		}
		if res.Swapped {
			outcome = "applied"
			return true, nil
		}
		if res.Expected == nil {
			// CAS saw no current value (e.g. the key vanished): re-read on the next step
			read = false
		} else if v, verr := res.Expected.Int64(); verr == nil {
			// CAS returns the observed old value: next round needs no extra Get
			current = v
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

	_, _ = client.Remove(ctx, paymentKey, hurricache.Options{})
	if _, err := client.Create(ctx, paymentKey, hurricache.Int(stateAuthorized), hurricache.Options{}); err != nil {
		fmt.Fprintln(os.Stderr, "seed:", err)
		os.Exit(1)
	}
	fmt.Println("seed:", stateNames[stateAuthorized])

	// Race: PAID vs REFUNDED from AUTHORIZED — both legal, order is decided by CAS
	var wg sync.WaitGroup
	results := make([]string, 2)
	for i, event := range []int64{statePaid, stateRefunded} {
		wg.Add(1)
		go func(idx int, ev int64) {
			defer wg.Done()
			out, err := applyEvent(ctx, client, ev)
			if err != nil {
				fmt.Fprintln(os.Stderr, "applyEvent:", err)
				out = "error"
			}
			results[idx] = out
		}(i, event)
	}
	wg.Wait()
	fmt.Printf("race: PAID -> %s, REFUNDED -> %s\n", results[0], results[1])

	// If PAID won, REFUNDED is the legal way to the terminal state
	if cur, err := readState(ctx, client); err == nil && cur == statePaid {
		out, err := applyEvent(ctx, client, stateRefunded)
		if err != nil {
			fmt.Fprintln(os.Stderr, "refund apply:", err)
			os.Exit(1)
		}
		fmt.Println("REFUNDED after PAID ->", out)
	}

	// Late event: a duplicated PAID arrives after the terminal state
	late, err := applyEvent(ctx, client, statePaid)
	if err != nil {
		fmt.Fprintln(os.Stderr, "late apply:", err)
		os.Exit(1)
	}
	fmt.Println("late PAID after terminal ->", late)

	final, err := readState(ctx, client)
	if err != nil {
		fmt.Fprintln(os.Stderr, "read final:", err)
		os.Exit(1)
	}
	if final != stateRefunded {
		fmt.Fprintln(os.Stderr, "BUG: expected terminal REFUNDED, got", stateNames[final])
		os.Exit(1)
	}
	if late != "rejected" {
		fmt.Fprintln(os.Stderr, "BUG: late event must be rejected after the terminal state, got", late)
		os.Exit(1)
	}
	fmt.Println("final:", stateNames[final])
	fmt.Println("INVARIANT OK: terminal state was never overwritten by a late event")
}

