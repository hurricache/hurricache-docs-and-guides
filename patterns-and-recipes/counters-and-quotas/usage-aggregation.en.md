# Recipe 11. Usage Aggregation: parallel metering without lost updates

## 1. Problem

Billing collects a subscriber's usage from several independent sources:
gateways meter traffic, call tracking meters minutes, the SMS gateway meters
messages. Events flow continuously from multiple nodes at once. The invariant:
no accounted event may be lost — otherwise billing undercharges — and a
correction (removing mistakenly metered units) must not race with new events.

## 2. Concurrent scenario

Two sources concurrently report 50 events each into the same subscriber
counters (3 MB + 2 minutes + 1 message per event). Later billing applies a
−30 traffic correction. The fair outcome: traffic=270, minutes=200,
messages=100 — no bump lost, the correction applied exactly once. The naive
"read counter → add → write" loses updates on any race: both sources read the
same value and write their own version.

## 3. Naive solution and why it breaks

```text
cur = read(counter)
write(counter, cur + delta)
```

Read and write are separate: another source's bump in between is overwritten.
The losses are invisible — the total is simply smaller than reality. The right
answer: **the increment itself must be an atomic operation** — the server
applies the delta to the value, without relying on the client's
"read → compute → write".

## 4. HurriCache solution

- One typed `INT` counter per metric: `usage:<sub>:traffic`,
  `usage:<sub>:minutes`, `usage:<sub>:messages`. Separate keys give natural
  sharding by subscriber and metric.
- Metering an event — `atomic_add(counter, delta)`: the delta is applied
  atomically on the server; concurrent bumps never lose each other at any
  source count. The returned value is the **old** one (fetch_add semantics);
  it is not used for plain metering.
- Correction — `atomic_sub(counter, delta)`: the same atomicity in the other
  direction; a correction does not race with new events and does not require
  reading the current value.
- Reading the total — a plain `get` per counter: a snapshot at read time; for
  a billing period the value is fixed by the window boundary (see limitations).

## 5. Algorithm flowchart

```mermaid
flowchart TD
    S[Metering source] --> A["atomic_add counter, delta"]
    A --> N[Next event]
    B[Billing] --> R["get counter: period total"]
    C[Correction] --> D["atomic_sub counter, delta"]
    D --> N2["Total reduced by exactly the delta"]
```

## 6. Sequence diagram

```mermaid
sequenceDiagram
    participant S1 as Source 1 (50 events)
    participant S2 as Source 2 (50 events)
    participant B as Billing
    participant HC as HurriCache

    par concurrent metering
        S1->>HC: atomic_add(traffic, 3) ×50
        S2->>HC: atomic_add(traffic, 3) ×50
    end
    Note over HC: traffic = 300, no losses
    B->>HC: atomic_sub(traffic, 30)
    HC-->>B: correction applied
    B->>HC: get(traffic) → 270
```

## 7. Python code

Full example: [`examples/python/usage-aggregation/main.py`](../examples/python/usage-aggregation/main.py).
Run: `PYTHONPATH=<path to hurricache-python-client> python3 main.py`.
Key fragment:

```python
for _ in range(EVENTS_PER_SOURCE):
    for key, delta in EVENT.items():
        cache.add(key, delta=delta)   # atomic: no update is ever lost
# ...
cache.sub(TRAFFIC, delta=30)          # correction without a read-modify-write race
```

## 8. Go code

Full example: [`examples/go/usage-aggregation/main.go`](../examples/go/usage-aggregation/main.go).
Run: `go run ./usage-aggregation` from the `examples/go` directory.
Key fragment:

```go
for _, kv := range []struct {
    key   []byte
    delta int64
}{{trafficKey, 3}, {minutesKey, 2}, {messagesKey, 1}} {
    if _, err := c.Add(ctx, kv.key, kv.delta, hurricache.Options{}); err != nil {
        return fmt.Errorf("%s add: %w", source, err)
    }
}
```

## 9. Errors and edge cases

- **Lost bump** — impossible: `atomic_add` applies on the server, and no
  increment is ever overwritten by another one — the final sum is always exact
  (the returned old value is not used here).
- **Correction under race** — `atomic_sub` is equally atomic: the total
  changes by exactly the delta regardless of concurrent bumps. "Apply the
  correction to the value as of time T" semantics is not supported — the
  correction applies to the current value.
- **Missing counter** — created explicitly at subscriber onboarding (`create`
  with 0); `add` on a missing key returns `KeyNotFoundError` /
  `codes.NotFound` — a provisioning error, do not mask it.
- **Period-boundary snapshot** — `get` does not "cut off" a window: boundary
  events may land in adjacent periods. For strict windows use period-suffixed
  keys (`usage:<sub>:traffic:<period>`) and drain the old period separately.
- **Negative total** — the engine does not forbid going below zero via
  `atomic_sub`; non-negativity is the application's policy (see the quota
  recipes).

## 10. Limitations and guarantees

- Atomicity is per single counter per call; the "3 counters per event" bundle
  is 3 atomic operations, not a transaction: a reader may observe counters
  from different moments. Acceptable for billing (metrics are independent);
  for coupled values use packing or a CAS-based approach.
- "Exactly once" metering is not claimed: a redelivered event from a source is
  metered twice — deduplicate events with idempotency keys (see recipe 12) on
  the source side.
- Counters do not reset themselves; period rotation (a new key per window or
  zeroing via `exchange`) is the application's job.
- Type overflow is server-side (int64 bounds); irrelevant for real usage
  volumes, but plan the scale upfront.
