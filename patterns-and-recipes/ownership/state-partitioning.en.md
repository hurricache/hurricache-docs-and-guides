# Recipe 28. Distributed State Partitioning by Owner: keys belong to services by partition

## 1. Problem

The keyspace is split into partitions, each served by its own service (by
id). "Key → service" routing is computed on the client — but a routing
mistake (a stale partition map, a hash bug) sends a write to the wrong place.
What is needed is for the engine itself to reject a write from the "wrong"
service: the partition boundary is enforced, not just computed on trust. The
`clientid` semantics are in the [preamble](README.en.md).

## 2. Concurrent scenario

Keys are distributed by the partition function `owner_of` (for the example's
default keys: `k1` → service 101, `k0` → service 102). Each service owns its
partition's keys. Then service 101 mistakenly writes to a foreign key (with
the wrong `client_id` for it). The fair outcome: the owners' writes pass, the
write to the foreign partition is denied (`PermissionDenied`), and the final
values come only from the owners.

## 3. Naive solution and why it breaks

```text
svc = route(key)          # computed by the client from its own map
svc.write(key, value)     # stale map — the write went to the wrong place, nobody objected
```

Routing lives entirely on the client: a stale partition map silently writes
into a foreign partition. The right answer: the service **holds ownership of
its partition's keys** by `client_id` — then a write with a foreign id is
denied by the engine regardless of what the client's router decided.

## 4. HurriCache solution

- The partition function `owner_of(key) → client_id` is the single source of
  truth for routing (a shared partition map).
- On partition assignment the service takes its keys into ownership:
  `lock(key, WRITE_LOCK, duration, client_id=owner)` + a periodic re-lock
  while the partition is its own.
- A write to a key only works with the partition owner's `client_id`; a
  misrouted write gets `PermissionDeniedError` / `codes.PermissionDenied`:
  the problem is visible immediately (and signals a stale map).
- Partition reassignment — the old owner releases (`unlock`/silence), the new
  one acquires: the handover channel is the same as in recipe 23.

Scale note: a lock is per key. If a partition is large, own the partition's
aggregating keys (root records/partition configs), not every key.

## 5. Algorithm flowchart

```mermaid
flowchart TD
    K[Write on a key] --> M["owner = owner_of key"]
    M --> W["write with client_id=owner"]
    W --> OK[OK]
    X["Write with a foreign client_id"] --> P[PermissionDenied: stale map]
    S[Service on assignment] --> L["lock the partition keys + re-lock"]
    L --> W
```

## 6. Sequence diagram

```mermaid
sequenceDiagram
    participant S1 as Service 1 (id=101)
    participant S2 as Service 2 (id=102)
    participant HC as HurriCache

    Note over S1,S2: owner_of for the default keys — k1 → 101, k0 → 102
    S1->>HC: lock k1 client_id=101
    S2->>HC: lock k0 client_id=102
    S1->>HC: add k1 +1 → OK
    S2->>HC: add k0 +1 → OK
    S1->>HC: add k0 +1 client_id=101 (stale map)
    HC-->>S1: PermissionDenied
    Note over S1: signal: the partition map is stale
```

## 7. Python code

Full example: [`examples/python/state-partitioning/main.py`](../examples/python/state-partitioning/main.py).
Run: `PYTHONPATH=<path to hurricache-python-client> python3 main.py`.
Key fragment:

```python
def owner_of(key: bytes) -> int:
    """Partition function: the owning service's client_id for this key."""
    return SVC_1 if sum(key) % 2 == 0 else SVC_2

# a misrouted write: any key written with the WRONG owner id
key = KEYS[0]
wrong_owner = SVC_2 if owners[key] == SVC_1 else SVC_1
try:
    cache.add(key, delta=1, client_id=wrong_owner)
    raise AssertionError("misrouted write must be denied by the engine")
except PermissionDeniedError:
    pass
```

## 8. Go code

Full example: [`examples/go/state-partitioning/main.go`](../examples/go/state-partitioning/main.go).
Run: `go run ./state-partitioning` from the `examples/go` directory.
Key fragment:

```go
// a misrouted write: any key written with the WRONG owner id
key := keys[0]
wrongOwner := svc1
if ownerOf(key) == svc1 {
    wrongOwner = svc2
}
if _, err := client.Add(ctx, key, 1, withID(wrongOwner)); err == nil || status.Code(err) != codes.PermissionDenied {
    fmt.Fprintln(os.Stderr, "misrouted write must be denied, got:", err)
    os.Exit(1)
}
```

## 9. Errors and edge cases

- **Write on a stale map** — `PermissionDeniedError` / `codes.PermissionDenied`:
  the partition boundary is enforced by the engine; the client must refresh
  the partition map and reroute.
- **Partition reassignment** — the old owner releases the keys (`unlock`) or
  goes silent (`duration` expiry), the new one acquires them; writes are
  unavailable during the silence window — plan it as in recipe 23.
- **`CANT_LOCK` on assignment** — the partition is still held by the previous
  owner: wait for expiry or ask it to `unlock` (an operations procedure), do
  not force-grab.
- **Two services with the same id** — the partitions merge: the id is the
  ownership unit; per-service id uniqueness is the id issuer's job.
- **Reading a foreign partition** — allowed under WRITE_LOCK (only writes are
  closed): a foreign partition's state is visible but not changeable; for
  full closure — GLOBAL.

## 10. Limitations and guarantees

- The partition boundary lives **while the lock is active**: without a
  re-lock the ownership expires and a foreign write passes — partition
  ownership is a process, not a setting.
- This is not an ACL: `client_id` is self-declared (see the preamble) —
  protection against stale maps and routing mistakes, not against a malicious
  client.
- A lock is per key: for large partitions, own the aggregates, otherwise the
  per-lock operational overhead grows.
- "Exactly once" writes are not claimed: partitioning answers "who writes";
  business-operation deduplication is recipe 12.
