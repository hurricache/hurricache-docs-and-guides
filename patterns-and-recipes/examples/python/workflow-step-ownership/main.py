"""Workflow step ownership: each step is owned by exactly one service at a time.

A workflow document moves through steps owned by different services. A step is
a short ownership burst: lock with the service's client_id → read-check-advance
→ unlock (handover). While a step is owned, a competing service gets
CANT_LOCK and its operations are denied — no mid-step interference.

Run:  PYTHONPATH=/ext/hurricache-python-client python3 main.py
Env:  HURRICACHE_MODE=standalone|cluster (see clients/python/hc.py)
"""

import os
import pathlib
import sys
import time
from concurrent.futures import ThreadPoolExecutor

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parents[3] / "clients" / "python"))
import hc  # noqa: E402
from hurricache.grpc.exceptions import KeyNotFoundError  # noqa: E402
from hurricache.grpc.models import LockStatus, LockType, Variant  # noqa: E402

DOC = os.environ.get("DOC_KEY", "recipe:r26:order:1").encode()
VALIDATE, CHARGE = 11, 22


def do_step(cache, svc: int, expect: int, hold_s: float = 0.0) -> str:
    """One workflow step as an ownership burst. Returns 'done' or 'busy'."""
    status = cache.lock(DOC, lock_type=LockType.WRITE_LOCK, lock_duration=5, client_id=svc)
    if status != LockStatus.OK:
        return "busy"  # CANT_LOCK: another service owns the step right now
    try:
        if hold_s:
            time.sleep(hold_s)  # work on the step while owned
        current = int(cache.get(DOC, client_id=svc).value)
        assert current == expect, f"unexpected state {current}"
        cache.add(DOC, delta=1, client_id=svc)  # advance the state
        return "done"
    finally:
        cache.unlock(DOC, client_id=svc)  # handover


def main() -> None:
    cache = hc.connect()
    try:
        cache.remove(DOC)
    except KeyNotFoundError:
        pass
    cache.create(DOC, value=Variant.of_long(0))

    # svc-validate starts step 0→1; svc-charge races in mid-step and is refused
    with ThreadPoolExecutor(max_workers=2) as pool:
        f1 = pool.submit(do_step, cache, VALIDATE, 0, 0.25)
        time.sleep(0.05)
        f2 = pool.submit(do_step, cache, CHARGE, 1)
        r1, r2 = f1.result(), f2.result()
    print(f"validate step -> {r1}, concurrent charge step -> {r2}")
    assert r1 == "done" and r2 == "busy", f"step owner must not be disturbed, got {(r1, r2)}"

    # after the handover the next service takes its step
    r3 = do_step(cache, CHARGE, 1)
    print(f"charge step after handover -> {r3}")

    final = int(cache.get(DOC).value)
    print(f"final state: {final}")
    assert r3 == "done" and final == 2, f"steps must apply in order 0→1→2, got {final}"
    print("INVARIANT OK: steps ran in order, each owned by exactly one service at a time")
    cache.close()


if __name__ == "__main__":
    main()
