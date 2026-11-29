# Recipe 23. Distributed Session Ownership: one node writes, failover by expiry

## 1. Problem

A user's session is served by a specific node (sticky routing). Only that
node may modify the session state: a parallel write from another node (a
balancer mistake, a retry gone elsewhere) corrupts the data. When the node
dies, another must take over — but not before the old one is provably silent,
otherwise split-brain: two nodes writing one session. The `clientid`
semantics are in the [preamble](README.en.md).

## 2. Concurrent scenario

Node-1 owns the session and writes to it. Node-2 (standby) tries to take
ownership and to write — refused (`CANT_LOCK` + `PermissionDenied`). Node-1
dies silently (stops extending the ownership). The fair outcome: after the
lock expires, node-2 takes over and writes; a late "revived" node-1 with its
stale ownership is denied on writes — there are never two writers at any
moment.

## 3. Naive solution and why it breaks

```text
if i_am_the_sticky_node(session):
    write(session_key, state)   # who checks I am still the current one?
```

"I think I am the current node" is unverifiable: after a balancer switch, the
old node keeps writing in parallel with the new one. The right answer: the
write right is **engine-level key ownership with auto-expiry**, and the
handover happens via natural expiry when the owner goes silent.

## 4. HurriCache solution

- Session ownership = `lock(session, WRITE_LOCK, duration, client_id=node)`:
  while active, only the owner writes; others get `CANT_LOCK` on acquire and
  `PermissionDenied` on writes (reads stay open under WRITE_LOCK).
- A live node extends the ownership with a periodic re-lock (more often than
  `duration`).
- Failover: the owner went silent → the lock expires by itself → the standby
  node's next `lock` succeeds and it continues. No explicit "switch command"
  is needed.
- Split-brain protection: a "revived" old node writes with what is now a
  foreign `client_id` — its operations are denied while the new owner is
  active.

## 5. Algorithm flowchart

```mermaid
flowchart TD
    N1[Node 1] --> L["lock WRITE client_id=101"]
    L --> W["Work with the session + timed re-lock"]
    N2[Node 2 standby] --> T["lock → CANT_LOCK"]
    T --> WT[Wait for expiry]
    N1 -- died --> E["Lock expired by duration"]
    E --> T2["Node 2: lock → OK"]
    T2 --> W2["Node 2 writes the session"]
    N1 -- revived --> D["write client_id=101 → PermissionDenied"]
```

## 6. Sequence diagram

```mermaid
sequenceDiagram
    participant N1 as Node 1 (id=101)
    participant N2 as Node 2 (id=102)
    participant HC as HurriCache

    N1->>HC: lock WRITE session client_id=101
    HC-->>N1: OK
    N1->>HC: add +1 → OK
    N1->>HC: re-lock: ownership extended
    HC-->>N1: OK
    N2->>HC: lock client_id=102
    HC-->>N2: CANT_LOCK
    N2->>HC: add client_id=102
    HC-->>N2: PermissionDenied
    Note over N1: node-1 died, re-lock stopped
    HC-->>HC: lock expired by duration
    N2->>HC: lock client_id=102 → OK
    N2->>HC: add +1 → OK
    N1->>HC: add client_id=101 (late)
    HC-->>N1: PermissionDenied
```

## 7. Python code

Full example: [`examples/python/session-ownership/main.py`](../examples/python/session-ownership/main.py).
Run: `PYTHONPATH=<path to hurricache-python-client> python3 main.py`.
Key fragment:

```python
# node-1 dies: it stops re-locking, the ownership expires by itself
time.sleep(OWNERSHIP_S + 1.5)

# node-2 takes over — and the late node-1 loses its write rights too
assert take_over(cache, NODE2) == LockStatus.OK
cache.add(SESSION, delta=1, client_id=NODE2)
try:
    cache.add(SESSION, delta=1, client_id=NODE1)
    raise AssertionError("late old owner must be denied after takeover")
except PermissionDeniedError:
    pass
```

## 8. Go code

Full example: [`examples/go/session-ownership/main.go`](../examples/go/session-ownership/main.go).
Run: `go run ./session-ownership` from the `examples/go` directory.
Key fragment:

```go
// node-1 dies: it stops re-locking, the ownership expires by itself
time.Sleep(ownership + 1500*time.Millisecond)

// node-2 takes over — and the late node-1 loses its write rights too
if takeOver(ctx, client, node2) != hurricache.LockOK {
    fmt.Fprintln(os.Stderr, "node-2 must take over after expiry")
    os.Exit(1)
}
```

## 9. Errors and edge cases

- **`CANT_LOCK` for the standby node** — normal: the owner is alive. The
  contender waits for expiry rather than storming.
- **Standby write before expiry** — `PermissionDeniedError` /
  `codes.PermissionDenied`: a misrouting signal, log it.
- **Expiry by `duration`** — the only failover mechanism: if the owner is
  alive but a network break prevents its re-lock, it loses the ownership and
  its subsequent writes are denied — that is exactly the split-brain
  protection, not a failure.
- **Expiry granularity** — seconds (lock times are in seconds); choose
  `duration` with a margin over the re-lock interval, and do not reuse keys
  immediately after a node death without waiting.
- **Seeding after a previous run** — residual ownership blocks create/remove:
  wait for expiry (the example uses a seed retry loop).

## 10. Limitations and guarantees

- Failover is **timeout-based, not instant**: until `duration` expires, the
  session is unavailable for writes by the new owner. Choose `duration` as a
  trade-off between false takeovers (short) and downtime (long).
- This is not an ACL: `client_id` is self-declared — a malicious client may
  claim any id (see the preamble). The mechanism protects against benign
  routing mistakes.
- "Exactly once" session writes are not claimed: the protection is "exactly
  one writer at any moment", not business-operation deduplication (for that —
  recipe 12).
- While the owner is active, foreign reads of the session are allowed
  (WRITE_LOCK closes writes only): readers do not notice the failover, writers
  are fenced off. If nobody may observe the failover's intermediate state —
  GLOBAL.
