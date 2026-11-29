# Recipe 18. Service Discovery & Health Registry: registered ≠ alive

## 1. Problem

A service's clients need a list of live instances for balancing. An instance
can die silently — its registration record stays, and clients keep hitting the
dead node. The model must separate registration from health: the member list
is stable, while liveness is proven by heartbeats and dies by itself on a
timeout.

## 2. Concurrent scenario

Two instances `i-1` and `i-2` of the payments service are registered and
heartbeat concurrently. Then `i-2` dies silently. The fair outcome: discovery
returns only `i-1`; after `i-2` comes back (re-registration), both are listed
again. The naive "one instance list, an instance removes itself on shutdown"
does not survive silent death: the dead record stays forever.

## 3. Naive solution and why it breaks

```text
on_start:  instances.add(me)
on_stop:   instances.remove(me)   # never runs on a crash
discover:  return instances
```

Silent death never triggers `on_stop` — the dead instance stays in the list
forever. The right answer: **health is a separate entity with a TTL**, refreshed
by heartbeats; discovery is "registered ∩ alive", and the intersection is
computed at read time.

## 4. HurriCache solution

- A `SET` `svc:<name>:instances` — the registered instance ids. Adding is
  idempotent (the set dedups); membership does not depend on heartbeats.
- Per instance, a separate alive key `alive:<id>` with a TTL: a heartbeat is a
  `set_ttl` with a fresh deadline. The key disappears by itself when
  heartbeats stop — that is "silent death".
- Discovery: `get_set` + an `exist_key(alive:<id>)` filter — only live
  instances are returned. The check happens at read time, so a death is
  visible to the very next reader after the TTL expires.
- Re-registration is the same `register`: the set does not grow (dedup), and
  the alive key is re-created (or prolonged via `set_ttl`).

Compared to recipe 14: there liveness is the last heartbeat's weight in an
OrderedSet (a staleness window without TTL); here it is a separate TTL key per
instance plus an `exist_key` filter. Choose by query shape: "who is fresh, as
a range" (14) vs "registered and alive" (18).

## 5. Algorithm flowchart

```mermaid
flowchart TD
    R[Register] --> S["add_element_unordered SET"]
    R --> K["create alive:id with TTL"]
    H[Heartbeat] --> T["set_ttl alive:id new deadline"]
    T -- NOT_FOUND --> D[Instance is dead: re-register]
    X[Discovery] --> M["get_set"]
    M --> F{"exist_key alive:id?"}
    F -- yes --> L[Into the live list]
    F -- no --> O[Filtered out]
    G[TTL expired] --> O
```

## 6. Sequence diagram

```mermaid
sequenceDiagram
    participant I1 as Instance i-1
    participant I2 as Instance i-2
    participant C as Client (discovery)
    participant HC as HurriCache

    I1->>HC: add to SET + create alive:i-1 ttl=1s
    I2->>HC: add to SET + create alive:i-2 ttl=1s
    par heartbeats
        I1->>HC: set_ttl(alive:i-1) ×N
        I2->>HC: set_ttl(alive:i-2) ×N
    end
    Note over I2: i-2 died silently
    HC-->>HC: alive:i-2 TTL expired
    C->>HC: get_set → [i-1, i-2], exist_key(i-1)=yes, exist_key(i-2)=no
    HC-->>C: live: [i-1]
```

## 7. Python code

Full example: [`examples/python/service-discovery/main.py`](../examples/python/service-discovery/main.py).
Run: `PYTHONPATH=<path to hurricache-python-client> python3 main.py`.
Key fragment:

```python
def heartbeat(cache, instance: str) -> str:
    try:
        cache.set_ttl(alive_key(instance), ttl=ALIVE_TTL_MS)
        return "alive"
    except KeyNotFoundError:
        return "dead"

def discover(cache) -> list[str]:
    """Registered instances whose alive key still exists."""
    members = cache.get_set(SET)
    return sorted(m.value.decode() for m in members
                  if cache.exist_key(alive_key(m.value.decode())))
```

## 8. Go code

Full example: [`examples/go/service-discovery/main.go`](../examples/go/service-discovery/main.go).
Run: `go run ./service-discovery` from the `examples/go` directory.
Key fragment:

```go
alive, err := c.ExistKey(ctx, aliveKey(string(b)), hurricache.Options{})
if err != nil {
    return nil, err
}
if alive {
    out = append(out, string(b))
}
```

## 9. Errors and edge cases

- **Silent death** — normal: the alive key expires and the instance drops out
  of discovery with no code on its side.
- **Heartbeat on a dead key** — `set_ttl` returns `KeyNotFoundError` /
  `codes.NotFound` → the instance must `register` again (the SET membership
  survives, so re-creating the alive key is enough).
- **Re-registration** — idempotent: the SET dedups the member, and the alive
  key is re-created/prolonged. No duplicates in the SET.
- **Flapping under a big TTL lag** — if TTL expiry lags (debug builds), a dead
  instance stays visible longer; release builds are precise. Choose a TTL of
  2–3 heartbeat intervals.
- **First creation** — the container is `create_set`; `add_element_unordered`
  without a container returns `KeyNotFoundError` / `codes.NotFound`.

## 10. Limitations and guarantees

- Liveness is **approximate, delayed by up to the TTL**: a just-died instance
  still looks alive until its TTL expires. This is not a real-time failure
  detector.
- Discovery is N+1 calls (`get_set` + one `exist_key` per member): with
  hundreds of instances cache the result client-side or switch to the recipe
  14 model.
- SET membership is not cleaned automatically: "cold" records of permanently
  dead instances should be swept by a reconciler pass.
- "Exactly once" heartbeats are not required: a repeated heartbeat just
  prolongs the TTL — idempotent in effect.
