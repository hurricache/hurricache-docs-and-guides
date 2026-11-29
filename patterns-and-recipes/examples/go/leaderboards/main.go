// Real-time ranking & leaderboards: atomic score bumps + range reads.
//
// An OrderedSet holds players with weight = score. IncrementOrder bumps the
// score atomically (an exact bytes+order selector, retried on race); top-N is
// a reverse range read from the top.
//
// Run:  go run ./leaderboards   (from patterns-and-recipes/examples/go)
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

var boardKey = []byte(getEnv("BOARD_KEY", "recipe:r8:leaderboard"))

var players = map[string]uint64{"alice": 100, "bob": 80, "carol": 60}

func getEnv(key, fallback string) string {
	if v := os.Getenv(key); v != "" {
		return v
	}
	return fallback
}

func board(ctx context.Context, c *hurricache.Client) (map[string]uint64, error) {
	entries, err := c.GetElementInRangeOrderedSet(ctx, boardKey,
		hurricache.Ptr(uint64(0)), hurricache.Ptr(^uint64(0)), true, hurricache.Options{})
	if err != nil {
		return nil, err
	}
	out := map[string]uint64{}
	for _, e := range entries {
		b, err := e.Value().Bytes()
		if err != nil || e.Order() == nil {
			continue
		}
		out[string(b)] = *e.Order()
	}
	return out, nil
}

func bump(ctx context.Context, c *hurricache.Client, player string, delta int64) error {
	for {
		state, err := board(ctx, c)
		if err != nil {
			return err
		}
		order, ok := state[player]
		if !ok {
			return fmt.Errorf("player %s missing from the board", player)
		}
		_, err = c.IncrementOrder(ctx, boardKey,
			hurricache.OrderedPayload{Payload: hurricache.Payload{Data: []byte(player)}, Order: &order},
			delta, hurricache.Options{})
		if err == nil {
			return nil
		}
		if status.Code(err) != codes.NotFound {
			return err
		}
		// score moved concurrently -> re-read the order
	}
}

type scored struct {
	name  string
	score uint64
}

// top returns the first n entries of the leaderboard, highest weight first.
func top(ctx context.Context, c *hurricache.Client, n int) ([]scored, error) {
	entries, err := c.GetElementInRangeOrderedSet(ctx, boardKey,
		hurricache.Ptr(uint64(0)), hurricache.Ptr(^uint64(0)), true, hurricache.Options{})
	if err != nil {
		return nil, err
	}
	var out []scored
	for _, e := range entries {
		if len(out) == n {
			break
		}
		b, err := e.Value().Bytes()
		if err != nil || e.Order() == nil {
			continue
		}
		out = append(out, scored{string(b), *e.Order()})
	}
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

	_, _ = client.Remove(ctx, boardKey, hurricache.Options{})
	seed := make([]hurricache.OrderedVariant, 0, len(players))
	for name, score := range players {
		s := score
		seed = append(seed, hurricache.Ordered(hurricache.Bytes([]byte(name)), &s))
	}
	if _, err := client.CreateOrderedSet(ctx, boardKey, seed, hurricache.Options{}); err != nil {
		fmt.Fprintln(os.Stderr, "create:", err)
		os.Exit(1)
	}
	state, _ := board(ctx, client)
	fmt.Println("seed:", state)

	// Race: two score sources bump alice +50 each concurrently
	var wg sync.WaitGroup
	errs := make([]error, 2)
	for i := 0; i < 2; i++ {
		wg.Add(1)
		go func(idx int) {
			defer wg.Done()
			for j := 0; j < 5 && errs[idx] == nil; j++ {
				errs[idx] = bump(ctx, client, "alice", 10)
			}
		}(i)
	}
	wg.Wait()
	for _, err := range errs {
		if err != nil {
			fmt.Fprintln(os.Stderr, "bump:", err)
			os.Exit(1)
		}
	}

	// top-N is a reverse range read from the top
	finalTop, err := top(ctx, client, 3)
	if err != nil {
		fmt.Fprintln(os.Stderr, "top:", err)
		os.Exit(1)
	}
	fmt.Println("final top-3:", finalTop)
	if len(finalTop) == 0 || finalTop[0].name != "alice" || finalTop[0].score != 200 {
		fmt.Fprintln(os.Stderr, "BUG: expected top-1 alice=200, got", finalTop)
		os.Exit(1)
	}
	fmt.Println("INVARIANT OK: no score update lost, top-1 is alice with 200")
}
