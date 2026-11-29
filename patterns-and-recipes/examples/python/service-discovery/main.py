"""Service discovery & health registry: registered vs alive, dead instances filtered.

Registration and health are separate: a SET holds the registered instance ids
of a service, and each instance owns an alive key with a TTL refreshed by
heartbeats. Discovery reads the SET and keeps only members whose alive key
still exists — a silently dead instance expires by itself.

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

SET = os.environ.get("SVC_KEY", "recipe:r18:svc:payments:instances").encode()
ALIVE_TTL_MS = 1000


def alive_key(instance: str) -> bytes:
    return f"recipe:r18:alive:{instance}".encode()


def register(cache, instance: str) -> None:
    # idempotent: SET dedups the member; the alive key restarts its TTL
    cache.add_element_unordered(SET, values=[Variant.of_bytes(instance.encode())])
    try:
        cache.create(alive_key(instance), value=Variant.of_long(1), ttl=ALIVE_TTL_MS)
    except Exception:
        cache.set_ttl(alive_key(instance), ttl=ALIVE_TTL_MS)


def heartbeat(cache, instance: str) -> str:
    try:
        cache.set_ttl(alive_key(instance), ttl=ALIVE_TTL_MS)
        return "alive"
    except KeyNotFoundError:
        return "dead"


def discover(cache) -> list[str]:
    """Registered instances whose alive key still exists."""
    members = cache.get_set(SET)
    return sorted(m.value.decode() for m in members
                  if cache.exist_key(alive_key(m.value.decode())))


def main() -> None:
    cache = hc.connect()
    try:
        cache.remove(SET)
    except KeyNotFoundError:
        pass
    for inst in ("i-1", "i-2"):
        try:
            cache.remove(alive_key(inst))
        except KeyNotFoundError:
            pass
    cache.create_set(SET, values=[Variant.of_bytes(b"i-1")])
    register(cache, "i-1")  # SET dedups the member; creates the alive key
    register(cache, "i-2")
    print(f"registered: {discover(cache)}")

    # both instances heartbeat concurrently
    with ThreadPoolExecutor(max_workers=2) as pool:
        f1 = pool.submit(lambda: [heartbeat(cache, "i-1") for _ in range(3)])
        f2 = pool.submit(lambda: [heartbeat(cache, "i-2") for _ in range(3)])
        print(f"heartbeats: i-1 {f1.result()}, i-2 {f2.result()}")

    # i-2 dies silently: it stops heartbeating; i-1 keeps going,
    # so its alive key outlives i-2's by the TTL margin
    for _ in range(4):
        time.sleep(0.4)
        heartbeat(cache, "i-1")
    alive = discover(cache)
    print(f"discover after i-2 died: {alive}")
    assert alive == ["i-1"], f"dead instance must be filtered, got {alive}"

    # i-2 comes back: re-registers and reappears in discovery
    register(cache, "i-2")
    back = discover(cache)
    print(f"discover after i-2 re-registered: {back}")
    assert back == ["i-1", "i-2"], f"re-registered instance must reappear, got {back}"
    print("INVARIANT OK: discovery returns only live instances; death and return are handled")
    cache.close()


if __name__ == "__main__":
    main()
