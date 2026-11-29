"""Protected configuration: only the config service writes; long ownership by re-lock.

The config service holds the config key long-term: a WRITE lock renewed by
periodic re-lock. While it is alive, other writers get CANT_LOCK on acquire
and PermissionDenied on writes. When the service goes silent (shutdown), the
lock expires and another writer can take over — ownership follows liveness.

Run:  PYTHONPATH=/ext/hurricache-python-client python3 main.py
Env:  HURRICACHE_MODE=standalone|cluster (see clients/python/hc.py)
"""

import os
import pathlib
import sys
import time

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parents[3] / "clients" / "python"))
import hc  # noqa: E402
from hurricache.grpc.exceptions import HurriCacheRpcError, KeyNotFoundError, PermissionDeniedError  # noqa: E402
from hurricache.grpc.models import LockStatus, LockType, Variant  # noqa: E402
import grpc  # noqa: E402

CONFIG = os.environ.get("CONFIG_KEY", "recipe:r27:config:app").encode()
CFG_SVC, OTHER = 1, 2
HOLD_S = 2


def main() -> None:
    cache = hc.connect()
    # a previous run may leave residual ownership: retry the seed until it expires
    for _ in range(10):
        try:
            cache.remove(CONFIG)
        except (KeyNotFoundError, PermissionDeniedError):
            pass
        try:
            cache.create(CONFIG, value=Variant.of_long(1))  # config version 1
            break
        except HurriCacheRpcError as e:
            if e.code != grpc.StatusCode.ALREADY_EXISTS:
                raise
            time.sleep(0.5)
    else:
        raise RuntimeError("cannot seed the config key")

    # the config service takes long-term ownership
    assert cache.lock(CONFIG, lock_type=LockType.WRITE_LOCK, lock_duration=HOLD_S,
                      client_id=CFG_SVC) == LockStatus.OK
    cache.add(CONFIG, delta=1, client_id=CFG_SVC)  # publish version 2

    # while the owner is alive, another writer is refused on both paths
    assert cache.lock(CONFIG, lock_type=LockType.WRITE_LOCK, lock_duration=HOLD_S,
                      client_id=OTHER) == LockStatus.CANT_LOCK
    try:
        cache.add(CONFIG, delta=10, client_id=OTHER)
        raise AssertionError("foreign writer must be denied while the service owns the config")
    except PermissionDeniedError:
        pass

    # the owner keeps the ownership alive while it works: periodic re-lock
    assert cache.lock(CONFIG, lock_type=LockType.WRITE_LOCK, lock_duration=HOLD_S,
                      client_id=CFG_SVC) == LockStatus.OK
    cache.add(CONFIG, delta=1, client_id=CFG_SVC)  # publish version 3

    # the service goes silent (shutdown): no more re-lock, the hold expires
    time.sleep(HOLD_S + 1.5)

    # now another writer can take over
    assert cache.lock(CONFIG, lock_type=LockType.WRITE_LOCK, lock_duration=HOLD_S,
                      client_id=OTHER) == LockStatus.OK
    cache.add(CONFIG, delta=1, client_id=OTHER)  # publish version 4
    version = int(cache.get(CONFIG, client_id=OTHER).value)
    print(f"final: version={version}, owner=writer-2")
    assert version == 4, f"versions 2..4 must land in order, got {version}"
    print("INVARIANT OK: only the owning service wrote; takeover followed its silence")
    cache.close()


if __name__ == "__main__":
    main()
