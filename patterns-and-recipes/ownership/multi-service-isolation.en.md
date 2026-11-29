# Recipe 22. Multi-Service State Isolation: an engine-enforced boundary between services

## 1. Problem

Several services share one store: each has its own state, and a mistake (a
bug, a manual operation, a mistyped key) in one service must not corrupt
another's state. Namespaces help but do not protect: another service's key is
physically writable by anyone. What is needed is an engine-enforced boundary
"only this service may modify this key". The `clientid` semantics are in the
[preamble](README.en.md).

## 2. Concurrent scenario

Service A (`client_id=100`) owns `recipe:r22:state:svc-a`, service B
(`client_id=200`) owns `recipe:r22:state:svc-b`. Each writes to its own key,
then each attempts to write to the other's. The fair outcome: own writes pass,
foreign writes are denied by the engine (`PermissionDenied`), and the states
never mix.

## 3. Naive solution and why it breaks

```text
# key prefixes per service: svc-a:*, svc-b:*
write("svc-b:state", value)   # from service A by mistake — nothing stops it
```

A prefix is just a naming convention: an operation on a foreign key goes
through, and the victim service discovers its corrupted state afterwards. The
right answer: the boundary must be **checked on every operation** — each
service owns its keys by `client_id`.

## 4. HurriCache solution

- Each service takes a WRITE lock with its own `client_id` on its keys:
  `lock(key, WRITE_LOCK, duration, client_id=svc)`. While the ownership is
  active, only it writes those keys; foreign reads stay allowed.
- A foreign write gets `PermissionDeniedError` / `codes.PermissionDenied`:
  the boundary violation is stopped at the attempt, not discovered later.
- Locks expire after `duration`; long-term ownership is a background re-lock
  (see recipe 27). Shutdown is an `unlock`.

Scale note: a lock is per key. With thousands of keys per service, ownership
is taken on aggregating keys (the service config, root records) or on
partition keys — see recipe 28.

## 5. Algorithm flowchart

```mermaid
flowchart TD
    A[Service A id=100] --> LA["lock WRITE recipe:r22:state:svc-a"]
    B[Service B id=200] --> LB["lock WRITE recipe:r22:state:svc-b"]
    LA --> WA["write svc-a OK"]
    LB --> WB["write svc-b OK"]
    WA --> X1["A → write svc-b"]
    X1 --> P1[PermissionDenied]
    WB --> X2["B → write svc-a"]
    X2 --> P2[PermissionDenied]
```

## 6. Sequence diagram

```mermaid
sequenceDiagram
    participant A as Service A (id=100)
    participant B as Service B (id=200)
    participant HC as HurriCache

    A->>HC: lock WRITE recipe:r22:state:svc-a client_id=100
    B->>HC: lock WRITE recipe:r22:state:svc-b client_id=200
    A->>HC: add svc-a +10 → OK
    B->>HC: add svc-b +20 → OK
    A->>HC: add svc-b +999 client_id=100
    HC-->>A: PermissionDenied
    B->>HC: add svc-a +999 client_id=200
    HC-->>B: PermissionDenied
```

## 7. Python code

Full example: [`examples/python/multi-service-isolation/main.py`](../examples/python/multi-service-isolation/main.py).
Run: `PYTHONPATH=<path to hurricache-python-client> python3 main.py`.
Key fragment:

```python
# cross-service writes are denied by the engine
for key, attacker in ((KEY_B, SVC_A), (KEY_A, SVC_B)):
    try:
        cache.add(key, delta=999, client_id=attacker)
        raise AssertionError("cross-service write must be denied")
    except PermissionDeniedError:
        pass
```

## 8. Go code

Full example: [`examples/go/multi-service-isolation/main.go`](../examples/go/multi-service-isolation/main.go).
Run: `go run ./multi-service-isolation` from the `examples/go` directory.
Key fragment:

```go
if _, err := client.Add(ctx, keyB, 999, withID(svcA)); status.Code(err) != codes.PermissionDenied {
    fmt.Fprintln(os.Stderr, "svc-a -> svc-b write must be denied, got:", err)
    os.Exit(1)
}
```

## 9. Errors and edge cases

- **Foreign write** — `PermissionDeniedError` / `codes.PermissionDenied`: the
  normal boundary signal; log it as an incident (it always means a bug in the
  caller).
- **Reading a foreign key** — allowed under WRITE_LOCK (only writes are
  closed): a service sees another's state but cannot change it. If foreign
  reads are unacceptable, take GLOBAL (it closes everything).
- **Ownership expiry** — after `duration` the key frees: extend with a
  periodic re-lock for long work, or another service may take the key.
- **Two services with the same id** — indistinguishable ownership: the engine
  differentiates clients only by `client_id`; agree on per-service id
  uniqueness.
- **Taking a foreign key after unlock/expiry** — allowed: the boundary lives
  while the lock is active; this is the ownership handover channel, not a
  bypass.

## 10. Limitations and guarantees

- This is **not security isolation**: `client_id` is self-declared, and any
  client may claim another's id (see the "not an ACL" preamble). The boundary
  protects against mistakes of well-behaved services.
- A lock is per key: mass ownership goes through aggregating keys or
  partitions; a lock per key across thousands of keys does not scale
  operationally.
- Foreign reads are allowed under WRITE_LOCK (only writes are closed); for
  full closure (reads too) — GLOBAL.
- Lock expiry silently drops the boundary: the owner must extend while the
  ownership is needed.
