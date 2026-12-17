// Reliable queue handoff with atomic MOVE, including an explicit retry.
//
// Run:  go run ./reliable-queue-move (from patterns-and-recipes/examples/go)
// Env:  HURRICACHE_MODE=standalone|cluster (see clients/go/hc)
// The queue and current-job keys must satisfy MOVE's partition placement rules.
package main

import (
	"context"
	"fmt"
	"math"
	"os"
	"time"

	hurricache "github.com/hurricache/hurricache-go-client"
	"hurricache-recipes/clients/go/hc"
)

var queueKey = []byte(getEnv("QUEUE_KEY", "recipe:r29:pending"))
var currentKey = []byte(getEnv("CURRENT_KEY", "recipe:r29:current"))
var queueHint *hurricache.KeyHint
var currentHint *hurricache.KeyHint

func getEnv(key, fallback string) string {
	if value := os.Getenv(key); value != "" {
		return value
	}
	return fallback
}

func claim(ctx context.Context, client *hurricache.Client) ([]byte, error) {
	result, err := client.Move(ctx,
		hurricache.MoveEndpoint{Key: queueKey, Selector: uint64(0), Hint: queueHint},
		hurricache.MoveEndpoint{Key: currentKey, Hint: currentHint},
		hurricache.MoveOptions{ReturnValue: true})
	if err != nil {
		return nil, err
	}
	if result.Status == hurricache.MoveSrcNotFound {
		return nil, nil
	}
	if !result.Success() {
		return nil, fmt.Errorf("move: %s", result.GetMessage())
	}
	if result.Hint != nil {
		currentHint = result.Hint
	}
	if result.Value == nil || result.Value.Value == nil {
		return nil, fmt.Errorf("move returned no value")
	}
	return result.Value.Value.Bytes()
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
	_, _ = client.Remove(ctx, queueKey, hurricache.Options{})
	_, _ = client.Remove(ctx, currentKey, hurricache.Options{})
	queueHint, err = client.CreateQueue(ctx, queueKey, []hurricache.Variant{
		hurricache.Bytes([]byte("job-1")),
	}, hurricache.Options{})
	if err != nil {
		fmt.Fprintln(os.Stderr, "create queue:", err)
		os.Exit(1)
	}
	if queueHint == nil || queueHint.WeakHash == nil {
		fmt.Fprintln(os.Stderr, "queue returned no weak hash")
		os.Exit(1)
	}
	currentHint = &hurricache.KeyHint{WeakHash: hurricache.Ptr(*queueHint.WeakHash)}
	_, _ = client.Remove(ctx, currentKey, hurricache.Options{Hint: currentHint})

	job, err := claim(ctx, client)
	if err != nil || string(job) != "job-1" {
		fmt.Fprintln(os.Stderr, "claim:", string(job), err)
		os.Exit(1)
	}
	fmt.Println("claimed:", string(job))

	retry, err := client.Move(ctx,
		hurricache.MoveEndpoint{Key: currentKey, Hint: currentHint},
		hurricache.MoveEndpoint{Key: queueKey, Selector: uint64(math.MaxUint64), Hint: queueHint},
		hurricache.MoveOptions{ReturnValue: true})
	if err != nil || !retry.Success() {
		fmt.Fprintln(os.Stderr, "retry:", retry.GetMessage(), err)
		os.Exit(1)
	}
	fmt.Println("returned to the pending tail for retry")

	job, err = claim(ctx, client)
	if err != nil || string(job) != "job-1" {
		fmt.Fprintln(os.Stderr, "second claim:", string(job), err)
		os.Exit(1)
	}
	if _, err = client.Remove(ctx, currentKey, hurricache.Options{Hint: currentHint}); err != nil {
		fmt.Fprintln(os.Stderr, "complete:", err)
		os.Exit(1)
	}
	size, err := client.GetSize(ctx, queueKey, hurricache.Options{})
	if err != nil || size != 0 {
		fmt.Fprintln(os.Stderr, "queue size:", size, err)
		os.Exit(1)
	}
	fmt.Println("INVARIANT OK: claim, retry, second claim and completion preserve the job")
}
