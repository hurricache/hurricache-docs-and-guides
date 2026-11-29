"""Real-time bidding state: only a strictly higher bid displaces the leader.

The auction's best bid lives in one INT value packed as amount*1000 + bidder
(ties break deterministically by bidder id). A bid is placed via CAS: it is
accepted only while it beats the currently stored packed value; a CAS conflict
hands back the observed value, so the retry needs no extra read.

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

BEST = os.environ.get("AUCTION_KEY", "recipe:r17:auction:slot-1").encode()


def pack(amount: int, bidder: int) -> int:
    return amount * 1000 + bidder


def unpack(packed: int) -> tuple[int, int]:
    return packed // 1000, packed % 1000


def read_best(cache) -> int | None:
    try:
        v = cache.get(BEST)
    except KeyNotFoundError:
        return None
    return None if v is None or v.value is None else int(v.value)


def place_bid(cache, bidder: int, amount: int) -> str:
    """Place a bid. Returns 'accepted', 'outbid' or 'contention'."""
    outcome = {"value": "contention"}
    cur = {"value": None, "read": False}

    def step() -> bool:
        if not cur["read"]:
            # exactly one read per retry loop; conflicts reuse the observed value
            cur["value"] = read_best(cache)
            cur["read"] = True
        best = cur["value"]
        offer = pack(amount, bidder)
        if best is not None and offer <= best:
            outcome["value"] = "outbid"
            return True
        if best is None:
            try:
                cache.create(BEST, value=Variant.of_long(offer))
                outcome["value"] = "accepted"
                return True
            except HurriCacheRpcError as e:
                # somebody created first -> re-read the state
                if e.code != grpc.StatusCode.ALREADY_EXISTS:
                    raise
                cur["read"] = False
                return False
        res = cache.compare_and_set(BEST, expected_value=best, new_value=offer)
        if res.success:
            outcome["value"] = "accepted"
            return True
        if res.expected_value is None:
            # CAS saw no current value (e.g. the key vanished): re-read
            cur["read"] = False
        else:
            # CAS returns the observed old value: retry without an extra get
            cur["value"] = int(res.expected_value)
        return False

    hc.cas_retry(step)
    return outcome["value"]


def main() -> None:
    cache = hc.connect()
    try:
        cache.remove(BEST)
    except KeyNotFoundError:
        pass
    cache.create(BEST, value=Variant.of_long(pack(100, 1)))  # bidder 1 opens at 100
    print("open: bidder=1 amount=100")

    # Race: bidder 2 raises to 150, bidder 1 counters with 140
    with ThreadPoolExecutor(max_workers=2) as pool:
        f1 = pool.submit(place_bid, cache, 2, 150)
        f2 = pool.submit(place_bid, cache, 1, 140)
        r1, r2 = f1.result(), f2.result()
    print(f"race: bidder2/150 -> {r1}, bidder1/140 -> {r2}")

    # a late lower bid must not displace the leader
    late = place_bid(cache, 1, 120)
    print(f"late bidder1/120 -> {late}")

    final = read_best(cache)
    amount, winner = unpack(final)
    print(f"final: winner=bidder{winner} amount={amount}")
    assert (amount, winner) == (150, 2), f"expected bidder2/150, got {(amount, winner)}"
    assert late == "outbid", f"lower late bid must be rejected, got {late}"
    print("INVARIANT OK: only strictly higher bids displaced the leader; the lower one lost")
    cache.close()


if __name__ == "__main__":
    main()
