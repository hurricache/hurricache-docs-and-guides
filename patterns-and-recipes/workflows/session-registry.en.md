# Recipe 10. Distributed Session Registry: TTL, heartbeat, and the logout race

## 1. Problem

A registry of active sessions: a session must expire by itself when the client
stops showing signs of life, be prolonged by heartbeats, and close correctly on
logout. The delicate spot is the "logout vs heartbeat" race: one node logs the
user out while another prolongs the session at the same moment. Without a
careful scheme, a heartbeat "revives" an already closed session — and the user
ends up logged in after logging out.

## 2. Concurrent scenario

Session `u-1` is alive (version 3, TTL 60 seconds). Simultaneously: a logout
(key deletion) and a heartbeat (prolongation). The fair outcome: exactly one
terminal result — either the heartbeat won (session alive, version bumped) or
the logout did (session deleted) — and no late heartbeat can recreate the
deleted session. The naive "heartbeat = create-if-absent with a fresh TTL"
does exactly that: it resurrects the session after logout.

## 3. Naive solution and why it breaks

```text
heartbeat():
    if not exists(session):
        create(session, ttl)   # "prolongs" a dead session
    else:
        refresh_ttl(session)
```

The existence check and the creation are separate: a heartbeat that started
before the logout and finished after it re-creates the key — the session is
"back from the dead". The right answer: a heartbeat never creates the key, it
only **atomically changes an existing one** — so after logout it has nothing
to act upon.

## 4. HurriCache solution

- One key per session with a `ttl` equal to the session timeout: TTL expiry by
  itself closes a "stuck" session — no separate "cleanup service" is needed.
- The value holds a version number. Heartbeat: `compare_and_set(version,
  version+1)` + `set_ttl` with the new timeout. CAS requires an existing key
  with the expected value: after logout the key is gone, and the heartbeat
  finishes as `expired` — recreation is impossible by construction.
- **The logout/heartbeat race is decided by CAS**: while the key is alive, the
  heartbeat prolongs it; once logout deletes the key, every subsequent
  heartbeat gets `KeyNotFoundError` and acknowledges the session is dead.
  Exactly one terminal outcome.
- **Retry without a fresh get**: a failed CAS returns the observed old value —
  take it as the new version and retry without issuing another `get`.
- Edge case "CAS succeeded, but logout landed before `set_ttl`": `set_ttl`
  gets `KeyNotFoundError` → the heartbeat honestly answers `expired`, and the
  session does not resurrect.

Version note: the version is the heartbeat's "proof of life"; every successful
heartbeat bumps it monotonically, so a redelivered old heartbeat cannot roll
the version back (a CAS on the stale value will not pass).

## 5. Algorithm flowchart

```mermaid
flowchart TD
    H[Heartbeat] --> R["get session version"]
    R --> M{Key exists?}
    M -- no --> E[expired: session is dead]
    M -- yes --> K["CAS version → version+1"]
    K --> D{CAS succeeded?}
    D -- NotFound --> E
    D -- no --> O["Take the observed value from the CAS reply"]
    O --> K
    D -- yes --> T["set_ttl new timeout"]
    T --> U{Key still there?}
    U -- yes --> A[alive]
    U -- no --> E
    L[Logout] --> X["remove key: session closed"]
```

## 6. Sequence diagram

```mermaid
sequenceDiagram
    participant H as Heartbeat
    participant L as Logout
    participant HC as HurriCache

    H->>HC: get(session) → version=3
    par race
        L->>HC: remove(session)
        H->>HC: CAS(3 → 4)
    end
    HC-->>H: CAS OK → version=4
    H->>HC: set_ttl(session, 60s)
    HC-->>H: NOT_FOUND (logout won)
    Note over H: heartbeat honestly answers expired
    H->>HC: late heartbeat
    HC-->>H: get → NOT_FOUND: expired
    Note over H,HC: the session does not resurrect after logout
```

## 7. Python code

Full example: [`examples/python/session-registry/main.py`](../examples/python/session-registry/main.py).
Run: `PYTHONPATH=<path to hurricache-python-client> python3 main.py`.
Key fragment:

```python
res = cache.compare_and_set(SESSION, expected_value=version, new_value=version + 1)
if res.success:
    try:
        cache.set_ttl(SESSION, ttl=SESSION_TTL_MS)
    except KeyNotFoundError:
        # logout won between our CAS and the TTL refresh
        outcome["value"] = "expired"
        return True
    outcome["value"] = "alive"
    return True
current["value"] = None if res.expected_value is None else int(res.expected_value)
return False
```

## 8. Go code

Full example: [`examples/go/session-registry/main.go`](../examples/go/session-registry/main.go).
Run: `go run ./session-registry` from the `examples/go` directory.
Key fragment:

```go
res, err := c.CompareAndSet(ctx, sessionKey, version, version+1, hurricache.Options{})
if err != nil {
    if isNotFound(err) {
        outcome = "expired"
        return true, nil
    }
    return false, err
}
if res.Swapped {
    if _, err := c.SetTTL(ctx, sessionKey, ttl, hurricache.Options{}); err != nil {
        if isNotFound(err) {
            // logout won between our CAS and the TTL refresh
            outcome = "expired"
            return true, nil
        }
        return false, err
    }
    outcome = "alive"
    return true, nil
}
```

## 9. Errors and edge cases

- **Session resurrection** — impossible by construction: a heartbeat only
  changes an existing key via CAS and never creates a new one; after logout it
  has nothing to act upon (`expired`).
- **CAS vs logout race** — if the CAS went through but the key was deleted
  before `set_ttl`, the heartbeat answers `expired`: exactly one terminal
  outcome, the session does not resurrect "halfway".
- **Heartbeat redelivery** — a CAS on the stale version does not pass: the
  observed value from the CAS reply becomes the new retry point, and the loop
  converges.
- **TTL expiring during a heartbeat** — the key disappears by itself; the
  heartbeat gets `NotFound` and answers `expired` — a correct close of a stuck
  session.
- **NotFound vs transport errors** — `KeyNotFoundError` (Python) /
  `codes.NotFound` (Go) means "no such session" — a final answer (`expired`);
  a transport failure follows your application's retry policy.

## 10. Limitations and guarantees

- A session is modelled as a single version value; profile data/permissions
  belong in a separate key — the recipe covers only the lifecycle
  "alive/prolonged/closed".
- "Exactly once" prolongation is not claimed: a heartbeat redelivery is
  idempotent thanks to the version, but two heartbeats with the same version
  from different nodes are an application-level conflict — solved by letting
  only the session owner prolong the version.
- TTL precision is engine-level key expiry (on the order of a second); fine
  for SLAs near the timeout boundary, but add headroom for strict deadlines.
- Consistency is per single value under CAS; it is not strict consistency
  across a set of keys: a "log out all sessions of this user" operation should
  iterate the user's keys explicitly.
- To enumerate live sessions keep a separate membership set
  (`sessions:<user>`) updated by the same heartbeat/logout paths — the recipe
  covers one session, not an index of them.
