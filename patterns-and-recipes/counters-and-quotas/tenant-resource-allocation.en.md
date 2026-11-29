# Recipe 20. Multi-Tenant Resource Allocation: tenant caps over a shared pool

## 1. Problem

A shared resource pool (slots, licenses, fund money) is divided between
several tenants. Two rules must hold at once: a tenant never exceeds its
individual cap (fairness), and the total allocated never exceeds the pool
(capacity). Both checks must survive concurrent requests from multiple nodes
without overspending.

## 2. Concurrent scenario

Pool 1500; caps: tenant-a = 1000, tenant-b = 800. Both concurrently request
700 — both pass (100 left in the pool). Then tenant-a requests 200 more: its
cap allows it, but the pool is short — rejection with a rollback. Tenant-b
requests 200 more: its own cap (900 > 800) — rejection. The fair outcome:
pool=100, usage={700, 700}, nothing lost or overspent. The naive "read both
counters → check → write" breaches both the cap and the pool under a race.

## 3. Naive solution and why it breaks

```text
if usage[tenant] + amount <= cap and pool >= amount:
    usage[tenant] += amount; pool -= amount
```

Two checks and two written values: between the read and the write, a foreign
request changes both the tenant usage and the pool — both limits are breached.
The right answer: **each guard is an atomic CAS** on its own counter, and the
pair of guards is joined by compensation (rolling back the first when the
second refuses).

## 4. HurriCache solution

- Key `pool` — the shared remainder, changed only via CAS: write `pool -
  amount` only if the value still equals what was read. A negative pool is
  impossible.
- Key `usage:<tenant>` — the tenant's accounting; the tenant prefix isolates
  the spaces. The cap guard is a CAS `usage → usage + amount` with the check
  `usage + amount <= cap`.
- Order: the cap guard first (cheap, rejects more often), then the pool
  guard. If the pool is short — compensation: `atomic_sub(usage:<tenant>,
  amount)` atomically rolls back the first guard.
- Retries use the observed values from CAS replies — no extra `get`.

Pairing note: two CASes are not one transaction; the window between them is
closed by the compensation. The invariant holds: units are either allocated by
both guards or fully returned.

## 5. Algorithm flowchart

```mermaid
flowchart TD
    A[Request tenant amount] --> U["read usage:tenant"]
    U --> C{"usage + amount <= cap?"}
    C -- no --> X1[cap exceeded]
    C -- yes --> K1["CAS usage → usage + amount"]
    K1 -- conflict --> U
    K1 -- success --> P["read pool"]
    P --> C2{"pool >= amount?"}
    C2 -- no --> R["atomic_sub usage:tenant: rollback"]
    R --> X2[pool exhausted]
    C2 -- yes --> K2["CAS pool → pool - amount"]
    K2 -- conflict --> P
    K2 -- success --> D[allocated]
```

## 6. Sequence diagram

```mermaid
sequenceDiagram
    participant A as Tenant A (700)
    participant B as Tenant B (700)
    participant HC as HurriCache

    A->>HC: CAS(usage:a 0→700) OK, CAS(pool 1500→800) OK
    B->>HC: CAS(usage:b 0→700) OK, CAS(pool 800→100) OK
    Note over HC: pool=100, both passed
    A->>HC: CAS(usage:a 700→900) OK, pool=100 < 200
    A->>HC: atomic_sub(usage:a, 200): rollback → pool exhausted
    B->>HC: 700+200 > cap 800 → cap exceeded, no write
```

## 7. Python code

Full example: [`examples/python/tenant-resource-allocation/main.py`](../examples/python/tenant-resource-allocation/main.py).
Run: `PYTHONPATH=<path to hurricache-python-client> python3 main.py`.
Key fragment:

```python
res = cache.compare_and_set(POOL, expected_value=current, new_value=current - amount)
if res.success:
    outcome["value"] = "allocated"
    return True
if res.expected_value is None:
    pool["read"] = False
else:
    pool["value"] = int(res.expected_value)
return False
# pool shortage branch: cache.sub(ukey, delta=amount)  # atomic rollback of guard 1
```

## 8. Go code

Full example: [`examples/go/tenant-resource-allocation/main.go`](../examples/go/tenant-resource-allocation/main.go).
Run: `go run ./tenant-resource-allocation` from the `examples/go` directory.
Key fragment:

```go
if pool < amount {
    if _, err := c.Sub(ctx, ukey, amount, hurricache.Options{}); err != nil {
        return false, err
    }
    outcome = "pool exhausted"
    return true, nil
}
res, err := c.CompareAndSet(ctx, poolKey, pool, pool-amount, hurricache.Options{})
```

## 9. Errors and edge cases

- **Cap or pool breach** — impossible: each guard is an atomic CAS with its
  own check; conflicts resolve via the observed value.
- **Pool refusal after a passed cap** — the `atomic_sub` compensation rolls
  the tenant usage back by exactly `amount`; a double compensation is
  impossible (the pool refusal is returned once per passed cap guard).
- **Crash between the cap guard and the pool guard** — usage is inflated with
  no pool debit: a "leak" until reconciled. Mitigation — a reconciler checking
  `pool + Σusage == size` (the example asserts this invariant) with
  compensation on detection.
- **Crash after the pool guard, before the client reply** — units are
  debited, the client does not know: a retry of the same request debits again.
  For money, layer idempotency keys (recipe 12) on top.
- **NOT_FOUND on the counters** — the keys are created at tenant onboarding;
  absence is a provisioning error, do not mask it.

## 10. Limitations and guarantees

- Two CASes are **not a transaction**: the window between the guards is closed
  by compensation, not by atomicity. The invariant "either fully allocated or
  fully returned" holds; an outside reader may observe the intermediate state
  (usage raised, pool not yet debited) — fine for accounting; for reports,
  read pairs with a re-check.
- Multitenancy here is a key prefix, not an ACL: any client that knows the
  key can write into another tenant's space. Write protection across tenants —
  recipe 24.
- Caps are application configuration; change them online via a versioned key
  (recipe 19), so guards do not compute against different revisions.
- "Exactly once" allocation is not claimed: a retry of the same request
  without an idempotency id debits again — see recipe 12.
