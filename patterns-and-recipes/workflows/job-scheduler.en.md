# Recipe 13. Distributed Job Scheduler: jobs with payloads, retried on failure

## 1. Problem

Background jobs (sending an email, a report, a sync) are scheduled by several
producers and drained by a pool of workers. A job must run exactly once, but
when execution fails it must be re-queued with a delay — otherwise work is
lost. Unlike a plain delayed list, a job carries a payload (what to do), and
the worker must receive it together with the claim.

## 2. Concurrent scenario

Four jobs: three are due now, one (`job-c`) is due in 300 ms, and `job-flaky`,
which fails on its first execution. Two workers race for the due jobs. The
fair outcome: every job is executed by exactly one worker exactly once;
`job-flaky` is re-queued with a backoff after its failure and finishes on the
second attempt; the queue is empty. The naive "read the due list → execute →
delete executed" duplicates execution under the race.

## 3. Naive solution and why it breaks

```text
due = read_due(queue, now)
for job in due:
    execute(job)
    delete(queue, job)
```

Read and delete are separate — two workers read the same range and execute the
same jobs twice. The right answer: **claim and delete must be one atomic
operation**, and the job payload must arrive together with the claim —
otherwise it takes a separate (unprotected) fetch.

## 4. HurriCache solution

- One `ORDERED_MAP` per schedule: key = job id, weight = `execute_at`
  (epoch ms), value = payload. OrderedMap orders by execution time and stores
  the payload inside the job record.
- Worker: `get_and_delete_element_in_range_ordered_map(pos=0, end=now)` —
  atomically returns `(key, value)` pairs and deletes them. Two workers get
  disjoint result sets — duplicates are impossible by construction.
- An execution failure is an application-level event: the worker itself
  re-queues the job via `add_element_ordered_map` with a new weight
  (`now + backoff`). The engine does not "redeliver" jobs — retry is an
  application policy, which is exactly what the example demonstrates.
- A range claim is indivisible: the whole claimed batch belongs to the worker;
  there is no partial claim.

## 5. Algorithm flowchart

```mermaid
flowchart TD
    P[Producer] --> S["add_element_ordered_map job_id execute_at payload"]
    S --> Q["ORDERED_MAP by weight"]
    W[Worker] --> R["get_and_delete_range 0..now"]
    R --> E{Any jobs?}
    E -- yes --> X{Execution ok?}
    X -- yes --> D[Job done]
    X -- no --> B["re-queue: add with weight = now + backoff"]
    B --> Q
    E -- no --> Z["Empty: next poll cycle"]
```

## 6. Sequence diagram

```mermaid
sequenceDiagram
    participant W1 as Worker 1
    participant W2 as Worker 2
    participant HC as HurriCache

    W1->>HC: get_and_delete_range 0..now
    HC-->>W1: job-a, job-b, job-flaky (with payloads)
    W2->>HC: get_and_delete_range 0..now
    HC-->>W2: empty: taken by W1
    Note over W1: job-flaky fails on execution
    W1->>HC: add_element_ordered_map(job-flaky, now+150ms, payload)
    W2->>HC: get_and_delete_range 0..now (later)
    HC-->>W2: job-flaky, job-c
    Note over W1,W2: which worker picks up job-flaky and job-c is timing-dependent
    Note over W1,W2: every job ran exactly once
```

## 7. Python code

Full example: [`examples/python/job-scheduler/main.py`](../examples/python/job-scheduler/main.py).
Run: `PYTHONPATH=<path to hurricache-python-client> python3 main.py`.
Key fragment:

```python
claimed = cache.get_and_delete_element_in_range_ordered_map(JOBS, pos=0, end=now_ms())
for key, payload in claimed.items():          # atomic: claimed == deleted
    job_id = key.value.decode()
    if job_id == FLAKY and not getattr(worker, "flaky_failed", False):
        # the job failed: re-queue it explicitly with a backoff weight
        worker.flaky_failed = True
        schedule(cache, job_id, RETRY_DELAY_MS, payload.value.decode())
        continue
    done.append(job_id)
```

## 8. Go code

Full example: [`examples/go/job-scheduler/main.go`](../examples/go/job-scheduler/main.go).
Run: `go run ./job-scheduler` from the `examples/go` directory.
Key fragment:

```go
claimed, err := c.GetAndDeleteElementInRangeOrderedMap(ctx, jobsKey,
    hurricache.Ptr(uint64(0)), hurricache.Ptr(nowMs()), false, hurricache.Options{})
// ...
if jobID == flakyJob && !flakyFailed {
    // the job failed: re-queue it explicitly with a backoff weight
    flakyFailed = true
    if err := schedule(ctx, c, jobID, retryDelayMs, string(payload)); err != nil {
        return nil, fmt.Errorf("%s requeue: %w", name, err)
    }
    continue
}
done = append(done, jobID)
```

## 9. Errors and edge cases

- **Double execution** — impossible for a claimed job: claim and delete are
  one atomic operation. A duplicate is possible only when a worker explicitly
  re-queues a job (a retry) — that is a managed re-submission, not a race.
- **Worker crash after claiming** — the job is lost (at most once per claim).
  For critical jobs keep an "in-flight" record with a timeout and re-queue via
  a reconciler — see limitations.
- **Infinite retry** — backoff policy and the attempt ceiling belong to the
  application; the example shows one re-queue, production should keep an
  attempt counter in the payload and drop/escalate past the limit.
- **First job** — the container is created with `create_ordered_map`; later
  jobs go through `add_element_ordered_map` (without a container you get
  `KeyNotFoundError` / `codes.NotFound`).
- **Empty claim** — normal: no due jobs, the worker waits for the next poll
  cycle. Do not confuse it with transport errors.

## 10. Limitations and guarantees

- Job delivery is **at most once per claim**: the atomic pop eliminates
  duplicates across workers but does not recover a job after a worker crash.
  "Exactly once" is not claimed: reliable execution is built with an execution
  journal plus a reconciler on top of these primitives.
- This is **not a replacement for a durable job broker**: HurriCache
  coordinates the schedule and the atomic claim of operational state;
  durability of the original jobs and their results belongs to the
  application's storage system.
- Scheduling precision is bounded by the worker poll interval and clock
  accuracy; this is soft real-time, not a deadline guarantee.
- A range claim is indivisible: with many overdue jobs one worker receives
  them all — scale with the number of workers and the poll rate.
