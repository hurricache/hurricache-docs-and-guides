# Recipe 2. Hierarchical Balance Management

## 1. Problem

Billing keeps money as a hierarchy: `subscriber → group → corporate`. A debit
from a subscriber account must decrease all three levels at once, and none of
them may drop below its limit (below zero in this example). Debits arrive in
parallel — from the mobile app, the partner API and the web portal. The
classic bug is a level going negative because the limit check ran against
stale data.

## 2. Concurrent scenario

With balances `alice=1000, group=5000, corporate=20000`, two debits of 700
arrive simultaneously — one from the app, one from the partner API. Each debit
reads all three balances, checks the limit and writes new values. If both read
the originals and both write, the result is `300, 4300, 19300` — a double
debit from a single allowance, even though only one debit may pass (the other
must get "insufficient funds").

## 3. Naive solution and why it breaks

```text
b1, b2, b3 = read(subscriber), read(group), read(corporate)
if b1 >= x and b2 >= x and b3 >= x:
    write(subscriber, b1 - x); write(group, b2 - x); write(corporate, b3 - x)
```

There are two race windows: (1) between read and write another debtor changes
the balances — the check passes on stale data; (2) writes land one at a time —
a reader sees a half-updated hierarchy (subscriber already debited, corporate
not yet). "Read → check → mutate" rounds must be serialized, and every record
mutation must be indivisible.

## 4. HurriCache solution

Store the balances as entries of a single `MAP` key. Serialize each debit
round with a distributed WRITE lock on that key: the locker takes the lock
with an explicit `client_id` and gets exclusive access (only the owner may
read or write the key while holding the lock). Inside the lock: read the three
entries, check the limit on every level, and decrease each level with an
atomic `sub_in_container` — one indivisible operation per record. Then unlock.
A concurrent debtor waits for the lock, then sees the new balances and gets an
honest "insufficient funds".

Note on `client_id`: a WRITE lock belongs to a specific non-zero `client_id`.
Every operation inside the critical section must carry the same `client_id`,
otherwise the engine rejects even reads ("Access Denied by Lock").

## 5. Algorithm flowchart

```mermaid
flowchart TD
    A[Debit X] --> B[Acquire WRITE lock on the balances key]
    B -- busy --> B
    B -- acquired --> C[Read 3 balances]
    C --> D{Every balance - X >= 0?}
    D -- no --> E[Unlock: insufficient funds]
    D -- yes --> F[sub_in_container for each level]
    F --> G[Unlock: debited]
```

## 6. Sequence diagram

```mermaid
sequenceDiagram
    participant A as Client A (debit 700)
    participant B as Client B (debit 700)
    participant HC as HurriCache

    A->>HC: lock(balances, WRITE, client_id=101)
    HC-->>A: OK
    B->>HC: lock(balances, WRITE, client_id=102)
    HC-->>B: CANT_LOCK (waiting)
    A->>HC: get_map(balances) → 1000/5000/20000
    A->>HC: sub_in_container(subscriber, 700)
    A->>HC: sub_in_container(group, 700)
    A->>HC: sub_in_container(corporate, 700)
    A->>HC: unlock(balances)
    B->>HC: lock(balances, WRITE, client_id=102)
    HC-->>B: OK
    B->>HC: get_map(balances) → 300/4300/19300
    Note over B: 300 - 700 < 0
    B->>HC: unlock → insufficient
```

## 7. Python code

Full example: [`examples/python/hierarchical-balance/main.py`](../examples/python/hierarchical-balance/main.py).
Run: `PYTHONPATH=<path to hurricache-python-client> python3 main.py`.
Key fragment:

```python
owner = owner_id()
while cache.lock(BALANCES, lock_type=LockType.WRITE_LOCK,
                 lock_duration=LOCK_DURATION_S, client_id=owner) != LockStatus.OK:
    time.sleep(0.005)
try:
    state = read_all(cache, owner)
    if any(state[level] - amount < 0 for level in LEVELS):
        return "insufficient"
    for level in LEVELS:
        cache.sub_in_container(BALANCES, selector=level, delta=amount, client_id=owner)
    return "debited"
finally:
    cache.unlock(BALANCES, client_id=owner)
```

## 8. Go code

Full example: [`examples/go/hierarchical-balance/main.go`](../examples/go/hierarchical-balance/main.go).
Run: `go run ./hierarchical-balance` from the `examples/go` directory.
Key fragment:

```go
res, err := c.LockObject(ctx, balancesKey, hurricache.WriteLock, lockDuration, owner)
// ...check...
for _, level := range levels {
    if _, err := c.SubInContainer(ctx, balancesKey, level, amount, owner); err != nil {
        return "", err
    }
}
```

## 9. Error and edge-case analysis

- **CANT_LOCK** is a normal branch: wait and retry; the lock owner must unlock
  (the example uses `finally`/`defer`).
- **Owner crash** — the lock carries a `lock_duration` and expires
  automatically. If the owner died mid-debit, balances stay partially updated
  until the lock expires — the next debtor sees the intermediate state. Keep
  the critical section short and the duration honest (see limits).
- **"Access Denied by Lock"** means an operation went with a different
  `client_id` than the lock owner's. Always pass the owner's `client_id` into
  every operation of the critical section (and never use 0).
- **Balances key missing** — the recipe seeds it at startup; if the key is
  absent, the read raises `KeyNotFoundError` (Python) / `codes.NotFound` (Go) —
  treat it as "balances not provisioned", not as zero values.

## 10. Limitations and guarantees

- A WRITE lock serializes access to **one key** — it is not a general
  transaction and not a lock "over the whole account" if account data is
  spread across multiple keys.
- While the owner holds the lock, other operations on the key are rejected —
  a short critical section is critical for throughput. A slow owner stalls
  every other debtor.
- `sub_in_container` is atomic **per record**; the chain of three debits is
  atomic only inside the lock. Outside the lock an intermediate state
  (subscriber already −X, corporate not yet) would be visible.
- If the owner dies mid-chain, balances stay partially debited until the lock
  expires via `lock_duration`; recovery (a compensating credit) is the
  application's responsibility, driven by its own journal.
- HurriCache is not a replacement for a financial database: the engine
  performs coordination and operational state management; durable accounting
  and audit of debits belong to a separate system of record.
