# ArrayList (vector)

A list with random access by index. Besides end operations it supports reading,
insertion, replacement and removal by position.

Use cases: ordered collections with positional access, ring buffers, index-based
state tables.

## Java API

| Method | What it does | When to use |
|---|---|---|
| `createVector(key, values, ttl?)` → `KeyHintData` | Create a vector with initial content | |
| `getVector(key)` → `List<Variant>` | Read the whole vector | |
| `getAt(key, pos)` → `Variant` | Read by zero-based index | `LINDEX` analogue |
| `getRange(key, from, to)` → `List<Variant>` | Read a range | `LRANGE` analogue |
| `insertAt(key, pos, value)` → `Integer` | Insert at position | |
| `insertBefore(key, pos, value)` / `insertAfter(key, pos, value)` → `Integer` | Insert before/after position | `LINSERT` analogue |
| `exchangeInContainer(key, pos, value)` → `Number` | Atomically replace a numeric element by index and return its previous value | Numeric `LSET` analogue |
| `removeAt(key, pos)` → `Integer` | Remove by position | |
| `popAt(key, pos)` → `Variant` | Atomically read and remove by position | |
| `getAndDeleteVectorElementsInRange(key, from, to)` → `List<Variant>` | Read and delete a range | |
| `pushHead` / `pushTail` / `popHead` / `popTail` | End operations | Same as LinkedList |
| `getSize(key)` → `Integer` | Length | |

## Run the Java example

Start a standalone node and install the Java SDK as described in
[Getting Started](../getting-started/getting_started_en.md). From the repository root,
run [ArrayListExample.java](java/src/main/java/com/hurricache/examples/ArrayListExample.java).

```sh
mvn -f datatypes/java/pom.xml compile exec:java '-Dexample.mainClass=com.hurricache.examples.ArrayListExample'
```

The example connects to `127.0.0.1:50000` by default. To use another endpoint, set
`HURRICACHE_HOST` or `HURRICACHE_PORT`.

Each run creates a fresh int64 vector `[10, 20, 30]` with a five-minute TTL.
`getAt` reads index `1`, the second element. `exchangeInContainer` replaces
that element with `25` and returns its previous value. `getVector` reads the
whole vector to verify the result.

```text
Index 1 before replacement: 20
Previous value returned by exchangeInContainer: 20
Updated vector: [10, 25, 30]
```

## Notes

- Middle insert/remove is O(n); for heavy end work prefer LinkedList.
- TTL applies to the whole container.
