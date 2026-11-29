"""Distributed configuration state: a version guard keeps stale writers out.

The config lives in two keys: cfg:version (an INT guarded by CAS) and
cfg:data (the payload). A writer bumps the version via CAS and only then
publishes the payload — a stale writer's CAS simply never lands. Readers do a
consistent read without locks: version → payload → version again, retrying if
the version moved in between.

Run:  PYTHONPATH=/ext/hurricache-python-client python3 main.py
Env:  HURRICACHE_MODE=standalone|cluster (see clients/python/hc.py)
"""

import os
import pathlib
import sys
from concurrent.futures import ThreadPoolExecutor

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parents[3] / "clients" / "python"))
import hc  # noqa: E402
from hurricache.grpc.exceptions import KeyNotFoundError  # noqa: E402
from hurricache.grpc.models import Variant  # noqa: E402

PREFIX = os.environ.get("CFG_KEY", "recipe:r19:config:app")
VERSION = f"{PREFIX}:version".encode()
DATA = f"{PREFIX}:data".encode()


def read_config(cache) -> tuple[int, str]:
    """Consistent read without locks: version -> payload -> version again."""
    while True:
        v1 = int(cache.get(VERSION).value)
        payload = cache.get(DATA).value.decode()
        v2 = int(cache.get(VERSION).value)
        if v1 == v2:
            return v1, payload
        # version moved mid-read: retry for a consistent pair


def update_config(cache, payload: str) -> str:
    """Publish a new config version. Returns 'published' or 'contention'."""
    outcome = {"value": "contention"}
    cur = {"value": None, "read": False}

    def step() -> bool:
        if not cur["read"]:
            # exactly one read per retry loop; conflicts reuse the observed value
            cur["value"] = int(cache.get(VERSION).value)
            cur["read"] = True
        version = cur["value"]
        res = cache.compare_and_set(VERSION, expected_value=version, new_value=version + 1)
        if res.success:
            # version guard passed: publish the payload for the new version
            cache.update_value(DATA, value=Variant.of_bytes(payload.encode()))
            outcome["value"] = "published"
            return True
        if res.expected_value is None:
            cur["read"] = False
        else:
            # CAS returns the observed old value: retry without an extra get
            cur["value"] = int(res.expected_value)
        return False

    hc.cas_retry(step)
    return outcome["value"]


def main() -> None:
    cache = hc.connect()
    for key in (VERSION, DATA):
        try:
            cache.remove(key)
        except KeyNotFoundError:
            pass
    cache.create(VERSION, value=Variant.of_long(1))
    cache.create(DATA, value=Variant.of_bytes(b"feature_x=off"))
    print(f"seed: {read_config(cache)}")

    # Race: two admins push different configs concurrently — both land, in some order
    with ThreadPoolExecutor(max_workers=2) as pool:
        f1 = pool.submit(update_config, cache, "feature_x=on")
        f2 = pool.submit(update_config, cache, "feature_y=on")
        r1, r2 = f1.result(), f2.result()
    print(f"race: admin-A -> {r1}, admin-B -> {r2}")

    version, payload = read_config(cache)
    print(f"final: version={version} payload={payload}")
    assert (r1, r2) == ("published", "published"), "both updates land via retry"
    assert version == 3, f"two updates from v1 must give v3, got {version}"
    assert payload in ("feature_x=on", "feature_y=on")

    # a stale writer with an old version must not overwrite anything
    stale = cache.compare_and_set(VERSION, expected_value=2, new_value=99)
    assert not stale.success, "stale CAS must fail"
    assert read_config(cache) == (version, payload), "stale write changed nothing"
    print("INVARIANT OK: versions only increase; a stale writer changed nothing")
    cache.close()


if __name__ == "__main__":
    main()
