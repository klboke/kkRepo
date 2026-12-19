"""Measure identical verified transfers to scratch space, never to the reader."""
import concurrent.futures
import json
from pathlib import Path
import statistics
import tempfile
import time
import worker
import os


def run(pool, mode, batch):
    with tempfile.TemporaryDirectory() as output:
        worker.ROOT = Path(output)
        start = time.monotonic()
        result = list(pool.map(lambda row: worker.copy(row, mode), batch))
        elapsed = time.monotonic() - start
        assert all(state == "copied" for state, _, _ in result)
        assert sum(size for _, size, _ in result) == sum(row[2] for row in batch)
        return elapsed


with concurrent.futures.ThreadPoolExecutor(max_workers=4) as threads:
    for count, size in (
        [(256, 65536), (16, 67108864)] if os.getenv("LARGE") == "1" else [(32, 65536), (8, 8388608)]
    ):
        batch = worker.rows(
            "AND b.size=:'size' ORDER BY b.id DESC LIMIT :'count'", size=size, count=count
        )
        assert len(batch) == count
        durations = {"https": [], "sftp": []}
        for mode in durations:
            run(threads, mode, batch[:4])
        for pair in (["https", "sftp"], ["sftp", "https"], ["https", "sftp"]):
            for mode in pair:
                durations[mode].append(run(threads, mode, batch))
        for mode, times in durations.items():
            seconds = statistics.median(times)
            print(
                json.dumps(
                    dict(
                        mode=mode,
                        count=count,
                        size=size,
                        seconds=round(seconds, 3),
                        MiBps=round(count * size / seconds / 2**20, 2),
                        runs=[round(t, 3) for t in times],
                    )
                )
            )
