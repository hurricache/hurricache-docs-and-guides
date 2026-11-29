# Recipe 12. Duplicate Transaction Protection: idempotency by request key

## 1. Problem

A payment API client sends a charge with a unique request id. Networks are
unreliable: timeouts make clients retry, and a balancer may land the retry on
a different node. Re-processing the same request charges the money twice.
Server-side deduplication is needed: the same `request_id` must execute
exactly once regardless of delivery count and nodes.

## 2. Concurrent scenario

Charge `req-1` for 100 arrives on two connections at once (client retry plus
balancer), and once more later on a timeout. A different charge `req-2` for 40
runs alongside. The fair outcome: exactly 140 is charged, `req-1` executes
once, and both redeliveries get "duplicate". The naive "check whether req_id
was seen → execute" lets both concurrent copies through: both see "not seen".

## 3. Naive solution and why it breaks

```text
if not exists(idem_key):
    execute_charge()
    mark(idem_key)
```

The check and the mark are separate: two concurrent copies both pass the
check. Even if "execute and mark" are merged, a window remains. The right
answer: **the mark itself must be the execution ticket** — one atomic
create-if-absent decides who executes and who answers "duplicate".

## 4. HurriCache solution

- Key `idem:<req_id>` with a TTL: the dedup record lives for a bounded time
  (the window in which a retry is still plausible), then disappears by itself.
- The handler first does `create(idem:<req_id>, payload)` — an unconditional
  creation. The winner (create succeeded) executes the charge; the loser gets
  `ALREADY_EXISTS` and answers "duplicate" without touching the money. The
  decision is made atomically by the server — two concurrent copies cannot
  both win.
- The charge itself is an `atomic_add` on the account: money moves exactly
  once per issued ticket.
- The `idem:` record stores the request payload, so you can verify that a
  retry carries the same parameters (see error analysis).

TTL note: the dedup record must outlive the client's maximum retry window —
otherwise a late retry after TTL expiry executes again. Size the TTL for the
worst-case delivery chain timeout.

## 5. Algorithm flowchart

```mermaid
flowchart TD
    A[Request req_id] --> B["create idem:req_id with TTL"]
    B --> C{Created?}
    C -- yes --> D["Execute: atomic_add on the account"]
    D --> E[Answer: charged]
    C -- ALREADY_EXISTS --> F[Answer: duplicate, money untouched]
    G[TTL expired] --> H[Dedup record is gone]
```

## 6. Sequence diagram

```mermaid
sequenceDiagram
    participant C1 as Copy 1 (req-1)
    participant C2 as Copy 2 (req-1)
    participant C3 as Request req-2
    participant HC as HurriCache

    par race for the ticket
        C1->>HC: create(idem:req-1, 100, ttl)
        C2->>HC: create(idem:req-1, 100, ttl)
    end
    HC-->>C1: OK: ticket granted
    HC-->>C2: ALREADY_EXISTS
    C1->>HC: atomic_add(charged, 100)
    Note over C2: answer: duplicate
    C3->>HC: create(idem:req-2, 40, ttl) → OK → add(40)
    C2->>HC: late retry create(idem:req-1)
    HC-->>C2: ALREADY_EXISTS: duplicate
    Note over C1,HC: exactly 100+40 is charged
```

## 7. Python code

Full example: [`examples/python/idempotency-keys/main.py`](../examples/python/idempotency-keys/main.py).
Run: `PYTHONPATH=<path to hurricache-python-client> python3 main.py`.
Key fragment:

```python
try:
    # the idempotency record doubles as the execution ticket:
    # whoever creates it, executes the charge
    cache.create(idem_key(req_id), value=Variant.of_long(amount), ttl=IDEM_TTL_MS)
except HurriCacheRpcError as e:
    if e.code != grpc.StatusCode.ALREADY_EXISTS:
        raise
    return "duplicate"
cache.add(TOTAL, delta=amount)  # atomic: money moves once per ticket
return "charged"
```

## 8. Go code

Full example: [`examples/go/idempotency-keys/main.go`](../examples/go/idempotency-keys/main.go).
Run: `go run ./idempotency-keys` from the `examples/go` directory.
Key fragment:

```go
if _, err := c.Create(ctx, idemKey(reqID), hurricache.Int(amount),
    hurricache.Options{TTL: &ttl}); err != nil {
    // duplicate request: somebody already holds the ticket for this reqID
    if status.Code(err) == codes.AlreadyExists {
        return "duplicate", nil
    }
    return "", err
}
if _, err := c.Add(ctx, totalKey, amount, hurricache.Options{}); err != nil {
    return "", err
}
return "charged", nil
```

## 9. Errors and edge cases

- **Double charge on retry** — impossible for a single `req_id`: one ticket,
  granted atomically; a late retry gets `ALREADY_EXISTS`.
- **Retry with DIFFERENT parameters under the same req_id** — dedup answers
  "duplicate" even though the request differs: that is a client protocol bug.
  Catch it by comparing the payload stored in the `idem:` record (store the
  amount/request hash and compare).
- **Crash between create and charge** — the ticket is taken but no money
  moved: a retry answers "duplicate" although nothing executed. For money you
  need a status in the record (`in-flight`/`done` via CAS) plus a reconciler
  for stuck tickets — see limitations.
- **Retry after TTL expiry** — the dedup record is gone and the retry executes
  again. The key TTL is the lower bound of the dedup window; set it above the
  worst retry window.
- **`ALREADY_EXISTS` vs transport errors** — `HurriCacheRpcError` with code
  `ALREADY_EXISTS` (Python) / `codes.AlreadyExists` (Go) is the normal
  "duplicate" branch; other errors propagate as failures.

## 10. Limitations and guarantees

- The semantics are **at most once per req_id within the TTL**: this is not
  "exactly once" — if the handler crashes between the ticket and the charge,
  the operation may never happen. For money keep a durable operation journal
  and a reconciler; HurriCache coordinates deduplication here, not financial
  accounting.
- The "ticket + execution" pair is not a transaction: two calls in a row. The
  failure window between them is described above and is closed by a record
  status plus reconciler, not by the engine.
- Deduplication by `req_id` does not protect against two DIFFERENT requests
  for the same amount — generating the req_id per operation (not per attempt)
  is the client's business logic.
- The execution result is not stored in the record (the example stores only
  the payload); if a retry must receive the same response, store the result in
  the record and update it with a CAS on completion.
