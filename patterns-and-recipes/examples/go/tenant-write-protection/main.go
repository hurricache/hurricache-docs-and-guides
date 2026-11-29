// Tenant data write protection: a tenant's records are writable only by that tenant.
//
// Each tenant's record is owned via a WRITE lock with the tenant's client ID.
// Knowing another tenant's key (prefixes are guessable) does not help: every
// write on a foreign record is denied while the owner holds it (reads stay
// open under WRITE_LOCK). The engine enforces the tenant boundary on every
// operation — not the naming convention.
//
// Run:  go run ./tenant-write-protection   (from patterns-and-recipes/examples/go)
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
	tenantA uint32 = 1001
	tenantB uint32 = 1002
)

var (
	recA = []byte(getEnv("REC_A", "recipe:r24:tenant-a:balance"))
	recB = []byte(getEnv("REC_B", "recipe:r24:tenant-b:balance"))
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

func mustDenied(ctx context.Context, c *hurricache.Client, key []byte, id uint32, what string) {
	if _, err := c.Add(ctx, key, 1, withID(id)); err == nil || status.Code(err) != codes.PermissionDenied {
		fmt.Fprintf(os.Stderr, "%s must be denied, got: %v\n", what, err)
		os.Exit(1)
	}
}

func mustRead(ctx context.Context, c *hurricache.Client, key []byte, id uint32) int64 {
	v, err := c.Get(ctx, key, withID(id))
	if err != nil {
		fmt.Fprintln(os.Stderr, "read:", err)
		os.Exit(1)
	}
	n, _ := v.Int64()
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

	for _, key := range [][]byte{recA, recB} {
		_, _ = client.Remove(ctx, key, hurricache.Options{})
		if _, err := client.Create(ctx, key, hurricache.Int(0), hurricache.Options{}); err != nil {
			fmt.Fprintln(os.Stderr, "seed:", err)
			os.Exit(1)
		}
	}

	// each tenant takes ownership of its own record
	mustLock(ctx, client, recA, tenantA)
	mustLock(ctx, client, recB, tenantB)

	// a tenant writes its own record
	if _, err := client.Add(ctx, recA, 100, withID(tenantA)); err != nil {
		fmt.Fprintln(os.Stderr, "tenant-a add:", err)
		os.Exit(1)
	}

	// knowing the other tenant's key does not help: writes are denied
	mustDenied(ctx, client, recA, tenantB, "tenant-b -> tenant-a write")
	mustDenied(ctx, client, recB, tenantA, "tenant-a -> tenant-b write")

	a, b := mustRead(ctx, client, recA, tenantA), mustRead(ctx, client, recB, tenantB)
	fmt.Printf("records: tenant-a=%d, tenant-b=%d\n", a, b)
	if a != 100 || b != 0 {
		fmt.Fprintln(os.Stderr, "BUG: protection broken:", a, b)
		os.Exit(1)
	}

	if _, err := client.Unlock(ctx, recA, withID(tenantA)); err != nil {
		fmt.Fprintln(os.Stderr, "unlock a:", err)
		os.Exit(1)
	}
	if _, err := client.Unlock(ctx, recB, withID(tenantB)); err != nil {
		fmt.Fprintln(os.Stderr, "unlock b:", err)
		os.Exit(1)
	}
	fmt.Println("INVARIANT OK: cross-tenant writes denied; each tenant's data intact")
}
