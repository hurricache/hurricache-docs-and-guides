# HashMap

A typed hash map: field (Payload) → value (Variant). Atomic operations on individual
fields run server-side. The analogue of a Redis hash, but with strictly typed fields
and values.

Use cases: user profiles, session settings, objects with fields, per-entity counters.

## Java API

| Method | What it does | When to use |
|---|---|---|
| `createMap(key, map, ttl?)` → `KeyHintData` | Create a map with initial content | Profile/settings initialization |
| `getMap(key)` → `Map<Payload, Variant>` | Read the whole map | Full object fetch |
| `getInContainer(key, field)` → `Variant` | Read a single field | Point reads |
| `putAll(key, map)` → `Integer` | Write/update a set of fields | Bulk updates |
| `update(key, field, value)` → `Variant` | Update a field | Point writes |
| `containsKey(key, field)` → `Boolean` | Field existence check | |
| `removeFromContainerByKey(key, field)` → `Integer` | Delete a field | |
| `popInContainer(key, field)` → `Variant` | Atomically read and delete a field | One-time tokens inside an object |
| `addInContainer(key, field, delta)` → `Number` | Atomically increment an int64/double field and return its previous value | Per-entity counters without locks |
| `exchangeInContainer` / `subInContainer` / `andInContainer` / `orInContainer` / `xorInContainer` | Remaining field atomics | Bit flags and counters inside an object |
| `getSize(key)` → `Integer` | Number of fields | |

## Run the Java example

Start a standalone node and install the Java SDK as described in
[Getting Started](../getting-started/getting_started_en.md). From the repository root,
run [HashMapExample.java](java/src/main/java/com/hurricache/examples/HashMapExample.java).

```sh
mvn -f datatypes/java/pom.xml compile exec:java '-Dexample.mainClass=com.hurricache.examples.HashMapExample'
```

The example connects to `127.0.0.1:50000` by default. To use another endpoint, set
`HURRICACHE_HOST` or `HURRICACHE_PORT`.

The example creates a fresh map with a five-minute TTL and an int64 field named
`visits`. It reads the field, adds 5 in one server-side operation, and reads it again.
`addInContainer` returns the previous value.

```text
Initial visits: 10
Previous visits returned by addInContainer: 10
Updated visits: 15
```

## Notes

- Fields are typed: a counter field stays int64, not a string.
- TTL applies to the whole container.
- Large maps can be streamed (batched) through the gRPC API.
