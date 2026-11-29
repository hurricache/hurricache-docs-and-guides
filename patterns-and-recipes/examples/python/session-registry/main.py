"""Distributed session registry: TTL expiry, heartbeat refresh, logout race.

A session is a key with a TTL (the session itself expires) holding a version
number. Heartbeat = CAS(version, version+1) + set_ttl to prolong. Logout races
with heartbeat — CAS decides; a heartbeat after logout simply cannot recreate
the session.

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
from hurricache.grpc.models import Variant  # noqa: E402

SESSION = os.environ.get("SESSION_KEY", "recipe:r10:session:u-1").encode()
SESSION_TTL_MS = 60_000


def heartbeat(cache) -> str:
    """Prolong the session: bump version and refresh TTL. Fails if gone."""
    outcome = {"value": "contention"}
    current = {"value": None, "read": False}

    def step() -> bool:
        if not current["read"]:
            try:
                v = cache.get(SESSION)
                current["value"] = None if v is None or v.value is None else int(v.value)
            except KeyNotFoundError:
                current["value"] = None  # session is gone (logout won or TTL fired)
            current["read"] = True
        version = current["value"]
        if version is None:
            outcome["value"] = "expired"
            return True
        res = cache.compare_and_set(SESSION, expected_value=version, new_value=version + 1)
        if res.success:
            try:
                cache.set_ttl(SESSION, ttl=SESSION_TTL_MS)
            except KeyNotFoundError:
                # logout won between our CAS and the TTL refresh
                outcome["value"] = "expired"
                return True
            outcome["value"] = "alive"
            return True
        current["value"] = None if res.expected_value is None else int(res.expected_value)
        return False

    hc.cas_retry(step)
    return outcome["value"]


def logout(cache) -> str:
    try:
        cache.remove(SESSION)
        return "logged out"
    except KeyNotFoundError:
        return "already gone"


def main() -> None:
    cache = hc.connect()
    try:
        cache.remove(SESSION)
    except KeyNotFoundError:
        pass
    cache.create(SESSION, value=Variant.of_long(1), ttl=SESSION_TTL_MS)
    print(f"registered: ttl={cache.get_ttl(SESSION)}ms")

    # heartbeat keeps the session alive and bumps the version
    print("heartbeat:", heartbeat(cache), "| heartbeat:", heartbeat(cache))

    # Race: logout vs heartbeat — exactly one terminal outcome
    with ThreadPoolExecutor(max_workers=2) as pool:
        r1 = pool.submit(logout, cache)
        r2 = pool.submit(heartbeat, cache)
        l, h = r1.result(), r2.result()
    print(f"race: logout -> {l}, heartbeat -> {h}")

    try:
        v = cache.get(SESSION)
        alive = v is not None and v.value is not None
    except KeyNotFoundError:
        v, alive = None, False
    if alive:
        print(f"final: alive, version={int(v.value)}")
        assert h == "alive", "heartbeat won — session must be alive"
    else:
        print("final: session is gone")
        assert l == "logged out", "logout won — session must be gone"

    # A late heartbeat on a dead session must not resurrect it
    if not alive:
        late = heartbeat(cache)
        assert late == "expired", f"dead session must not resurrect, got {late}"
        print(f"late heartbeat after logout -> {late}")
    print("INVARIANT OK: logout and heartbeat serialized; no resurrection after logout")
    cache.close()


if __name__ == "__main__":
    main()
