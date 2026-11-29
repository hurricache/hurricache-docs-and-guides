// Distributed session registry: TTL expiry, heartbeat refresh, logout race.
//
// A session is a key with a TTL (the session itself expires) holding a version
// number. Heartbeat = CAS(version, version+1) + SetTTL to prolong. Logout
// races with heartbeat — CAS decides; a heartbeat after logout cannot
// resurrect the session.
//
// Run:  go run ./session-registry   (from patterns-and-recipes/examples/go)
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

var sessionKey = []byte(getEnv("SESSION_KEY", "recipe:r10:session:u-1"))

const sessionTTL = 60 * time.Second

func getEnv(key, fallback string) string {
	if v := os.Getenv(key); v != "" {
		return v
	}
	return fallback
}

func isNotFound(err error) bool { return err != nil && status.Code(err) == codes.NotFound }

// readVersion returns (0, false, nil) when the session is gone — "no key" is
// reported explicitly, never as a magic version value.
func readVersion(ctx context.Context, c *hurricache.Client) (int64, bool, error) {
	v, err := c.Get(ctx, sessionKey, hurricache.Options{})
	if err != nil {
		if isNotFound(err) {
			return 0, false, nil
		}
		return 0, false, err
	}
	if v.IsNone() {
		return 0, false, nil
	}
	version, err := v.Int64()
	return version, err == nil, err
}

func heartbeat(ctx context.Context, c *hurricache.Client) (string, error) {
	outcome := "contention"
	var version int64
	read := false
	_, err := hc.CASRetry(func() (bool, error) {
		if !read {
			// exactly one read per retry loop; conflicts reuse the observed value
			var alive bool
			var err error
			version, alive, err = readVersion(ctx, c)
			if err != nil {
				return false, err
			}
			read = true
			if !alive {
				outcome = "expired"
				return true, nil
			}
		}
		res, err := c.CompareAndSet(ctx, sessionKey, version, version+1, hurricache.Options{})
		if err != nil {
			if isNotFound(err) {
				outcome = "expired"
				return true, nil
			}
			return false, err
		}
		if res.Swapped {
			ttl := sessionTTL
			if _, err := c.SetTTL(ctx, sessionKey, ttl, hurricache.Options{}); err != nil {
				if isNotFound(err) {
					// logout won between our CAS and the TTL refresh
					outcome = "expired"
					return true, nil
				}
				return false, err
			}
			outcome = "alive"
			return true, nil
		}
		// CAS returns the observed old value: retry without an extra Get
		if res.Expected != nil {
			if v, verr := res.Expected.Int64(); verr == nil {
				version = v
			}
		}
		return false, nil
	}, 100)
	return outcome, err
}

func logout(ctx context.Context, c *hurricache.Client) (string, error) {
	if _, err := c.Remove(ctx, sessionKey, hurricache.Options{}); err != nil {
		// only NotFound means "already gone"; anything else is a real error
		if isNotFound(err) {
			return "already gone", nil
		}
		return "", err
	}
	return "logged out", nil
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

	_, _ = client.Remove(ctx, sessionKey, hurricache.Options{})
	ttl := sessionTTL
	if _, err := client.Create(ctx, sessionKey, hurricache.Int(1),
		hurricache.Options{TTL: &ttl}); err != nil {
		fmt.Fprintln(os.Stderr, "register:", err)
		os.Exit(1)
	}
	fmt.Println("registered: ttl=60s")

	// heartbeat keeps the session alive and bumps the version
	for i := 0; i < 2; i++ {
		out, err := heartbeat(ctx, client)
		if err != nil {
			fmt.Fprintln(os.Stderr, "heartbeat:", err)
			os.Exit(1)
		}
		fmt.Print("heartbeat: ", out, " ")
	}
	fmt.Println()

	// Race: logout vs heartbeat — exactly one terminal outcome
	var wg sync.WaitGroup
	results := make([]string, 2)
	var logoutErr, hbErr error
	wg.Add(2)
	go func() { defer wg.Done(); results[0], logoutErr = logout(ctx, client) }()
	go func() { defer wg.Done(); results[1], hbErr = heartbeat(ctx, client) }()
	wg.Wait()
	if logoutErr != nil {
		fmt.Fprintln(os.Stderr, "logout:", logoutErr)
		os.Exit(1)
	}
	if hbErr != nil {
		fmt.Fprintln(os.Stderr, "heartbeat:", hbErr)
		os.Exit(1)
	}
	fmt.Printf("race: logout -> %s, heartbeat -> %s\n", results[0], results[1])

	version, alive, err := readVersion(ctx, client)
	if err != nil {
		fmt.Fprintln(os.Stderr, "read final:", err)
		os.Exit(1)
	}
	if alive {
		fmt.Printf("final: alive, version=%d\n", version)
		if results[1] != "alive" {
			fmt.Fprintln(os.Stderr, "BUG: heartbeat won — session must be alive, got", results[1])
			os.Exit(1)
		}
	} else {
		fmt.Println("final: session is gone")
		if results[0] != "logged out" {
			fmt.Fprintln(os.Stderr, "BUG: logout won — session must be gone, got", results[0])
			os.Exit(1)
		}
		// A late heartbeat on a dead session must not resurrect it
		late, err := heartbeat(ctx, client)
		if err != nil {
			fmt.Fprintln(os.Stderr, "late heartbeat:", err)
			os.Exit(1)
		}
		if late != "expired" {
			fmt.Fprintln(os.Stderr, "BUG: dead session must not resurrect, got", late)
			os.Exit(1)
		}
		fmt.Println("late heartbeat after logout ->", late)
	}
	fmt.Println("INVARIANT OK: logout and heartbeat serialized; no resurrection after logout")
}
