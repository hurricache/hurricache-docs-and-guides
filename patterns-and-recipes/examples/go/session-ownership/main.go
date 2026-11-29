// Distributed session ownership: one node writes the session; failover by lock expiry.
//
// The node serving a user owns the session key: a WRITE lock with the node's
// client ID. While it is active, other nodes get CantLock on acquire and
// PermissionDenied on writes. The lock lives `duration` seconds; if the owner
// dies, it stops re-locking, the lock expires by itself, and the failover node
// takes over — after which the old owner's writes are denied too (split-brain
// protection).
//
// Run:  go run ./session-ownership   (from patterns-and-recipes/examples/go)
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

var sessionKey = []byte(getEnv("SESSION_KEY", "recipe:r23:session:u-1"))

const (
	node1 uint32 = 101
	node2 uint32 = 102
)

const ownership = 2 * time.Second

func getEnv(key, fallback string) string {
	if v := os.Getenv(key); v != "" {
		return v
	}
	return fallback
}

func withID(id uint32) hurricache.Options { return hurricache.Options{ClientID: &id} }

func takeOver(ctx context.Context, c *hurricache.Client, node uint32) hurricache.LockStatus {
	res, err := c.LockObject(ctx, sessionKey, hurricache.WriteLock, ownership, withID(node))
	if err != nil {
		fmt.Fprintln(os.Stderr, "lock:", err)
		os.Exit(1)
	}
	return res.Status
}

func mustAdd(ctx context.Context, c *hurricache.Client, node uint32, delta int64) {
	if _, err := c.Add(ctx, sessionKey, delta, withID(node)); err != nil {
		fmt.Fprintln(os.Stderr, "add:", err)
		os.Exit(1)
	}
}

func mustDenied(ctx context.Context, c *hurricache.Client, node uint32, what string) {
	if _, err := c.Add(ctx, sessionKey, 1, withID(node)); status.Code(err) != codes.PermissionDenied {
		fmt.Fprintf(os.Stderr, "%s must be denied, got: %v\n", what, err)
		os.Exit(1)
	}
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

	// a previous run may leave residual ownership: retry the seed until it expires
	seeded := false
	for i := 0; i < 10 && !seeded; i++ {
		_, _ = client.Remove(ctx, sessionKey, hurricache.Options{})
		if _, err := client.Create(ctx, sessionKey, hurricache.Int(0), hurricache.Options{}); err == nil {
			seeded = true
		} else if status.Code(err) != codes.AlreadyExists {
			fmt.Fprintln(os.Stderr, "seed:", err)
			os.Exit(1)
		} else {
			time.Sleep(500 * time.Millisecond)
		}
	}
	if !seeded {
		fmt.Fprintln(os.Stderr, "cannot seed the session key")
		os.Exit(1)
	}

	// node-1 owns the session and works with it
	if takeOver(ctx, client, node1) != hurricache.LockOK {
		fmt.Fprintln(os.Stderr, "node-1 must take ownership")
		os.Exit(1)
	}
	mustAdd(ctx, client, node1, 1)

	// the live owner extends the ownership before it lapses (re-lock)
	time.Sleep(ownership - time.Second)
	if takeOver(ctx, client, node1) != hurricache.LockOK {
		fmt.Fprintln(os.Stderr, "re-lock by the owner must succeed")
		os.Exit(1)
	}
	mustAdd(ctx, client, node1, 1)

	// failover attempt while the owner is alive: politely refused
	if takeOver(ctx, client, node2) != hurricache.CantLock {
		fmt.Fprintln(os.Stderr, "node-2 must get CantLock while node-1 owns")
		os.Exit(1)
	}
	mustDenied(ctx, client, node2, "standby write")

	// node-1 dies: it stops re-locking, the ownership expires by itself
	time.Sleep(ownership + 1500*time.Millisecond)

	// node-2 takes over — and the late node-1 loses its write rights too
	if takeOver(ctx, client, node2) != hurricache.LockOK {
		fmt.Fprintln(os.Stderr, "node-2 must take over after expiry")
		os.Exit(1)
	}
	mustAdd(ctx, client, node2, 1)
	v, err := client.Get(ctx, sessionKey, withID(node2))
	if err != nil {
		fmt.Fprintln(os.Stderr, "read:", err)
		os.Exit(1)
	}
	n, _ := v.Int64()
	if n != 3 {
		fmt.Fprintln(os.Stderr, "BUG: expected counter 3, got", n)
		os.Exit(1)
	}
	mustDenied(ctx, client, node1, "late old owner write")

	fmt.Printf("final: counter=%d, owner=node-2\n", n)
	fmt.Println("INVARIANT OK: single writer at a time; takeover after expiry; old owner fenced off")
}
