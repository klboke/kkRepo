"""Race two writers on one mutable name, then read the result at both nodes."""
from concurrent.futures import ThreadPoolExecutor
import secrets
from threading import Barrier

from lab import req, primary, regional
from verify import publish


def exercise():
    path = publish(secrets.token_bytes(16384))
    for _ in range(5):
        barrier = Barrier(2, timeout=10)
        values = [secrets.token_bytes(4096), secrets.token_bytes(8192)]

        def put(site, data):
            barrier.wait()
            return req(site, path, "PUT", data, ok=(200, 201, 204, 409))[0]

        with ThreadPoolExecutor(max_workers=2) as pool:
            codes = list(pool.map(put, (regional, primary), values))
        result = req(primary, path)[2]
        assert result in [v for v, code in zip(values, codes) if code != 409], codes
        assert req(regional, path)[2] == result
    print("5 concurrent overwrites of the same Raw path converge on one complete value OK")


if __name__ == "__main__":
    exercise()
