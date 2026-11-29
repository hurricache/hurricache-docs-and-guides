# Recipe 27. Protected Configuration: only the config service writes

## 1. Problem

Service configuration is a central key read by many but writable only by the
config service. A manual edit or a bug in foreign code must not replace the
config while the official owner is alive. At the same time, transferring
control (deploying a new config-service instance) must happen without manual
intervention. The `clientid` semantics are in the [preamble](README.en.md).

## 2. Concurrent scenario

The config service (id=1) holds the key and publishes versions 2 and 3.
Another writer (id=2) tries to acquire the key and to write — `CANT_LOCK` and
`PermissionDenied`. Then the service goes silent (shutdown, re-lock stopped).
The fair outcome: after the hold expires, the other writer acquires the key
and publishes version 4; the version order is intact.

## 3. Naive solution and why it breaks

```text
# "only the config service changes the config" — a convention + paper ACL
write(config, new_version)   # from any service: technically goes through
```

Without engine-level ownership, a config replacement is indistinguishable
from a legitimate publication, and owner failover requires a manual "release
the lock" step. The right answer: **long-term ownership with a periodic
re-lock** — ownership lives while the owner lives, and dies with it
automatically.

## 4. HurriCache solution

- Long-term ownership: `lock(config, WRITE_LOCK, duration, client_id=svc)` +
  a periodic re-lock (more often than `duration`). While the owner is alive,
  the key is its own: foreign acquires get `CANT_LOCK`, foreign writes get
  `PermissionDenied`.
- Control transfer: the owner went silent → the hold expires → the new
  instance's next `lock` succeeds. There is no explicit "hand over" command.
- Version publication — ordinary owner operations under the ownership (here,
  `atomic_add` on the version number; for protecting version content see
  recipe 19).
- Consumer reads: under WRITE_LOCK foreign reads are allowed — consumers read
  the current version at any moment. If nobody may observe the publication's
  intermediate state, take GLOBAL for the write duration (it closes reads
  too).

## 5. Algorithm flowchart

```mermaid
flowchart TD
    S[Config service id=1] --> L["lock WRITE duration"]
    L --> R["re-lock on a timer: ownership alive"]
    R --> P["publish version+1"]
    P --> R
    X[Other writer id=2] --> C["lock → CANT_LOCK"]
    X --> D["write → PermissionDenied"]
    S -- went silent --> E["hold expired"]
    E --> T["Writer: lock → OK, publish"]
```

## 6. Sequence diagram

```mermaid
sequenceDiagram
    participant S as Config Svc (id=1)
    participant W as Writer (id=2)
    participant HC as HurriCache

    S->>HC: lock WRITE config client_id=1
    S->>HC: publish v2 → OK
    W->>HC: lock client_id=2
    HC-->>W: CANT_LOCK
    W->>HC: write client_id=2
    HC-->>W: PermissionDenied
    S->>HC: re-lock (extension)
    S->>HC: publish v3 → OK
    Note over S: service went silent
    HC-->>HC: hold expired
    W->>HC: lock client_id=2 → OK
    W->>HC: publish v4 → OK
```

## 7. Python code

Full example: [`examples/python/protected-configuration/main.py`](../examples/python/protected-configuration/main.py).
Run: `PYTHONPATH=<path to hurricache-python-client> python3 main.py`.
Key fragment:

```python
# the owner keeps the ownership alive while it works: periodic re-lock
assert cache.lock(CONFIG, lock_type=LockType.WRITE_LOCK, lock_duration=HOLD_S,
                  client_id=CFG_SVC) == LockStatus.OK
cache.add(CONFIG, delta=1, client_id=CFG_SVC)  # publish version 3

# the service goes silent (shutdown): no more re-lock, the hold expires
time.sleep(HOLD_S + 1.5)

# now another writer can take over
assert cache.lock(CONFIG, lock_type=LockType.WRITE_LOCK, lock_duration=HOLD_S,
                  client_id=OTHER) == LockStatus.OK
```

## 8. Go code

Full example: [`examples/go/protected-configuration/main.go`](../examples/go/protected-configuration/main.go).
Run: `go run ./protected-configuration` from the `examples/go` directory.
Key fragment:

```go
// the owner keeps the ownership alive while it works: periodic re-lock
if lock(ctx, client, cfgSvcID) != hurricache.LockOK {
    fmt.Fprintln(os.Stderr, "re-lock by the owner must succeed")
    os.Exit(1)
}
mustAdd(ctx, client, cfgSvcID, 1) // publish version 3
```

## 9. Errors and edge cases

- **`CANT_LOCK` for a foreign acquire** — normal: the owner is alive and
  extending. The contender waits for silence instead of storming.
- **Foreign write** — `PermissionDeniedError` / `codes.PermissionDenied`:
  the config replacement is stopped at the attempt.
- **Missed re-lock** — the ownership expires after `duration`: the service
  must extend more often than the hold lasts, or it loses the key while still
  alive.
- **Frozen but alive node (GC pause, network)** — may honestly lose the
  ownership: after recovery its writes are denied (split-brain protection, as
  in recipe 23).
- **Readers during the hold** — read freely (WRITE_LOCK closes writes only):
  the published value is always available; only the owner can write.

## 10. Limitations and guarantees

- Control transfer is **timeout-based**: the new owner waits for the
  `duration` to expire after the old one's silence; there is no instant
  handover.
- This is not an ACL: `client_id` is self-declared (see the preamble) —
  protection against accidental replacement, not against a malicious writer.
- Versions in the example are a numeric counter; version the config content
  per recipe 19 (a version guard), otherwise "last writer wins".
- While the owner holds the key continuously, foreign writes are closed and
  reads stay open — the consumer read channel works at all times.
