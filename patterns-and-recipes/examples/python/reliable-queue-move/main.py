"""Reliable queue handoff with atomic MOVE, including an explicit retry.

Run:  PYTHONPATH=/ext/hurricache-python-client python3 main.py
Env:  HURRICACHE_MODE=standalone|cluster (see clients/python/hc.py)
The queue and current-job keys must satisfy MOVE's partition placement rules.
"""

import os
import pathlib
import sys

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parents[3] / "clients" / "python"))
import hc  # noqa: E402
from hurricache.grpc.exceptions import KeyNotFoundError  # noqa: E402
from hurricache.grpc.models import KeyHintData, MoveStatus, Variant  # noqa: E402

QUEUE = os.environ.get("QUEUE_KEY", "recipe:r29:pending").encode()
CURRENT = os.environ.get("CURRENT_KEY", "recipe:r29:current").encode()
TAIL = (1 << 64) - 1


def claim(cache, current, queue_hint, current_hint):
    result = cache.move(QUEUE, current, src_hint=queue_hint, dst_hint=current_hint,
                        src_selector=0, return_value=True)
    if result.status == MoveStatus.SRC_NOT_FOUND:
        return None
    if not result.success:
        raise RuntimeError(result.message)
    assert result.value is not None
    return result


def main() -> None:
    cache = hc.connect()
    try:
        for key in (QUEUE, CURRENT):
            try:
                cache.remove(key)
            except KeyNotFoundError:
                pass
        queue_hint = cache.create_queue(QUEUE, values=[Variant.of_bytes(b"job-1")])
        current = CURRENT
        current_hint = KeyHintData(weak_hash=queue_hint.weak_hash)

        claimed = claim(cache, current, queue_hint, current_hint)
        assert claimed is not None and claimed.value is not None
        job = claimed.value.require_bytes()
        assert job == b"job-1"
        current_hint = claimed.hint or current_hint
        print(f"claimed: {job.decode()}")

        retry = cache.move(current, QUEUE, src_hint=current_hint, dst_hint=queue_hint,
                           dst_selector=TAIL, return_value=True)
        assert retry.success, retry.message
        assert cache.get_size(QUEUE) == 1
        print("returned to the pending tail for retry")

        completed = claim(cache, current, queue_hint, current_hint)
        assert completed is not None and completed.value is not None
        assert completed.value.require_bytes() == b"job-1"
        current_hint = completed.hint or current_hint
        assert cache.remove(current, hint=current_hint)
        assert cache.get_size(QUEUE) == 0
        print("INVARIANT OK: claim, retry, second claim and completion preserve the job")
    finally:
        cache.close()


if __name__ == "__main__":
    main()
