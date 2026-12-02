# OrderedMap (weight + payload)

HurriCache's signature container: key + weight + payload in one structure with a shared
TTL. It replaces the Redis "sorted set for ordering + hash for data" idiom — ordering
and content are updated in one operation and live under one TTL, without application
glue between two keys.

Use cases: routing candidates with weight and metadata, price lists, ratings with
attributes, delayed jobs with bodies.

## Java API

| Method | What it does | When to use |
|---|---|---|
| `createOrderedMap(key, map, ttl?)` → `KeyHintData` | Create with initial content (`OrderedPayload` = key+weight → `Variant`) | |
| `addElementOrderedMap(key, orderedKey, value)` → `Integer` | Add/update an element | |
| `incrementOrder(key, OrderedPayload(key, curWeight), delta)` → `Boolean` | Atomic weight increment/decrement, payload preserved; leaving uint64 range → `OUT_OF_RANGE` | Ratings/priorities with attributes |
| `update(key, OrderedPayload(key, curWeight), newWeight)` → `Boolean` | Absolute weight, payload preserved | Reordering without data loss |
| `getOrderedMap(key)` → `Map<OrderedPayload, Variant>` | Read the whole map | |
| `getElementInRangeOrderedMap(key, from, to, reverse)` → `Map<OrderedPayload, Variant>` | Read a weight range | Top-N candidates, priority selection |
| `getAndDeleteElementInRangeOrderedMap(key, from, to, reverse)` → `Map<OrderedPayload, Variant>` | Atomically read and delete a weight range | Claiming ready jobs with their bodies |
| `getInContainer(key, orderedKey)` → `Variant` | Point read of a payload | |
| `removeFromContainerByKey(key, orderedKey)` → `Integer` | Remove an element | |
| `addInContainer` / other `*InContainer` | Atomics on fields | Counters inside elements |
| `getSize(key)` → `Integer` | Element count | |

## Run the Java example

Start a standalone node and install the Java SDK as described in
[Getting Started](../getting-started/getting_started_en.md). From the repository root,
run [OrderedMapExample.java](java/src/main/java/com/hurricache/examples/OrderedMapExample.java).

```sh
mvn -f datatypes/java/pom.xml compile exec:java '-Dexample.mainClass=com.hurricache.examples.OrderedMapExample'
```

The example connects to `127.0.0.1:50000` by default. To use another endpoint, set
`HURRICACHE_HOST` or `HURRICACHE_PORT`.

Each run creates a fresh map with a five-minute TTL and jobs at logical times `10`,
`20`, and `30`. The ID and scheduled time form the `OrderedPayload` key, and
the job body is stored as a `Variant` value. One call to
`getAndDeleteElementInRangeOrderedMap` claims the jobs in the inclusive range
`1..20` with their bodies. Repeating the claim finds the range empty, and the
job at time `30` remains scheduled.

```text
Claimed due jobs: [job-1@10=send reminder, job-2@20=refresh report]
Second claim: []
Still scheduled: [job-3@30=export summary]
```

See the [job-scheduler recipe](../patterns-and-recipes/workflows/job-scheduler.en.md)
for timestamp-based scheduling and requeuing.

## Notes

- `OrderedPayload` combines an element key and its weight — an element is addressed by
  the (key, weight) pair.
- One TTL per container: ordering and payload never drift apart in lifetime.
- Weight is uint64; reads are ordered by ascending weight.
