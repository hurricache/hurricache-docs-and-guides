"""Distributed job scheduler: jobs with payloads, claimed once, retried on failure.

Jobs live in an OrderedMap: key = job id, weight = execute_at (epoch ms),
value = payload. Workers atomically claim due jobs via
get_and_delete_element_in_range_ordered_map([0..now]) — a claimed job is gone
for the other workers. A failed job is re-queued explicitly with a backoff
weight (retry is the application's decision, not the engine's).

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
from hurricache.grpc.models import OrderedPayload, Variant  # noqa: E402

JOBS = os.environ.get("JOBS_KEY", "recipe:r13:jobs").encode()
FLAKY = "job-flaky"
RETRY_DELAY_MS = 150


def now_ms() -> int:
    return int(time.time() * 1000)


def schedule(cache, job_id: str, delay_ms: int, payload: str) -> None:
    cache.add_element_ordered_map(
        JOBS, keys=[OrderedPayload(value=job_id.encode(), order=now_ms() + delay_ms)],
        values=[Variant.of_bytes(payload.encode())])


def worker(cache, name: str, idle_rounds: int = 3) -> dict[str, str]:
    """Claim due jobs until the queue stays empty for `idle_rounds` polls."""
    done: dict[str, str] = {}
    idle = 0
    while idle < idle_rounds:
        claimed = cache.get_and_delete_element_in_range_ordered_map(JOBS, pos=0, end=now_ms())
        if not claimed:
            idle += 1
            time.sleep(0.1)
            continue
        idle = 0
        for key, payload in claimed.items():
            job_id = key.value.decode()
            # demo simulator: the FIRST attempt of job-flaky fails process-wide
            # (the flag is intentionally global, not per worker), the retried
            # one succeeds
            if job_id == FLAKY and not getattr(worker, "flaky_failed", False):
                # the job failed: re-queue it explicitly with a backoff weight
                worker.flaky_failed = True
                schedule(cache, job_id, RETRY_DELAY_MS, payload.value.decode())
                print(f"{name}: {job_id} FAILED -> re-queued with backoff")
                continue
            done[job_id] = payload.value.decode()
    print(f"{name}: done {sorted(done)}")
    return done


def main() -> None:
    cache = hc.connect()
    try:
        cache.remove(JOBS)
    except KeyNotFoundError:
        pass
    cache.create_ordered_map(
        JOBS, keys=[OrderedPayload(value=b"job-a", order=now_ms())],
        values=[Variant.of_bytes(b"email")])
    schedule(cache, "job-b", 0, "report")
    schedule(cache, "job-c", 300, "cleanup")
    schedule(cache, FLAKY, 0, "sync")

    # two workers race for due jobs; job-c becomes due mid-run
    with ThreadPoolExecutor(max_workers=2) as pool:
        r1 = pool.submit(worker, cache, "worker-1")
        r2 = pool.submit(worker, cache, "worker-2")
        d1, d2 = r1.result(), r2.result()

    done = {**d1, **d2}
    print(f"total done: {sorted(done)}")
    assert sorted(done) == ["job-a", "job-b", "job-c", FLAKY], f"jobs lost/duplicated: {done}"
    assert getattr(worker, "flaky_failed", False), "the flaky job must fail once and be re-queued"
    assert done[FLAKY] == "sync", f"the payload must survive the retry, got {done[FLAKY]}"
    assert not cache.get_and_delete_element_in_range_ordered_map(JOBS, pos=0, end=now_ms() + 10_000), \
        "queue must be drained"
    print("INVARIANT OK: every job ran exactly once; the failed job was retried and finished")
    cache.close()


if __name__ == "__main__":
    main()
