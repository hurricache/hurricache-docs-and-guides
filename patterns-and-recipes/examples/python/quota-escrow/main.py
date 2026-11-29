"""Distributed quota & escrow: children reserve chunks of a shared limit and
consume them locally, without hitting the parent on every operation.

The parent pool is a scalar counter guarded by CAS; a child takes an escrow
chunk (CAS on the pool), spends it locally with atomic_sub, and returns the
leftover to the pool when done.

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

POOL = os.environ.get("POOL_KEY", "recipe:r3:pool").encode()
CHUNK = 1000


def escrow_key(node: str) -> bytes:
    return f"recipe:r3:escrow:{node}".encode()


def take_escrow(cache, node: str) -> bool:
    """Reserve CHUNK units from the parent pool. CAS keeps the pool >= 0."""
    key = escrow_key(node)
    won = {"value": False}
    pool = {"value": None, "read": False}

    def step() -> bool:
        if not pool["read"]:
            # exactly one read per retry loop; conflicts reuse the observed value
            pool["value"] = int(cache.get(POOL).value)
            pool["read"] = True
        current = pool["value"]
        if current < CHUNK:
            return True  # decision: pool exhausted
        res = cache.compare_and_set(POOL, expected_value=current, new_value=current - CHUNK)
        if res.success:
            cache.add(key, delta=CHUNK)  # local escrow balance, atomic
            won["value"] = True
            return True
        if res.expected_value is None:
            # CAS saw no current value (e.g. the key vanished): re-read on the next step
            pool["read"] = False
        else:
            # CAS returns the observed old value: next round needs no extra get
            pool["value"] = int(res.expected_value)
        return False

    hc.cas_retry(step)
    return won["value"]


def consume_local(cache, node: str, ops: int) -> str:
    """Spend `ops` units from the local escrow; top up from the pool if needed."""
    key = escrow_key(node)
    spent = 0
    while spent < ops:
        escrow = int(cache.get(key).value)
        if escrow <= 0 and not take_escrow(cache, node):
            break
        cache.sub(key, delta=1)
        spent += 1
    return f"{node}: consumed={spent}"


def release(cache, node: str) -> int:
    """Return the unused escrow remainder to the parent pool."""
    key = escrow_key(node)
    leftover = int(cache.get(key).value)
    if leftover > 0:
        cache.add(POOL, delta=leftover)
        cache.exchange(key, value=0)
    return leftover


def main() -> None:
    cache = hc.connect()
    for key in (POOL, escrow_key("node-1"), escrow_key("node-2")):
        try:
            cache.remove(key)
        except KeyNotFoundError:
            pass
    cache.create(POOL, value=Variant.of_long(1500))
    cache.create(escrow_key("node-1"), value=Variant.of_long(0))
    cache.create(escrow_key("node-2"), value=Variant.of_long(0))

    # Race: two children each try to reserve CHUNK=1000 from a pool of 1500
    with ThreadPoolExecutor(max_workers=2) as pool:
        r1 = pool.submit(take_escrow, cache, "node-1")
        r2 = pool.submit(take_escrow, cache, "node-2")
        w1, w2 = r1.result(), r2.result()
    print(f"escrow race: node-1 -> {w1}, node-2 -> {w2}, pool={int(cache.get(POOL).value)}")
    assert [w1, w2].count(True) == 1, "only one child can get the chunk"

    # The winner consumes locally, then returns the remainder
    winner = "node-1" if w1 else "node-2"
    print(consume_local(cache, winner, 250))
    returned = release(cache, winner)
    print(f"released {returned} back to pool, pool={int(cache.get(POOL).value)}")

    total = int(cache.get(POOL).value)
    assert total == 1500 - 250, f"pool drift: expected 1250, got {total}"
    print("INVARIANT OK: pool - spent == initial pool, no double reservation")
    cache.close()


if __name__ == "__main__":
    main()
