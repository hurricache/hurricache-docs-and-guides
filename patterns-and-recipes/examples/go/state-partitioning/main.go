// Distributed state partitioning by owner: keys belong to services by partition.
//
// The keyspace is partitioned: ownerOf(key) maps a key to the service that
// owns it (client ID 101 or 102). Each service holds WRITE locks on its
// partition's keys. A write routed to the wrong service is denied by the
// engine — the partition boundary is enforced, not just computed on the
// caller side.
//
// Run:  go run ./state-partitioning   (from patterns-and-recipes/examples/go)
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
	svc1 uint32 = 101
	svc2 uint32 = 102
)

var keys = [][]byte{
	[]byte(getEnv("K0", "recipe:r28:k0")),
	[]byte(getEnv("K1", "recipe:r28:k1")),
}

func getEnv(key, fallback string) string {
	if v := os.Getenv(key); v != "" {
		return v
	}
	return fallback
}

// ownerOf is the partition function: the owning service's client ID for a key.
func ownerOf(key []byte) uint32 {
	sum := 0
	for _, b := range key {
		sum += int(b)
	}
	if sum%2 == 0 {
		return svc1
	}
	return svc2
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

	for _, key := range keys {
		_, _ = client.Remove(ctx, key, hurricache.Options{})
		if _, err := client.Create(ctx, key, hurricache.Int(0), hurricache.Options{}); err != nil {
			fmt.Fprintln(os.Stderr, "seed:", err)
			os.Exit(1)
		}
	}

	// each service owns the keys of its partition
	for _, key := range keys {
		res, err := client.LockObject(ctx, key, hurricache.WriteLock, 10*time.Second, withID(ownerOf(key)))
		if err != nil || res.Status != hurricache.LockOK {
			fmt.Fprintln(os.Stderr, "lock:", res.Status, err)
			os.Exit(1)
		}
	}

	// correctly routed writes: each key is written by its partition owner
	for _, key := range keys {
		if _, err := client.Add(ctx, key, 1, withID(ownerOf(key))); err != nil {
			fmt.Fprintln(os.Stderr, "owner write:", err)
			os.Exit(1)
		}
	}

	// a misrouted write: any key written with the WRONG owner id
	key := keys[0]
	wrongOwner := svc1
	if ownerOf(key) == svc1 {
		wrongOwner = svc2
	}
	if _, err := client.Add(ctx, key, 1, withID(wrongOwner)); err == nil || status.Code(err) != codes.PermissionDenied {
		fmt.Fprintln(os.Stderr, "misrouted write must be denied, got:", err)
		os.Exit(1)
	}

	for _, key := range keys {
		v, err := client.Get(ctx, key, withID(ownerOf(key)))
		if err != nil {
			fmt.Fprintln(os.Stderr, "read:", err)
			os.Exit(1)
		}
		n, _ := v.Int64()
		if n != 1 {
			fmt.Fprintln(os.Stderr, "BUG: only owner writes must land, got", n, "for", string(key))
			os.Exit(1)
		}
		if _, err := client.Unlock(ctx, key, withID(ownerOf(key))); err != nil {
			fmt.Fprintln(os.Stderr, "unlock:", err)
			os.Exit(1)
		}
	}
	fmt.Println("final: every partition key == 1")
	fmt.Println("INVARIANT OK: every key was written only by its partition owner")
}
