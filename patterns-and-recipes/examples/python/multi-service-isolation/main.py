"""Multi-service state isolation: each service owns its keys; cross writes denied.

Service A (client_id=100) and service B (client_id=200) each take a WRITE lock
on their own state key. While the locks are active, A cannot write to B's key
and vice versa — the engine enforces the boundary on every operation, not by
convention.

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

SVC_A, SVC_B = 100, 200
KEY_A = os.environ.get("KEY_A", "recipe:r22:state:svc-a").encode()
KEY_B = os.environ.get("KEY_B", "recipe:r22:state:svc-b").encode()


def main() -> None:
    cache = hc.connect()
    for key in (KEY_A, KEY_B):
        try:
            cache.remove(key)
        except KeyNotFoundError:
            pass
    cache.create(KEY_A, value=Variant.of_long(0))
    cache.create(KEY_B, value=Variant.of_long(0))

    # each service owns its own key
    assert cache.lock(KEY_A, lock_type=LockType.WRITE_LOCK, lock_duration=10,
                      client_id=SVC_A) == LockStatus.OK
    assert cache.lock(KEY_B, lock_type=LockType.WRITE_LOCK, lock_duration=10,
                      client_id=SVC_B) == LockStatus.OK

    # each service modifies its own state freely
    cache.add(KEY_A, delta=10, client_id=SVC_A)
    cache.add(KEY_B, delta=20, client_id=SVC_B)

    # cross-service writes are denied by the engine
    for key, attacker in ((KEY_B, SVC_A), (KEY_A, SVC_B)):
        try:
            cache.add(key, delta=999, client_id=attacker)
            raise AssertionError("cross-service write must be denied")
        except PermissionDeniedError:
            pass

    a = int(cache.get(KEY_A, client_id=SVC_A).value)
    b = int(cache.get(KEY_B, client_id=SVC_B).value)
    print(f"state: svc-a={a}, svc-b={b}")
    assert (a, b) == (10, 20), f"isolation broken: {(a, b)}"

    assert cache.unlock(KEY_A, client_id=SVC_A) == LockStatus.OK
    assert cache.unlock(KEY_B, client_id=SVC_B) == LockStatus.OK
    print("INVARIANT OK: each service changed only its own key; cross writes were denied")
    cache.close()


if __name__ == "__main__":
    main()
