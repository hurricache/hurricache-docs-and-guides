# Recipe 8. Real-time Leaderboards: atomic score bumps + top-N reads

## 1. Problem

A leaderboard: player scores are constantly updated by several sources (game
sessions, bonus grants), and readers expect the top-N "right now". Two
requirements: concurrent grants to the same player must not lose one another
(every bump counts), and top-N reads are fast — no full-table sort per
request. The classic "read score, add, write back" loses updates on any race.

## 2. Concurrent scenario

The table has three players: alice=100, bob=80, carol=60. Two sources
concurrently grant alice +50 each (five bumps of +10). The fair outcome:
alice=200, no grant lost, top-1 is alice. The naive "read current score →
write score+delta" yields alice=150 (or 110) under the race: both sources read
100 and each wrote its own version.

## 3. Naive solution and why it breaks

```text
score = read(board, player)
write(board, player, score + delta)
```

Read and write are two operations; another source's bump in between is
overwritten. Even a serial lock around "read → write" fixes this at the cost
of serializing all grants. The right answer: **the bump as a single atomic
operation** — the server itself finds the entry and shifts its weight, without
relying on the client's "read → compute → write".

## 4. HurriCache solution

- One `ORDERED_SET` per board: element = player name, weight = score. The set
  is already sorted by weight — top-N is a reverse range read from the top, no
  client-side sorting.
- Granting: `increment_order` with the exact `(payload, current_order)`
  selector and a delta. The operation runs atomically on the server under the
  container lock: concurrent bumps never lose each other. The exact selector
  is required because a set entry's identity is composite `(weight, payload)` —
  the server must know which exact entry to shift.
- **Retry on race**: if another grant shifts the entry between your read of
  the current score and your bump, `increment_order` returns
  `KeyNotFoundError` ("element with exact key+order not found"). This is a
  normal working case: re-read the current weight and retry — the loop
  converges because every failed bump means someone else's successful one.
- Reading: `get_element_in_range_ordered_set(pos=0, end=MAX, reverse=True)` —
  entries from the highest weight downward; the first N are the top-N.

Retry note: the retry does not re-poll the table needlessly — a conflict means
your selector went stale by exactly one foreign bump, and the freshly read
weight immediately gives the correct point for the next attempt.

## 5. Algorithm flowchart

```mermaid
flowchart TD
    A[Score source] --> B["read current weight via range"]
    B --> C["increment_order selector = payload + weight, delta"]
    C --> D{Success?}
    D -- yes --> E[Done: grant is counted]
    D -- KeyNotFoundError --> F["Weight moved by another grant: re-read"]
    F --> B
    G[Reader] --> H["get_range reverse=True"]
    H --> I["First N entries: top-N"]
```

## 6. Sequence diagram

```mermaid
sequenceDiagram
    participant S1 as Source 1 (+50)
    participant S2 as Source 2 (+50)
    participant HC as HurriCache

    S1->>HC: read alice → 100
    S2->>HC: read alice → 100
    S1->>HC: increment_order(alice@100, +10)
    HC-->>S1: OK → alice=110
    S2->>HC: increment_order(alice@100, +10)
    HC-->>S2: NOT_FOUND (selector is stale)
    S2->>HC: read alice → 110
    S2->>HC: increment_order(alice@110, +10)
    HC-->>S2: OK → alice=120
    Note over S1,S2: both +50 packs are fully counted
```

## 7. Python code

Full example: [`examples/python/leaderboards/main.py`](../examples/python/leaderboards/main.py).
Run: `PYTHONPATH=<path to hurricache-python-client> python3 main.py`.
Key fragment:

```python
def bump(cache, player: str, delta: int) -> None:
    """Atomic score increment: exact (bytes+order) selector, retry on race."""
    while True:
        order = current_order(cache, player)
        if order is None:
            raise RuntimeError(f"player {player} is missing from the board")
        try:
            cache.increment_order(
                BOARD, element_key=OrderedPayload.of(player.encode(), order=order), delta=delta)
            return
        except KeyNotFoundError:
            continue  # score moved concurrently -> re-read the order
```

## 8. Go code

Full example: [`examples/go/leaderboards/main.go`](../examples/go/leaderboards/main.go).
Run: `go run ./leaderboards` from the `examples/go` directory.
Key fragment:

```go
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
```

## 9. Errors and edge cases

- **Lost grant** — impossible: `increment_order` applies atomically on the
  server; both concurrent bumps land. The recipe verifies this with the
  invariant "sum of all grants on the board".
- **Stale selector (NOT_FOUND)** — a working case, not a failure: the weight
  was moved by another grant. Re-read the current weight and retry. Do not
  confuse this with transport errors — those follow your application's retry
  policy.
- **Player missing** — a separate case: the range read does not find the
  payload. In the example it is fatal (the board is created upfront); for new
  players joining use `add_element_with_weight` on the existing set.
- **First creation** — `create_ordered_set`; `add_element_with_weight` without
  a container returns `KeyNotFoundError`.
- **Delta sign and weight overflow** — the recipe uses positive deltas (score
  grants); the server also accepts negative `delta_order` (weight decrement),
  rejecting overflow beyond `uint64` and underflow below zero
  (`OUT_OF_RANGE`). For very large scores plan the scale upfront.

## 10. Limitations and guarantees

- Atomicity is per single entry under the container lock; it is **not** a
  multi-entry transaction and not strict read consistency across entries:
  top-N is a range snapshot at read time, and concurrent grants may change the
  table while you read.
- "Exactly once" granting is not claimed: if a client retries a successful
  bump after a network failure that followed the apply, the grant applies
  twice; build idempotency at the application level (event id + a separate set
  of processed ids).
- Top-N reads are O(log n + k) on the sorted container with no full sort; the
  bump retry converges because a conflict means a foreign successful grant,
  not a deadlock.
- For separate periods (day/week) use separate boards (`lb:<period>`) — the
  engine shards by key, and switching periods requires no cleanup.
