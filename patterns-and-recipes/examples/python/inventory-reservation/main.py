"""Concurrent inventory reservation: the last items must never go negative.

Stock is a scalar counter changed only via CAS (write the new value only if it
still equals the value we checked against). A successful reservation also
writes a reservation record with a TTL — unpaid reservations expire by
themselves. The reservation key doubles as the idempotency key: a retried
request with the same resv_id sees the existing record and is a duplicate,
not a new reservation.

Run:  PYTHONPATH=/ext/hurricache-python-client python3 main.py
Env:  HURRICACHE_MODE=standalone|cluster (see clients/python/hc.py)
"""

import os
import pathlib
import sys
from concurrent.futures import ThreadPoolExecutor

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parents[3] / "clients" / "python"))
import hc  # noqa: E402
from hurricache.grpc.exceptions import HurriCacheRpcError, KeyNotFoundError  # noqa: E402
from hurricache.grpc.models import Variant  # noqa: E402
import grpc  # noqa: E402

STOCK = os.environ.get("STOCK_KEY", "recipe:r5:stock:sku-1").encode()
RESERVATION_TTL_MS = 60_000


def reserve(cache, resv_id: str, qty: int) -> str:
    """Reserve qty items. Returns 'reserved', 'duplicate', 'soldout' or 'contention'."""
    resv_key = f"recipe:r5:resv:{resv_id}".encode()

    # idempotency: a retried request with the same resv_id sees the existing
    # reservation record — it is a duplicate, not a new reservation
    try:
        cache.get(resv_key)
        return "duplicate"
    except KeyNotFoundError:
        pass

    outcome = {"value": "contention"}
    stock = {"value": None, "read": False}

    def step() -> bool:
        if not stock["read"]:
            # exactly one read per retry loop; conflicts reuse the observed value
            stock["value"] = int(cache.get(STOCK).value)
            stock["read"] = True
        current = stock["value"]
        if current < qty:
            outcome["value"] = "soldout"
            return True
        res = cache.compare_and_set(STOCK, expected_value=current, new_value=current - qty)
        if res.success:
            # reservation record with TTL: an unpaid reservation expires by itself
            try:
                cache.create(resv_key, value=Variant.of_long(qty), ttl=RESERVATION_TTL_MS)
            except HurriCacheRpcError as e:
                # a concurrent request with the same resv_id created the record first
                if e.code != grpc.StatusCode.ALREADY_EXISTS:
                    raise
                outcome["value"] = "duplicate"
                return True
            outcome["value"] = "reserved"
            return True
        if res.expected_value is None:
            # CAS saw no current value (e.g. the key vanished): re-read, not reuse None
            stock["read"] = False
        else:
            # CAS returns the observed old value: next round needs no extra get
            stock["value"] = int(res.expected_value)
        return False

    hc.cas_retry(step)
    return outcome["value"]


def main() -> None:
    cache = hc.connect()
    for key in [STOCK] + [f"recipe:r5:resv:{rid}".encode() for rid in ("buyer-1", "buyer-2")]:
        try:
            cache.remove(key)
        except KeyNotFoundError:
            pass
    cache.create(STOCK, value=Variant.of_long(5))
    print("seed: stock = 5")

    # Race: two buyers each try to reserve 4 of the 5 items
    with ThreadPoolExecutor(max_workers=2) as pool:
        r1 = pool.submit(reserve, cache, "buyer-1", 4)
        r2 = pool.submit(reserve, cache, "buyer-2", 4)
        d1, d2 = r1.result(), r2.result()
    print(f"race: buyer-1 -> {d1}, buyer-2 -> {d2}")

    # a client retry with the same resv_id is a duplicate, not a second reservation
    winner = "buyer-1" if d1 == "reserved" else "buyer-2"
    dup = reserve(cache, winner, 4)
    print(f"retry of {winner} -> {dup}")

    stock = int(cache.get(STOCK).value)
    print(f"final: stock = {stock}")
    assert stock >= 0, "stock went negative"
    assert [d1, d2].count("reserved") == 1, "exactly one buyer can win the last items"
    assert dup == "duplicate", f"a retry with the same resv_id must be a duplicate, got {dup}"
    assert stock == 1, f"expected stock 1 after one reservation of 4, got {stock}"
    print("INVARIANT OK: stock never went below 0, exactly one reservation applied")
    cache.close()


if __name__ == "__main__":
    main()
