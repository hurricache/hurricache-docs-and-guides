"""Distributed worker registry: liveness by heartbeat weight, dead workers filtered.

Workers live in an OrderedSet: element = worker id, weight = last heartbeat
time (epoch ms). A heartbeat is an atomic increment_order that moves the
weight to "now". Liveness is a range read [now - STALE..+inf): no heartbeat in
the window means the worker is dead — no separate reaper is needed.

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
from hurricache.grpc.models import OrderedPayload, OrderedVariant  # noqa: E402

WORKERS = os.environ.get("WORKERS_KEY", "recipe:r14:workers").encode()
MAX_ORDER = 2**64 - 1
STALE_MS = 400


def now_ms() -> int:
    return int(time.time() * 1000)


def current_weight(cache, worker: str) -> int | None:
    for e in cache.get_element_in_range_ordered_set(WORKERS, pos=0, end=MAX_ORDER):
        if e.variant.value == worker.encode():
            return e.order
    return None


def register(cache, worker: str) -> None:
    cache.add_element_with_weight(
        WORKERS, values=[OrderedVariant.of_bytes(worker.encode(), order=now_ms())])


def heartbeat(cache, worker: str) -> str:
    """Move the worker's weight to now. Exact selector, retry on race."""
    while True:
        w = current_weight(cache, worker)
        if w is None:
            return "unregistered"
        delta = now_ms() - w
        if delta == 0:
            return "alive"
        try:
            cache.increment_order(
                WORKERS, element_key=OrderedPayload.of(worker.encode(), order=w), delta=delta)
            return "alive"
        except KeyNotFoundError:
            continue  # weight moved concurrently -> re-read


def live(cache) -> list[str]:
    """Workers with a heartbeat inside the staleness window."""
    cutoff = now_ms() - STALE_MS
    return [e.variant.value.decode()
            for e in cache.get_element_in_range_ordered_set(WORKERS, pos=cutoff, end=MAX_ORDER)]


def main() -> None:
    cache = hc.connect()
    try:
        cache.remove(WORKERS)
    except KeyNotFoundError:
        pass
    cache.create_ordered_set(
        WORKERS, values=[OrderedVariant.of_bytes(b"worker-1", order=now_ms())])
    register(cache, "worker-2")
    print(f"registered: {live(cache)}")

    # both workers heartbeat concurrently — distinct entries, no conflict
    with ThreadPoolExecutor(max_workers=2) as pool:
        f1 = pool.submit(lambda: [heartbeat(cache, "worker-1") for _ in range(3)])
        f2 = pool.submit(lambda: [heartbeat(cache, "worker-2") for _ in range(3)])
        print(f"heartbeats: worker-1 {f1.result()}, worker-2 {f2.result()}")

    # worker-2 dies: it simply stops heartbeating
    time.sleep(STALE_MS / 1000 + 0.15)
    print(f"worker-1 heartbeat after pause: {heartbeat(cache, 'worker-1')}")

    alive = live(cache)
    print(f"live after worker-2 stopped: {alive}")
    assert alive == ["worker-1"], f"dead worker must be filtered, got {alive}"
    print("INVARIANT OK: liveness is derived from heartbeat weights; the dead worker dropped out")
    cache.close()


if __name__ == "__main__":
    main()
