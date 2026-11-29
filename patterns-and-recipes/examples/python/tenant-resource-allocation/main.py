"""Multi-tenant resource allocation: per-tenant caps over a shared pool.

Tenants reserve chunks of a shared resource pool. Two guards, both CAS:
(1) the tenant's own usage counter must stay within the tenant cap,
(2) the shared pool must stay non-negative. If the pool is short, the tenant
counter is compensated back with an atomic sub. Tenant key prefixes isolate
per-tenant accounting.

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

POOL = os.environ.get("POOL_KEY", "recipe:r20:pool").encode()
POOL_SIZE = 1500
CAPS = {"tenant-a": 1000, "tenant-b": 800}


def usage_key(tenant: str) -> bytes:
    return f"recipe:r20:usage:{tenant}".encode()


def allocate(cache, tenant: str, amount: int) -> str:
    """Reserve `amount` for a tenant. Returns 'allocated', 'cap exceeded',
    'pool exhausted' or 'contention'."""
    outcome = {"value": "contention"}
    ukey = usage_key(tenant)
    cur = {"value": None, "read": False}

    def cap_step() -> bool:
        """Guard 1: tenant usage + amount <= tenant cap, via CAS."""
        if not cur["read"]:
            # exactly one read per retry loop; conflicts reuse the observed value
            cur["value"] = int(cache.get(ukey).value)
            cur["read"] = True
        usage = cur["value"]
        if usage + amount > CAPS[tenant]:
            outcome["value"] = "cap exceeded"
            return True
        res = cache.compare_and_set(ukey, expected_value=usage, new_value=usage + amount)
        if res.success:
            return True
        if res.expected_value is None:
            cur["read"] = False
        else:
            cur["value"] = int(res.expected_value)
        return False

    hc.cas_retry(cap_step)
    if outcome["value"] != "contention":
        return outcome["value"]

    pool = {"value": None, "read": False}

    def pool_step() -> bool:
        """Guard 2: pool - amount >= 0, via CAS; compensate the tenant on shortage."""
        if not pool["read"]:
            pool["value"] = int(cache.get(POOL).value)
            pool["read"] = True
        current = pool["value"]
        if current < amount:
            cache.sub(ukey, delta=amount)  # atomic rollback of guard 1
            outcome["value"] = "pool exhausted"
            return True
        res = cache.compare_and_set(POOL, expected_value=current, new_value=current - amount)
        if res.success:
            outcome["value"] = "allocated"
            return True
        if res.expected_value is None:
            pool["read"] = False
        else:
            pool["value"] = int(res.expected_value)
        return False

    hc.cas_retry(pool_step)
    return outcome["value"]


def totals(cache) -> tuple[int, dict[str, int]]:
    return (int(cache.get(POOL).value),
            {t: int(cache.get(usage_key(t)).value) for t in CAPS})


def main() -> None:
    cache = hc.connect()
    for key in [POOL] + [usage_key(t) for t in CAPS]:
        try:
            cache.remove(key)
        except KeyNotFoundError:
            pass
    cache.create(POOL, value=Variant.of_long(POOL_SIZE))
    for tenant in CAPS:
        cache.create(usage_key(tenant), value=Variant.of_long(0))

    # Race: both tenants reserve 700 concurrently — pool has room for both
    with ThreadPoolExecutor(max_workers=2) as pool:
        f1 = pool.submit(allocate, cache, "tenant-a", 700)
        f2 = pool.submit(allocate, cache, "tenant-b", 700)
        r1, r2 = f1.result(), f2.result()
    print(f"race: tenant-a/700 -> {r1}, tenant-b/700 -> {r2}")

    # tenant-a asks 200 more: cap allows, pool does not (1500-1400=100 < 200)
    r3 = allocate(cache, "tenant-a", 200)
    # tenant-b asks 200 more: over its own cap (700+200 > 800)
    r4 = allocate(cache, "tenant-b", 200)
    print(f"tenant-a/200 -> {r3}; tenant-b/200 -> {r4}")

    pool_left, usage = totals(cache)
    print(f"final: pool={pool_left}, usage={usage}")
    assert (r1, r2) == ("allocated", "allocated")
    assert r3 == "pool exhausted", f"pool shortage must compensate, got {r3}"
    assert r4 == "cap exceeded", f"tenant cap must hold, got {r4}"
    assert pool_left == 100 and usage == {"tenant-a": 700, "tenant-b": 700}
    assert pool_left + sum(usage.values()) == POOL_SIZE, "conservation broken"
    print("INVARIANT OK: pool never negative, tenant caps hold, units conserved")
    cache.close()


if __name__ == "__main__":
    main()
