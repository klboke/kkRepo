"""Test the same API as the replication page. No browser secrets in the test log."""
import base64
import json
import secrets
import os
import subprocess as sp
import time

from lab import req, primary, regional, env
from database import mysql, catchup
from verify import publish, lookup

api = "/internal/replication"
header = {"X-KkRepo-Settings": "replication"}
defaults = dict(
    interval=0, transport="https", concurrency=4, batchSize=256, bandwidth=0, verifyAll=False
)


def get():
    result = req(regional, api)[2]
    assert env["FETCH_TOKEN"].encode() not in result
    assert b"/keys" not in result
    state = json.loads(result)
    assert not state["readOnly"] and state["configured"] and state["editable"]
    assert state["database"] == ("MYSQL" if mysql else "POSTGRESQL")
    return state


def change(payload, status=200):
    req(regional, api, "PUT", payload, headers=header, ok=(status,))


def recreate(**values):
    sp.run(
        [
            "deploy/regional-file/dc",
            "up",
            "-d",
            "--wait",
            "--force-recreate",
            "--no-deps",
            "worker",
        ],
        env=os.environ | values,
        check=True,
    )
    for _ in range(50):
        if "worker" in get():
            return
        time.sleep(0.2)
    raise RuntimeError("no response from regional worker")


def unprivileged():
    users = "/service/rest/v1/security/users"
    password = secrets.token_hex(18)
    user = "viewer-" + secrets.token_hex(4)
    req(
        primary,
        users,
        "POST",
        dict(
            userId=user,
            firstName="Lab",
            lastName="Viewer",
            emailAddress=user + "@example.org",
            password=password,
            status="active",
            roles=["nx-anonymous"],
        ),
        ok=(200, 201, 204),
    )
    try:
        catchup()
        auth = "Basic " + base64.b64encode((user + ":" + password).encode()).decode()
        req(regional, api, auth=auth, ok=(403,))
        req(regional, "/admin/replication", auth=auth, ok=(403,))
        req(regional, api, "PUT", defaults, headers=header, auth=auth, ok=(403,))
        req(regional, api, "POST", headers=header, auth=auth, ok=(403,))
    finally:
        req(primary, users + "/" + user, "DELETE", ok=(200, 204))


def completed():
    deadline = time.monotonic() + 40
    while time.monotonic() < deadline:
        worker = get()["worker"]
        if not worker["running"]:
            assert not worker.get("lastFailure"), worker
            return worker["lastRun"]
        time.sleep(0.15)
    raise AssertionError("manual sync timeout")


def manual():
    blobs = [os.urandom(1024 * 1024) for _ in range(2)]
    for body in blobs:
        publish(body)
        assert not lookup(body).exists()
    config = defaults | dict(concurrency=2, batchSize=3, bandwidth=1, verifyAll=True)
    change(config)
    req(regional, api, "POST", headers=header)
    req(regional, api, "POST", headers=header, ok=(409,))
    change(dict(concurrency=1))
    assert get()["worker"]["currentRun"]["config"] == config
    run = completed()
    assert run["copied"] >= 2 and run["bytes"] >= 2 * 1024**2 and not run["skipped"], run
    assert run["elapsed"] >= 1.9 and run["mode"] == "https", run
    for body in blobs:
        assert lookup(body).read_bytes() == body
    change(defaults)
    req(regional, api, "POST", headers=header)
    cached = completed()
    assert cached["skipped"] >= 2 and cached["bytes"] == 0, cached
    print("Manual transfer at 1 MiB/s:", run, "cached:", cached)


def verify():
    plain = json.loads(req(primary, api)[2])
    assert not plain["configured"] and not plain["editable"] and "worker" not in plain
    req(primary, api, "POST", headers=header, ok=(409,))
    req(primary, api, "PUT", defaults, headers=header, ok=(409,))
    unprivileged()
    req(regional, api, auth=None, ok=(401,))
    req(regional, "/admin/replication", auth=None, ok=(401,))
    req(regional, api, "POST", headers=header, auth=None, ok=(401, 403))
    req(regional, api, "POST", ok=(400, 404, 405))
    assert b"blob-sync-view" in req(regional, "/admin/replication")[2]
    req(regional, api, "PUT", defaults, headers=header, auth=None, ok=(401, 403))
    req(
        regional,
        api,
        "PUT",
        defaults,
        ok=(
            400,
            404,
            405,
        ),
    )
    for invalid in [
        {"concurrency": 17},
        {"concurrency": 0},
        {"batchSize": 4097},
        {"batchSize": 0},
        {"bandwidth": -1},
        {"bandwidth": 10241},
        {"bandwidth": 1.5},
        {"verifyAll": "true"},
        {"interval": -1},
        {"interval": False},
        {"transport": "http"},
        {"onDemand": "yes"},
        {"readOnly": False},
        {"url": "https://example.org"},
        {},
    ]:
        change(invalid, 400)
    try:
        manual()
        change(dict(interval=0, transport="sftp"))
        recreate()
        assert get()["worker"]["values"] == defaults | {"transport": "sftp"}
        body = os.urandom(16384)
        path = publish(body)
        catchup()
        req(regional, "/repository/raw/hello.txt")
        assert not lookup(body).exists()
        change({"interval": 2})
        for _ in range(100):
            run = get()["worker"].get("lastRun")
            if run and run["mode"] == "sftp":
                break
            time.sleep(0.25)
        assert run and run["mode"] == "sftp"
        assert lookup(body).read_bytes() == body
        assert req(regional, path)[2] == body
        change(defaults)
        recreate(
            TRANSPORT="sftp",
            INTERVAL="0",
            SYNC_CONCURRENCY="5",
            SYNC_BATCH_SIZE="37",
            SYNC_BANDWIDTH_MIB="10",
            SYNC_VERIFY_ALL="true",
        )
        current = get()["worker"]
        assert set(current["locked"]) == defaults.keys() and current["values"] == dict(
            transport="sftp", interval=0, concurrency=5, batchSize=37, bandwidth=10, verifyAll=True
        )
        for key, value in defaults.items():
            change({key: value}, 409)
        print("settings auth, validation, persistence, scheduled SFTP and environment locks OK")
    finally:
        recreate()
        change(defaults)


if __name__ == "__main__":
    verify()
