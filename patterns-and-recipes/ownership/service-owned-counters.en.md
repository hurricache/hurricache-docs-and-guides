# Recipe 25. Service-Owned Counters: only the owning service writes

## 1. Problem

A metrics service publishes counters (requests, errors, events) that many
consumers read. The invariant: increments are applied only by the owning
service — an accidental write from foreign code must not distort the metric.
At the same time, readers (dashboards) must see the value most of the time.
The `clientid` semantics are in the [preamble](README.en.md).

## 2. Concurrent scenario

The service (id=42) owns the counter `metrics:api`. During its working
"burst", a foreign service (id=7) tries to increment and to read the counter.
The fair outcome: the foreign write is denied (`PermissionDenied`), the read
is allowed (ownership controls writes); only the owner's increments apply, and
the total is visible to everyone.

## 3. Naive solution and why it breaks

```text
# "only the metrics service writes this counter" — a convention
atomic_add(counter, 1)   # from any service: the engine does not object
```

Increment atomicity handles races but not the right to write: a foreign
service can technically write, and the distortion is indistinguishable from
legitimate increments. The right answer: writes happen only under the
service's ownership (`client_id`), and ownership comes in **short bursts** so
readers are not cut off for long.

## 4. HurriCache solution

- Work in bursts: `lock(counter, WRITE_LOCK, duration, client_id=svc)` → a
  series of `atomic_add` → `unlock`. Inside the burst only the owner writes;
  others read freely (WRITE_LOCK closes writes only).
- Readers are never blocked: dashboards see the total at any moment. A burst
  rather than a permanent hold is needed not for the readers' sake but to keep
  the ownership window short: a service crash frees the counter almost
  immediately (plus the `duration` expiry as a safety net). For continuous
  ownership see recipe 27.
- A foreign write during a burst gets `PermissionDeniedError` /
  `codes.PermissionDenied`: the violation is visible immediately.

## 5. Algorithm flowchart

```mermaid
flowchart TD
    S[Service id=42] --> L["lock WRITE counter"]
    L --> A["atomic_add ×N with client_id=42"]
    A --> U["unlock"]
    U --> R[Readers: free get]
    X[Foreign id=7] --> D["add during the burst"]
    D --> P[PermissionDenied]
    X --> G["get during the burst"]
    G --> OK[OK: reads stay open]
    L -- expired before unlock --> F["Key frees itself: no eternal burst"]
```

## 6. Sequence diagram

```mermaid
sequenceDiagram
    participant S as Metrics Svc (id=42)
    participant X as Foreign (id=7)
    participant HC as HurriCache

    S->>HC: lock WRITE counter client_id=42
    S->>HC: add +3 → OK
    X->>HC: add +100 client_id=7
    HC-->>X: PermissionDenied
    X->>HC: get client_id=7
    HC-->>X: OK: reads stay open
    S->>HC: add +4 → OK
    S->>HC: unlock client_id=42
    X->>HC: get → 7 OK
    Note over S,X: total = owner's increments only
```

## 7. Python code

Full example: [`examples/python/service-owned-counters/main.py`](../examples/python/service-owned-counters/main.py).
Run: `PYTHONPATH=<path to hurricache-python-client> python3 main.py`.
Key fragment:

```python
assert cache.lock(COUNTER, lock_type=LockType.WRITE_LOCK, lock_duration=5,
                  client_id=SVC) == LockStatus.OK
cache.add(COUNTER, delta=3, client_id=SVC)
# during the burst, a foreign service can read but not write
assert int(cache.get(COUNTER, client_id=OTHER).value) == 3
try:
    cache.add(COUNTER, delta=100, client_id=OTHER)
    raise AssertionError("foreign write must be denied during the burst")
except PermissionDeniedError:
    pass
cache.add(COUNTER, delta=4, client_id=SVC)
assert cache.unlock(COUNTER, client_id=SVC) == LockStatus.OK
```

## 8. Go code

Full example: [`examples/go/service-owned-counters/main.go`](../examples/go/service-owned-counters/main.go).
Run: `go run ./service-owned-counters` from the `examples/go` directory.
Key fragment:

```go
// during the burst, a foreign service can read but not write
if v, err := client.Get(ctx, counterKey, withID(otherID)); err != nil {
    fmt.Fprintln(os.Stderr, "foreign read must be allowed, got:", err)
    os.Exit(1)
} else if n, _ := v.Int64(); n != 3 {
    fmt.Fprintln(os.Stderr, "foreign read must see the mid-burst value 3, got", n)
    os.Exit(1)
}
if _, err := client.Add(ctx, counterKey, 100, withID(otherID)); err == nil || status.Code(err) != codes.PermissionDenied {
    fmt.Fprintln(os.Stderr, "foreign write must be denied, got:", err)
    os.Exit(1)
}
```

## 9. Errors and edge cases

- **Foreign write during a burst** — `PermissionDeniedError` /
  `codes.PermissionDenied`: the metric is not distorted, and the attempt is
  visible immediately.
- **Foreign read during a burst** — allowed: readers see the current value at
  any moment (WRITE_LOCK closes writes only). If a batch must not be observed
  "half-applied", take GLOBAL for the burst duration.
- **Service crash mid-burst** — the lock expires after `duration` and the
  counter frees itself; part of the batch is applied (atomicity is per
  increment, not per batch).
- **Foreign `lock` during a burst** — `CANT_LOCK`: the contender waits for
  `unlock` or expiry.
- **Forgotten `unlock`** — the `duration` expiry frees the key anyway; still,
  unlock explicitly: readers wait less.

## 10. Limitations and guarantees

- Atomicity is per single increment; the burst's batch of increments is not a
  transaction: after a mid-burst crash, a part of it is applied. Need "the
  whole batch or nothing" — aggregate locally and write one value under the
  burst.
- This is not an ACL: `client_id` is self-declared (see the preamble) —
  protection against mistakes of well-behaved services.
- Readers never lose access (under WRITE_LOCK reads stay open); bound the
  burst length for fast release on failure, not for the readers' sake.
- "Exactly once" increments are not claimed: retrying a failed `add` after it
  was applied doubles the increment; deduplication — recipe 12.
