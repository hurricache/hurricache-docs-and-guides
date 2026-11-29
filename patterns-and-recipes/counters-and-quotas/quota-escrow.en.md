# Recipe 3. Distributed Quota & Escrow

## 1. Problem

A corporate account has a shared daily limit (say, 100,000 traffic units).
Dozens of service nodes (child accounts) consume it at a high rate. Hitting
the "master counter" for every single unit — thousands of RPCs per second on
one key — is a bottleneck and a jitter source. Nodes should spend the limit
locally and only rarely touch the central counter: to take the next escrow
chunk and to return the unused remainder.

## 2. Concurrent scenario

The pool has 1500 units left; the escrow chunk size is 1000. Two nodes request
a reservation simultaneously. Both read 1500, both decide "enough" and both
subtract 1000 — the pool ends at −500. A classic double sale of quota: 2000 of
1500 available was handed out. The second race is the return path: two nodes
credit leftovers concurrently, and with a non-atomic read-modify-write some of
the returned units are lost.

## 3. Naive solution and why it breaks

```text
pool = read(pool_key)
if pool >= CHUNK:
    write(pool_key, pool - CHUNK)
```

Between reading and writing the pool, the other node subtracts its own chunk —
both pass the check against the stale value. Same race window as in recipe 1:
check and mutation must be indivisible.

## 4. HurriCache solution

- **Pool** — a typed `INT` counter; the reservation is a CAS: write
  `pool - CHUNK` only if the current value still equals what was read. On
  conflict, retry with the observed value from the CAS response (no extra `get`
  per retry). The pool never goes below zero.
- **Local escrow** — a separate `INT` key per node, spent with an atomic `sub`
  without touching the pool per operation (tens of thousands of cheap local
  decrements per reservation).
- **Return** of the remainder — an atomic `add` back to the pool (adding is
  commutative and race-safe without CAS) and zeroing the escrow via `exchange`.

System invariant: `pool + Σ escrow + Σ consumed = const`.

## 5. Algorithm flowchart

```mermaid
flowchart TD
    A[Node needs quota] --> B{Local escrow left?}
    B -- yes --> C["sub(escrow, 1): spend"]
    B -- no --> D[Read pool]
    D --> E{pool >= CHUNK?}
    E -- no --> F[Reject: quota exhausted]
    E -- yes --> G[CAS: pool, cur -> cur - CHUNK]
    G -- conflict --> D
    G -- success --> H["add(escrow, CHUNK)"]
    H --> C
    C --> I[Operation done locally]
    J[Node finished work] --> K["add(pool, leftover); exchange(escrow, 0)"]
```

## 6. Sequence diagram

```mermaid
sequenceDiagram
    participant N1 as Node 1 (reserve 1000)
    participant N2 as Node 2 (reserve 1000)
    participant HC as HurriCache

    N1->>HC: get(pool) → 1500
    N2->>HC: get(pool) → 1500
    N1->>HC: compare_and_set(pool, 1500, 500)
    HC-->>N1: success=true (reserved)
    N2->>HC: compare_and_set(pool, 1500, 500)
    HC-->>N2: success=false, observed=500 (conflict)
    Note over N2: retry without a fresh get: 500 < CHUNK → quota exhausted
    N1->>HC: sub(escrow:n1, 1) ×250 — locally, no pool RPCs
    N1->>HC: add(pool, 750), exchange(escrow:n1, 0)
    HC-->>N1: pool = 1250
```

## 7. Python code

Full example: [`examples/python/quota-escrow/main.py`](../examples/python/quota-escrow/main.py).
Run: `PYTHONPATH=<path to hurricache-python-client> python3 main.py`.
Key fragment — CAS reservation:

```python
def step() -> bool:
    if not pool["read"]:
        # exactly one read per retry loop; conflicts reuse the observed value
        pool["value"] = int(cache.get(POOL).value)
        pool["read"] = True
    current = pool["value"]
    if current < CHUNK:
        return True  # decision: pool exhausted
    res = cache.compare_and_set(POOL, expected_value=current, new_value=current - CHUNK)
    if res.success:
        cache.add(key, delta=CHUNK)  # local escrow balance, atomic
        won["value"] = True
        return True
    if res.expected_value is None:
        # CAS saw no current value (e.g. the key vanished): re-read on the next step
        pool["read"] = False
    else:
        # CAS returns the observed old value: retry without an extra get
        pool["value"] = int(res.expected_value)
    return False

hc.cas_retry(step)
return won["value"]
```

## 8. Go code

Full example: [`examples/go/quota-escrow/main.go`](../examples/go/quota-escrow/main.go).
Run: `go run ./quota-escrow` from the `examples/go` directory.
Key fragment:

```go
res, err := c.CompareAndSet(ctx, poolKey, pool, pool-chunk, hurricache.Options{})
if err != nil {
    return false, err
}
if !res.Swapped {
    if res.Expected != nil {
        // CAS returns the observed old value: retry without an extra Get
        if v, verr := res.Expected.Int64(); verr == nil {
            pool = v
        }
    } else {
        // CAS saw no current value (e.g. the key vanished): re-read
        read = false
    }
    return false, nil
}
if _, err := c.Add(ctx, key, chunk, hurricache.Options{}); err != nil {
    return false, err
}
won = true
return true, nil
```

## 9. Error and edge-case analysis

- **CAS conflict during reservation** — normal: retry with the observed pool
  value returned by the failed CAS, re-applying if still needed; the limit
  is exhausted exactly once.
- **Node crash holding unused escrow** — its chunk is "frozen": `pool + Σ escrow`
  stays below the nominal total. Cure: a TTL on escrow keys plus a periodic
  sweeper returning stale remainders to the pool (the application must
  implement this).
- **Crash between the pool CAS and `add(escrow)`** — the reservation left the
  pool but never reached the node: a narrow loss of one chunk. Mitigated by
  the same sweeper / a reservation journal.
- **Return race** — `add` to the pool is commutative and atomic; zeroing the
  escrow after the `add` may drop a concurrently credited new reservation —
  that is why the example returns only when the node has finished its work.

## 10. Limitations and guarantees

- An escrow is **not a transaction** "subtract from pool + credit the node":
  those are two operations with a failure window between them (see above).
- The quota may be under-used but is **never oversold**: the pool cannot go
  below zero — the CAS on the pool guarantees that. Excess is impossible;
  only frozen chunks are possible.
- Sweeping stale reservations and journaling escrows is the application's
  job; HurriCache provides the primitives (CAS, atomic counters, TTL) but
  does not orchestrate them.
- `exchange(escrow, 0)` is not atomic with respect to `add(pool, leftover)` —
  re-running the return may double-credit it. Make the return idempotent with
  a reservation id in the application journal.
