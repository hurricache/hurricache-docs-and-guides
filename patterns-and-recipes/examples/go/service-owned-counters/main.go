// Service-owned counters: only the owning service writes; bursts, not holds.
//
// A counter is owned by the metrics service during a short ownership burst:
// lock → atomic adds → unlock. During the burst every other client ID can
// read but gets PermissionDenied on writes; between bursts everyone reads the
// total freely. Short bursts, not a permanent hold, keep the handover crisp.
//
// Run:  go run ./service-owned-counters   (from patterns-and-recipes/examples/go)
// Env:  HURRICACHE_MODE=standalone|cluster (see clients/go/hc)
package main

import (
	"context"
	"fmt"
	"os"
	"time"

	hurricache "github.com/hurricache/hurricache-go-client"
	"google.golang.org/grpc/codes"
	"google.golang.org/grpc/status"
	"hurricache-recipes/clients/go/hc"
)

var counterKey = []byte(getEnv("COUNTER_KEY", "recipe:r25:metrics:api"))

const (
	svcID   uint32 = 42
	otherID uint32 = 7
)

func getEnv(key, fallback string) string {
	if v := os.Getenv(key); v != "" {
		return v
	}
	return fallback
}

func withID(id uint32) hurricache.Options { return hurricache.Options{ClientID: &id} }

func main() {
	ctx, cancel := context.WithTimeout(context.Background(), 30*time.Second)
	defer cancel()

	client, err := hc.Connect()
	if err != nil {
		fmt.Fprintln(os.Stderr, "connect:", err)
		os.Exit(1)
	}
	defer client.Close()

	_, _ = client.Remove(ctx, counterKey, hurricache.Options{})
	if _, err := client.Create(ctx, counterKey, hurricache.Int(0), hurricache.Options{}); err != nil {
		fmt.Fprintln(os.Stderr, "seed:", err)
		os.Exit(1)
	}

	// ownership burst by the owning service: lock -> adds -> unlock
	res, err := client.LockObject(ctx, counterKey, hurricache.WriteLock, 5*time.Second, withID(svcID))
	if err != nil || res.Status != hurricache.LockOK {
		fmt.Fprintln(os.Stderr, "lock:", res.Status, err)
		os.Exit(1)
	}
	if _, err := client.Add(ctx, counterKey, 3, withID(svcID)); err != nil {
		fmt.Fprintln(os.Stderr, "owner add:", err)
		os.Exit(1)
	}

	// during the burst, a foreign service can read but not write
	if v, err := client.Get(ctx, counterKey, withID(otherID)); err != nil {
		fmt.Fprintln(os.Stderr, "foreign read must be allowed, got:", err)
		os.Exit(1)
	} else if n, _ := v.Int64(); n != 3 {
		fmt.Fprintln(os.Stderr, "foreign read must see the mid-burst value 3, got", n)
		os.Exit(1)
	}
	if _, err := client.Add(ctx, counterKey, 100, withID(otherID)); err == nil || status.Code(err) != codes.PermissionDenied {
		fmt.Fprintln(os.Stderr, "foreign write must be denied, got:", err)
		os.Exit(1)
	}

	if _, err := client.Add(ctx, counterKey, 4, withID(svcID)); err != nil {
		fmt.Fprintln(os.Stderr, "owner add:", err)
		os.Exit(1)
	}
	if _, err := client.Unlock(ctx, counterKey, withID(svcID)); err != nil {
		fmt.Fprintln(os.Stderr, "unlock:", err)
		os.Exit(1)
	}

	// between bursts, everyone reads the total freely
	v, err := client.Get(ctx, counterKey, withID(otherID))
	if err != nil {
		fmt.Fprintln(os.Stderr, "read:", err)
		os.Exit(1)
	}
	total, _ := v.Int64()
	fmt.Println("total after burst:", total)
	if total != 7 {
		fmt.Fprintln(os.Stderr, "BUG: only the owner's increments must apply, got", total)
		os.Exit(1)
	}
	fmt.Println("INVARIANT OK: only the owning service wrote; the total is readable between bursts")
}
