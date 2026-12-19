"""Test the same API as the replication page. No browser secrets in the test log."""
import base64
import json
import secrets
import os
import subprocess as sp
import time

from lab import req, primary, reader, env
from database import mysql, check_writes, catchup
from verify import publish, lookup

api = "/internal/replication"
header = {"X-KkRepo-Settings": "replication"}
defaults = dict(interval=0, transport="https", onDemand=True)


def get():
    result = req(reader, api)[2]
    assert env["FETCH_TOKEN"].encode() not in result
    assert b"/keys" not in result
    state = json.loads(result)
    assert state["readOnly"] and state["configured"] and state["editable"]
    assert state["database"] == ("MYSQL" if mysql else "POSTGRESQL")
    return state


def change(payload, status=200):
    req(reader, api, "PUT", payload, headers=header, ok=(status,))


def recreate(**values):
    sp.run(
        ["deploy/read-only-replica/dc", "up", "-d", "--wait", "--force-recreate", "--no-deps", "worker"],
        env=os.environ | values,
        check=True,
    )
    for _ in range(50):
        if "worker" in get():
            return
        time.sleep(0.2)
    raise RuntimeError("no response from replica worker")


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
        req(reader, api, auth=auth, ok=(403,))
        req(reader, "/admin/replication", auth=auth, ok=(403,))
        req(reader, api, "PUT", defaults, headers=header, auth=auth, ok=(403,))
    finally:
        req(primary, users + "/" + user, "DELETE", ok=(200, 204))


def verify():
    unprivileged()
    req(reader, api, auth=None, ok=(401,))
    req(reader, "/admin/replication", auth=None, ok=(401,))
    assert b"replication.js" in req(reader, "/admin/replication")[2]
    req(reader, api, "PUT", defaults, headers=header, auth=None, ok=(401, 403))
    req(
        reader,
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
        change(dict(interval=0, transport="sftp", onDemand=False))
        recreate()
        assert get()["worker"]["values"] == dict(interval=0, transport="sftp", onDemand=False)
        body = os.urandom(16384)
        path = publish(body)
        catchup()
        req(reader, path, ok=(503,))
        req(reader, "/repository/raw/hello.txt")
        assert not lookup(body).exists()
        change({"interval": 2})
        for _ in range(100):
            run = get()["worker"].get("lastRun")
            if run and run["mode"] == "sftp":
                break
            time.sleep(0.25)
        assert run and run["mode"] == "sftp"
        assert req(reader, path)[2] == body
        change(defaults)
        recreate(TRANSPORT="sftp", INTERVAL="0", ON_DEMAND="true")
        current = get()["worker"]
        assert (
            set(current["locked"]) == defaults.keys() and current["values"]["transport"] == "sftp"
        )
        for key, value in defaults.items():
            change({key: value}, 409)
        print("settings auth, validation, persistence, scheduled SFTP and environment locks OK")
    finally:
        recreate()
        change(defaults)
    check_writes()


if __name__ == "__main__":
    verify()
