# TTL and lifecycle

## Three independent time mechanisms

| Mechanism | Unit | What happens on expiry |
|---|---|---|
| Data TTL (`setTtl`) | milliseconds | the object becomes stale and is removed |
| Lock TTL (`lock`) | seconds | the lock is released automatically; data is untouched |
| Cluster stability window | seconds (30–120) | a short node restart without migrations |

## Data TTL

- Pass a `Duration` when creating an object with the Java SDK, or set its data TTL
  later in milliseconds with `setTtl(key, ttlMs)`. Read the remaining TTL in
  milliseconds with `getTtl(key)`.
- TTL applies to the whole object: a container has one TTL for all its elements.
- Removing TTL (persist): `setTtl` with the "never expires" value.
- A stale object reads as missing (`NOT_FOUND`); physical removal is done by the
  background sweeper and is invisible to clients.

## Lock TTL

- A lock has its own lifetime in seconds, unrelated to data TTL.
- An expired lock is released automatically: the object is unlocked, the data stays.
- A finite lock TTL lets other clients regain access if the owner stops responding.

## Run the Java example

Start a fresh standalone node and install the Java SDK as described in
[Getting Started](../getting-started/getting_started_en.md). From the repository root,
run [LifecycleExample.java](java/src/main/java/com/hurricache/examples/LifecycleExample.java).

```sh
mvn -f lifecycle/java/pom.xml compile exec:java
```

The example connects to `127.0.0.1:50000` by default. To use another endpoint, set
`HURRICACHE_HOST` or `HURRICACHE_PORT`.

The example sets a scalar's data TTL to `1500` ms and polls until reading it returns
`NOT_FOUND`. It then creates a second scalar with a five-minute data TTL and takes
a three-second `GLOBAL` lock. Client B's reads are denied until the lock expires.
Client B then reads the original value, `42`. Each expiry check polls for up to
10 seconds.

```text
Data TTL set: 1500 ms
Read after data expiry: NOT_FOUND
GLOBAL lock TTL: 3 seconds
Client B read while locked: PERMISSION_DENIED
Client B read after lock expiry: 42
```

## Deletion and its deferral

- `remove` / `pop` / TTL expiry — logically immediate; physical reclamation is slightly
  deferred so that readers already holding a reference finish cleanly.
- This is transparent to clients: after `remove` the key is immediately gone.

## Rules of thumb

- Always set a TTL for session/temporary data — the cache takes care of itself.
- Do not use data TTL as a lock substitute or vice versa: they solve different problems.
