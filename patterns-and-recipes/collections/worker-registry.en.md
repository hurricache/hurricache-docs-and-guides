# Recipe 14. Distributed Worker Registry: liveness by heartbeat weight, no reaper

## 1. Problem

A coordinator needs an up-to-date list of live workers to hand work only to
them. A worker can die silently (process killed, network lost) — there will be
no explicit "I'm leaving". The registry must derive liveness from signs of
life rather than explicit unsubscription, and dead members must drop out by
themselves, without a separate "reaper".

## 2. Concurrent scenario

Two workers register and send heartbeats concurrently. Then worker-2 goes
silent (dead). The fair outcome: before the silence both are listed as alive;
after the staleness window only worker-1 is alive. The naive "a list in one
key: read → add/remove myself → write" races on writes and does not solve
silent death: the dead worker's entry stays forever.

## 3. Naive solution and why it breaks

```text
members = read(registry)
if alive: members.add(me); write(registry, members)
on_shutdown: members.remove(me); write(registry, members)
```

Two problems: read-modify-write over the shared list loses updates under a
race, and silent death never calls `on_shutdown` — the dead member stays in
the list forever. The right answer: **liveness is derived from the last
heartbeat time**, stored and updated atomically — not an explicit flag.

## 4. HurriCache solution

- One `ORDERED_SET` per registry: element = worker id, weight = last
  heartbeat time (epoch ms). Ordering by weight makes the "tail" of the set —
  the freshest — readable with a single range.
- Heartbeat: `increment_order` with the exact `(worker, current_weight)`
  selector and a delta up to "now" — atomically shifts the weight on the
  server. Retry on race — same as the leaderboard: re-read the weight and
  retry.
- Liveness: `get_element_in_range_ordered_set(pos=now-STALE, end=MAX)` —
  whoever heartbeated within the window is alive. A silent worker simply falls
  out of the range — no reaper needed.
- Registration — `add_element_with_weight` with weight = now (the container is
  created by the first entry via `create_ordered_set`).

Why not per-key TTL: TTL in the engine applies to a whole key, while the
registry is a set of members inside one key. The staleness window on the
weight plays the role of a "per-member TTL": a stale member is not deleted,
it just stops matching the liveness range. A design with a separate TTL key
per member is shown in recipe 18 (service discovery).

## 5. Algorithm flowchart

```mermaid
flowchart TD
    R[Register] --> A["add_element_with_weight worker now"]
    H[Heartbeat] --> B["increment_order worker weight → now"]
    B -- NOT_FOUND --> C["Weight moved: re-read and retry"]
    C --> B
    L[Who is alive?] --> Q["get_range pos=now-STALE end=MAX"]
    Q --> D[Live workers]
    M[Worker went silent] --> O["Its weight is stale: out of range"]
```

## 6. Sequence diagram

```mermaid
sequenceDiagram
    participant W1 as Worker 1
    participant W2 as Worker 2
    participant K as Coordinator
    participant HC as HurriCache

    W1->>HC: add_element_with_weight(w1, now)
    W2->>HC: add_element_with_weight(w2, now)
    par heartbeats
        W1->>HC: increment_order(w1@t1, delta) → OK
        W2->>HC: increment_order(w2@t1, delta) → OK
    end
    Note over W2: worker-2 died, no heartbeats
    K->>HC: get_range(now-STALE..MAX)
    HC-->>K: worker-1 only
```

## 7. Python code

Full example: [`examples/python/worker-registry/main.py`](../examples/python/worker-registry/main.py).
Run: `PYTHONPATH=<path to hurricache-python-client> python3 main.py`.
Key fragment:

```python
def heartbeat(cache, worker: str) -> str:
    """Move the worker's weight to now. Exact selector, retry on race."""
    while True:
        w = current_weight(cache, worker)
        if w is None:
            return "unregistered"
        delta = now_ms() - w
        if delta == 0:
            return "alive"
        try:
            cache.increment_order(
                WORKERS, element_key=OrderedPayload.of(worker.encode(), order=w), delta=delta)
            return "alive"
        except KeyNotFoundError:
            continue  # weight moved concurrently -> re-read
```

## 8. Go code

Full example: [`examples/go/worker-registry/main.go`](../examples/go/worker-registry/main.go).
Run: `go run ./worker-registry` from the `examples/go` directory.
Key fragment:

```go
_, err = c.IncrementOrder(ctx, workersKey,
    hurricache.OrderedPayload{Payload: hurricache.Payload{Data: []byte(worker)}, Order: &w},
    int64(delta), hurricache.Options{})
if err == nil {
    return "alive", nil
}
if status.Code(err) != codes.NotFound {
    return "", err
}
// weight moved concurrently -> re-read
```

## 9. Errors and edge cases

- **Silent death** — the normal case: heartbeats stop, the weight goes stale,
  and the worker falls out of the liveness range after STALE. Deleting the
  entry is optional — it stays harmlessly "cold".
- **Stale heartbeat selector (NOT_FOUND)** — a working race: the weight was
  moved by another heartbeat of the same worker (e.g. after a restart on
  another node). Re-read the weight and retry — same as recipe 8.
- **Double registration of the same id** — `(weight, payload)` is the identity:
  a repeated `add_element_with_weight` with a different weight creates a
  second entry for the same id. Register once at startup; on restart with a
  new weight wait for the old entry to go stale (or delete it with the exact
  selector).
- **Clock skew** — the STALE window must exceed the node clock skew and the
  heartbeat interval, otherwise a live worker will blink "dead".
- **Heartbeat time is client-side**: the delta is computed on the client
  before the call, so the resulting weight is the compute moment, not the
  server apply moment. With narrow STALE windows, budget the network latency
  into the window (or send absolute time via a `new_order`-style update
  instead of a delta).
- **Weight re-read per heartbeat** — scanning the full range to find your own
  entry is O(n) per heartbeat with many workers; shard the registry by id
  prefix for thousands of members.

## 10. Limitations and guarantees

- Liveness is **approximate and delayed by the STALE window**: a worker that
  just died counts as alive until the window closes. This is not a real-time
  failure detector.
- "Cold" entries of dead workers stay in the set: for a long-lived registry,
  sweep them separately (a `(-inf, now-STALE)` range with deletion by exact
  selectors).
- "Exactly once" heartbeats are neither required nor claimed: a repeated
  heartbeat is idempotent in effect (just a fresher weight).
- The set stores no worker metadata (address, capacity) — only id and
  liveness; keep metadata in a separate key per member.
