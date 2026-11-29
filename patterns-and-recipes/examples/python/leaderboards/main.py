"""Real-time ranking & leaderboards: atomic score bumps + range reads.

An OrderedSet holds players with weight = score. increment_order bumps the
score atomically (concurrent bumps never lose an update); top-N is a reverse
range read from the top.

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
from hurricache.grpc.models import OrderedPayload, OrderedVariant  # noqa: E402

BOARD = os.environ.get("BOARD_KEY", "recipe:r8:leaderboard").encode()
MAX_ORDER = 2**64 - 1

PLAYERS = {"alice": 100, "bob": 80, "carol": 60}


def current_order(cache, player: str) -> int | None:
    entries = cache.get_element_in_range_ordered_set(BOARD, pos=0, end=MAX_ORDER)
    for e in entries:
        if e.variant.value == player.encode():
            return e.order
    return None


def bump(cache, player: str, delta: int) -> None:
    """Atomic score increment: exact (bytes+order) selector, retry on race."""
    while True:
        order = current_order(cache, player)
        if order is None:
            raise RuntimeError(f"player {player} is missing from the board")
        try:
            cache.increment_order(
                BOARD, element_key=OrderedPayload.of(player.encode(), order=order), delta=delta)
            return
        except KeyNotFoundError:
            continue  # score moved concurrently -> re-read the order


def top(cache, n: int) -> list[tuple[str, int]]:
    entries = cache.get_element_in_range_ordered_set(BOARD, pos=0, end=MAX_ORDER, reverse=True)
    return [(e.variant.value.decode(), e.order) for e in entries[:n]]


def main() -> None:
    cache = hc.connect()
    try:
        cache.remove(BOARD)
    except KeyNotFoundError:
        pass
    cache.create_ordered_set(
        BOARD,
        values=[OrderedVariant.of_bytes(p.encode(), order=s) for p, s in PLAYERS.items()],
    )
    print(f"seed: {top(cache, 3)}")

    # Race: two score sources bump alice +50 each concurrently
    with ThreadPoolExecutor(max_workers=2) as pool:
        r1 = pool.submit(lambda: [bump(cache, "alice", 10) for _ in range(5)])
        r2 = pool.submit(lambda: [bump(cache, "alice", 10) for _ in range(5)])
        r1.result()
        r2.result()

    board = top(cache, 3)
    print(f"final top-3: {board}")
    assert board[0] == ("alice", 200), f"expected alice=200, got {board[0]}"
    total = sum(order for _, order in board)
    assert total == 200 + 80 + 60, "a bump was lost"
    print("INVARIANT OK: no score update lost, top-1 is alice with 200")
    cache.close()


if __name__ == "__main__":
    main()
