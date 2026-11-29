# Recipe 7. Priority Work Distribution: priority-ordered claiming without duplicates

## 1. Problem

A task queue with priorities: more urgent tasks must be picked up first, but
throughput comes from several workers. Two requirements: entries with the
lowest priority value (most urgent) are always taken first, and the same work
must never reach two workers. An extra twist: the same task (same name) may
live at several priorities at once — e.g. a "normal" run and an "urgent"
re-run of the same job — and those must be independent entries, not one
priority overwriting another.

## 2. Concurrent scenario

The queue holds five entries: `("job-A", 10)`, `("job-B", 50)`,
`("job-A", 50)`, `("job-A", 90)`, `("job-C", 90)` (lower weight = more
urgent). Two workers each take three entries concurrently. The fair outcome:
`("job-A", 10)` is popped first, all five entries are distributed with no
losses or duplicates, and `("job-A", 10)` and `("job-A", 90)` coexist as
distinct entries. The naive "read top-N → delete" implementation duplicates
entries under the race, and a key-value map "name → priority" overwrites one
priority with another.

## 3. Naive solution and why it breaks

```text
top = read_range(queue, order asc, limit N)
for t in top:
    execute(t)
    delete(queue, t)
```

Read and delete are separate — both workers grab the same top. And if the
priority is stored as a map value keyed by name, re-submitting `job-A` with a
new priority erases the old one — one of the submissions is lost. What is
needed is a container whose entry identity is composite `(weight, name)`, plus
one atomic "return and delete the most urgent" operation.

## 4. HurriCache solution

- One `ORDERED_SET` per queue: element = task name, weight = priority. The
  entry identity is composite `(weight, payload)`: the same name at several
  priorities means several distinct set entries — they do not conflict and do
  not overwrite each other.
- Worker: `get_and_delete_element_in_range_ordered_set(pos=0, end=MAX)` —
  atomically returns and deletes entries in ascending weight order, i.e. most
  urgent first. Concurrent calls from two workers get disjoint result sets —
  duplicates are impossible by construction.
- Changing a priority: delete the old entry with the exact `(name, old
  priority)` selector and add the new one — there is no implicit "overwrite by
  name", and there should not be one. This step is not shown in the example —
  it is assembled from the same primitives (exact delete +
  `add_element_with_weight`).

Claiming note: the operation takes the whole matching range in one call — the
batch is indivisible. The worker processes everything it claimed, so no limit
is needed inside a single claim: there is no partial claim to lose.

## 5. Algorithm flowchart

```mermaid
flowchart TD
    P[Producer] --> Q["add_element_with_weight name priority"]
    Q --> S["ORDERED_SET key = weight + name"]
    S --> D{Same name at two priorities?}
    D -- yes --> E["Two independent entries"]
    W[Worker] --> R["get_and_delete_range 0..MAX"]
    R --> F{Any entries?}
    F -- yes --> X["Execute in weight asc order"]
    X --> R
    F -- no --> Z["Queue is empty"]
```

## 6. Sequence diagram

```mermaid
sequenceDiagram
    participant P as Producer
    participant W1 as Worker 1
    participant W2 as Worker 2
    participant HC as HurriCache

    P->>HC: add job-A@10, job-B@50, job-A@50, job-A@90, job-C@90
    Note over HC: job-A lives at three priorities as three entries
    par race for the most urgent range
        W1->>HC: get_and_delete_range 0..MAX
        W2->>HC: get_and_delete_range 0..MAX
    end
    HC-->>W1: job-A@10, job-B@50, job-A@50
    HC-->>W2: job-A@90, job-C@90
    Note over W1,W2: priorities respected, no duplicates
    Note over W1,W2: the split between workers is race-dependent, not fixed
```

## 7. Python code

Full example: [`examples/python/priority-work-distribution/main.py`](../examples/python/priority-work-distribution/main.py).
Run: `PYTHONPATH=<path to hurricache-python-client> python3 main.py`.
Key fragment:

```python
def enqueue(cache, task: str, priority: int) -> None:
    cache.add_element_with_weight(QUEUE, values=[OrderedVariant.of_bytes(task.encode(), order=priority)])

def worker(cache, name: str) -> list[tuple[str, int]]:
    """A claim batch is atomic and unbounded: process everything claimed."""
    got: list[tuple[str, int]] = []
    while True:
        batch = cache.get_and_delete_element_in_range_ordered_set(QUEUE, pos=0, end=MAX_URGENT_ORDER)
        if not batch:
            break
        got += [(item.variant.value.decode(), item.order) for item in batch]
    return got
```

## 8. Go code

Full example: [`examples/go/priority-work-distribution/main.go`](../examples/go/priority-work-distribution/main.go).
Run: `go run ./priority-work-distribution` from the `examples/go` directory.
Key fragment:

```go
batch, err := c.GetAndDeleteElementInRangeOrderedSet(ctx, queueKey,
    hurricache.Ptr(uint64(0)), hurricache.Ptr(^uint64(0)), false, hurricache.Options{})
// The whole range is claimed atomically: the most urgent entries go first,
// and they are already deleted for the other workers
```

## 9. Errors and edge cases

- **Duplicate claiming** — impossible: read and delete are one atomic
  operation, and the engine guarantees disjoint result sets.
- **Priority overwrite by name** — does not happen: entry identity is
  composite `(weight, payload)`, so "same name, different priority" is an
  independent entry. If you actually need to change a priority, delete the old
  entry with the exact selector and add the new one.
- **First insert** — `add_element_with_weight` requires an existing container
  (`KeyNotFoundError` otherwise); the first entry is created via
  `create_ordered_set`.
- **Empty queue** — an empty result set, not an error; do not confuse it with
  transport errors.
- **Worker crash after claiming** — the claimed entry is lost if the worker
  dies before executing it (at most once). Reliable re-queuing requires a
  second "in-flight" set with timeout-based requeue — out of scope here.

## 10. Limitations and guarantees

- Delivery semantics are **at most once**: the atomic pop eliminates
  duplicates but does not recover tasks after a worker crash. "Exactly once"
  is not claimed.
- Ordering is strictly by ascending weight within a claim; ties on weight are
  ordered by payload, so the order within one priority level is deterministic.
- Priorities are absolute numbers (lower = more urgent); the assignment policy
  is up to the application. For flexible schemes use value bands (`0-999`
  urgent, `1000+` background).
- A duplicated id at several priorities is executed as many times as it was
  submitted — if the business rule requires "at most one execution per id",
  deduplicate on the executor side (e.g. a separate set of completed ids).
