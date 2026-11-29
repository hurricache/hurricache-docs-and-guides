"""Concurrent task claiming from a shared queue: every task taken exactly once.

Tasks live in a QUEUE container. Workers claim with pop_head — an atomic
"return and remove the head": a claimed task is gone for the other workers.
Producers append with push_tail. An empty queue is a normal outcome, not an
error.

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
from hurricache.grpc.exceptions import HurriCacheRpcError, KeyNotFoundError  # noqa: E402
from hurricache.grpc.models import Variant  # noqa: E402

TASKS = os.environ.get("TASKS_KEY", "recipe:r15:tasks").encode()
TASK_COUNT = 6


def worker(cache, name: str, idle_rounds: int = 2) -> list[str]:
    """Pop tasks until the queue stays empty for `idle_rounds` polls."""
    done: list[str] = []
    idle = 0
    while idle < idle_rounds:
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
    print(f"{name}: processed {sorted(done)}")
    return done


def main() -> None:
    cache = hc.connect()
    try:
        cache.remove(TASKS)
    except KeyNotFoundError:
        pass
    cache.create_queue(TASKS, values=[Variant.of_bytes(f"task-{i}".encode()) for i in range(1, 4)])

    with ThreadPoolExecutor(max_workers=2) as pool:
        f1 = pool.submit(worker, cache, "worker-1")
        f2 = pool.submit(worker, cache, "worker-2")
        time.sleep(0.05)
        # producer appends more tasks mid-run
        cache.push_tail(TASKS, values=[Variant.of_bytes(f"task-{i}".encode()) for i in range(4, TASK_COUNT + 1)])
        d1, d2 = f1.result(), f2.result()

    done = d1 + d2
    print(f"total processed: {sorted(done)}")
    assert sorted(done) == [f"task-{i}" for i in range(1, TASK_COUNT + 1)], \
        f"tasks lost/duplicated: {done}"
    assert len(done) == len(set(done)), "a task was processed twice"
    left = cache.pop_head(TASKS)
    assert left is None or left.value is None, "queue must be drained"
    print("INVARIANT OK: every task was claimed by exactly one worker; the queue is drained")
    cache.close()


if __name__ == "__main__":
    main()
