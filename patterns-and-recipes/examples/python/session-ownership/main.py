"""Distributed session ownership: one node writes the session; failover by lock expiry.

The node serving a user owns the session key: a WRITE lock with the node's
client_id. While it is active, other nodes get CANT_LOCK on acquire and
PermissionDenied on writes. The lock lives `duration` seconds; if the owner
dies, it stops re-locking, the lock expires by itself, and the failover node
takes over — after which the old owner's writes are denied too (split-brain
protection).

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

SESSION = os.environ.get("SESSION_KEY", "recipe:r23:session:u-1").encode()
NODE1, NODE2 = 101, 102
OWNERSHIP_S = 2


def take_over(cache, node: int) -> LockStatus:
    return cache.lock(SESSION, lock_type=LockType.WRITE_LOCK,
                      lock_duration=OWNERSHIP_S, client_id=node)


def main() -> None:
    cache = hc.connect()
    # a previous run may leave residual ownership: retry the seed until it expires
    for _ in range(10):
        try:
            cache.remove(SESSION)
        except (KeyNotFoundError, PermissionDeniedError):
            pass
        try:
            cache.create(SESSION, value=Variant.of_long(0))
            break
        except HurriCacheRpcError as e:
            # still owned by a previous run's lock -> wait for it to expire
            if e.code != grpc.StatusCode.ALREADY_EXISTS:
                raise
            time.sleep(0.5)
    else:
        raise RuntimeError("cannot seed the session key")

    # node-1 owns the session and works with it
    assert take_over(cache, NODE1) == LockStatus.OK
    cache.add(SESSION, delta=1, client_id=NODE1)

    # the live owner extends the ownership before it lapses (re-lock)
    time.sleep(OWNERSHIP_S - 1)
    assert take_over(cache, NODE1) == LockStatus.OK  # re-lock extends the hold
    cache.add(SESSION, delta=1, client_id=NODE1)

    # failover attempt while the owner is alive: politely refused
    assert take_over(cache, NODE2) == LockStatus.CANT_LOCK
    try:
        cache.add(SESSION, delta=1, client_id=NODE2)
        raise AssertionError("standby node must not write while node-1 owns")
    except PermissionDeniedError:
        pass

    # node-1 dies: it stops re-locking, the ownership expires by itself
    time.sleep(OWNERSHIP_S + 1.5)

    # node-2 takes over — and the late node-1 loses its write rights too
    assert take_over(cache, NODE2) == LockStatus.OK
    cache.add(SESSION, delta=1, client_id=NODE2)
    assert int(cache.get(SESSION, client_id=NODE2).value) == 3
    try:
        cache.add(SESSION, delta=1, client_id=NODE1)
        raise AssertionError("late old owner must be denied after takeover")
    except PermissionDeniedError:
        pass

    print(f"final: counter={int(cache.get(SESSION, client_id=NODE2).value)}, owner=node-2")
    print("INVARIANT OK: single writer at a time; takeover after expiry; old owner fenced off")
    cache.close()


if __name__ == "__main__":
    main()
