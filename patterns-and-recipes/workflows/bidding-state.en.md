# Recipe 17. Real-Time Bidding State: only a strictly higher bid displaces the leader

## 1. Problem

A real-time auction: several participants bid for a slot concurrently, and the
decision must be made in milliseconds. The invariant: the current leader
changes only to a strictly higher bid — no late lower bid may "steal" the
leadership back. The usual "read the best → compare → write mine" overwrites a
foreign high bid with a lower one under any race.

## 2. Concurrent scenario

Opening: bidder-1 at 100. Simultaneously bidder-2 raises to 150 and bidder-1
counters with 140. Later bidder-1 sends a late 120. The fair outcome: the
leader is bidder-2 at 150; the 140 may be accepted only if it arrived before
the 150 (a raise), otherwise rejected; the late 120 is always rejected. The
naive "read 100 → mine is higher → write" from bidder-1 at 140 overwrites the
already accepted 150.

## 3. Naive solution and why it breaks

```text
best = read(auction)
if my_bid > best:
    write(auction, my_bid)
else:
    reject()
```

Compare and write are separate: in between, a foreign higher bid is accepted,
and our lower one overwrites it. The right answer: **compare and replace as
one atomic CAS**, with the bid packed so that "higher" is simply "greater" as
a number.

## 4. HurriCache solution

- One `INT` key per auction: the best bid is packed as `amount * 1000 +
  bidder_id` — bid comparison reduces to integer comparison (on equal amounts
  the higher id wins deterministically; change the packing for your own
  tie-break policy).
- A bid is a CAS loop: read the packed value, reject `offer <= best` as
  `outbid` without writing, otherwise `compare_and_set(best → offer)`. On
  conflict, take the observed value from the CAS reply and re-check on it —
  no extra `get`.
- The first bid is a `create`; the creation-race loser gets `ALREADY_EXISTS`,
  re-reads, and moves to the CAS branch.
- Acceptance is decided atomically by the server: two concurrent bids
  serialize, and the outcome is always the maximum, regardless of arrival
  order.

## 5. Algorithm flowchart

```mermaid
flowchart TD
    A[Bid bidder amount] --> B["offer = amount*1000 + bidder"]
    B --> R["read best"]
    R --> C{offer > best?}
    C -- no --> O[Reject: outbid]
    C -- yes --> K["CAS best → offer"]
    K --> D{CAS succeeded?}
    D -- yes --> E[Accepted: new leader]
    D -- no --> V["Take the observed value from the CAS reply"]
    V --> C
```

## 6. Sequence diagram

```mermaid
sequenceDiagram
    participant B1 as Bidder 1 (140)
    participant B2 as Bidder 2 (150)
    participant HC as HurriCache

    Note over HC: best = 100100 (100, bidder 1)
    B2->>HC: CAS(100100 → 150002)
    HC-->>B2: OK: new leader
    B1->>HC: CAS(100100 → 140001)
    HC-->>B1: conflict: observed=150002
    Note over B1: 140001 <= 150002 → outbid, no write
    B1->>HC: late bid 120
    HC-->>B1: outbid
```

## 7. Python code

Full example: [`examples/python/bidding-state/main.py`](../examples/python/bidding-state/main.py).
Run: `PYTHONPATH=<path to hurricache-python-client> python3 main.py`.
Key fragment:

```python
res = cache.compare_and_set(BEST, expected_value=best, new_value=offer)
if res.success:
    outcome["value"] = "accepted"
    return True
if res.expected_value is None:
    # CAS saw no current value (e.g. the key vanished): re-read
    cur["read"] = False
else:
    # CAS returns the observed old value: retry without an extra get
    cur["value"] = int(res.expected_value)
return False
```

## 8. Go code

Full example: [`examples/go/bidding-state/main.go`](../examples/go/bidding-state/main.go).
Run: `go run ./bidding-state` from the `examples/go` directory.
Key fragment:

```go
res, err := c.CompareAndSet(ctx, bestKey, best, offer, hurricache.Options{})
if err != nil {
    return false, err
}
if res.Swapped {
    outcome = "accepted"
    return true, nil
}
if res.Expected == nil {
    // CAS saw no current value (e.g. the key vanished): re-read
    read = false
} else if v, verr := res.Expected.Int64(); verr == nil {
    // CAS returns the observed old value: retry without an extra Get
    best = v
    exists = true
}
return false, nil
```

## 9. Errors and edge cases

- **Late lower bid** — rejected by comparing against the observed value with
  no write: leadership never moves backwards.
- **CAS conflict** — normal: the observed value from the CAS reply is the new
  check point; the loop converges because a conflict means a foreign accepted
  bid.
- **First-bid race** — the `create` loser gets `ALREADY_EXISTS`, re-reads the
  state, and retries; two "first" auctions are never created.
- **Tie-break on equal amounts** — decided by the packing: the example favours
  the higher `bidder_id`. For "first by time" pack time digits (or a separate
  seq) in, minding the bit budget.
- **Bid withdrawal / auction cancel** — out of scope: lowering the best bid is
  intentionally impossible via `place_bid`; a separate admin reset goes
  through `remove` or `exchange` with the same audit rules.

## 10. Limitations and guarantees

- Atomicity is per single value under CAS; it is not a "bid + journal +
  notification" transaction: side effects of acceptance should happen after a
  successful CAS and be idempotent.
- The `amount * 1000 + bidder` packing caps the participant count (<1000) and
  the amount's digits; for larger spaces use bit shifts.
- Cost is one CAS round per conflict: with tens of thousands of bids per
  second on one slot the key becomes hot; shard by slot (which is natural:
  one key per auction).
- "The winner as of time T" is the key's value at read time: bids arriving
  during the read apply after; that is honest live-auction semantics, not a
  "strict world snapshot".
