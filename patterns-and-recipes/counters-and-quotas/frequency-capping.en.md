# Recipe 16. Frequency Capping: at most CAP impressions per user per window

## 1. Problem

An ad platform runs campaigns for several tenants. The frequency cap: at most
CAP impressions for one user per window (say, 5 per minute) — otherwise the
user gets annoyed and the tenant burns budget. Several ad servers show ads
concurrently, so the counter must be shared. An extra requirement is
multitenancy: the same user in different tenants caps independently — other
tenants' impressions must not interfere.

## 2. Concurrent scenario

Two ad servers get 4 requests each to show an ad to user `u-1` in tenant-a
(cap 5). The fair outcome: exactly 5 impressions, 3 rejections. Nearby,
tenant-b shows ads to the same `u-1` — with its own cap, independent of
tenant-a. The naive "read counter → if below cap, show and increment" admits
6–7 impressions under the race: both servers read 4 and decide "ok".

## 3. Naive solution and why it breaks

```text
count = read(counter)
if count < CAP:
    show(); write(counter, count + 1)
else:
    skip()
```

The check and the increment are separate — the cap is breached by exactly the
number of concurrent servers. The right answer: **the decision is derived from
the atomic increment's own result**, with no separate check. Tenant isolation
is done via the key space, not hand-maintained separate counters.

## 4. HurriCache solution

- The counter key is `fc:<tenant>:<user>`: the tenant prefix isolates tenant
  data spaces naturally — the same `user` in different tenants gets
  independent counters.
- The show/no-show decision comes only from the `atomic_add(+1)` return value:
  it is the **old** value (pre-increment), and exactly the calls with a value
  `< CAP` are shown. Atomicity guarantees exactly CAP admissions at any server
  count.
- Self-resetting window: the first impression of a window creates the key with
  a `ttl` equal to the cap window. When the TTL expires, the key disappears
  and the cap reopens from a clean counter. The creation race is resolved by
  `ALREADY_EXISTS` — the loser does `atomic_add`.

Over-counting note: rejected impressions increment the counter too — the
window closes slightly earlier under a burst. For frequency capping this is
acceptable (and often desired) semantics.

## 5. Algorithm flowchart

```mermaid
flowchart TD
    A[Ad request user tenant] --> K["key = fc:tenant:user"]
    K --> B["prev = atomic_add counter, 1"]
    B --> C{prev < CAP?}
    C -- yes --> D[Show the ad]
    C -- no --> E[Reject: capped]
    B -- NOT_FOUND --> F["create counter, 1, ttl=window"]
    F -- created --> D
    F -- ALREADY_EXISTS --> B
    G[TTL expired] --> H[Key gone: new window from zero]
```

## 6. Sequence diagram

```mermaid
sequenceDiagram
    participant A1 as AdServer 1 (4 requests)
    participant A2 as AdServer 2 (4 requests)
    participant B as AdServer (tenant-b)
    participant HC as HurriCache

    par race for the tenant-a cap
        A1->>HC: atomic_add(fc:tenant-a:u-1, 1) → prev=0..4
        A2->>HC: atomic_add(fc:tenant-a:u-1, 1) → prev=2..7
    end
    Note over A1,A2: exactly 5 shown, 3 rejected
    B->>HC: atomic_add(fc:tenant-b:u-1, 1) → own counter
    HC-->>B: tenant-b cap is independent
    HC-->>A1: TTL expired: the window reopens
```

## 7. Python code

Full example: [`examples/python/frequency-capping/main.py`](../examples/python/frequency-capping/main.py).
Run: `PYTHONPATH=<path to hurricache-python-client> python3 main.py`.
Key fragment:

```python
def show_ad(cache, tenant: str, user: str) -> bool:
    """True if this impression fits the cap. Decision by pre-increment value."""
    key = counter_key(tenant, user)
    try:
        return cache.add(key, delta=1) < CAP
    except KeyNotFoundError:
        # first impression in the window: create the counter with the window TTL
        try:
            cache.create(key, value=Variant.of_long(1), ttl=WINDOW_MS)
            return True
        except HurriCacheRpcError as e:
            if e.code != grpc.StatusCode.ALREADY_EXISTS:
                raise
            return cache.add(key, delta=1) < CAP
```

## 8. Go code

Full example: [`examples/go/frequency-capping/main.go`](../examples/go/frequency-capping/main.go).
Run: `go run ./frequency-capping` from the `examples/go` directory.
Key fragment:

```go
prev, err := c.Add(ctx, key, 1, hurricache.Options{})
if err == nil {
    n, cerr := toInt64(prev)
    return cerr == nil && n < cap, cerr // pre-increment value decides
}
if status.Code(err) != codes.NotFound {
    return false, err
}
// first impression in the window -> create with the window TTL
```

## 9. Errors and edge cases

- **Cap breach under burst** — impossible: admission is decided by the atomic
  increment; concurrent calls get strictly distinct values.
- **Window creation race** — the `create` loser gets `ALREADY_EXISTS` and does
  `atomic_add`; the window may start at 2 immediately — semantically fine.
- **NOT_FOUND vs transport errors** — `KeyNotFoundError` / `codes.NotFound`
  opens the window; a transport failure follows your application's retry
  policy.
- **Requests near the window boundary** — some land in the old window, some in
  the new one; expected for a fixed window. For smoothness use a sliding
  window made of sub-window counters on the same primitives.
- **Old window key living next to the new one** — no: there is one key per
  (tenant, user) pair; after TTL it is gone, and the new create uses the same
  key.

## 10. Limitations and guarantees

- This is a **fixed window**: a short double-cap burst is possible at the
  boundary (end of old + start of new). A strict sliding cap takes a series of
  sub-window counters — out of scope.
- Multitenancy here is **a tenant-prefixed key space, not an ACL**: any client
  that knows the key can write into another tenant's space. For write
  protection across tenants see recipe 24 (Tenant Data Write Protection).
- Window precision is the engine's TTL precision (on release builds; do not
  use debug builds for TTL cases).
- Keys are numerous (one per tenant+user pair): that is normal sharding — hot
  pairs live independently, and there is no global "narrow" counter.
