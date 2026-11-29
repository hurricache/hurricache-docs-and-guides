"""Tenant data write protection: a tenant's records are writable only by that tenant.

Each tenant's record is owned via a WRITE lock with the tenant's client_id.
Knowing another tenant's key (prefixes are guessable) does not help: every
write on a foreign record is denied while the owner holds it (reads stay open
under WRITE_LOCK). The engine enforces the tenant boundary on every operation —
not the naming convention.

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

TENANT_A, TENANT_B = 1001, 1002
REC_A = os.environ.get("REC_A", "recipe:r24:tenant-a:balance").encode()
REC_B = os.environ.get("REC_B", "recipe:r24:tenant-b:balance").encode()


def main() -> None:
    cache = hc.connect()
    for key in (REC_A, REC_B):
        try:
            cache.remove(key)
        except KeyNotFoundError:
            pass
    cache.create(REC_A, value=Variant.of_long(0))
    cache.create(REC_B, value=Variant.of_long(0))

    # each tenant takes ownership of its own record
    assert cache.lock(REC_A, lock_type=LockType.WRITE_LOCK, lock_duration=10,
                      client_id=TENANT_A) == LockStatus.OK
    assert cache.lock(REC_B, lock_type=LockType.WRITE_LOCK, lock_duration=10,
                      client_id=TENANT_B) == LockStatus.OK

    # a tenant writes its own record
    cache.add(REC_A, delta=100, client_id=TENANT_A)

    # knowing the other tenant's key does not help: writes are denied
    try:
        cache.add(REC_A, delta=-50, client_id=TENANT_B)
        raise AssertionError("tenant-b must not write tenant-a's record")
    except PermissionDeniedError:
        pass
    try:
        cache.add(REC_B, delta=999, client_id=TENANT_A)
        raise AssertionError("tenant-a must not write tenant-b's record")
    except PermissionDeniedError:
        pass

    a = int(cache.get(REC_A, client_id=TENANT_A).value)
    b = int(cache.get(REC_B, client_id=TENANT_B).value)
    print(f"records: tenant-a={a}, tenant-b={b}")
    assert (a, b) == (100, 0), f"protection broken: {(a, b)}"

    assert cache.unlock(REC_A, client_id=TENANT_A) == LockStatus.OK
    assert cache.unlock(REC_B, client_id=TENANT_B) == LockStatus.OK
    print("INVARIANT OK: cross-tenant writes denied; each tenant's data intact")
    cache.close()


if __name__ == "__main__":
    main()
