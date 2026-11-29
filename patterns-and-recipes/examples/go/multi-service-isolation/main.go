// Multi-service state isolation: each service owns its keys; cross writes denied.
//
// Service A (client ID 100) and service B (client ID 200) each take a WRITE
// lock on their own state key. While the locks are active, A cannot write to
// B's key and vice versa — the engine enforces the boundary on every
// operation, not by convention.
//
// Run:  go run ./multi-service-isolation   (from patterns-and-recipes/examples/go)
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

const (
	svcA uint32 = 100
	svcB uint32 = 200
)

var (
	keyA = []byte(getEnv("KEY_A", "recipe:r22:state:svc-a"))
	keyB = []byte(getEnv("KEY_B", "recipe:r22:state:svc-b"))
)

func getEnv(key, fallback string) string {
	if v := os.Getenv(key); v != "" {
		return v
	}
	return fallback
}

func withID(id uint32) hurricache.Options { return hurricache.Options{ClientID: &id} }

func mustLock(ctx context.Context, c *hurricache.Client, key []byte, id uint32) {
	res, err := c.LockObject(ctx, key, hurricache.WriteLock, 10*time.Second, withID(id))
	if err != nil || res.Status != hurricache.LockOK {
		fmt.Fprintln(os.Stderr, "lock:", res.Status, err)
		os.Exit(1)
	}
}

func mustRead(ctx context.Context, c *hurricache.Client, key []byte, id uint32) int64 {
	v, err := c.Get(ctx, key, withID(id))
	if err != nil {
		fmt.Fprintln(os.Stderr, "read:", err)
		os.Exit(1)
	}
	n, err := v.Int64()
	if err != nil {
		fmt.Fprintln(os.Stderr, "parse:", err)
		os.Exit(1)
	}
	return n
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

	for _, key := range [][]byte{keyA, keyB} {
		_, _ = client.Remove(ctx, key, hurricache.Options{})
		if _, err := client.Create(ctx, key, hurricache.Int(0), hurricache.Options{}); err != nil {
			fmt.Fprintln(os.Stderr, "seed:", err)
			os.Exit(1)
		}
	}

	// each service owns its own key
	mustLock(ctx, client, keyA, svcA)
	mustLock(ctx, client, keyB, svcB)

	// each service modifies its own state freely
	if _, err := client.Add(ctx, keyA, 10, withID(svcA)); err != nil {
		fmt.Fprintln(os.Stderr, "svc-a add:", err)
		os.Exit(1)
	}
	if _, err := client.Add(ctx, keyB, 20, withID(svcB)); err != nil {
		fmt.Fprintln(os.Stderr, "svc-b add:", err)
		os.Exit(1)
	}

	// cross-service writes are denied by the engine
	if _, err := client.Add(ctx, keyB, 999, withID(svcA)); err == nil || status.Code(err) != codes.PermissionDenied {
		fmt.Fprintln(os.Stderr, "svc-a -> svc-b write must be denied, got:", err)
		os.Exit(1)
	}
	if _, err := client.Add(ctx, keyA, 999, withID(svcB)); err == nil || status.Code(err) != codes.PermissionDenied {
		fmt.Fprintln(os.Stderr, "svc-b -> svc-a write must be denied, got:", err)
		os.Exit(1)
	}

	a, b := mustRead(ctx, client, keyA, svcA), mustRead(ctx, client, keyB, svcB)
	fmt.Printf("state: svc-a=%d, svc-b=%d\n", a, b)
	if a != 10 || b != 20 {
		fmt.Fprintln(os.Stderr, "BUG: isolation broken:", a, b)
		os.Exit(1)
	}

	if _, err := client.Unlock(ctx, keyA, withID(svcA)); err != nil {
		fmt.Fprintln(os.Stderr, "unlock a:", err)
		os.Exit(1)
	}
	if _, err := client.Unlock(ctx, keyB, withID(svcB)); err != nil {
		fmt.Fprintln(os.Stderr, "unlock b:", err)
		os.Exit(1)
	}
	fmt.Println("INVARIANT OK: each service changed only its own key; cross writes were denied")
}
