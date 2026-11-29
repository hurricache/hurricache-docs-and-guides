"""Frequency capping: at most CAP impressions per user per tenant per window.

The impression counter lives under a tenant-scoped key fc:<tenant>:<user> with
a TTL equal to the capping window — the window resets itself. The admission
decision is made solely by the atomic_add return value (pre-increment): values
0..CAP-1 are shown. Tenant prefixes isolate counters: the same user id in two
tenants caps independently.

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

CAP = 5
WINDOW_S = 2
WINDOW_MS = WINDOW_S * 1000
USER = "u-1"


def counter_key(tenant: str, user: str) -> bytes:
    return f"recipe:r16:fc:{tenant}:{user}".encode()


def show_ad(cache, tenant: str, user: str) -> bool:
    """True if this impression fits the cap. Decision by pre-increment value."""
    key = counter_key(tenant, user)
    try:
        return cache.add(key, delta=1) < CAP
    except KeyNotFoundError:
        # first impression in the window: create the counter with the window TTL
        try:
            cache.create(key, value=Variant.of_long(1), ttl=WINDOW_MS)
            return True
        except HurriCacheRpcError as e:
            # somebody else created it first -> atomic add instead
            if e.code != grpc.StatusCode.ALREADY_EXISTS:
                raise
            return cache.add(key, delta=1) < CAP


def main() -> None:
    cache = hc.connect()
    for tenant in ("tenant-a", "tenant-b"):
        try:
            cache.remove(counter_key(tenant, USER))
        except KeyNotFoundError:
            pass

    # Race: two ad servers show to the same user in tenant-a, 4 requests each
    def hammer(tenant: str) -> int:
        return sum(show_ad(cache, tenant, USER) for _ in range(4))

    with ThreadPoolExecutor(max_workers=2) as pool:
        f1 = pool.submit(hammer, "tenant-a")
        f2 = pool.submit(hammer, "tenant-a")
        shown_a = f1.result() + f2.result()

    # tenant-b is a different counter: the same user id caps independently
    shown_b = sum(show_ad(cache, "tenant-b", USER) for _ in range(7))

    print(f"tenant-a: {shown_a}/8 shown (cap {CAP}); tenant-b: {shown_b}/7 shown (cap {CAP})")
    assert shown_a == CAP, f"cap breached or lost: tenant-a {shown_a}"
    assert shown_b == CAP, f"tenant isolation broken: tenant-b {shown_b}"

    # the window expires by TTL — the cap opens again
    time.sleep(WINDOW_S + 0.3)
    ok = show_ad(cache, "tenant-a", USER)
    print(f"after window TTL: tenant-a show -> {ok}")
    assert ok, "new window should admit impressions again"
    print("INVARIANT OK: at most CAP impressions per window, tenants fully isolated")
    cache.close()


if __name__ == "__main__":
    main()
