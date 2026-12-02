# HashSet

A classic set of unique typed values. Atomic member add/remove operations run
server-side.

Use cases: tags, unique identifiers, allow/deny lists, membership checks.

## Java API

| Method | What it does | When to use |
|---|---|---|
| `createSet(key, members, ttl?)` → `KeyHintData` | Create a set with initial content | |
| `addElementUnordered(key, members)` → `Integer` | Add members and return how many were new | `SADD` analogue |
| `getSet(key)` → `List<Variant>` | Read the whole set | `SMEMBERS` analogue |
| `containsKey(key, memberBytes)` → `Boolean` | Check membership for a byte-valued member | `SISMEMBER` analogue |
| `removeFromContainerByKeyAndValue(key, ContainerType.SET, List.of(), members)` → `Integer` | Remove members by value and return how many were removed | `SREM` analogue |
| `popInContainer(key, member)` → `Variant` | Atomically take a member | `SPOP` analogue for a specific member |
| `getSize(key)` → `Integer` | Set cardinality | `SCARD` analogue |

## Run the Java example

Start a standalone node and install the Java SDK as described in
[Getting Started](../getting-started/getting_started_en.md). From the repository root,
run [HashSetExample.java](java/src/main/java/com/hurricache/examples/HashSetExample.java).

```sh
mvn -f datatypes/java/pom.xml compile exec:java '-Dexample.mainClass=com.hurricache.examples.HashSetExample'
```

The example connects to `127.0.0.1:50000` by default. To use another endpoint, set
`HURRICACHE_HOST` or `HURRICACHE_PORT`.

Each run creates a fresh set containing `alpha` with a five-minute TTL. The first
addition of `beta` increases the set size to `2`. Adding `beta` again returns `0`
because it is already present. The example checks membership before and after
removing `beta` by value, then confirms `alpha` remains.

```text
Added beta: 1
Added beta again: 0
Set size after adds: 2
Beta present before removal: true
Removed beta: 1
Beta present after removal: false
Remaining members: [alpha]
```

## Notes

- Set algebra (`SINTER`/`SUNION`/`SDIFF`) is computed client-side from `getSet`.
- Duplicates are dropped — the set stores unique values.
- TTL applies to the whole container.
- If members need weights, see OrderedSet.
