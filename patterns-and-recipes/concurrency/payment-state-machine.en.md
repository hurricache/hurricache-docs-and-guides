# Recipe 1. Payment State Machine

## 1. Problem

A payment flows through `NEW → AUTHORIZED → PAID`, and may end in `REFUNDED`
(or `CANCELLED` from the early stages). Events arrive from several independent
sources — the payment gateway, an antifraud worker, the refund job — and the
network delivers them out of order. Business rule: terminal states (`REFUNDED`,
`CANCELLED`) are irreversible — a late `PAID` after `REFUNDED` must not
"resurrect" the payment, otherwise money is charged twice.

## 2. Concurrent scenario

Two events hit `AUTHORIZED` at the same time: the gateway confirms capture
(`PAID`) and the antifraud worker triggers a refund (`REFUNDED`). Both outcomes
are legal — but only in one order: either `AUTHORIZED→PAID→REFUNDED` or
`AUTHORIZED→REFUNDED`. The `REFUNDED→PAID` order is illegal: a late event must
not rewrite a terminal state. A second later the gateway retries and delivers
a duplicate `PAID` — it must be ignored.

## 3. Naive solution and why it breaks

```text
state = read(key)
if transition_allowed(state, event):
    write(key, event)
```

An arbitrary amount of time passes between `read` and `write`: both handlers
read `AUTHORIZED`, both see "transition allowed", both write. The last writer
wins — and if that is `PAID` after `REFUNDED` was already stored, the terminal
state is destroyed. Check and write must be **one atomic operation**, or the
write must apply only when the state has not changed in between.

## 4. HurriCache solution

Store the state as a typed `INT` in a single key and mutate it only via CAS
(compare-and-set): write the new value only if the current value still equals
what was read. On a conflict (someone else changed the state first) the round
repeats — validation then runs against the new state (e.g. `PAID→REFUNDED` is
legal, `REFUNDED→PAID` is not). Efficiency detail: **a failed CAS returns the
observed old value**, so the retry needs no extra read — one `get` per whole
retry loop is enough. Creating the machine uses `create` with the first legal
event; the creation race is resolved by the "already exists" error.

## 5. Algorithm flowchart

```mermaid
flowchart TD
    A[Event E for the payment] --> B[Read state]
    B --> C{Key exists?}
    C -- no --> D{E legal from NEW?}
    D -- no --> R1[Reject event]
    D -- yes --> E[create: state = E]
    E -- created --> F[Done]
    E -- already exists --> B
    C -- yes --> G{Transition legal from current state?}
    G -- no --> R2[Reject: terminal or illegal transition]
    G -- yes --> H[CAS: expect current, write E]
    H -- conflict --> B
    H -- success --> F
```

## 6. Sequence diagram

```mermaid
sequenceDiagram
    participant GW as Gateway (PAID event)
    participant AF as Antifraud (REFUNDED event)
    participant HC as HurriCache

    GW->>HC: get(payment) → AUTHORIZED
    AF->>HC: get(payment) → AUTHORIZED
    AF->>HC: compare_and_set(expected=AUTHORIZED, new=REFUNDED)
    HC-->>AF: success=true (winner)
    GW->>HC: compare_and_set(expected=AUTHORIZED, new=PAID)
    HC-->>GW: success=false, observed=REFUNDED (CAS conflict)
    Note over GW: retry without a fresh get: REFUNDED→PAID is illegal
    GW->>GW: reject event
    AF->>HC: get(payment) → REFUNDED
```

## 7. Python code

Full example: [`examples/python/payment-state-machine/main.py`](../examples/python/payment-state-machine/main.py).
Run: `PYTHONPATH=<path to hurricache-python-client> python3 main.py`.
Key fragment — the "read → validate → CAS" loop, retrying on the observed value:

```python
def apply_event(cache, event: int) -> str:
    outcome = {"value": "contention"}
    current = {"value": None, "read": False}

    def step() -> bool:
        if not current["read"]:
            # exactly one read per retry loop; conflicts reuse the observed value
            current["value"] = read_state(cache)
            current["read"] = True
        state = current["value"]
        if state is None:
            if event not in TRANSITIONS[NEW]:
                outcome["value"] = "rejected"
                return True
            try:
                cache.create(PAYMENT, value=Variant.of_long(event))
                outcome["value"] = "applied"
                return True
            except HurriCacheRpcError as e:
                # duplicate create means somebody created first -> re-read the state
                if e.code != grpc.StatusCode.ALREADY_EXISTS:
                    raise
                current["read"] = False
                return False
        elif event not in TRANSITIONS.get(state, set()):
            outcome["value"] = "rejected"  # late event or illegal transition
            return True
        res = cache.compare_and_set(PAYMENT, expected_value=state, new_value=event)
        if res.success:
            outcome["value"] = "applied"
            return True
        if res.expected_value is None:
            # CAS saw no current value (e.g. the key vanished): re-read on the next step
            current["read"] = False
        else:
            # CAS returns the observed old value: next round needs no extra get
            current["value"] = int(res.expected_value)
        return False

    hc.cas_retry(step)
    return outcome["value"]
```

## 8. Go code

Full example: [`examples/go/payment-state-machine/main.go`](../examples/go/payment-state-machine/main.go).
Run: `go run ./payment-state-machine` from the `examples/go` directory.
Key fragment:

```go
res, err := c.CompareAndSet(ctx, paymentKey, current, event, hurricache.Options{})
if err != nil {
    return false, err
}
if res.Swapped {
    outcome = "applied"
    return true, nil
}
if res.Expected == nil {
    // CAS saw no current value (e.g. the key vanished): re-read on the next step
    read = false
} else if v, verr := res.Expected.Int64(); verr == nil {
    // CAS returns the observed old value: retry without an extra Get
    current = v
}
return false, nil
```

## 9. Error and edge-case analysis

- **CAS conflict** is a normal branch, not a failure: retry with the observed
  value returned by the failed CAS — no extra read needed.
- **Duplicate event (delivery retry)** — rejected by the transition table when the
  state is terminal; applied legally otherwise (the end state stays correct — see
  the limits below).
- **Key creation race** — the second `create` returns "already exists"; the
  handler simply continues from the observed state.
- **Handler crash between read and CAS** — no corruption: the key is either old
  or updated; a restarted handler continues from the actual state.
- **CAS attempts exhausted** under extreme contention — the application gets
  `contention` and decides (backoff, requeue, alert).

## 10. Limitations and guarantees

- HurriCache does **not** guarantee exactly-once event delivery. CAS guarantees
  linearizable mutation of a single key: the FSM's final state is always correct,
  but the business effect of an event (charge, refund) must be executed
  idempotently by the application and recorded in its own durable journal.
- `REFUNDED → PAID` is forbidden by the transition table in application code;
  the engine only checks value equality in CAS — transition semantics belong to
  the caller.
- CAS is per-key atomicity: it protects one key, not a multi-key transaction.
  For multi-record operations see the "Hierarchical Balance Management" recipe.
- In an Active-Active cluster a write goes to the partition master; asynchronous
  replication means a replica read in a narrow window may return the previous
  state — use master reads for transition decisions.
