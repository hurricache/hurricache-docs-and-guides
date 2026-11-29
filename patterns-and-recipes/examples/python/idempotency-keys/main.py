"""Duplicate transaction protection with idempotency keys.

Every incoming charge carries a client-generated request id. The first thing
the handler does is create-if-absent on idem:<req_id> with a TTL: the winner
executes the charge, the loser sees ALREADY_EXISTS and answers "duplicate"
without touching money. The TTL bounds how long the dedup record lives.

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

TOTAL = os.environ.get("TOTAL_KEY", "recipe:r12:charged:u-1").encode()
IDEM_TTL_MS = 300_000  # dedup record lives 5 minutes


def idem_key(req_id: str) -> bytes:
    return f"recipe:r12:idem:{req_id}".encode()


def charge(cache, req_id: str, amount: int) -> str:
    """Charge `amount` exactly once per req_id. Returns 'charged' or 'duplicate'."""
    try:
        # the idempotency record doubles as the execution ticket:
        # whoever creates it, executes the charge
        cache.create(idem_key(req_id), value=Variant.of_long(amount), ttl=IDEM_TTL_MS)
    except HurriCacheRpcError as e:
        # duplicate request: somebody already holds the ticket for this req_id
        if e.code != grpc.StatusCode.ALREADY_EXISTS:
            raise
        return "duplicate"
    cache.add(TOTAL, delta=amount)  # atomic: money moves once per ticket
    return "charged"


def main() -> None:
    cache = hc.connect()
    try:
        cache.remove(TOTAL)
    except KeyNotFoundError:
        pass
    for rid in ("req-1", "req-2"):
        try:
            cache.remove(idem_key(rid))
        except KeyNotFoundError:
            pass
    cache.create(TOTAL, value=Variant.of_long(0))

    # Race: the same charge req-1 arrives on two connections at once,
    # plus a different charge req-2
    with ThreadPoolExecutor(max_workers=3) as pool:
        f1 = pool.submit(charge, cache, "req-1", 100)
        f2 = pool.submit(charge, cache, "req-1", 100)
        f3 = pool.submit(charge, cache, "req-2", 40)
        r1, r2, r3 = f1.result(), f2.result(), f3.result()
    print(f"race: req-1 -> {r1}, req-1 retry -> {r2}, req-2 -> {r3}")

    # a later client retry of req-1 must still be a duplicate
    late = charge(cache, "req-1", 100)
    print(f"late retry of req-1 -> {late}")

    total = int(cache.get(TOTAL).value)
    print(f"total charged: {total}")
    assert sorted([r1, r2]) == ["charged", "duplicate"], "req-1 must execute exactly once"
    assert r3 == "charged", "req-2 is a different charge"
    assert late == "duplicate", f"late retry must not re-charge, got {late}"
    assert total == 140, f"expected 100+40, got {total}"
    print("INVARIANT OK: duplicate requests never re-charge; total == 100 + 40")
    cache.close()


if __name__ == "__main__":
    main()
