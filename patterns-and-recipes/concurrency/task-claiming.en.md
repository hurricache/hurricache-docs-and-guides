# Recipe 15. Concurrent Task Claiming: draining a shared queue without duplicates

## 1. Problem

A pool of workers drains tasks from a shared queue: every task must go to
exactly one executor. Producers append tasks at any time, including while the
workers are busy. The classic mistake — "read the head → work on it → delete"
— duplicates execution when two workers race for the same queue head.

## 2. Concurrent scenario

The queue holds three tasks, and a producer appends three more mid-run. Two
workers race for the queue head. The fair outcome: all six tasks are
processed, each by exactly one worker, and the queue ends empty. The naive
"peek head → process → delete head" lets both workers take the same head:
both read it before either deletes it.

## 3. Naive solution and why it breaks

```text
task = peek_head(queue)
execute(task)
delete_head(queue)
```

There is a race window between the read and the delete: the second worker
reads the same head. The right answer: **"return and remove the head" must be
one atomic operation** — a claimed task is gone for everyone else at the
moment of the claim.

## 4. HurriCache solution

- One `QUEUE` container per task queue — FIFO by construction.
- Producer: `push_tail` — append to the tail (single or batch).
- Worker: `pop_head` — atomically returns and removes the head. Two workers
  calling pop concurrently get different tasks: the second head is already the
  next one.
- An empty queue is not an error: `pop_head` returns an empty value (or
  `NotFound` when the key is absent) — that is the "no work" signal, and the
  worker waits for the next poll cycle.

Semantics note: pop is at most once per task: a claimed task is deleted for
everyone else, but a worker that crashes after claiming loses it. For reliable
processing see recipe 13 (job scheduler with explicit re-queue) and the
limitations below.

## 5. Algorithm flowchart

```mermaid
flowchart TD
    P[Producer] --> T["push_tail tasks"]
    T --> Q[QUEUE FIFO]
    W[Worker] --> R[pop_head]
    R --> E{Queue empty?}
    E -- no --> X["Process the task"]
    X --> R
    E -- yes --> Z["No work: next poll cycle"]
```

## 6. Sequence diagram

```mermaid
sequenceDiagram
    participant P as Producer
    participant W1 as Worker 1
    participant W2 as Worker 2
    participant HC as HurriCache

    P->>HC: push_tail(task-4..task-6)
    par race for the head
        W1->>HC: pop_head
        W2->>HC: pop_head
    end
    HC-->>W1: task-1
    HC-->>W2: task-2
    Note over W1,W2: different tasks, no duplicates
    W1->>HC: pop_head → task-3
    W2->>HC: pop_head → task-4
    W1->>HC: pop_head → empty
    Note over HC: queue is drained
```

## 7. Python code

Full example: [`examples/python/task-claiming/main.py`](../examples/python/task-claiming/main.py).
Run: `PYTHONPATH=<path to hurricache-python-client> python3 main.py`.
Key fragment:

```python
try:
    task = cache.pop_head(TASKS)
except KeyNotFoundError:
    task = None
if task is None or task.value is None:
    idle += 1  # empty queue is a normal outcome, not an error
    time.sleep(0.05)
    continue
idle = 0
done.append(task.value.decode())
```

## 8. Go code

Full example: [`examples/go/task-claiming/main.go`](../examples/go/task-claiming/main.go).
Run: `go run ./task-claiming` from the `examples/go` directory.
Key fragment:

```go
task, err := c.PopHead(ctx, tasksKey, hurricache.Options{})
if err != nil {
    if status.Code(err) == codes.NotFound {
        idle++
        time.Sleep(50 * time.Millisecond)
        continue
    }
    return nil, fmt.Errorf("%s pop: %w", name, err)
}
if task.IsNone() {
    idle++ // empty queue is a normal outcome, not an error
    time.Sleep(50 * time.Millisecond)
    continue
}
```

## 9. Errors and edge cases

- **Double claim of one task** — impossible: `pop_head` is atomic, exactly one
  call gets the head; the second gets the next one (or emptiness).
- **Empty queue** — a normal branch: an empty value from `pop_head`, not an
  error; a missing key is `KeyNotFoundError` / `codes.NotFound` (the queue was
  never created). Distinguish them: the first means "no work", the second "no
  queue".
- **Worker crash after pop** — the task is lost: pop deleted it before
  execution. If loss is unacceptable, use the recipe 13 approach (in-flight
  records + timeout re-queue).
- **Producer appends mid-run** — normal: new tasks land on the tail and are
  taken by the next pops; there is no "append vs claim" race.
- **First queue creation** — `create_queue` with an initial batch; `push_tail`
  without a container returns `KeyNotFoundError` / `codes.NotFound`.

## 10. Limitations and guarantees

- The semantics are **at most once per task**: the atomic pop eliminates
  duplicates but does not recover a task after a worker crash. "Exactly once"
  is not claimed.
- This is not a replacement for a durable broker: HurriCache coordinates the
  atomic claim from an operational queue; durability of tasks and results
  belongs to the application's storage.
- Ordering is FIFO by append time; QUEUE has no priorities — for priority
  queues see recipe 7.
- `pop_head` takes one task per call; for batches use the range operations on
  LIST/VECTOR (get_and_delete range) with the same atomic claim semantics.
