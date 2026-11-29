// Distributed FSM with out-of-order events: stale events are rejected.
//
// State and version live packed in one INT value: value = seq * 100 + state.
// An event carries its sequence number; anything not newer than the stored
// seq is stale and rejected. CAS on the packed value serializes concurrent
// events.
//
// Run:  go run ./distributed-fsm   (from patterns-and-recipes/examples/go)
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

var docKey = []byte(getEnv("DOC_KEY", "recipe:r9:document"))

// document workflow: DRAFT(1) -> REVIEW(2) -> APPROVED(3) -> PUBLISHED(4)
var stateNames = map[int64]string{1: "DRAFT", 2: "REVIEW", 3: "APPROVED", 4: "PUBLISHED"}
var nextState = map[int64]int64{1: 2, 2: 3, 3: 4}

func getEnv(key, fallback string) string {
	if v := os.Getenv(key); v != "" {
		return v
	}
	return fallback
}

func pack(seq, state int64) int64 { return seq*100 + state }

func unpack(packed int64) (int64, int64) { return packed / 100, packed % 100 }

// readPacked returns exists=false (and the phantom initial state) when the key
// is absent — "no key" is reported explicitly, not inferred from seq values.
func readPacked(ctx context.Context, c *hurricache.Client) (int64, int64, bool, error) {
	v, err := c.Get(ctx, docKey, hurricache.Options{})
	if err != nil {
		if status.Code(err) == codes.NotFound {
			return 0, 1, false, nil
		}
		return 0, 0, false, err
	}
	if v.IsNone() {
		return 0, 1, false, nil
	}
	packed, err := v.Int64()
	if err != nil {
		return 0, 0, false, err
	}
	seq, state := unpack(packed)
	return seq, state, true, nil
}

func applyEvent(ctx context.Context, c *hurricache.Client, seq, eventState int64) (string, error) {
	outcome := "contention"
	var curSeq, curState int64
	var exists, read bool
	_, err := hc.CASRetry(func() (bool, error) {
		if !read {
			// exactly one read per retry loop; conflicts reuse the observed value
			var err error
			curSeq, curState, exists, err = readPacked(ctx, c)
			if err != nil {
				return false, err
			}
			read = true
		}
		if seq <= curSeq {
			outcome = "stale"
			return true, nil
		}
		if nextState[curState] != eventState {
			outcome = "illegal"
			return true, nil
		}
		newPacked := pack(seq, eventState)
		if !exists {
			_, err := c.Create(ctx, docKey, hurricache.Int(newPacked), hurricache.Options{})
			if err == nil {
				outcome = "applied"
				return true, nil
			}
			if status.Code(err) != codes.AlreadyExists {
				return false, err
			}
			// somebody created first -> re-read the state on the next step
			read = false
			return false, nil
		}
		res, err := c.CompareAndSet(ctx, docKey, pack(curSeq, curState), newPacked, hurricache.Options{})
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
			// CAS returns the observed old value: retry without an extra Get
			curSeq, curState = unpack(v)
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

	_, _ = client.Remove(ctx, docKey, hurricache.Options{})
	if _, err := client.Create(ctx, docKey, hurricache.Int(pack(1, 1)), hurricache.Options{}); err != nil {
		fmt.Fprintln(os.Stderr, "seed:", err)
		os.Exit(1)
	}
	fmt.Println("seed: seq=1 DRAFT")

	// events arrive shuffled: seq 3 (APPROVED) before seq 2 (REVIEW)
	var wg sync.WaitGroup
	results := make([]string, 2)
	errs := make([]error, 2)
	wg.Add(2)
	go func() { defer wg.Done(); results[0], errs[0] = applyEvent(ctx, client, 3, 3) }()
	go func() { defer wg.Done(); results[1], errs[1] = applyEvent(ctx, client, 2, 2) }()
	wg.Wait()
	for _, err := range errs {
		if err != nil {
			fmt.Fprintln(os.Stderr, "applyEvent:", err)
			os.Exit(1)
		}
	}
	fmt.Printf("shuffled: seq3/APPROVED -> %s, seq2/REVIEW -> %s\n", results[0], results[1])

	// seq3 may have been rejected as skip-ahead (illegal) — re-apply once seq2 landed
	if results[0] != "applied" {
		var err error
		results[0], err = applyEvent(ctx, client, 3, 3)
		if err != nil {
			fmt.Fprintln(os.Stderr, "seq3 retry:", err)
			os.Exit(1)
		}
		fmt.Println("seq3/APPROVED retry ->", results[0])
	}

	dup, err := applyEvent(ctx, client, 2, 2)
	if err != nil {
		fmt.Fprintln(os.Stderr, "dup apply:", err)
		os.Exit(1)
	}
	fmt.Println("duplicate seq2/REVIEW ->", dup)

	finalSeq, finalState, _, err := readPacked(ctx, client)
	if err != nil {
		fmt.Fprintln(os.Stderr, "read final:", err)
		os.Exit(1)
	}
	fmt.Printf("final: seq=%d state=%s\n", finalSeq, stateNames[finalState])
	if finalSeq != 3 || finalState != 3 {
		fmt.Fprintln(os.Stderr, "BUG: expected seq=3 APPROVED")
		os.Exit(1)
	}
	if dup != "stale" {
		fmt.Fprintln(os.Stderr, "BUG: duplicate must be stale")
		os.Exit(1)
	}
	fmt.Println("INVARIANT OK: stale events rejected, latest sequence wins")
}
