# Recipe 4. Distributed Rate Limiter

## 1. Problem

A public API is served by several gateway nodes. The business limit is N
requests per second per client **across all nodes combined**, otherwise the
backend is overloaded. Per-node local counters do not work: 3 nodes at a
limit of 10 allow up to 30 requests in total. A shared atomic counter with a
self-resetting window is needed — without a dedicated "reset service".

## 2. Concurrent scenario

The limit is 10 requests per window. Two gateways receive 8 requests each at
the same time. The honest outcome: exactly 10 admitted, 6 rejected (429). A
naive "read the counter → increment if below the limit" admits 11–12: both
gateways read 9 and both decide "allowed".

## 3. Naive solution and why it breaks

```text
count = read(counter)
if count < LIMIT:
    write(counter, count + 1); allow()
else:
    reject()
```

Check and increment are two operations; in between, the other gateway
increments too, and the limit is breached by exactly the number of concurrent
contenders. The decision must be derived **from the result of the atomic
operation itself**, with no separate check.

## 4. HurriCache solution

- One `INT` counter per window. The admission decision uses **only** the
  return value of `atomic_add(+1)`: the operation returns the pre-increment
  value, and exactly the calls where it is `< LIMIT` are admitted. Atomicity
  of the increment guarantees exactly LIMIT such calls — never one more, no
  matter how many gateways race.
- **Self-resetting window**: the first request of a window creates the key
  with a `ttl` equal to the window length. The creation race resolves via the
  "already exists" error — the loser simply does `atomic_add`. When the TTL
  expires the key disappears and the next window starts from a clean counter.

Note on overshoot counting: rejected requests increment the counter too, so a
burst closes the window slightly early. For rate limiting this is an
acceptable semantic (and it stops retry-storms from breaching the window).

## 5. Algorithm flowchart

```mermaid
flowchart TD
    A[Request at gateway] --> B["prev = atomic_add(counter, 1)"]
    B --> C{prev < LIMIT?}
    C -- yes --> D[Admit request]
    C -- no --> E[Reject: 429]
    B -- NOT_FOUND --> F["create(counter, 1, ttl=window)"]
    F -- created --> D
    F -- exists --> B
    G[TTL expired] --> H[Key disappears: new window starts clean]
```

## 6. Sequence diagram

```mermaid
sequenceDiagram
    participant G1 as Gateway 1 (8 requests)
    participant G2 as Gateway 2 (8 requests)
    participant HC as HurriCache

    G1->>HC: create(counter, 1, ttl=2s)
    HC-->>G1: OK (window opened)
    Note over G1,G2: in the example create happens inside the race — the loser does atomic_add
    par concurrent adds
        G1->>HC: atomic_add(counter, 1) → prev=1..8
        G2->>HC: atomic_add(counter, 1) → prev=2..9
    end
    G2->>HC: atomic_add(counter, 1) → prev=10
    HC-->>G2: prev=10 >= LIMIT → reject
    Note over G1,G2: exactly 10 admitted, 6 rejected
    HC-->>G1: TTL expired: key gone
    G1->>HC: create(counter, 1, ttl=2s) → new window
```

## 7. Python code

Full example: [`examples/python/rate-limiter/main.py`](../examples/python/rate-limiter/main.py).
Run: `PYTHONPATH=<path to hurricache-python-client> python3 main.py`.
Key fragment:

```python
def acquire(cache) -> bool:
    try:
        return cache.add(COUNTER, delta=1) < LIMIT  # pre-increment value decides
    except KeyNotFoundError:
        try:
            cache.create(COUNTER, value=Variant.of_long(1), ttl=WINDOW_MS)
            return True
        except HurriCacheRpcError as e:
            # somebody else created it first -> atomic add instead
            if e.code != grpc.StatusCode.ALREADY_EXISTS:
                raise
            return cache.add(COUNTER, delta=1) < LIMIT
```

## 8. Go code

Full example: [`examples/go/rate-limiter/main.go`](../examples/go/rate-limiter/main.go).
Run: `go run ./rate-limiter` from the `examples/go` directory.
Key fragment:

```go
prev, err := c.Add(ctx, counterKey, 1, hurricache.Options{})
if err == nil {
    n, cerr := toInt64(prev)
    return cerr == nil && n < limit, cerr // pre-increment value decides
}
// NOT_FOUND: first request in the window -> create with the window TTL
```

## 9. Error and edge-case analysis

- **Burst overshoot** — impossible: admission is decided by the atomic
  increment; concurrent calls get strictly distinct values.
- **Window creation race** — the `create` loser does `atomic_add`; the window
  may start at 2 — semantically fine.
- **Requests at the window edge** — some land in the old window, some in the
  new one; expected for fixed window. For smoothness use a sliding window
  (several sub-window counters) on top of the same primitives.
- **NOT_FOUND vs transport errors** — distinguish them: NOT_FOUND opens a
  window, a transport failure follows the application's retry policy.

## 10. Limitations and guarantees

- This is a **fixed window**: at the edge of two windows a short double-limit
  burst is possible (end of old + start of new). A strict sliding limit is
  built from a series of sub-window counters — out of scope here.
- Rejected requests consume the counter — a deliberate simplicity choice; to
  count only admitted requests use a CAS variant with read + conditional
  increment (more expensive under contention).
- TTL is engine-side key expiry; window precision is bounded by TTL precision
  (about a second), acceptable at the window boundary for typical SLAs.
- For per-client limits, make the key composite (`rl:<client_id>`); the limit
  then localizes per client and shards naturally.
