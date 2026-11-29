"""Distributed FSM with out-of-order events: stale events are rejected.

State and version live packed in one INT value: value = seq * 100 + state.
An event carries its sequence number; anything not newer than the stored seq
is stale and rejected. CAS on the packed value serializes concurrent events.

Run:  PYTHONPATH=/ext/hurricache-python-client python3 main.py
Env:  HURRICACHE_MODE=standalone|cluster (see clients/python/hc.py)
"""

import os
import pathlib
import sys
from concurrent.futures import ThreadPoolExecutor

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parents[3] / "clients" / "python"))
import hc  # noqa: E402
from hurricache.grpc.exceptions import HurriCacheRpcError, KeyNotFoundError  # noqa: E402
from hurricache.grpc.models import Variant  # noqa: E402
import grpc  # noqa: E402

DOC = os.environ.get("DOC_KEY", "recipe:r9:document").encode()

# document workflow: DRAFT(1) -> REVIEW(2) -> APPROVED(3) -> PUBLISHED(4)
NAMES = {1: "DRAFT", 2: "REVIEW", 3: "APPROVED", 4: "PUBLISHED"}
NEXT_STATE = {1: 2, 2: 3, 3: 4}


def pack(seq: int, state: int) -> int:
    return seq * 100 + state


def read_packed(cache) -> tuple[int, int] | None:
    try:
        v = cache.get(DOC)
    except KeyNotFoundError:
        return None  # no machine yet: the phantom initial state applies
    if v is None or v.value is None:
        return None
    packed = int(v.value)
    return packed // 100, packed % 100


def apply_event(cache, seq: int, event_state: int) -> str:
    """Apply (seq, state). Returns 'applied', 'stale', 'illegal' or 'contention'."""
    outcome = {"value": "contention"}
    current = {"value": None, "read": False}

    def step() -> bool:
        if not current["read"]:
            current["value"] = read_packed(cache)
            current["read"] = True
        packed = current["value"]
        cur_seq, cur_state = (0, 1) if packed is None else packed
        if seq <= cur_seq:
            outcome["value"] = "stale"
            return True
        if event_state != NEXT_STATE.get(cur_state):
            outcome["value"] = "illegal"
            return True
        new_packed = pack(seq, event_state)
        if packed is None:
            try:
                cache.create(DOC, value=Variant.of_long(new_packed))
                outcome["value"] = "applied"
                return True
            except HurriCacheRpcError as e:
                # duplicate create means somebody created first -> re-read the state
                if e.code != grpc.StatusCode.ALREADY_EXISTS:
                    raise
                current["read"] = False
                return False
        res = cache.compare_and_set(DOC, expected_value=pack(cur_seq, cur_state),
                                    new_value=new_packed)
        if res.success:
            outcome["value"] = "applied"
            return True
        if res.expected_value is None:
            # CAS saw no current value (e.g. the key vanished): re-read on the next step
            current["read"] = False
        else:
            # CAS returns the observed old value: retry without an extra get
            current["value"] = (int(res.expected_value) // 100, int(res.expected_value) % 100)
        return False

    hc.cas_retry(step)
    return outcome["value"]


def main() -> None:
    cache = hc.connect()
    try:
        cache.remove(DOC)
    except KeyNotFoundError:
        pass
    cache.create(DOC, value=Variant.of_long(pack(1, 1)))  # seq 1, DRAFT
    print("seed: seq=1 DRAFT")

    # events arrive shuffled: seq 3 (APPROVED) before seq 2 (REVIEW)
    with ThreadPoolExecutor(max_workers=2) as pool:
        r3 = pool.submit(apply_event, cache, 3, 3)
        r2 = pool.submit(apply_event, cache, 2, 2)
        e3, e2 = r3.result(), r2.result()
    print(f"shuffled: seq3/APPROVED -> {e3}, seq2/REVIEW -> {e2}")

    # seq3 may have been rejected as skip-ahead (illegal) — re-apply once seq2 landed
    if e3 != "applied":
        e3 = apply_event(cache, 3, 3)
        print(f"seq3/APPROVED retry -> {e3}")

    # a duplicated old event must not roll anything back
    dup = apply_event(cache, 2, 2)
    print(f"duplicate seq2/REVIEW -> {dup}")

    final = read_packed(cache)
    print(f"final: seq={final[0]} state={NAMES[final[1]]}")
    assert final == (3, 3), f"expected seq=3 APPROVED, got {final}"
    assert e2 in ("applied", "stale"), "REVIEW is the only legal step from DRAFT"
    assert e3 == "applied", "APPROVED must land after REVIEW"
    assert dup == "stale", "the duplicate must be rejected as stale"
    print("INVARIANT OK: stale events rejected, latest sequence wins")
    cache.close()


if __name__ == "__main__":
    main()
