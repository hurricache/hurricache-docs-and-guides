"""Distributed state partitioning by owner: keys belong to services by partition.

The keyspace is partitioned: owner_of(key) maps a key to the service that owns
it (client_id 101 or 102). Each service holds WRITE locks on its partition's
keys. A write routed to the wrong service is denied by the engine — the
partition boundary is enforced, not just computed on the caller side.

Run:  PYTHONPATH=/ext/hurricache-python-client python3 main.py
Env:  HURRICACHE_MODE=standalone|cluster (see clients/python/hc.py)
"""

import os
import pathlib
import sys

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parents[3] / "clients" / "python"))
import hc  # noqa: E402
from hurricache.grpc.exceptions import KeyNotFoundError, PermissionDeniedError  # noqa: E402
from hurricache.grpc.models import LockStatus, LockType, Variant  # noqa: E402

KEYS = [os.environ.get("K0", "recipe:r28:k0").encode(),
        os.environ.get("K1", "recipe:r28:k1").encode()]
SVC_1, SVC_2 = 101, 102


def owner_of(key: bytes) -> int:
    """Partition function: the owning service's client_id for this key."""
    return SVC_1 if sum(key) % 2 == 0 else SVC_2


def main() -> None:
    cache = hc.connect()
    for key in KEYS:
        try:
            cache.remove(key)
        except KeyNotFoundError:
            pass
    for key in KEYS:
        cache.create(key, value=Variant.of_long(0))

    # each service owns the keys of its partition
    owners = {key: owner_of(key) for key in KEYS}
    for key, owner in owners.items():
        assert cache.lock(key, lock_type=LockType.WRITE_LOCK, lock_duration=10,
                          client_id=owner) == LockStatus.OK
    print(f"partitions: {[(k.decode(), o) for k, o in owners.items()]}")

    # correctly routed writes: each key is written by its partition owner
    for key, owner in owners.items():
        cache.add(key, delta=1, client_id=owner)

    # a misrouted write: any key written with the WRONG owner id
    key = KEYS[0]
    wrong_owner = SVC_2 if owners[key] == SVC_1 else SVC_1
    try:
        cache.add(key, delta=1, client_id=wrong_owner)
        raise AssertionError("misrouted write must be denied by the engine")
    except PermissionDeniedError:
        pass

    totals = {k.decode(): int(cache.get(k, client_id=o).value) for k, o in owners.items()}
    print(f"final: {totals}")
    assert all(v == 1 for v in totals.values()), f"only owner writes must land, got {totals}"

    for key, owner in owners.items():
        assert cache.unlock(key, client_id=owner) == LockStatus.OK
    print("INVARIANT OK: every key was written only by its partition owner")
    cache.close()


if __name__ == "__main__":
    main()
