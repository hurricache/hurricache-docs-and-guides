// Protected configuration: only the config service writes; long ownership by re-lock.
//
// The config service holds the config key long-term: a WRITE lock renewed by
// periodic re-lock. While it is alive, other writers get CantLock on acquire
// and PermissionDenied on writes. When the service goes silent (shutdown),
// the lock expires and another writer can take over — ownership follows
// liveness.
//
// Run:  go run ./protected-configuration   (from patterns-and-recipes/examples/go)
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

var configKey = []byte(getEnv("CONFIG_KEY", "recipe:r27:config:app"))

const (
	cfgSvcID uint32 = 1
	otherID  uint32 = 2
)

const hold = 2 * time.Second

func getEnv(key, fallback string) string {
	if v := os.Getenv(key); v != "" {
		return v
	}
	return fallback
}

func withID(id uint32) hurricache.Options { return hurricache.Options{ClientID: &id} }

func lock(ctx context.Context, c *hurricache.Client, id uint32) hurricache.LockStatus {
	res, err := c.LockObject(ctx, configKey, hurricache.WriteLock, hold, withID(id))
	if err != nil {
		fmt.Fprintln(os.Stderr, "lock:", err)
		os.Exit(1)
	}
	return res.Status
}

func mustAdd(ctx context.Context, c *hurricache.Client, id uint32, delta int64) {
	if _, err := c.Add(ctx, configKey, delta, withID(id)); err != nil {
		fmt.Fprintln(os.Stderr, "add:", err)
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
		_, _ = client.Remove(ctx, configKey, hurricache.Options{})
		if _, err := client.Create(ctx, configKey, hurricache.Int(1), hurricache.Options{}); err == nil {
			seeded = true
		} else if status.Code(err) != codes.AlreadyExists {
			fmt.Fprintln(os.Stderr, "seed:", err)
			os.Exit(1)
		} else {
			time.Sleep(500 * time.Millisecond)
		}
	}
	if !seeded {
		fmt.Fprintln(os.Stderr, "cannot seed the config key")
		os.Exit(1)
	}

	// the config service takes long-term ownership
	if lock(ctx, client, cfgSvcID) != hurricache.LockOK {
		fmt.Fprintln(os.Stderr, "config service must take ownership")
		os.Exit(1)
	}
	mustAdd(ctx, client, cfgSvcID, 1) // publish version 2

	// while the owner is alive, another writer is refused on both paths
	if lock(ctx, client, otherID) != hurricache.CantLock {
		fmt.Fprintln(os.Stderr, "other writer must get CantLock")
		os.Exit(1)
	}
	if _, err := client.Add(ctx, configKey, 10, withID(otherID)); status.Code(err) != codes.PermissionDenied {
		fmt.Fprintln(os.Stderr, "foreign write must be denied, got:", err)
		os.Exit(1)
	}

	// the owner keeps the ownership alive while it works: periodic re-lock
	if lock(ctx, client, cfgSvcID) != hurricache.LockOK {
		fmt.Fprintln(os.Stderr, "re-lock by the owner must succeed")
		os.Exit(1)
	}
	mustAdd(ctx, client, cfgSvcID, 1) // publish version 3

	// the service goes silent (shutdown): no more re-lock, the hold expires
	time.Sleep(hold + 1500*time.Millisecond)

	// now another writer can take over
	if lock(ctx, client, otherID) != hurricache.LockOK {
		fmt.Fprintln(os.Stderr, "takeover must succeed after the silence")
		os.Exit(1)
	}
	mustAdd(ctx, client, otherID, 1) // publish version 4
	v, err := client.Get(ctx, configKey, withID(otherID))
	if err != nil {
		fmt.Fprintln(os.Stderr, "read:", err)
		os.Exit(1)
	}
	version, _ := v.Int64()
	fmt.Printf("final: version=%d, owner=writer-2\n", version)
	if version != 4 {
		fmt.Fprintln(os.Stderr, "BUG: versions 2..4 must land in order, got", version)
		os.Exit(1)
	}
	fmt.Println("INVARIANT OK: only the owning service wrote; takeover followed its silence")
}
