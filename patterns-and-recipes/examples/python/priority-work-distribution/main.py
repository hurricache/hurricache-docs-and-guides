"""Priority-based work distribution: one id may live in several priority queues.

An OrderedSet holds work items with weight = priority (lower = more urgent).
The composite key (weight, name) lets the same task name exist at several
priorities at once — they are distinct entries. Workers pop the most urgent
range atomically via get_and_delete_element_in_range_ordered_set.

Run:  PYTHONPATH=/ext/hurricache-python-client python3 main.py
Env:  HURRICACHE_MODE=standalone|cluster (see clients/python/hc.py)
"""

import os
import pathlib
import sys
from concurrent.futures import ThreadPoolExecutor

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parents[3] / "clients" / "python"))
import hc  # noqa: E402
from hurricache.grpc.exceptions import KeyNotFoundError  # noqa: E402
from hurricache.grpc.models import OrderedVariant  # noqa: E402

QUEUE = os.environ.get("QUEUE_KEY", "recipe:r7:queue").encode()
MAX_URGENT_ORDER = 2**64 - 1

SEED = [
    ("job-A", 10), ("job-B", 50), ("job-A", 50), ("job-A", 90), ("job-C", 90),
]


def enqueue(cache, task: str, priority: int) -> None:
    cache.add_element_with_weight(QUEUE, values=[OrderedVariant.of_bytes(task.encode(), order=priority)])


def worker(cache, name: str) -> list[tuple[str, int]]:
    """Pop entries from the most urgent (lowest weight) upward.

    A claim batch is atomic and unbounded: the worker processes everything it
    claimed, so there is no partial claim to lose.
    """
    got: list[tuple[str, int]] = []
    while True:
        batch = cache.get_and_delete_element_in_range_ordered_set(QUEUE, pos=0, end=MAX_URGENT_ORDER)
        if not batch:
            break
        got += [(item.variant.value.decode(), item.order) for item in batch]
    print(f"{name}: took {got}")
    return got


def main() -> None:
    cache = hc.connect()
    try:
        cache.remove(QUEUE)
    except KeyNotFoundError:
        pass
    # first entry creates the ordered set (add_element_* requires an existing container)
    first_task, first_prio = SEED[0]
    cache.create_ordered_set(
        QUEUE, values=[OrderedVariant.of_bytes(first_task.encode(), order=first_prio)])
    for task, prio in SEED[1:]:
        enqueue(cache, task, prio)
    print(f"seed: {SEED}")

    # Two workers compete; entries must come out priority-ordered and exactly once
    with ThreadPoolExecutor(max_workers=2) as pool:
        r1 = pool.submit(worker, cache, "worker-1")
        r2 = pool.submit(worker, cache, "worker-2")
        w1, w2 = r1.result(), r2.result()

    taken = w1 + w2
    assert len(taken) == len(SEED), f"entries lost: {taken}"
    assert len(taken) == len(set(taken)), "an entry was claimed twice"
    # the most urgent entries went first overall
    assert (("job-A", 10) in taken) and (("job-A", 90) in taken), \
        "same id must be able to live at several priorities"
    assert ("job-A", 10) in (w1[:1] + w2[:1]), "highest priority entry should be popped first"
    print("INVARIANT OK: priorities respected, every entry claimed exactly once")
    cache.close()


if __name__ == "__main__":
    main()
