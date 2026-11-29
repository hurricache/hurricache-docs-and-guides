# Recipe 24. Tenant Data Write Protection: another tenant's data cannot be overwritten

## 1. Problem

A multitenant store: every tenant's records live in the shared cluster under
predictable keys (`tenant-a:*`). A bug or a leak in one tenant's code must not
let it overwrite another tenant's data. Key prefixes are not protection:
knowing the key, a foreign write goes through. What is needed is a boundary
the engine enforces on every operation. The `clientid` semantics are in the
[preamble](README.en.md); note: this is **not** a security model between
tenants (see limitations).

## 2. Concurrent scenario

Records `tenant-a:balance` and `tenant-b:balance` belong to tenants with
`client_id` 1001 and 1002. Tenant A writes to its own record, then both try
writing to each other's (knowing the key). The fair outcome: the own write
passes, the foreign ones are denied (`PermissionDenied`), and each tenant's
data stays intact.

## 3. Naive solution and why it breaks

```text
if key.startswith(my_tenant_prefix):
    write(key, value)   # a client-side check — what if one path forgets it?
```

A prefix check in the client is a convention: one forgotten write path or a
manual request bypasses it. The right answer: the boundary must be checked by
the **engine**, not the caller — ownership of the record by the tenant's
`client_id`.

## 4. HurriCache solution

- A tenant owns its records: `lock(record, WRITE_LOCK, duration,
  client_id=tenant)`. While the ownership is active, only it reads and writes.
- A write/read with a foreign `client_id` gets `PermissionDeniedError` /
  `codes.PermissionDenied`: knowing the key grants nothing.
- The ownership expires after `duration` (extend via re-lock); shutdown is an
  `unlock`.
- Tenant ids are issued by your onboarding system (one `client_id` per
  tenant, up to 2^30).

## 5. Algorithm flowchart

```mermaid
flowchart TD
    A[Tenant A id=1001] --> LA["lock WRITE rec:a"]
    B[Tenant B id=1002] --> LB["lock WRITE rec:b"]
    LA --> WA["write rec:a OK"]
    WA --> X["A → write rec:b"]
    X --> P1[PermissionDenied]
    LB --> X2["B → write rec:a"]
    X2 --> P2[PermissionDenied]
```

## 6. Sequence diagram

```mermaid
sequenceDiagram
    participant A as Tenant A (id=1001)
    participant B as Tenant B (id=1002)
    participant HC as HurriCache

    A->>HC: lock WRITE rec:a client_id=1001
    B->>HC: lock WRITE rec:b client_id=1002
    A->>HC: add rec:a +100 → OK
    B->>HC: add rec:a -50 client_id=1002
    HC-->>B: PermissionDenied
    A->>HC: add rec:b +999 client_id=1001
    HC-->>A: PermissionDenied
    Note over A,B: records intact: a=100, b=0
```

## 7. Python code

Full example: [`examples/python/tenant-write-protection/main.py`](../examples/python/tenant-write-protection/main.py).
Run: `PYTHONPATH=<path to hurricache-python-client> python3 main.py`.
Key fragment:

```python
try:
    cache.add(REC_A, delta=-50, client_id=TENANT_B)
    raise AssertionError("tenant-b must not write tenant-a's record")
except PermissionDeniedError:
    pass
```

## 8. Go code

Full example: [`examples/go/tenant-write-protection/main.go`](../examples/go/tenant-write-protection/main.go).
Run: `go run ./tenant-write-protection` from the `examples/go` directory.
Key fragment:

```go
if _, err := c.Add(ctx, recA, 1, withID(tenantB)); status.Code(err) != codes.PermissionDenied {
    fmt.Fprintf(os.Stderr, "%s must be denied, got: %v\n", what, err)
    os.Exit(1)
}
```

## 9. Errors and edge cases

- **Foreign write** — `PermissionDeniedError` / `codes.PermissionDenied`: the
  normal boundary reaction; treat it as an incident on the caller's side.
- **Reading a foreign record** — allowed under WRITE_LOCK (only writes are
  closed): a foreign state is visible but not changeable. If foreign reads are
  unacceptable — GLOBAL.
- **Ownership expiry** — after `duration` the boundary drops: extend with a
  re-lock while the tenant is active (see recipe 27).
- **One `client_id` for several tenants** — the boundary vanishes: the id is
  the isolation unit, and issuing unique ids is the onboarding system's job.
- **Seeding after a previous run** — residual ownership blocks create/remove:
  wait for expiry or unlock with the owner.

## 10. Limitations and guarantees

- This is **not security between tenants**: `client_id` is self-declared — a
  malicious tenant may claim another's id (see the "not an ACL" preamble). The
  boundary protects against mistakes in well-behaved code, not attacks; real
  isolation requires authentication at the cluster access layer.
- Ownership is per key: mass protection goes through aggregating keys or
  tenant partitions (recipe 28), not a lock per record.
- Foreign reads are allowed under WRITE_LOCK (ownership is write control, not
  secrecy); for full closure — GLOBAL.
- `duration` expiry silently drops the protection: the owner must extend it.
