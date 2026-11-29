// Workflow step ownership: each step is owned by exactly one service at a time.
//
// A workflow document moves through steps owned by different services. A step
// is a short ownership burst: lock with the service's client ID →
// read-check-advance → unlock (handover). While a step is owned, a competing
// service gets CantLock and its operations are denied — no mid-step
// interference.
//
// Run:  go run ./workflow-step-ownership   (from patterns-and-recipes/examples/go)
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

var docKey = []byte(getEnv("DOC_KEY", "recipe:r26:order:1"))

const (
	validateID uint32 = 11
	chargeID   uint32 = 22
)

func getEnv(key, fallback string) string {
	if v := os.Getenv(key); v != "" {
		return v
	}
	return fallback
}

func withID(id uint32) hurricache.Options { return hurricache.Options{ClientID: &id} }

// doStep runs one workflow step as an ownership burst. Returns "done" or "busy".
func doStep(ctx context.Context, c *hurricache.Client, svc uint32, expect int64, hold time.Duration) (string, error) {
	res, err := c.LockObject(ctx, docKey, hurricache.WriteLock, 5*time.Second, withID(svc))
	if err != nil {
		return "", err
	}
	if res.Status != hurricache.LockOK {
		return "busy", nil // CantLock: another service owns the step right now
	}
	defer func() { _, _ = c.Unlock(ctx, docKey, withID(svc)) }() // handover

	if hold > 0 {
		time.Sleep(hold) // work on the step while owned
	}
	v, err := c.Get(ctx, docKey, withID(svc))
	if err != nil {
		return "", err
	}
	current, err := v.Int64()
	if err != nil {
		return "", err
	}
	if current != expect {
		return "", fmt.Errorf("unexpected state %d", current)
	}
	if _, err := c.Add(ctx, docKey, 1, withID(svc)); err != nil {
		return "", err
	}
	return "done", nil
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
	if _, err := client.Create(ctx, docKey, hurricache.Int(0), hurricache.Options{}); err != nil {
		fmt.Fprintln(os.Stderr, "seed:", err)
		os.Exit(1)
	}

	// svc-validate starts step 0→1; svc-charge races in mid-step and is refused
	var wg sync.WaitGroup
	results := make([]string, 2)
	errs := make([]error, 2)
	wg.Add(2)
	go func() { defer wg.Done(); results[0], errs[0] = doStep(ctx, client, validateID, 0, 250*time.Millisecond) }()
	time.Sleep(50 * time.Millisecond)
	go func() { defer wg.Done(); results[1], errs[1] = doStep(ctx, client, chargeID, 1, 0) }()
	wg.Wait()
	for _, err := range errs {
		if err != nil {
			fmt.Fprintln(os.Stderr, "step:", err)
			os.Exit(1)
		}
	}
	fmt.Printf("validate step -> %s, concurrent charge step -> %s\n", results[0], results[1])
	if results[0] != "done" || results[1] != "busy" {
		fmt.Fprintln(os.Stderr, "BUG: step owner must not be disturbed, got", results)
		os.Exit(1)
	}

	// after the handover the next service takes its step
	r3, err := doStep(ctx, client, chargeID, 1, 0)
	if err != nil {
		fmt.Fprintln(os.Stderr, "charge step:", err)
		os.Exit(1)
	}
	fmt.Println("charge step after handover ->", r3)

	v, err := client.Get(ctx, docKey, hurricache.Options{})
	if err != nil {
		fmt.Fprintln(os.Stderr, "read final:", err)
		os.Exit(1)
	}
	final, _ := v.Int64()
	fmt.Println("final state:", final)
	if r3 != "done" || final != 2 {
		fmt.Fprintln(os.Stderr, "BUG: steps must apply in order 0→1→2, got", r3, final)
		os.Exit(1)
	}
	fmt.Println("INVARIANT OK: steps ran in order, each owned by exactly one service at a time")
}
