"""Cross-node tests using only the two loopback APIs and dedicated Compose project."""
from concurrent.futures import ThreadPoolExecutor
from contextlib import contextmanager
import hashlib
import json
import os
import secrets
import subprocess as sp
import time

from database import catchup, check_replica, destination, pause, resume, sql
from lab import primary, regional, req, wait

DC = "deploy/regional-file/dc"


def dc(*args):
    return sp.check_output([DC, *args], text=True, timeout=100)


def sync(mode):
    result = json.loads(dc("exec", "-T", "worker", "python3", "/worker.py", mode).splitlines()[-1])
    print("mirror", result)
    return result


def publish(data, site=primary, path=None, store="raw"):
    path = path or "/repository/" + store + "/" + secrets.token_hex(10) + ".bin"
    req(site, path, "PUT", data, ok=(200, 201, 204))
    return path


def lookup(data, store="default"):
    digest = hashlib.sha256(data).hexdigest()
    key = sql(
        "pg",
        f"SELECT object_key FROM asset_blob WHERE sha256='{digest}' AND deleted_at IS NULL ORDER BY id DESC LIMIT 1",
    )
    assert key.startswith("repositories/") and digest in key
    return destination / store / key


@contextmanager
def disconnected(service):
    dc("stop", "-t", "5", service)
    try:
        yield
    finally:
        dc("start", service)
        if service == "primary":
            wait(primary, "/v2/", (401,))


def verify_rw():
    catchup()
    check_replica()
    pause()
    try:
        a, b = os.urandom(16384), os.urandom(20480)
        path = publish(a)
        assert not lookup(a).exists()
        req(regional, path, auth=None, ok=(401,))
        assert not lookup(a).exists()
        assert req(regional, path)[2] == a == lookup(a).read_bytes()
        publish(b, regional, path)
        assert req(primary, path)[2] == b == req(regional, path)[2]
        publish(a, primary, path)
        assert req(regional, path)[2] == a
        req(primary, path, "DELETE", ok=(200, 204))
        for site in primary, regional:
            req(site, path, ok=(404,))
        alt = os.urandom(524288)
        path = publish(alt, regional, store="raw-alt")
        assert req(primary, path)[2] == alt == lookup(alt, "packages").read_bytes()
        req(regional, path, "DELETE", ok=(200, 204))
        req(primary, path, ok=(404,))
        print("RW, overwrite, deletes, two stores, anonymous access denied with standby paused OK")
    finally:
        resume()
        catchup()
        check_replica()
    jar = "/repository/maven/org/example/demo/1.0/demo-1.0.jar"
    content = req(primary, jar)[2]
    h = {"Range": "bytes=1-7"}
    for site in regional, primary:
        _, headers, data = req(site, jar, headers=h, ok=(206,))
        assert data == content[1:8] and headers["Content-Range"] == f"bytes 1-7/{len(content)}"
    print("Maven byte ranges OK")


def check_concurrency():
    body = os.urandom(1024 * 1024)
    url = publish(body)
    local = lookup(body)
    with ThreadPoolExecutor(max_workers=8) as pool:
        assert all(data == body for data in pool.map(lambda _: req(regional, url)[2], range(8)))
    assert dc("logs", "origin").count("GET /" + str(local.relative_to(destination)) + " HTTP") == 1
    assert local.read_bytes() == body
    local.write_bytes(os.urandom(len(body)))
    assert req(regional, url)[2] == body == local.read_bytes()

    def write(i):
        site, other = (primary, regional) if i % 2 else (regional, primary)
        data = os.urandom(8192)
        assert req(other, publish(data, site))[2] == data

    with ThreadPoolExecutor(max_workers=4) as pool:
        list(pool.map(write, range(16)))
    print(
        "8 parallel misses, 1 origin GET, same-size cache damage repaired, 16 concurrent writes OK"
    )


def check_sync():
    sync("https")
    for mode in ("https", "sftp"):
        body = os.urandom(256 * 1024)
        url = publish(body)
        local = lookup(body)
        local.parent.mkdir(exist_ok=True, parents=True)
        local.with_suffix(".part").write_bytes(body[:16384])
        result = sync(mode)
        assert result["copied"] == 1 and result["bytes"] == len(body) - 16384
        assert local.read_bytes() == body == req(regional, url)[2]
        assert sync(mode)["bytes"] == 0
    bad = os.urandom(16384)
    url = publish(bad)
    local = lookup(bad)
    local.parent.mkdir(exist_ok=True, parents=True)
    local.with_suffix(".part").write_bytes(os.urandom(8192))
    assert req(regional, url)[2] == local.read_bytes() == bad
    print("HTTPS and SFTP resume, corrupt partial retry, digest and second pass OK")


def check_outages():
    warm = os.urandom(38750)
    live = publish(warm)
    assert req(regional, live)[2] == warm
    cold = os.urandom(128)
    new = publish(cold)
    with disconnected("origin"):
        assert req(regional, live)[2] == warm
        for path, method, data in [(new, "GET", None), (live, "PUT", os.urandom(12345))]:
            _, headers, _ = req(regional, path, method, data, ok=(503,))
            assert headers.get("Retry-After") == "5"
        assert not lookup(cold).exists()
        assert req(primary, live)[2] == warm == req(regional, live)[2]
    for _ in range(30):
        if req(regional, new, ok=(503, 200))[2] == cold:
            break
        time.sleep(0.25)
    else:
        raise AssertionError("origin did not recover")
    with disconnected("primary"):
        payload = os.urandom(32768)
        path = publish(payload, regional)
        assert req(regional, path)[2] == payload
    assert req(primary, path)[2] == payload
    catchup()
    check_replica()
    print(
        "origin outage warm reads OK, cold reads and writes 503, previous version preserved, primary app outage OK"
    )


if __name__ == "__main__":
    verify_rw()
    check_concurrency()
    check_sync()
    check_outages()
