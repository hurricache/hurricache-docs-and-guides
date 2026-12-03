# Locks (READ / WRITE / GLOBAL)

Locks are first-class API operations on any object (scalar or container), bound to the
owning client. They are available only through the typed gRPC API (the RESP connector
does not expose locks).

## Levels

| Level | Read | Write | Closest Redis pattern |
|---|---|---|---|
| `READ` | all clients read in parallel | nobody (owner included) | no equivalent — GET does not lock |
| `WRITE` | all clients read in parallel | owner only | SET NX EX, without a read/write distinction |
| `GLOBAL` | owner only | owner only | no client-side global locks in Redis |

## Java API

| Method | What it does |
|---|---|
| `lock(key, hint, level, clientId, duration, timeout)` → `LockStatus` | Acquire a READ/WRITE/GLOBAL lock. Pass a Java `Duration` for the lock lifetime. The server uses second precision and releases the lock at expiry. |
| `unlock(key, hint, clientId, timeout)` → `LockStatus` | Release the lock (owner only) |

## Run the Java example

Start a standalone node and install the Java SDK as described in
[Getting Started](../getting-started/getting_started_en.md). From the repository root,
run [LocksExample.java](java/src/main/java/com/hurricache/examples/LocksExample.java).

```sh
mvn -f datatypes/java/pom.xml compile exec:java '-Dexample.mainClass=com.hurricache.examples.LocksExample'
```

The example connects to `127.0.0.1:50000` by default. To use another endpoint, set
`HURRICACHE_HOST` or `HURRICACHE_PORT`.

Each run creates a fresh int64 key with a five-minute data TTL. Client A takes a
30-second `WRITE_LOCK` and increments the value from `10` to `11`. During the lock,
client B can read the key. Its write returns the gRPC error `PERMISSION_DENIED`,
and its unlock returns the lock result `CANT_UNLOCK`. Client A releases the lock
in a `finally` block, then client B increments the value to `12`.

```text
Client A lock: OK
Client A incremented value: 11
Client B write while locked: PERMISSION_DENIED
Client B unlock: CANT_UNLOCK
Client A unlock: OK
Client B incremented value after unlock: 12
```

## Rules

- **Lock TTL and data TTL are different things.** A lock carries its own TTL **in
  seconds**, independent of the object's TTL. When the lock TTL expires the lock is
  **released automatically** — the object is unlocked, but the data is never deleted and
  stays available.
- **Only the owner controls the lock**: no other client can unlock it or change its
  parameters (unlike `DEL` on a SET NX EX key, which anyone can issue).
- **Atomic READ → WRITE upgrade**: the level upgrade is a single operation with no race
  window — nobody can slip in between release and re-acquire.
- Locks work for scalars and containers alike (a whole queue can be locked for the
  duration of a batch operation).

## When to use

- Critical sections over compound state (several container fields).
- Worker coordination: a READ lock for a consistent read, upgraded to WRITE for mutation.
- Protecting a queue/map for the duration of a batch operation.
