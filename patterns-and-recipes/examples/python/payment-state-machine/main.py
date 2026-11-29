"""Payment state machine: late events must not resurrect a terminal state.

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

PAYMENT = os.environ.get("PAYMENT_KEY", "recipe:r1:payment:0001").encode()

NEW, AUTHORIZED, PAID, REFUNDED, CANCELLED = 1, 2, 3, 4, 5
STATE_NAMES = {NEW: "NEW", AUTHORIZED: "AUTHORIZED", PAID: "PAID",
               REFUNDED: "REFUNDED", CANCELLED: "CANCELLED"}

# allowed transitions; REFUNDED and CANCELLED are terminal
TRANSITIONS = {
    NEW: {AUTHORIZED, CANCELLED},
    AUTHORIZED: {PAID, REFUNDED, CANCELLED},
    PAID: {REFUNDED},
    REFUNDED: set(),
    CANCELLED: set(),
}


def read_state(cache) -> int | None:
    try:
        value = cache.get(PAYMENT)
    except KeyNotFoundError:
        return None  # no machine yet
    if value is None or value.value is None:
        return None
    return int(value.value)


def apply_event(cache, event: int) -> str:
    """One event through the FSM. Returns 'applied', 'rejected' or 'contention'."""
    outcome = {"value": "contention"}
    current = {"value": None, "read": False}

    def step() -> bool:
        if not current["read"]:
            # exactly one read per retry loop; conflicts reuse the observed value
            current["value"] = read_state(cache)
            current["read"] = True
        state = current["value"]
        if state is None:
            # first event creates the machine straight from NEW
            if event not in TRANSITIONS[NEW]:
                outcome["value"] = "rejected"
                return True
            try:
                cache.create(PAYMENT, value=Variant.of_long(event))
                outcome["value"] = "applied"
                return True
            except HurriCacheRpcError as e:
                # duplicate create means somebody created first -> re-read the state
                if e.code != grpc.StatusCode.ALREADY_EXISTS:
                    raise
                current["read"] = False
                return False
        elif event not in TRANSITIONS.get(state, set()):
            outcome["value"] = "rejected"  # late event or illegal transition
            return True
        res = cache.compare_and_set(PAYMENT, expected_value=state, new_value=event)
        if res.success:
            outcome["value"] = "applied"
            return True
        if res.expected_value is None:
            # CAS saw no current value (e.g. the key vanished): re-read on the next step
            current["read"] = False
        else:
            # CAS returns the observed old value: next round needs no extra get
            current["value"] = int(res.expected_value)
        return False

    hc.cas_retry(step)
    return outcome["value"]


def main() -> None:
    cache = hc.connect()
    try:
        cache.remove(PAYMENT)
    except KeyNotFoundError:
        pass
    cache.create(PAYMENT, value=Variant.of_long(AUTHORIZED))
    print(f"seed: {STATE_NAMES[AUTHORIZED]}")

    # Race: PAID vs REFUNDED from AUTHORIZED — both legal, exactly one wins first;
    # the loser then re-reads and hits the terminal state.
    with ThreadPoolExecutor(max_workers=2) as pool:
        first = pool.submit(apply_event, cache, PAID)
        second = pool.submit(apply_event, cache, REFUNDED)
        r1, r2 = first.result(), second.result()
    print(f"race: PAID -> {r1}, REFUNDED -> {r2}")

    # If PAID won, REFUNDED is the legal way to the terminal state
    if read_state(cache) == PAID:
        print(f"REFUNDED after PAID -> {apply_event(cache, REFUNDED)}")

    # Late event: a duplicated PAID arrives after the terminal state
    late = apply_event(cache, PAID)
    print(f"late PAID after terminal -> {late}")

    final = read_state(cache)
    assert final == REFUNDED, f"expected terminal REFUNDED, got {STATE_NAMES[final]}"
    assert late == "rejected", "late event must be rejected after the terminal state"
    print(f"final: {STATE_NAMES[final]}")
    print("INVARIANT OK: terminal state was never overwritten by a late event")
    cache.close()


if __name__ == "__main__":
    main()
