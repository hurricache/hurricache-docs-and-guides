# Recipe 26. Workflow Step Ownership: each step runs under exactly one service

## 1. Problem

A document (an order, a request) goes through a chain of steps run by
different services: validation, charging, shipping. Each step is "read the
state, check it, advance it", and during that moment nobody else may touch
the document: otherwise two services start the same step at once, or the next
step starts on a half-finished one. The `clientid` semantics are in the
[preamble](README.en.md).

## 2. Concurrent scenario

The validation service (id=11) has started step `0→1` of the order and is
still working; the charging service (id=22) tries to grab the document at
that moment. The fair outcome: the contender gets `CANT_LOCK` and defers;
after the handover (`unlock`) it runs step `1→2`. The final state is exactly
2, and the steps never overlapped.

## 3. Naive solution and why it breaks

```text
state = read(doc)
if state == expected:
    write(doc, state + 1)   # a race window between the read and the write
```

Without ownership, two services read the same state and both advance — the
step runs twice or on top of someone else's. A CAS on the value fixes the
write race but does not cover "the step takes time": another service can slip
in between the read and the decision. The right answer: a step is a **short
ownership of the document** with an explicit handover.

## 4. HurriCache solution

- A step is an ownership burst: `lock(doc, WRITE_LOCK, duration,
  client_id=svc)` → read/check the state → advance → `unlock` (handover to
  the next).
- While the step belongs to a service, contenders get `CANT_LOCK` on acquire
  and defer (the `busy` branch in the example); if someone tries to write to
  the document without the ownership — `PermissionDenied`. The document is
  indivisible for the step's duration.
- Checking the expected state inside the ownership protects against a
  repeated step: "wrong state" means the step is already done or not due.
- A service dying mid-step — the lock expires after `duration`, freeing the
  document for a re-claim (the retry policy is the application's).

## 5. Algorithm flowchart

```mermaid
flowchart TD
    S[Step service] --> L["lock doc client_id=svc"]
    L -- CANT_LOCK --> B[busy: defer and retry later]
    L -- OK --> C{"state == expected?"}
    C -- no --> X[Step already done/not due]
    C -- yes --> A["advance state +1"]
    A --> U["unlock: handover to the next"]
    X --> U
    B -. retry .-> L
```

## 6. Sequence diagram

```mermaid
sequenceDiagram
    participant V as Svc Validate (id=11)
    participant C as Svc Charge (id=22)
    participant HC as HurriCache

    V->>HC: lock doc client_id=11
    HC-->>V: OK
    C->>HC: lock doc client_id=22
    HC-->>C: CANT_LOCK
    V->>HC: get → 0, add +1 → OK
    V->>HC: unlock: handover
    C->>HC: lock client_id=22 → OK
    C->>HC: get → 1, add +1 → OK
    C->>HC: unlock
    Note over V,C: state 0→1→2, steps never overlapped
```

## 7. Python code

Full example: [`examples/python/workflow-step-ownership/main.py`](../examples/python/workflow-step-ownership/main.py).
Run: `PYTHONPATH=<path to hurricache-python-client> python3 main.py`.
Key fragment:

```python
status = cache.lock(DOC, lock_type=LockType.WRITE_LOCK, lock_duration=5, client_id=svc)
if status != LockStatus.OK:
    return "busy"  # CANT_LOCK: another service owns the step right now
try:
    current = int(cache.get(DOC, client_id=svc).value)
    assert current == expect, f"unexpected state {current}"
    cache.add(DOC, delta=1, client_id=svc)  # advance the state
    return "done"
finally:
    cache.unlock(DOC, client_id=svc)  # handover
```

## 8. Go code

Full example: [`examples/go/workflow-step-ownership/main.go`](../examples/go/workflow-step-ownership/main.go).
Run: `go run ./workflow-step-ownership` from the `examples/go` directory.
Key fragment:

```go
res, err := c.LockObject(ctx, docKey, hurricache.WriteLock, 5*time.Second, withID(svc))
if err != nil {
    return "", err
}
if res.Status != hurricache.LockOK {
    return "busy", nil // CantLock: another service owns the step right now
}
defer func() { _, _ = c.Unlock(ctx, docKey, withID(svc)) }() // handover
```

## 9. Errors and edge cases

- **`CANT_LOCK` for a contender** — normal: the step is owned. The policy is
  to defer and retry (the example retries after the handover), not to storm.
- **Wrong state on entry** — the step is already done or not due: exit with
  `unlock`, changing nothing. The `expect` check is the protection against
  re-running the same step.
- **Service crash mid-step** — the document frees after `duration`; the "step
  started but not finished" state is visible in the value: a re-claim sees
  the un-advanced state and can redo the step (step idempotency is the
  application's job).
- **`PermissionDenied` for foreign operations** — the signal of interfering
  with someone's step; log it as a routing bug.
- **Forgotten `unlock`** — the document hangs until `duration` expires;
  unlock explicitly (`defer` in Go, `finally` in Python).
- **A step longer than `duration`** — the lock expires mid-work: the owner's
  operations start getting `PermissionDenied`, and `unlock` returns something
  other than `LockOK`. Keep `duration` above the worst step time (the examples
  do not check the `unlock` status — their steps are provably shorter).

## 10. Limitations and guarantees

- Steps serialize **per document**: different documents are processed in
  parallel freely. No global "stop the world" is needed or used.
- Step order is enforced by the `expect` check, not the engine: the engine
  provides step indivisibility; routing and order are your logic.
- "Exactly once" per step is not claimed: after a mid-step crash a step may
  be redone — make steps idempotent or mark completion with a separate value
  (recipes 9/12).
- This is not an ACL: `client_id` is self-declared (see the preamble) —
  protection against benign orchestration mistakes.
