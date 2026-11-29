"""Distributed rate limiter: one global limit shared by all gateway nodes.

A counter key per fixed time window (created with a TTL, so the window resets
itself). The admission decision is made solely by the atomic_add return value
(pre-increment): values 0..LIMIT-1 are admitted, anything at or above the
limit is rejected — no check-then-act window.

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
import grpc  # noqa: E402

LIMIT = 10
WINDOW_S = 2
WINDOW_MS = WINDOW_S * 1000
COUNTER = os.environ.get("COUNTER_KEY", "recipe:r4:ratelimit").encode()


def acquire(cache) -> bool:
    """True if this request fits the window limit."""
    try:
        return cache.add(COUNTER, delta=1) < LIMIT
    except KeyNotFoundError:
        # first request in the window: create the counter with the window TTL
        try:
            cache.create(COUNTER, value=Variant.of_long(1), ttl=WINDOW_MS)
            return True
        except HurriCacheRpcError as e:
            # somebody else created it first -> atomic add instead
            if e.code != grpc.StatusCode.ALREADY_EXISTS:
                raise
            return cache.add(COUNTER, delta=1) < LIMIT


def main() -> None:
    cache = hc.connect()
    try:
        cache.remove(COUNTER)
    except KeyNotFoundError:
        pass

    # Two gateway nodes, 8 concurrent requests each, limit is 10
    def hammer(node: str) -> list[bool]:
        return [acquire(cache) for _ in range(8)]

    with ThreadPoolExecutor(max_workers=2) as pool:
        r1 = pool.submit(hammer, "gw-1")
        r2 = pool.submit(hammer, "gw-2")
        a1, a2 = r1.result(), r2.result()

    passed = a1.count(True) + a2.count(True)
    rejected = a1.count(False) + a2.count(False)
    print(f"gw-1: {a1.count(True)} pass / {a1.count(False)} reject")
    print(f"gw-2: {a2.count(True)} pass / {a2.count(False)} reject")
    print(f"total: {passed} pass / {rejected} reject (limit {LIMIT})")
    assert passed <= LIMIT, f"limit breached: {passed} > {LIMIT}"
    assert passed == LIMIT, f"expected exactly {LIMIT} admitted, got {passed}"

    # The window expires by TTL — the next window starts clean
    time.sleep(WINDOW_S + 0.2)
    ok = acquire(cache)
    print(f"after window TTL: acquire -> {ok}")
    assert ok, "new window should admit requests again"
    print("INVARIANT OK: at most LIMIT requests passed per window")
    cache.close()


if __name__ == "__main__":
    main()
