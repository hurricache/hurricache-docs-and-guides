"""Delayed task scheduler: tasks execute at a given time, claimed exactly once.

An OrderedSet holds tasks with weight = execute_at (epoch ms). Workers atomically
pop due tasks with get_and_delete_element_in_range_ordered_set([0..now]) — an
entry claimed by one worker is gone for the others.

Run:  PYTHONPATH=/ext/hurricache-python-client python3 main.py
Env:  HURRICACHE_MODE=standalone|cluster (see clients/python/hc.py)
"""

import os
import pathlib
import sys
import time
from concurrent.futures import ThreadPoolExecutor

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parents[3] / "clients" / "python"))
import hc  # noqa: E402
from hurricache.grpc.exceptions import KeyNotFoundError  # noqa: E402
from hurricache.grpc.models import OrderedVariant  # noqa: E402

TASKS = os.environ.get("TASKS_KEY", "recipe:r6:tasks").encode()


def now_ms() -> int:
    return int(time.time() * 1000)


def schedule(cache, task: str, delay_ms: int) -> None:
    cache.add_element_with_weight(
        TASKS, values=[OrderedVariant.of_bytes(task.encode(), order=now_ms() + delay_ms)])


def worker(cache, name: str, rounds: int) -> list[str]:
    """Pop and 'execute' due tasks until none are left."""
    done: list[str] = []
    for _ in range(rounds):
        due = cache.get_and_delete_element_in_range_ordered_set(TASKS, pos=0, end=now_ms())
        for item in due:
            done.append(item.variant.value.decode())
        if not due:
            break
    print(f"{name}: executed {sorted(done)}")
    return done


def main() -> None:
    cache = hc.connect()
    try:
        cache.remove(TASKS)
    except KeyNotFoundError:
        pass
    # five tasks: two due now, three due in 300ms
    # first one creates the ordered set (add_element_* requires an existing container)
    cache.create_ordered_set(
        TASKS, values=[OrderedVariant.of_bytes(b"task-1", order=now_ms())])
    for i in range(2, 6):
        schedule(cache, f"task-{i}", 0 if i <= 2 else 300)

    # first pass: only the due-now tasks are claimed
    first = worker(cache, "worker-early", 1)
    assert sorted(first) == ["task-1", "task-2"], f"early pass got {first}"

    time.sleep(0.35)

    # two workers race for the rest — each task is executed exactly once
    with ThreadPoolExecutor(max_workers=2) as pool:
        r1 = pool.submit(worker, cache, "worker-1", 5)
        r2 = pool.submit(worker, cache, "worker-2", 5)
        d1, d2 = r1.result(), r2.result()

    total = first + d1 + d2
    assert sorted(total) == [f"task-{i}" for i in range(1, 6)], f"tasks lost/duplicated: {total}"
    assert len(total) == len(set(total)), "a task was executed twice"
    assert not cache.get_and_delete_element_in_range_ordered_set(TASKS, pos=0, end=now_ms() + 10_000)
    print("INVARIANT OK: every due task was executed exactly once, by exactly one worker")
    cache.close()


if __name__ == "__main__":
    main()
