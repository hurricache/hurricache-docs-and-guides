# Recipe 6. Delayed Task Scheduler: tasks "run at time T", claimed exactly once

## 1. Problem

A delayed-task scheduler: a producer submits tasks with an execution time, and
several workers pick up the ones whose time has come. Two requirements: a task
must not run before its scheduled time, and every task must be executed by
**exactly one** worker — otherwise a payment is charged twice or an email is
sent twice. Keeping the queue in-process is not an option: any node may
restart, and the workers run on different machines.

## 2. Concurrent scenario

Three overdue tasks sit in the queue; two workers simultaneously query "all
tasks with execute_at <= now". The fair outcome: every task goes to exactly
one worker — three executions, no duplicates. The naive "read range → execute
→ delete executed" implementation executes some tasks twice: both workers read
the same range before either of them has deleted anything.

The example runs a two-phase scenario: first an "early" worker claims the two
zero-delay tasks (proving that due tasks are visible immediately), then after
a 350 ms pause two workers race for the three delayed tasks — each task is
claimed by exactly one executor.

## 3. Naive solution and why it breaks

```text
due = read_range(tasks, weight <= now)
for t in due:
    execute(t)
    delete(tasks, t)
```

Read and delete are two operations; the window between them lets the second
worker read the same tasks. Wrapping the whole "read → execute → delete" cycle
in a lock serializes the polling and still does not save you if a worker dies
mid-list. The correct answer is **one** atomic "return and delete range"
operation — a claimed entry is gone for everyone else at the moment of the
claim.

## 4. HurriCache solution

- One `ORDERED_SET` per queue: element = task name, weight = `execute_at`
  (epoch ms). Ordering by weight gives a natural "overdue first" order.
- Producer: `add_element_with_weight` with weight = `now + delay`. The
  container must exist — the first task is created via `create_ordered_set`,
  the rest are added to it.
- Worker: `get_and_delete_element_in_range_ordered_set(pos=0, end=now)` —
  atomically returns and deletes all elements with weight <= now. Two workers
  calling it concurrently get disjoint result sets: a claimed entry is already
  deleted for the others. Duplicates are impossible by construction.
- "Not due yet" is just an empty range: an empty result means no overdue
  tasks; the next tasks become due later.

Performance note: the operation claims the whole matching range in one call,
so with thousands of overdue tasks a worker receives all of them at once —
scale the number of calls, not the range size.

## 5. Algorithm flowchart

```mermaid
flowchart TD
    P[Producer] --> Q["add_element_with_weight task execute_at"]
    Q --> S["ORDERED_SET sorted by weight"]
    W[Worker] --> R["get_and_delete_range 0..now"]
    R --> E{Any due tasks?}
    E -- yes --> X["Execute the claimed tasks"]
    X --> R
    E -- no --> Z["Sleep until the next poll cycle"]
```

## 6. Sequence diagram

```mermaid
sequenceDiagram
    participant P as Producer
    participant W1 as Worker 1
    participant W2 as Worker 2
    participant HC as HurriCache

    P->>HC: add_element_with_weight(task-3, weight=T+300ms)
    P->>HC: add_element_with_weight(task-4, weight=T+300ms)
    P->>HC: add_element_with_weight(task-5, weight=T+300ms)
    Note over HC: time T+300ms arrives
    par race for the range
        W1->>HC: get_and_delete_range 0..now
        W2->>HC: get_and_delete_range 0..now
    end
    HC-->>W1: task-3, task-4, task-5
    HC-->>W2: empty
    Note over W1,W2: every task was claimed by exactly one worker
```

## 7. Python code

Full example: [`examples/python/delayed-task-scheduler/main.py`](../examples/python/delayed-task-scheduler/main.py).
Run: `PYTHONPATH=<path to hurricache-python-client> python3 main.py`.
Key fragment:

```python
def schedule(cache, task: str, delay_ms: int) -> None:
    cache.add_element_with_weight(
        TASKS, values=[OrderedVariant.of_bytes(task.encode(), order=now_ms() + delay_ms)])

def worker(cache, name: str, rounds: int) -> list[str]:
    done: list[str] = []
    for _ in range(rounds):
        due = cache.get_and_delete_element_in_range_ordered_set(TASKS, pos=0, end=now_ms())
        done += [item.variant.value.decode() for item in due]
        if not due:
            break
    return done
```

## 8. Go code

Full example: [`examples/go/delayed-task-scheduler/main.go`](../examples/go/delayed-task-scheduler/main.go).
Run: `go run ./delayed-task-scheduler` from the `examples/go` directory.
Key fragment:

```go
due, err := c.GetAndDeleteElementInRangeOrderedSet(ctx, tasksKey,
    hurricache.Ptr(uint64(0)), hurricache.Ptr(nowMs()), false, hurricache.Options{})
// Every returned element is deleted from the set atomically with the read —
// the second worker will never see it
```

## 9. Errors and edge cases

- **Double execution** — impossible by construction: read and delete are a
  single atomic operation, and the engine guarantees disjoint result sets.
- **Worker crash after claiming** — the task is considered done and is lost if
  the worker dies before executing it. The recipe models "at most once"; for
  re-delivery keep a second "in-flight" set and re-queue tasks on a timeout
  (that hardened variant is an extra step, out of scope here).
- **First insert** — `add_element_with_weight` requires an existing container
  (`KeyNotFoundError` otherwise); the first task is created via
  `create_ordered_set`.
- **Empty result** — not an error: an empty list is returned. Do not confuse
  it with transport errors — those follow your application's retry policy.
- **Duplicate task names** — a set element is identified by the `(weight,
  payload)` pair: the same name with a different execution time means two
  independent entries, and both will run (the second does not overwrite the
  first). A fully identical pair (same weight + same name) is deduplicated
  into one entry. If running the same name twice is unacceptable, either make
  the name unique (uuid/seq) or deduplicate on the executor side.

## 10. Limitations and guarantees

- Delivery semantics are **at most once**: the atomic pop guarantees no
  duplicates, but no recovery after a worker crash. "Exactly once" is not
  claimed here — it would require an execution journal on top of these
  primitives.
- Scheduling precision is bounded by the worker's poll interval and clock
  accuracy; this is a soft real-time scheduler, not a strict deadline
  guarantee.
- Cost is O(log n) per insert and O(k) per claim of k overdue tasks; output is
  ordered by weight, so tasks with equal times come out in submission order.
- For different task classes use separate sets (`tasks:<class>`) — the queue
  shards naturally and requires no filtering at claim time.
