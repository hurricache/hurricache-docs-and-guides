# LinkedList

A doubly linked list of typed values. Efficient O(1) push/pop at both ends, atomic —
suitable for queues and stacks.

Use cases: task queues, stacks, event journals with double-ended access.

## Java API

| Method | What it does | When to use |
|---|---|---|
| `createList(key, values, ttl?)` → `KeyHintData` | Create a list with initial content | |
| `getList(key)` → `List<Variant>` | Read the whole list | Full fetch |
| `pushHead(key, values)` → `Integer` | Add at the head | Stack (LIFO) together with `popHead` |
| `pushTail(key, values)` → `Integer` | Add at the tail | Queue (FIFO) together with `popHead` |
| `popHead(key)` → `Variant` | Atomically take from the head | Race-free task assignment |
| `popTail(key)` → `Variant` | Atomically take from the tail | |
| `peekHead(key)` / `peekTail(key)` → `Variant` | Read without removing | |
| `deleteHead(count)` / `deleteTail(count)` → `Integer` | Delete N elements from an end | Journal trimming |
| `getAndDeleteListElementsInRange(key, from, to)` → `List<Variant>` | Read and delete a range | Batch consumption |
| `removeAt(key, pos)` → `Integer` | Remove by position | |
| `getSize(key)` → `Integer` | List length | |

## Run the Java example

Start a standalone node and install the Java SDK as described in
[Getting Started](../getting-started/getting_started_en.md). From the repository root,
run [LinkedListExample.java](java/src/main/java/com/hurricache/examples/LinkedListExample.java).

```sh
mvn -f datatypes/java/pom.xml compile exec:java '-Dexample.mainClass=com.hurricache.examples.LinkedListExample'
```

The example connects to `127.0.0.1:50000` by default. To use another endpoint, set
`HURRICACHE_HOST` or `HURRICACHE_PORT`.

Each run creates a fresh list with a five-minute TTL and an initial value of `2`.
`pushHead` prepends `1` and `pushTail` appends `3`. Then `popHead` and `popTail`
each atomically remove and return one element, leaving `2` in the list.

```text
After pushes: [1, 2, 3]
Popped head: 1
Popped tail: 3
Remaining list: [2]
```

## Notes

- All pop/push operations are atomic server-side — two clients can never take the same
  element.
- TTL applies to the whole container.
- If you need random access by index, see ArrayList.
