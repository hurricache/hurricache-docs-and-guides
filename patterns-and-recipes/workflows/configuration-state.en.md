# Recipe 19. Distributed Configuration State: a version guard against overwrites

## 1. Problem

A service's configuration is changed by several admins/automations from
different nodes. The dangerous scenario: a reader applied a "fresh" version,
and a late writer with an older version overwrites it back. The invariant:
the config version only increases, and a stale writer cannot overwrite
anything.

## 2. Concurrent scenario

The config is at version 1. Two admins concurrently publish different changes
(`feature_x=on` and `feature_y=on`). The fair outcome: both publications land
sequentially (v2, v3 — order does not matter), and the final version is 3.
Then a writer with the stale version 2 tries to write "version 99" — and
nothing changes. The naive "write the new value wholesale" accepts the stale
write and rolls the config back.

## 3. Naive solution and why it breaks

```text
write(config, new_payload)          # no version check
read:  payload = read(config)
```

The write is unconditional: a writer with an old snapshot overwrites a fresher
config. And a reader fetching "version and payload" separately may assemble an
inconsistent pair (new version, old payload). The right answer: **the version
is a separate CAS-guarded counter**, the payload is published only after the
version step succeeds, and the reader re-reads the pair until it is
consistent.

## 4. HurriCache solution

- Key `cfg:version` — an `INT`, changed only via CAS `v → v+1`. This is the
  single serialization point for writers: two publications never overlap, and
  a stale version never passes the CAS.
- Key `cfg:data` — the payload; published (`update_value` / `Replace`)
  **after** the version CAS succeeds. The "version first" order makes the
  version authoritative: a reader seeing v3 knows the payload is not older
  than v3.
- Reader without locks: read version → payload → version again; if the
  version moved in between, retry. The `(version, payload)` pair is always
  consistent.
- The writer retries on the observed value from the CAS reply — no extra
  `get`.

Two-key note: the "version + payload" pair is not a transaction (see
limitations). The write order "version → payload" and the read order
"version → payload → version" make the race observable and re-readable, but
at an instant a reader may see the new version with the old payload — covered
honestly below.

## 5. Algorithm flowchart

```mermaid
flowchart TD
    W[Config publish] --> R["read version"]
    R --> K["CAS version → version+1"]
    K -- conflict --> V["Take the observed value from the CAS reply"]
    V --> K
    K -- success --> P["write payload of the new version"]
    P --> D[Published]
    S[Reader] --> G1["read version → payload → version"]
    G1 --> Q{Version unchanged?}
    Q -- yes --> C[Consistent pair]
    Q -- no --> G1
```

## 6. Sequence diagram

```mermaid
sequenceDiagram
    participant A as Admin A (feature_x=on)
    participant B as Admin B (feature_y=on)
    participant R as Reader
    participant HC as HurriCache

    A->>HC: CAS(version 1→2)
    HC-->>A: OK → write payload A
    B->>HC: CAS(version 1→2)
    HC-->>B: conflict: observed=2
    B->>HC: CAS(version 2→3)
    HC-->>B: OK → write payload B
    R->>HC: read version=3, payload=B, version=3
    HC-->>R: consistent pair (3, B)
    A->>HC: CAS(version 2→99) stale
    HC-->>A: fail: nothing changed
```

## 7. Python code

Full example: [`examples/python/configuration-state/main.py`](../examples/python/configuration-state/main.py).
Run: `PYTHONPATH=<path to hurricache-python-client> python3 main.py`.
Key fragment:

```python
def read_config(cache) -> tuple[int, str]:
    """Consistent read without locks: version -> payload -> version again."""
    while True:
        v1 = int(cache.get(VERSION).value)
        payload = cache.get(DATA).value.decode()
        v2 = int(cache.get(VERSION).value)
        if v1 == v2:
            return v1, payload
        # version moved mid-read: retry for a consistent pair

# writer side:
res = cache.compare_and_set(VERSION, expected_value=version, new_value=version + 1)
if res.success:
    # version guard passed: publish the payload for the new version
    cache.update_value(DATA, value=Variant.of_bytes(payload.encode()))
```

## 8. Go code

Full example: [`examples/go/configuration-state/main.go`](../examples/go/configuration-state/main.go).
Run: `go run ./configuration-state` from the `examples/go` directory.
Key fragment:

```go
res, err := c.CompareAndSet(ctx, versionKey, version, version+1, hurricache.Options{})
if err != nil {
    return false, err
}
if res.Swapped {
    // version guard passed: publish the payload for the new version
    if _, err := c.Replace(ctx, dataKey, hurricache.Bytes([]byte(payload)), hurricache.Options{}); err != nil {
        return false, err
    }
    outcome = "published"
    return true, nil
}
```

## 9. Errors and edge cases

- **Stale writer** — its CAS on the old version simply never lands: nothing is
  overwritten. That is exactly the "newer is never overwritten by older"
  protection.
- **CAS conflict** — normal: the observed value from the CAS reply is the new
  retry point; the loop converges because a conflict means a foreign
  successful publication, not a deadlock.
- **Crash between the version CAS and the payload write** — the version moved
  ahead with the old payload: the reader notices the skew via the second
  version check (and once a writer publishes, the version grows again). A
  reconciler can compare "version ↔ payload write time".
- **Reading mid-publication** — a reader may catch the new version with the
  old payload; the second version check catches it once the payload write has
  completed. The consistent pair is guaranteed precisely by the re-read.
- **Deleted key** — `get` returns `KeyNotFoundError` / `codes.NotFound`: for
  the recipe this is a provisioning error (keys are seeded upfront).

## 10. Limitations and guarantees

- Two keys are **not a transaction**: the window between version and payload
  is closed by the read protocol (the re-check), not by write atomicity. If
  strict value atomicity is required, pack the version inside the payload and
  CAS it whole (when the client CAS supports non-numeric values; the current
  Go client is numeric-only, so this recipe is two-key and portable).
- The scheme is "last writer wins on content": both publications in the
  example land, but the final payload is one of them. Content merging is the
  application's job (read-modify-write inside the same version CAS loop).
- "Exactly once" publication is not claimed: republishing the same config
  just bumps the version again; build semantic idempotency by comparing
  payloads.
- The version is int64; a config reset goes through `remove` of both keys and
  re-seeding (with the same race rules).
