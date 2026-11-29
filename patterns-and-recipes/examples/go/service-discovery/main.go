// Service discovery & health registry: registered vs alive, dead instances filtered.
//
// Registration and health are separate: a SET holds the registered instance
// ids of a service, and each instance owns an alive key with a TTL refreshed
// by heartbeats. Discovery reads the SET and keeps only members whose alive
// key still exists — a silently dead instance expires by itself.
//
// Run:  go run ./service-discovery   (from patterns-and-recipes/examples/go)
// Env:  HURRICACHE_MODE=standalone|cluster (see clients/go/hc)
package main

import (
	"context"
	"fmt"
	"os"
	"sort"
	"sync"
	"time"

	hurricache "github.com/hurricache/hurricache-go-client"
	"google.golang.org/grpc/codes"
	"google.golang.org/grpc/status"
	"hurricache-recipes/clients/go/hc"
)

var setKey = []byte(getEnv("SVC_KEY", "recipe:r18:svc:payments:instances"))

const aliveTTL = time.Second

func getEnv(key, fallback string) string {
	if v := os.Getenv(key); v != "" {
		return v
	}
	return fallback
}

func aliveKey(instance string) []byte { return []byte("recipe:r18:alive:" + instance) }

func register(ctx context.Context, c *hurricache.Client, instance string) error {
	// idempotent: SET dedups the member; the alive key restarts its TTL
	if _, err := c.AddElementUnordered(ctx, setKey,
		[]hurricache.Variant{hurricache.Bytes([]byte(instance))}, hurricache.Options{}); err != nil {
		return err
	}
	ttl := aliveTTL
	if _, err := c.Create(ctx, aliveKey(instance), hurricache.Int(1), hurricache.Options{TTL: &ttl}); err != nil {
		if status.Code(err) != codes.AlreadyExists {
			return err
		}
		if _, err := c.SetTTL(ctx, aliveKey(instance), ttl, hurricache.Options{}); err != nil {
			return err
		}
	}
	return nil
}

func heartbeat(ctx context.Context, c *hurricache.Client, instance string) (string, error) {
	if _, err := c.SetTTL(ctx, aliveKey(instance), aliveTTL, hurricache.Options{}); err != nil {
		if status.Code(err) == codes.NotFound {
			return "dead", nil
		}
		return "", err
	}
	return "alive", nil
}

func discover(ctx context.Context, c *hurricache.Client) ([]string, error) {
	members, err := c.GetSet(ctx, setKey, hurricache.Options{})
	if err != nil {
		return nil, err
	}
	var out []string
	for _, m := range members {
		b, err := m.Bytes()
		if err != nil {
			return nil, err
		}
		alive, err := c.ExistKey(ctx, aliveKey(string(b)), hurricache.Options{})
		if err != nil {
			return nil, err
		}
		if alive {
			out = append(out, string(b))
		}
	}
	sort.Strings(out)
	return out, nil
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

	_, _ = client.Remove(ctx, setKey, hurricache.Options{})
	for _, inst := range []string{"i-1", "i-2"} {
		_, _ = client.Remove(ctx, aliveKey(inst), hurricache.Options{})
	}
	if _, err := client.CreateSet(ctx, setKey,
		[]hurricache.Variant{hurricache.Bytes([]byte("i-1"))}, hurricache.Options{}); err != nil {
		fmt.Fprintln(os.Stderr, "create:", err)
		os.Exit(1)
	}
	for _, inst := range []string{"i-1", "i-2"} {
		// SET dedups the member; register creates the alive key
		if err := register(ctx, client, inst); err != nil {
			fmt.Fprintln(os.Stderr, "register:", err)
			os.Exit(1)
		}
	}

	// both instances heartbeat concurrently
	var wg sync.WaitGroup
	errs := make([]error, 2)
	for i, inst := range []string{"i-1", "i-2"} {
		wg.Add(1)
		go func(idx int, instance string) {
			defer wg.Done()
			for j := 0; j < 3 && errs[idx] == nil; j++ {
				_, errs[idx] = heartbeat(ctx, client, instance)
			}
		}(i, inst)
	}
	wg.Wait()
	for _, err := range errs {
		if err != nil {
			fmt.Fprintln(os.Stderr, "heartbeat:", err)
			os.Exit(1)
		}
	}
	fmt.Println("both instances heartbeated 3 times")

	// i-2 dies silently: it stops heartbeating; i-1 keeps going,
	// so its alive key outlives i-2's by the TTL margin
	for i := 0; i < 4; i++ {
		time.Sleep(400 * time.Millisecond)
		if _, err := heartbeat(ctx, client, "i-1"); err != nil {
			fmt.Fprintln(os.Stderr, "heartbeat:", err)
			os.Exit(1)
		}
	}
	alive, err := discover(ctx, client)
	if err != nil {
		fmt.Fprintln(os.Stderr, "discover:", err)
		os.Exit(1)
	}
	fmt.Println("discover after i-2 died:", alive)
	if len(alive) != 1 || alive[0] != "i-1" {
		fmt.Fprintln(os.Stderr, "BUG: dead instance must be filtered, got", alive)
		os.Exit(1)
	}

	// i-2 comes back: re-registers and reappears in discovery
	if err := register(ctx, client, "i-2"); err != nil {
		fmt.Fprintln(os.Stderr, "re-register:", err)
		os.Exit(1)
	}
	back, err := discover(ctx, client)
	if err != nil {
		fmt.Fprintln(os.Stderr, "discover:", err)
		os.Exit(1)
	}
	fmt.Println("discover after i-2 re-registered:", back)
	if len(back) != 2 || back[0] != "i-1" || back[1] != "i-2" {
		fmt.Fprintln(os.Stderr, "BUG: re-registered instance must reappear, got", back)
		os.Exit(1)
	}
	fmt.Println("INVARIANT OK: discovery returns only live instances; death and return are handled")
}
