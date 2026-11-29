// Per-key ownership: one client owns the key; others read but never write.
//
// Ownership is a WRITE lock taken with the owner's client ID: while the lock
// is active, only the owner writes; every other client ID reads freely and
// gets PermissionDenied on writes. The lock lives `duration` seconds and
// expires by itself; the owner can extend it (re-lock). Unlock returns full
// access to everyone.
//
// Run:  go run ./per-key-ownership   (from patterns-and-recipes/examples/go)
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

var stateKey = []byte(getEnv("OWNERSHIP_KEY", "recipe:r21:state"))

const (
	ownerID uint32 = 100
	otherID uint32 = 200
)

func getEnv(key, fallback string) string {
	if v := os.Getenv(key); v != "" {
		return v
	}
	return fallback
}

func withID(id uint32) hurricache.Options { return hurricache.Options{ClientID: &id} }

func readInt(ctx context.Context, c *hurricache.Client, o hurricache.Options) (int64, error) {
	v, err := c.Get(ctx, stateKey, o)
	if err != nil {
		return 0, err
	}
	return v.Int64()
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

	_, _ = client.Remove(ctx, stateKey, hurricache.Options{})
	if _, err := client.Create(ctx, stateKey, hurricache.Int(0), withID(ownerID)); err != nil {
		fmt.Fprintln(os.Stderr, "seed:", err)
		os.Exit(1)
	}

	// owner takes ownership: a WRITE lock with its client ID
	res, err := client.LockObject(ctx, stateKey, hurricache.WriteLock, 10*time.Second, withID(ownerID))
	if err != nil || res.Status != hurricache.LockOK {
		fmt.Fprintln(os.Stderr, "owner lock:", res.Status, err)
		os.Exit(1)
	}

	// while owned, the other client can read but not write
	if _, err := client.Get(ctx, stateKey, withID(otherID)); err != nil {
		fmt.Fprintln(os.Stderr, "other read must be allowed, got:", err)
		os.Exit(1)
	}
	if _, err := client.Add(ctx, stateKey, 1, withID(otherID)); status.Code(err) != codes.PermissionDenied {
		fmt.Fprintln(os.Stderr, "other write must be denied, got:", err)
		os.Exit(1)
	}

	// a competing lock attempt is a normal CantLock, not an error
	res, err = client.LockObject(ctx, stateKey, hurricache.WriteLock, 10*time.Second, withID(otherID))
	if err != nil || res.Status != hurricache.CantLock {
		fmt.Fprintln(os.Stderr, "other lock must be CantLock, got:", res.Status, err)
		os.Exit(1)
	}

	// the owner works freely
	if _, err := client.Add(ctx, stateKey, 5, withID(ownerID)); err != nil {
		fmt.Fprintln(os.Stderr, "owner add:", err)
		os.Exit(1)
	}
	v, err := readInt(ctx, client, withID(ownerID))
	if err != nil || v != 5 {
		fmt.Fprintln(os.Stderr, "owner read: want 5, got", v, err)
		os.Exit(1)
	}

	// release: ownership ends, everyone gets access back
	unlock, err := client.Unlock(ctx, stateKey, withID(ownerID))
	if err != nil || unlock != hurricache.LockOK {
		fmt.Fprintln(os.Stderr, "unlock:", unlock, err)
		os.Exit(1)
	}
	if _, err := client.Add(ctx, stateKey, 1, withID(otherID)); err != nil {
		fmt.Fprintln(os.Stderr, "other add after release:", err)
		os.Exit(1)
	}
	v, err = readInt(ctx, client, withID(otherID))
	if err != nil || v != 6 {
		fmt.Fprintln(os.Stderr, "other read: want 6, got", v, err)
		os.Exit(1)
	}

	fmt.Println("INVARIANT OK: only the owner touched the key while owned; access returned after release")
}
