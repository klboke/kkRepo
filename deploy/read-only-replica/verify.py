import concurrent.futures
import json
import hashlib
import os
from pathlib import Path
import subprocess as sp
import time
import uuid
from lab import req, sql, primary, reader, wait

from database import mysql, destination, catchup, pause, resume, check_replica, check_writes

DEST = destination / "default"
DOCKER_PATH = "/v2/docker/lab/demo"
IMAGE = "127.0.0.1:39171/docker/lab/demo:1.0"
DC = ["deploy/read-only-replica/dc"]


def dc(*args):
    return sp.check_output([*DC, *args], text=True)


def sync(mode):
    raw = dc("exec", "-T", "worker", "python3", "/worker.py", mode)
    print(raw.splitlines()[-1])
    return json.loads(raw.splitlines()[-1])


def publish(data, name=None):
    url = "/repository/raw/" + (name or uuid.uuid4().hex + ".bin")
    req(primary, url, "PUT", data, ok=(200, 201, 204))
    return url


def lookup(data):
    digest = hashlib.sha256(data).hexdigest()
    key = sql(
        "replica",
        f"select object_key from asset_blob where sha256='{digest}' and deleted_at is null order by id desc limit 1",
    )
    assert key and ".." not in key and key.startswith("repositories/")
    return DEST / key


def docker_content(site):
    token = json.loads(
        req(
            site,
            "/service/rest/v1/docker/token?service="
            + site.split("//")[1]
            + "&scope=repository:docker/lab/demo:pull,push",
        )[2]
    )
    if site == reader:
        assert token["expires_in"] == 60
    auth = "Bearer " + token["token"]
    manifest_path = DOCKER_PATH + "/manifests/1.0"
    head = req(site, manifest_path, "HEAD", auth=auth)[1]["Docker-Content-Digest"]
    manifest = req(site, manifest_path, auth=auth)[2]
    assert head == "sha256:" + hashlib.sha256(manifest).hexdigest()
    items = json.loads(manifest)
    for desc in [items["config"], *items["layers"]]:
        blob = req(site, DOCKER_PATH + "/blobs/" + desc["digest"], auth=auth)[2]
        assert len(blob) == desc["size"]
        assert "sha256:" + hashlib.sha256(blob).hexdigest() == desc["digest"]
    print("OCI", site, "manifest, config and layers verified", head[:21])
    return head


def check_access():
    wait(reader, "/v2/", (401,))
    for method in ("PUT", "POST", "DELETE", "PATCH"):
        for p in [
            "/repository/raw/hello.txt",
            DOCKER_PATH + "/blobs/uploads/",
            "/internal/repositories",
        ]:
            req(reader, p, method, ok=(405,))
    for p in [
        "/internal/repositories",
        "/repository/raw/missing.bin",
        "/repository/unknown/o",
        "/internal/security/session",
    ]:
        req(reader, p, ok=(404,))
    req(reader, DOCKER_PATH + "/manifests/1.0", auth="Bearer invalid", ok=(401,))
    req(reader, "/repository/raw/hello.txt", auth=None, ok=(401,))
    req(reader, "/repository/raw/hello.txt", auth="Basic YWRtaW46d3Jvbmc=", ok=(401,))
    req(reader, "/v2/", auth=None, ok=(401,))
    check_replica()
    print("replication, SELECT-only role, 401/404/405 OK")


def overwrite():
    old = docker_content(reader)
    try:
        pause()
        sp.run(["deploy/read-only-replica/image.sh"], check=True)
        fresh = os.urandom(16384)
        new_url = publish(fresh)
        assert req(primary, new_url)[2] == fresh
        req(reader, new_url, ok=(404,))
        latest = docker_content(primary)
        assert old != latest and docker_content(reader) == old
    finally:
        resume()
    catchup()
    assert docker_content(reader) == latest
    assert req(reader, new_url)[2] == fresh
    print("new name returns 404 while replay paused, 200 after replay")
    print("mutable Docker tag remains old during replay pause, refreshes after replay")
    return latest


def verify():
    catchup()
    check_access()
    expected = {}
    for url in [
        "/repository/raw/hello.txt",
        "/repository/helm/index.yaml",
        "/repository/helm/demo-1.0.0.tgz",
        "/repository/maven/org/example/demo/1.0/demo-1.0.pom",
        "/repository/maven/org/example/demo/1.0/demo-1.0.jar",
    ]:
        expected[url] = req(primary, url)[2]
        assert req(reader, url)[2] == expected[url]
        req(reader, url, "HEAD")
    head = docker_content(primary)
    assert docker_content(reader) == head
    print("4 hosted formats OK")
    head = overwrite()
    for mode in ["sftp", "https"]:
        data = os.urandom(2**20)
        url = publish(data)
        catchup()
        path = lookup(data)
        assert not path.exists()
        path.parent.mkdir(parents=True, exist_ok=True)
        part = path.with_suffix(".part")
        part.write_bytes(data[:12345])
        results = sync(mode)
        assert (
            results["bytes"] >= len(data) - 12345
            and path.read_bytes() == data
            and not part.exists()
        )
        assert req(reader, url)[2] == data
        assert sync(mode)["bytes"] == 0
        print(mode, "partial transfer and idempotence OK")
    bad = os.urandom(128 * 1024)
    url = publish(bad)
    catchup()
    path = lookup(bad)
    path.parent.mkdir(parents=True, exist_ok=True)
    part = path.with_suffix(".part")
    part.write_bytes(b"wrong prefix")
    req(reader, url, ok=(503,))
    assert not part.exists() and not path.exists()
    assert req(reader, url)[2] == bad
    print("SHA-256 mismatch -> 503, no publication, retry OK")
    data = os.urandom(2**20)
    url = publish(data)
    catchup()
    path = lookup(data)
    assert not path.exists()
    req(reader, url, auth=None, ok=(401,))
    assert not path.exists()
    with concurrent.futures.ThreadPoolExecutor(4) as pool:
        assert all(x == data for x in pool.map(lambda _: req(reader, url)[2], range(4)))
    assert path.read_bytes() == data
    print("anonymous miss denied, 4 concurrent authorized misses OK")
    new = os.urandom(8192)
    cold = publish(new)
    catchup()
    assert not lookup(new).exists()
    try:
        dc("stop", "-t", "5", "origin", "origin-ssh", "primary")
        dc("stop", "-t", "5", "pg")
        assert (
            sql("replica", "SELECT @@global.super_read_only") == "1"
            if mysql
            else sql("replica", "select pg_is_in_recovery()") == "t"
        )
        dc("restart", "reader")
        wait(reader, "/v2/", (401,))
        for url, data in expected.items():
            assert req(reader, url)[2] == data
        assert docker_content(reader) == head
        sp.run(["docker", "--config", ".local/docker", "pull", IMAGE], check=True)
        assert req(reader, cold, ok=(503,))[1]["Retry-After"] == "5"
        print(
            "reader restarted with primary, DB writer and both origins OFF, warm hits 200, cold miss 503"
        )
    finally:
        dc("start", "pg", "origin", "origin-ssh")
        dc("start", "primary")
        wait(primary, "/internal/security/session", (200, 401))
    catchup()
    assert req(reader, cold)[2] == new
    check_access()
    print("recovery after outage OK")
    check_writes()


if __name__ == "__main__":
    verify()
