"""Local latency sensitivity experiment. Timings are for the unmodified protocol handlers."""
import json
import secrets
from statistics import median
import time
from image import DOCKER_PATH
from lab import req, regional
from verify import dc, publish

token = json.loads(
    req(
        regional,
        "/service/rest/v1/docker/token?service="
        + regional.split("//")[1]
        + "&scope=repository:docker/lab/demo:pull",
    )[2]
)
auth = "Bearer " + token["token"]
manifest = DOCKER_PATH + "/manifests/1.0"
layer = json.loads(req(regional, manifest, auth=auth)[2])["layers"][0]["digest"]
payload = secrets.token_bytes(16384)
raw = publish(payload)
ops = {
    "Docker HEAD tag": lambda: req(regional, manifest, "HEAD", auth=auth),
    "Docker GET layer": lambda: req(regional, DOCKER_PATH + "/blobs/" + layer, auth=auth),
    "Raw GET 16KiB": lambda: req(regional, raw),
    "Raw PUT 16KiB": lambda: publish(secrets.token_bytes(16384), regional),
}
for fn in ops.values():
    fn()

for ms in [0, 40]:
    if ms:
        dc("exec", "-T", "delay", "touch", "/tmp/slow")
    try:
        for name, fn in ops.items():
            timings = []
            for _ in range(5):
                start = time.monotonic()
                fn()
                timings.append(round(1000 * (time.monotonic() - start), 1))
            print(name, "DB delay", ms, "ms, median", median(timings), "ms", timings)
    finally:
        dc("exec", "-T", "delay", "rm", "-f", "/tmp/slow")


def verify_db_partition():
    from lab import primary
    from verify import disconnected

    assert req(regional, raw)[2] == payload
    with disconnected("delay"):
        start = time.monotonic()
        status, _, body = req(regional, raw, ok=range(400, 600))
        assert payload not in body
        elapsed = time.monotonic() - start
        assert req(primary, raw)[2] == payload
        print(f"Regional DB link down, warm Raw GET {status} in {elapsed:.2f}s, primary GET OK")
    for _ in range(10):
        try:
            if req(regional, raw)[2] == payload:
                print("Regional DB link restored, warm Raw GET OK")
                return
        except (OSError, RuntimeError):
            time.sleep(1)
    raise RuntimeError("Regional database connection failed to recover")


verify_db_partition()
