# FIFO queue

A first-in-first-out queue with an atomic pop. The main scenario is distributing tasks
across concurrent workers. Each element can be claimed by at most one client.

Use cases: order/task queues, work balancing across workers, event buffers.

## Java API

| Method | What it does | When to use |
|---|---|---|
| `createQueue(key, values, ttl?)` → `KeyHintData` | Create a queue with initial content | |
| `pushTail(key, values)` → `Integer` | Enqueue at the tail | Submitting a task |
| `popHead(key)` → `Variant` | Atomically take from the head | Assigning a task to a worker: one element — one recipient |
| `peekHead(key)` / `peekTail(key)` → `Variant` | Read without removing | Queue inspection |
| `deleteHead(count)` / `deleteTail(count)` → `Integer` | Delete N from an end | Cleanup/trimming |
| `getSize(key)` → `Integer` | Queue depth | Lag monitoring |

## Run the Java example

Start a standalone node and install the Java SDK as described in
[Getting Started](../getting-started/getting_started_en.md). From the repository root,
run [QueueExample.java](java/src/main/java/com/hurricache/examples/QueueExample.java).

```sh
mvn -f datatypes/java/pom.xml compile exec:java '-Dexample.mainClass=com.hurricache.examples.QueueExample'
```

The example connects to `127.0.0.1:50000` by default. To use another endpoint, set
`HURRICACHE_HOST` or `HURRICACHE_PORT`.

Each run creates an empty queue with a fresh key and a five-minute TTL, then
enqueues `job-1` and `job-2` in that order. The first pop returns `job-1`. Two
asynchronous pops with distinct client IDs then compete for `job-2`. Either can
win, and the other receives an empty result.

```text
First claim: job-1
Competing claims: one got job-2, one got no job
Final queue depth: 0
```

See the [concurrent task-claiming recipe](../patterns-and-recipes/concurrency/task-claiming.en.md)
for worker loops and delivery semantics.

## Notes

- `popHead` atomicity eliminates races: no SET NX EX-style patterns needed to hand out
  tasks.
- Pop removes the element immediately. At-least-once processing requires tracking
  claimed jobs and requeuing jobs a worker fails to acknowledge.
- TTL applies to the whole container.
