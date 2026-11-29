// Frequency capping: at most CAP impressions per user per tenant per window.
//
// The impression counter lives under a tenant-scoped key fc:<tenant>:<user>
// with a TTL equal to the capping window — the window resets itself. The
// admission decision is made solely by the atomic Add return value
// (pre-increment): values 0..CAP-1 are shown. Tenant prefixes isolate
// counters: the same user id in two tenants caps independently.
//
// Run:  go run ./frequency-capping   (from patterns-and-recipes/examples/go)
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

const (
	cap     = 5
	windowS = 2
	userID  = "u-1"
)

func getEnv(key, fallback string) string {
	if v := os.Getenv(key); v != "" {
		return v
	}
	return fallback
}

func counterKey(tenant, user string) []byte {
	return []byte("recipe:r16:fc:" + tenant + ":" + user)
}

func toInt64(v any) (int64, error) {
	switch value := v.(type) {
	case int64:
		return value, nil
	case hurricache.Variant:
		return value.Int64()
	default:
		return 0, fmt.Errorf("unexpected add result type %T", v)
	}
}

// showAd reports whether this impression fits the cap.
// Decision by the pre-increment value of the atomic Add.
func showAd(ctx context.Context, c *hurricache.Client, tenant string) (bool, error) {
	key := counterKey(tenant, userID)
	prev, err := c.Add(ctx, key, 1, hurricache.Options{})
	if err == nil {
		n, cerr := toInt64(prev)
		return cerr == nil && n < cap, cerr
	}
	if status.Code(err) != codes.NotFound {
		return false, err
	}
	// first impression in the window: create the counter with the window TTL
	ttl := time.Duration(windowS) * time.Second
	if _, cerr := c.Create(ctx, key, hurricache.Int(1), hurricache.Options{TTL: &ttl}); cerr == nil {
		return true, nil
	} else if status.Code(cerr) != codes.AlreadyExists {
		return false, cerr
	}
	// somebody else created it first -> atomic add instead
	prev, err = c.Add(ctx, key, 1, hurricache.Options{})
	if err != nil {
		return false, err
	}
	n, cerr := toInt64(prev)
	return cerr == nil && n < cap, cerr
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

	for _, tenant := range []string{"tenant-a", "tenant-b"} {
		_, _ = client.Remove(ctx, counterKey(tenant, userID), hurricache.Options{})
	}

	// Race: two ad servers show to the same user in tenant-a, 4 requests each
	var wg sync.WaitGroup
	shown := make([]int, 2)
	errs := make([]error, 2)
	for i := range shown {
		wg.Add(1)
		go func(idx int) {
			defer wg.Done()
			for j := 0; j < 4 && errs[idx] == nil; j++ {
				var ok bool
				ok, errs[idx] = showAd(ctx, client, "tenant-a")
				if errs[idx] == nil && ok {
					shown[idx]++
				}
			}
		}(i)
	}
	wg.Wait()
	for _, err := range errs {
		if err != nil {
			fmt.Fprintln(os.Stderr, "showAd:", err)
			os.Exit(1)
		}
	}
	shownA := shown[0] + shown[1]

	// tenant-b is a different counter: the same user id caps independently
	shownB := 0
	for i := 0; i < 7; i++ {
		ok, err := showAd(ctx, client, "tenant-b")
		if err != nil {
			fmt.Fprintln(os.Stderr, "showAd:", err)
			os.Exit(1)
		}
		if ok {
			shownB++
		}
	}

	fmt.Printf("tenant-a: %d/8 shown (cap %d); tenant-b: %d/7 shown (cap %d)\n", shownA, cap, shownB, cap)
	if shownA != cap {
		fmt.Fprintln(os.Stderr, "BUG: cap breached or lost: tenant-a", shownA)
		os.Exit(1)
	}
	if shownB != cap {
		fmt.Fprintln(os.Stderr, "BUG: tenant isolation broken: tenant-b", shownB)
		os.Exit(1)
	}

	// the window expires by TTL — the cap opens again
	time.Sleep(time.Duration(windowS)*time.Second + 300*time.Millisecond)
	ok, err := showAd(ctx, client, "tenant-a")
	if err != nil || !ok {
		fmt.Fprintln(os.Stderr, "BUG: new window should admit impressions again:", ok, err)
		os.Exit(1)
	}
	fmt.Println("after window TTL: tenant-a show ->", ok)
	fmt.Println("INVARIANT OK: at most CAP impressions per window, tenants fully isolated")
}
