"""Per-key ownership: one client owns the key; others read but never write.

Ownership is a WRITE lock taken with the owner's client_id: while the lock is
active, only the owner writes; every other client_id reads freely and gets
PermissionDenied on writes. The lock lives `duration` seconds and expires by
itself; the owner can extend it (re-lock). Unlock returns full access to
everyone.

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

KEY = os.environ.get("OWNERSHIP_KEY", "recipe:r21:state").encode()
OWNER, OTHER = 100, 200


def main() -> None:
    cache = hc.connect()
    try:
        cache.remove(KEY)
    except KeyNotFoundError:
        pass
    cache.create(KEY, value=Variant.of_long(0), client_id=OWNER)

    # owner takes ownership: a WRITE lock with its client_id
    status = cache.lock(KEY, lock_type=LockType.WRITE_LOCK, lock_duration=10, client_id=OWNER)
    assert status == LockStatus.OK, f"owner lock: {status}"

    # while owned, the other client can read but not write
    assert int(cache.get(KEY, client_id=OTHER).value) == 0
    try:
        cache.add(KEY, delta=1, client_id=OTHER)
        raise AssertionError("other client must not write while the key is owned")
    except PermissionDeniedError:
        pass

    # a competing lock attempt is a normal CANT_LOCK, not an error
    assert cache.lock(KEY, lock_type=LockType.WRITE_LOCK, lock_duration=10,
                      client_id=OTHER) == LockStatus.CANT_LOCK

    # the owner works freely
    cache.add(KEY, delta=5, client_id=OWNER)
    assert int(cache.get(KEY, client_id=OWNER).value) == 5

    # release: ownership ends, everyone gets access back
    assert cache.unlock(KEY, client_id=OWNER) == LockStatus.OK
    cache.add(KEY, delta=1, client_id=OTHER)
    assert int(cache.get(KEY, client_id=OTHER).value) == 6

    print("INVARIANT OK: only the owner touched the key while owned; access returned after release")
    cache.close()


if __name__ == "__main__":
    main()
