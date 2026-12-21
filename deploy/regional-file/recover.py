"""Promote only a disposable test stack after fencing both applications."""
import hashlib
import os
import re
import secrets
import subprocess as sp

from database import catchup, check_replica, destination, mysql, sql
from image import docker_content
from lab import primary, req, wait
from verify import dc, lookup, publish, sync

if __name__ == "__main__":
    project = os.environ.get("COMPOSE_PROJECT_NAME", "")
    if (
        not re.fullmatch(r"kkregion-test-(mysql|postgresql)-[0-9]+", project)
        or destination.name != project
    ):
        raise SystemExit("Only run via test.sh on its own throwaway project")

    digest = docker_content(primary)
    data = secrets.token_bytes(128 * 1024)
    url = publish(data)
    catchup()
    check_replica()
    target = lookup(data)
    assert not target.exists(), "must exercise the gap between DB replay and file sync"
    print("Standby caught up, last blob still missing before final sync as expected")
    dc("stop", "-t", "10", "primary")
    dc("pause", "regional")
    try:
        sync("https")
    finally:
        dc("unpause", "regional")
    dc("stop", "-t", "10", "worker", "regional", "origin", "origin-ssh")
    catchup()
    check_replica()
    manifest = sql(
        "replica",
        """SELECT s.name, b.object_key,b.size,b.sha256
       FROM asset_blob b JOIN blob_store s ON b.blob_store_id=s.id
       WHERE b.deleted_at IS NULL AND b.delete_claimed_at IS NULL AND s.type='file'""",
    )
    for row in manifest.splitlines():
        store, key, size, sha = row.split("\t" if mysql else "|")
        file = destination / store / key
        assert file.resolve().is_relative_to(destination.resolve())
        assert file.stat().st_size == int(size)
        assert hashlib.sha256(file.read_bytes()).hexdigest() == sha
    assert target.read_bytes() == data
    print(
        "Fenced both applications, verified",
        len(manifest.splitlines()),
        "live blob references on standby",
    )
    dc("stop", "-t", "30", "pg")
    if mysql:
        sql(
            "replica",
            "STOP REPLICA; RESET REPLICA ALL; SET GLOBAL super_read_only=OFF; SET GLOBAL read_only=OFF;",
        )
        assert sql("replica", "SELECT @@global.read_only,@@global.super_read_only") == "0\t0"
        jdbc = "jdbc:mysql://replica:3306/kkrepo?useSSL=false&allowPublicKeyRetrieval=true&serverTimezone=UTC"
    else:
        assert sql("replica", "SELECT pg_promote(true,30)") == "t"
        assert sql("replica", "SELECT pg_is_in_recovery()") == "f"
        jdbc = "jdbc:postgresql://replica:5432/kkrepo"
    takeover = "http://127.0.0.1:39272"
    container = dc(
        "run",
        "--rm",
        "--no-deps",
        "-d",
        "-p",
        "127.0.0.1:39272:8080",
        "-e",
        "SPRING_DATASOURCE_URL=" + jdbc,
        "-e",
        "KKREPO_STORAGE_FILE_REGIONALPORT=0",
        "-e",
        "KKREPO_STORAGE_FILE_REGIONALTOKEN=",
        "regional",
    ).strip()
    try:
        wait(takeover, "/v2/", (401,))
        assert req(takeover, url)[2] == data
        assert docker_content(takeover) == digest
        after = secrets.token_bytes(16384)
        assert req(takeover, publish(after, takeover))[2] == after
        print("Isolated promotion, latest Raw and Docker digest, new RW on former standby OK")
    finally:
        sp.run(["docker", "stop", "-t", "10", container], check=True)
