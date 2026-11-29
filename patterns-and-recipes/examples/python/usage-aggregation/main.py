"""Usage aggregation: many sources meter usage into shared counters.

Per-subscriber usage (traffic, minutes, messages) lives in typed scalar
counters mutated only by atomic_add / atomic_sub. Parallel metering sources
can never lose an update: every bump is applied atomically on the server, and
atomic_sub applies corrections without a read-modify-write window.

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
from hurricache.grpc.models import Variant  # noqa: E402

SUBSCRIBER = os.environ.get("SUB_KEY", "recipe:r11:usage:u-1")
TRAFFIC = f"{SUBSCRIBER}:traffic".encode()
MINUTES = f"{SUBSCRIBER}:minutes".encode()
MESSAGES = f"{SUBSCRIBER}:messages".encode()
KEYS = [TRAFFIC, MINUTES, MESSAGES]

# per event: 3 MB traffic, 2 minutes of calls, 1 message
EVENT = {TRAFFIC: 3, MINUTES: 2, MESSAGES: 1}
EVENTS_PER_SOURCE = 50


def meter(cache, source: str) -> str:
    """One metering source reports EVENTS_PER_SOURCE events atomically."""
    for _ in range(EVENTS_PER_SOURCE):
        for key, delta in EVENT.items():
            cache.add(key, delta=delta)
    return f"{source}: metered {EVENTS_PER_SOURCE} events"


def totals(cache) -> dict[str, int]:
    return {k.decode().rsplit(":", 1)[-1]: int(cache.get(k).value) for k in KEYS}


def main() -> None:
    cache = hc.connect()
    for key in KEYS:
        try:
            cache.remove(key)
        except KeyNotFoundError:
            pass
    for key in KEYS:
        cache.create(key, value=Variant.of_long(0))

    # Race: two metering sources report concurrently into the same counters
    with ThreadPoolExecutor(max_workers=2) as pool:
        r1 = pool.submit(meter, cache, "src-1")
        r2 = pool.submit(meter, cache, "src-2")
        print(r1.result(), "|", r2.result())

    # Billing correction: 30 traffic units were metered by mistake.
    # atomic_sub applies it without a read-modify-write race.
    cache.sub(TRAFFIC, delta=30)

    t = totals(cache)
    print(f"totals: {t}")
    assert t["traffic"] == 2 * EVENTS_PER_SOURCE * 3 - 30, f"traffic drift: {t}"
    assert t["minutes"] == 2 * EVENTS_PER_SOURCE * 2, f"minutes drift: {t}"
    assert t["messages"] == 2 * EVENTS_PER_SOURCE * 1, f"messages drift: {t}"
    print("INVARIANT OK: no metered event lost, correction applied exactly once")
    cache.close()


if __name__ == "__main__":
    main()
