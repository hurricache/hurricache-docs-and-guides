"""Hierarchical balance: every debit must keep all levels non-negative.

Balances live in one MAP (subscriber -> group -> corporate). A WRITE lock on the
map serializes read-check-update rounds; each level is debited by an atomic
sub_in_container. The lock is taken with an explicit client_id — only the owner
may read/write the key while holding the lock.

Run:  PYTHONPATH=/ext/hurricache-python-client python3 main.py
Env:  HURRICACHE_MODE=standalone|cluster (see clients/python/hc.py)
"""

import os
import pathlib
import sys
import threading
import time
from concurrent.futures import ThreadPoolExecutor

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parents[3] / "clients" / "python"))
import hc  # noqa: E402
from hurricache.grpc.exceptions import KeyNotFoundError  # noqa: E402
from hurricache.grpc.models import LockStatus, LockType, Variant  # noqa: E402

BALANCES = os.environ.get("BALANCES_KEY", "recipe:r2:balances").encode()
SUBSCRIBER, GROUP, CORPORATE = b"subscriber:alice", b"group:g1", b"corporate"
LEVELS = [SUBSCRIBER, GROUP, CORPORATE]

SEED = {SUBSCRIBER: 1000, GROUP: 5000, CORPORATE: 20000}
LOCK_DURATION_S = 10

# Each worker needs its own owner id: locks are owned by client_id, and only
# the owner may access the key while holding a WRITE lock. The counter is
# guarded — two threads must never get the same owner id.
_owner_ids = threading.local()
_next_owner = [100]
_owner_lock = threading.Lock()


def owner_id() -> int:
    if not hasattr(_owner_ids, "value"):
        with _owner_lock:
            _next_owner[0] += 1
            _owner_ids.value = _next_owner[0]
    return _owner_ids.value


def read_all(cache, client_id: int) -> dict[bytes, int]:
    m = cache.get_map(BALANCES, client_id=client_id)
    return {k.value: int(v.value) for k, v in m.items()}


def debit(cache, amount: int) -> str:
    """Debit the same amount at every level; all levels must stay >= 0."""
    owner = owner_id()
    while cache.lock(BALANCES, lock_type=LockType.WRITE_LOCK,
                     lock_duration=LOCK_DURATION_S, client_id=owner) != LockStatus.OK:
        time.sleep(0.005)
    try:
        state = read_all(cache, owner)
        if any(state[level] - amount < 0 for level in LEVELS):
            return "insufficient"
        for level in LEVELS:
            cache.sub_in_container(BALANCES, selector=level, delta=amount, client_id=owner)
        return "debited"
    finally:
        cache.unlock(BALANCES, client_id=owner)


def main() -> None:
    cache = hc.connect()
    try:
        cache.remove(BALANCES)
    except KeyNotFoundError:
        pass
    cache.create_map(
        BALANCES,
        keys=list(SEED),
        values=[Variant.of_long(v) for v in SEED.values()],
    )
    print(f"seed: {read_all(cache, 0)}")

    # Race: two debits of 700 — only one can pass without going negative
    with ThreadPoolExecutor(max_workers=2) as pool:
        r1 = pool.submit(debit, cache, 700)
        r2 = pool.submit(debit, cache, 700)
        d1, d2 = r1.result(), r2.result()
    print(f"race: debit(700) -> {d1}, debit(700) -> {d2}")

    final = read_all(cache, 0)
    print(f"final: {final}")
    assert all(final[level] >= 0 for level in LEVELS), "a level went below zero"
    assert {d1, d2} == {"debited", "insufficient"}, "exactly one debit must win"
    print("INVARIANT OK: no level ever went below 0, and exactly one debit applied")
    cache.close()


if __name__ == "__main__":
    main()
