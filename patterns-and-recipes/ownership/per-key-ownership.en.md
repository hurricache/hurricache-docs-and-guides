# Recipe 21. Per-Key Ownership: one owner per key

## 1. Problem

A service must be the only one modifying a specific key (its session state,
its counter, its config). Other clients — even readers — must not observe the
intermediate state while the owner works. The shared contract of "who may
touch the key" must be enforced by the engine, not by conventions between
services. The `clientid` semantics and the access matrix are in the
[preamble](README.en.md); the "this is not an ACL" disclaimer lives there too.

## 2. Concurrent scenario

The client with `client_id=100` declares itself the owner of the key `state`.
While the ownership is active, client `200` tries to read and modify the key,
and also tries to take ownership itself. The fair outcome: the read is allowed
(ownership controls writes), the write is denied (`PermissionDenied`), and the
acquire attempt is `CANT_LOCK`; the owner works freely. After `unlock`, access
returns to everyone.

## 3. Naive solution and why it breaks

```text
# convention: "only service A writes these keys"
if my_service == "A":
    write(key, value)
```

A convention is worth nothing in practice: a bug in another service, a manual
operation, or a forgotten job writes to the same key, and the owner never even
learns about it. The right answer: the right must be **enforced by the engine
on every operation** — ownership via a client_id lock.

## 4. HurriCache solution

- Ownership = `lock(key, WRITE_LOCK, duration, client_id=owner)`. While the
  lock is active: the owner reads and writes; everyone else reads freely and
  gets `PermissionDenied` on writes (matrix in the preamble; full isolation
  including reads is GLOBAL).
- A competing `lock` from another client returns `CANT_LOCK`: a normal answer,
  not an error; the contender waits for expiry or `unlock`.
- The owner extends ownership with a repeated `lock` (re-lock) — the lock
  expires by itself after `duration`; a dead owner does not hold the key.
- Release — `unlock` by the owner (or the system id); after the release,
  access returns to everyone.

## 5. Algorithm flowchart

```mermaid
flowchart TD
    O[Owner 100] --> L["lock WRITE duration client_id=100"]
    L --> S{Acquired?}
    S -- CANT_LOCK --> W[Key is owned: wait for expiry]
    S -- OK --> W1["read/write with client_id=100"]
    W1 --> R["unlock owner"]
    R --> A[Access returned to everyone]
    X[Other client 200] --> D["get/add client_id=200"]
    D --> P[PermissionDenied]
```

## 6. Sequence diagram

```mermaid
sequenceDiagram
    participant O as Owner (id=100)
    participant X as Other (id=200)
    participant HC as HurriCache

    O->>HC: lock WRITE client_id=100
    HC-->>O: OK: ownership assigned
    X->>HC: get client_id=200
    HC-->>X: OK: reads stay open
    X->>HC: add client_id=200
    HC-->>X: PermissionDenied
    X->>HC: lock WRITE client_id=200
    HC-->>X: CANT_LOCK
    O->>HC: add +5 client_id=100 → OK
    O->>HC: unlock client_id=100
    X->>HC: add +1 client_id=200 → OK
```

## 7. Python code

Full example: [`examples/python/per-key-ownership/main.py`](../examples/python/per-key-ownership/main.py).
Run: `PYTHONPATH=<path to hurricache-python-client> python3 main.py`.
Key fragment:

```python
status = cache.lock(KEY, lock_type=LockType.WRITE_LOCK, lock_duration=10, client_id=OWNER)
assert status == LockStatus.OK
# while owned, the other client can neither write nor even read
try:
    cache.add(KEY, delta=1, client_id=OTHER)
    raise AssertionError("other client must be denied while the key is owned")
except PermissionDeniedError:
    pass
```

## 8. Go code

Full example: [`examples/go/per-key-ownership/main.go`](../examples/go/per-key-ownership/main.go).
Run: `go run ./per-key-ownership` from the `examples/go` directory.
Key fragment:

```go
if _, err := client.Add(ctx, stateKey, 1, withID(otherID)); status.Code(err) != codes.PermissionDenied {
    fmt.Fprintln(os.Stderr, "other write must be denied, got:", err)
    os.Exit(1)
}
```

## 9. Errors and edge cases

- **`PermissionDenied` for foreign writes** — the normal reaction to an
  ownership violation, not a failure: `PermissionDeniedError` (Python) /
  `codes.PermissionDenied` (Go). Foreign reads under WRITE_LOCK are allowed.
- **`CANT_LOCK` for a contender** — a normal acquire outcome: the key is
  owned. The policy is to wait for the `duration` to expire, not to hammer in
  a tight loop.
- **Owner death** — the lock expires after `duration` and the key frees
  itself; there is no eternal lock by a dead owner. Long-term ownership is a
  periodic re-lock — see recipe 27.
- **Locking a missing key** — `KeyNotFoundError` / `codes.NotFound`: create
  the key first.
- **`client_id=0`** — can never be an owner; operations with zero id on a
  foreign key are denied as foreign. Pass a meaningful non-zero id.

## 10. Limitations and guarantees

- This is **not an ACL and not security**: `client_id` is a self-declared
  number; any client may claim any id (see the preamble). The mechanism
  protects against benign coordination mistakes, not against an attacker.
- Ownership is effective **while the lock is active**: `duration` expiry ends
  the ownership, without notifying the owner.
- Under WRITE_LOCK others read freely: ownership controls writes. If nobody
  must observe the owner's intermediate state, take GLOBAL (it closes reads
  too).
- `SYSTEM_ADMIN_ID (0x3FFFFFFF)` always has full access — for maintenance
  operations; do not use it in regular flows.
