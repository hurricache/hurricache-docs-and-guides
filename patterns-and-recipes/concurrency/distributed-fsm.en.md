# Recipe 9. Distributed FSM: a state machine with out-of-order events

## 1. Problem

A document goes through the workflow `DRAFT → REVIEW → APPROVED → PUBLISHED`,
and events arrive from several independent actors — not necessarily in
transition order. Two requirements: "old" events (redelivery, late retries)
must not roll the machine back, and transitions that violate the state graph
are rejected. Keeping the state in a dedicated owner service is not an option —
any node must be able to apply an event.

## 2. Concurrent scenario

The document is in `DRAFT` (seq=1). Two events arrive shuffled: seq=3
(`APPROVED`) before seq=2 (`REVIEW`). The fair outcome: the final state is
`APPROVED` with seq=3; a repeated seq=2 event is rejected as stale; the
attempt to skip a step (seq=3 from `DRAFT`) is rejected as an illegal
transition and may be retried once seq=2 has landed. The naive "read state →
write new state" implementation overwrites foreign transitions under a race
and accepts stale events.

## 3. Naive solution and why it breaks

```text
cur = read(doc_state)
if legal(cur, event):
    write(doc_state, event.state)
```

Check and write are two operations: in between, a foreign event changes the
state, and writing is no longer safe — that would be a rollback. Also, without
a version there is no way to tell a redelivery from a new event. The right
answer: **state + version in one value**, updated by a single atomic CAS — so
"is the version newer?" and the transition itself are indivisible.

## 4. HurriCache solution

- One `INT` key per document: the value is packed as `seq * 100 + state`.
  Version and state live in one atomically updated value — no separate version
  field is needed.
- An event carries its `seq`. Apply rule: `seq <= stored_seq` → the event is
  stale, reject (`stale`); `event_state != next(stored_state)` → transition
  outside the graph, reject (`illegal`); otherwise apply via CAS on the packed
  value.
- CAS performs "check the version and change the state" as one operation —
  concurrent events serialize, and the larger seq wins, not whoever happens to
  write last.
- **Retry without a fresh get**: a failed CAS returns the observed old value
  (`expected_value` / `Expected`) — take the actual `(seq, state)` from it and
  retry, without a new `get`. One `get` for the whole retry loop.
- First event: the key is absent → `create`; the loser of the creation race
  gets "already exists", re-reads the state and repeats the step.

Semantics note: "larger seq wins" plus the transition legality check give a
deterministic outcome regardless of delivery order — a redelivery always loses
to the fresher state.

## 5. Algorithm flowchart

```mermaid
flowchart TD
    A[Event seq state] --> B["read packed = seq*100+state"]
    B --> C{seq > stored seq?}
    C -- no --> S[Reject: stale]
    C -- yes --> L{Transition legal?}
    L -- no --> I[Reject: illegal]
    L -- yes --> K["CAS packed → new packed"]
    K --> D{CAS succeeded?}
    D -- yes --> E[Applied]
    D -- no --> R["Take the observed value from the CAS reply"]
    R --> C
```

## 6. Sequence diagram

```mermaid
sequenceDiagram
    participant A1 as Actor 1 (seq=3 APPROVED)
    participant A2 as Actor 2 (seq=2 REVIEW)
    participant HC as HurriCache

    A2->>HC: CAS(101 → 202)
    HC-->>A2: OK: seq=2 REVIEW
    A1->>HC: CAS(101 → 303)
    HC-->>A1: fail: observed=202
    A1->>HC: check on observed value: 3>2 and APPROVED is legal from REVIEW
    A1->>HC: CAS(202 → 303)
    HC-->>A1: OK: seq=3 APPROVED
    A2->>HC: redelivery of seq=2
    HC-->>A2: rejected: stale
```

## 7. Python code

Full example: [`examples/python/distributed-fsm/main.py`](../examples/python/distributed-fsm/main.py).
Run: `PYTHONPATH=<path to hurricache-python-client> python3 main.py`.
Key fragment:

```python
res = cache.compare_and_set(DOC, expected_value=pack(cur_seq, cur_state),
                            new_value=new_packed)
if res.success:
    outcome["value"] = "applied"
    return True
if res.expected_value is None:
    # CAS saw no current value (e.g. the key vanished): re-read on the next step
    current["read"] = False
else:
    # CAS returns the observed old value: retry without an extra get
    current["value"] = (int(res.expected_value) // 100, int(res.expected_value) % 100)
return False
```

## 8. Go code

Full example: [`examples/go/distributed-fsm/main.go`](../examples/go/distributed-fsm/main.go).
Run: `go run ./distributed-fsm` from the `examples/go` directory.
Key fragment:

```go
res, err := c.CompareAndSet(ctx, docKey, pack(curSeq, curState), newPacked, hurricache.Options{})
if res.Swapped {
    outcome = "applied"
    return true, nil
}
if res.Expected == nil {
    // CAS saw no current value (e.g. the key vanished): re-read on the next step
    read = false
} else if v, verr := res.Expected.Int64(); verr == nil {
    // CAS returns the observed old value: retry without an extra Get
    curSeq, curState = unpack(v)
}
return false, nil
```

## 9. Errors and edge cases

- **Redelivery** — rejected as `stale` because its `seq` is not greater than
  the stored one. That is exactly the rollback protection: a duplicate never
  overwrites the fresher state.
- **Skipped step** — an event requiring a transition from a different state
  (`APPROVED` from `DRAFT`) is rejected as `illegal`. After the intermediate
  event lands, resubmitting the same event applies — a normal outcome, not a
  dead end. That is exactly what the example's `main` does: it resubmits
  `seq=3` once `seq=2` has landed.
- **CAS race** — the loser takes the observed value from the CAS reply and
  re-checks on it: the retry converges because a conflict means a foreign
  successful transition, not mutual blocking.
- **First-event creation race** — the `create` loser gets "already exists",
  re-reads the state and repeats the step; two "first" events cannot create
  two documents.
- **Missing key on read** — `KeyNotFoundError` (Python) / `codes.NotFound`
  (Go) is treated as the initial state `(0, DRAFT)`; it is not a transport
  error — those follow your application's retry policy.

## 10. Limitations and guarantees

- The `seq * 100 + state` packing caps the number of states (up to 99); for
  larger machines use a different packing (e.g. bit shifts).
- Consistency is per single value under CAS; it is **not** strict consistency
  across documents and not a transaction: synchronize dependent documents with
  explicit events carrying their own seq.
- "Exactly once" for events is not claimed: application is idempotent with
  respect to `seq` (duplicates are rejected as `stale`), but the same `seq`
  with different meanings from two actors is an application-level conflict —
  assign seq numbers from a single source.
- Events with equal `seq` and different `state` are unresolvable — agree on a
  monotonic numbering source (sequencer, timestamp with tie-break).
- The machine does not keep a transition history; build audit as a separate
  journal key on top of the same events.
