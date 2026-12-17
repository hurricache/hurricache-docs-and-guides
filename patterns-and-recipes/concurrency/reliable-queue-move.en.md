# Recipe 29. Reliable Queue Handoff with MOVE

## 1. Problem

A worker needs to take a job from a queue and keep it in a visible `current_job`
slot while it is being processed. A client-side `pop → store` sequence has a
failure window: after the pop and before the store, the job exists nowhere.
Concurrent workers also need an atomic claim.

## 2. MOVE as the handoff primitive

`moveData` removes a value from its source and inserts it at the destination as
one operation. For a queue worker:

```text
MOVE queue[0] → current_job
process(current_job)
REMOVE current_job
```

If the job must be retried, move the scalar back to the queue at `UINT64_MAX`
(the tail). There is no application-side read/delete/insert cycle and no
intermediate state in which the job is duplicated or absent from both places.

The primitive is also a resource-claim operation outside queues:
`MOVE AVAILABLE_RESOURCES → WORKER_RESERVED_RESOURCE`. Two workers cannot claim
the same resource, an occupied destination remains untouched, and `return_value`
can return the reserved value. The general operation is an atomic transfer of
typed state between data structures.

## 3. Partition and placement rules

- By default, both keys must belong to the same logical partition; one partition
  write lock covers the entire handoff.
- `allow_cross_partition=true` permits two partitions on the same node and takes
  both locks in partition-index order. MOVE between nodes is rejected.
- A scalar destination must be absent. An existing scalar or MAP key returns
  `MOVE_DST_ALREADY_EXIST` without consuming the source.
- SET is a destination-only container. Use an empty `dstContainerKey` as its
  destination selector. MOVE from SET returns `MOVE_NOT_APPLICABLE`.
- TTL travels with the value. The TTL of a destination container is unchanged.
- Control destination placement through the destination endpoint's key hint. The
  weak hash selects its logical partition; the server computes an omitted strong
  hash from the actual key. Reuse the returned `destinationKeyHint` for every
  later read, removal, or MOVE of that key, especially when custom placement was used.
- `MOVE_OK` acknowledges atomic application by the partition owner. Backup
  replication is asynchronous: the response does not mean that the backup has
  already applied the move, and it is not a durability guarantee across node loss.

## 4. Queue → scalar → completed

```mermaid
flowchart LR
    Q[Pending QUEUE] -->|MOVE head| C[current_job scalar]
    C -->|process| W[Worker]
    W -->|success: REMOVE| D[Job acknowledged; slot removed]
    C -->|retry: MOVE to tail| Q
```

The source queue remains present when empty. A missing source key or element
returns `MOVE_SRC_NOT_FOUND`; a missing destination container returns
`MOVE_DST_NOT_FOUND`.

## 5. Concurrent workers

```mermaid
sequenceDiagram
    participant P as Producer
    participant W1 as Worker 1
    participant W2 as Worker 2
    participant HC as HurriCache

    P->>HC: push_tail(job-1, job-2)
    W1->>HC: MOVE queue[0] → current:worker-1
    W2->>HC: MOVE queue[0] → current:worker-2
    HC-->>W1: MOVE_OK + job-1
    HC-->>W2: MOVE_OK + job-2
    W1->>HC: REMOVE current:worker-1
    W2->>HC: MOVE current:worker-2 → queue[UINT64_MAX]
```

Each worker needs its own destination scalar. `return_value=true` includes the
moved value in `MoveResponse` and avoids a follow-up `GET`. The response's
`destinationKeyHint` is available as `result.hint` in Python, `result.Hint` in Go,
`result.getHint()` in Java, and `result.hint` in C++; retain it for subsequent
operations on the destination key.

## 6. Python

Full example: [`examples/python/reliable-queue-move/main.py`](../examples/python/reliable-queue-move/main.py).

```python
result = cache.move(QUEUE, CURRENT, src_selector=0, return_value=True)
if result.status == MoveStatus.SRC_NOT_FOUND:
    return False  # no pending job
if not result.success:
    raise RuntimeError(result.message)
process(result.value.require_bytes())
cache.remove(CURRENT, hint=result.hint)
```

Run from the example directory:

```bash
PYTHONPATH=/ext/hurricache-python-client python3 main.py
```

## 7. Go

Full example: [`examples/go/reliable-queue-move/main.go`](../examples/go/reliable-queue-move/main.go).

```go
result, err := client.Move(ctx,
    hurricache.MoveEndpoint{Key: queueKey, Selector: uint64(0)},
    hurricache.MoveEndpoint{Key: currentKey},
    hurricache.MoveOptions{ReturnValue: true})
if err != nil {
    return err
}
if result.Status == hurricache.MoveSrcNotFound {
    return nil // no pending job
}
if !result.Success() {
    return fmt.Errorf("move: %s", result.GetMessage())
}
currentHint = result.Hint // use for the next MOVE/REMOVE of currentKey
```

Run `go run ./reliable-queue-move` from `patterns-and-recipes/examples/go`.

## 8. Retry instead of completion

On success, remove `current_job`. To retry, move it back instead:

- Python: `dst_selector=(1 << 64) - 1`.
- Go: `Selector: uint64(math.MaxUint64)`.
- Java: `MoveEndpoint.atTail(queueKey)`.

A retry decision and the queue insertion share the same atomic MOVE. The job
returns to the pending queue without a separate producer call.

### Recovery after a worker crash

```text
Worker crashes
    → current_job remains available
        → a recovery owner determines that the worker is unavailable
        → MOVE current_job → queue[UINT64_MAX]   # explicit retry
        → or TTL cleanup                         # deletion only
```

Deciding whether a worker is dead, temporarily unreachable, or merely slow belongs
to the application's recovery policy. TTL expiration is not a retry mechanism: it
only removes the expired record. If completed-job history is required, MOVE the
value to an application-owned completed store instead of removing it.

## 9. Error handling

`MoveResult` is separate from transport success. Check `MOVE_OK` before using the
optional returned value. `message` explains result-level rejections. Protocol
errors, lock denial, and single-partition routing use their normal gRPC statuses.
Use unique job identifiers when payloads can be equal, especially before adding
jobs to SET.

## 10. Guarantees and limitations

MOVE guarantees an atomic source removal plus destination insertion under the
partition lock(s). It does not provide exactly-once execution: a worker can crash
after completing external side effects. Recovery, retry limits, idempotency of
side effects, and durable result storage remain application concerns. A scalar
left after a worker crash stays available for an explicit retry or TTL cleanup;
TTL by itself does not requeue the job. `MOVE_OK` is an owner-side acknowledgement;
backup application remains asynchronous and is not a cross-node durability guarantee.
