"""Service-owned counters: only the owning service writes; bursts, not holds.

A counter is owned by the metrics service during a short ownership burst:
lock → atomic adds → unlock. During the burst every other client_id can read
but gets PermissionDenied on writes; between bursts everyone reads the total
freely. Short bursts, not a permanent hold, keep the handover crisp.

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

COUNTER = os.environ.get("COUNTER_KEY", "recipe:r25:metrics:api").encode()
SVC, OTHER = 42, 7


def main() -> None:
    cache = hc.connect()
    try:
        cache.remove(COUNTER)
    except KeyNotFoundError:
        pass
    cache.create(COUNTER, value=Variant.of_long(0))

    # ownership burst by the owning service: lock -> adds -> unlock
    assert cache.lock(COUNTER, lock_type=LockType.WRITE_LOCK, lock_duration=5,
                      client_id=SVC) == LockStatus.OK
    cache.add(COUNTER, delta=3, client_id=SVC)

    # during the burst, a foreign service can read but not write
    assert int(cache.get(COUNTER, client_id=OTHER).value) == 3
    try:
        cache.add(COUNTER, delta=100, client_id=OTHER)
        raise AssertionError("foreign write must be denied during the burst")
    except PermissionDeniedError:
        pass

    cache.add(COUNTER, delta=4, client_id=SVC)
    assert cache.unlock(COUNTER, client_id=SVC) == LockStatus.OK

    # between bursts, everyone reads the total freely
    total = int(cache.get(COUNTER, client_id=OTHER).value)
    print(f"total after burst: {total}")
    assert total == 7, f"only the owner's increments must apply, got {total}"

    print("INVARIANT OK: only the owning service wrote; the total is readable between bursts")
    cache.close()


if __name__ == "__main__":
    main()
