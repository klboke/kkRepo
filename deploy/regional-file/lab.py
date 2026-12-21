import base64
import hashlib
import io
import json
import os
import subprocess as sp
import tarfile
import time
import urllib.error
import urllib.request
import zipfile
from http.cookiejar import CookieJar
from pathlib import Path

from database import env, mysql, sql

primary = "http://127.0.0.1:39270"
regional = "http://127.0.0.1:39271"
basic = "Basic " + base64.b64encode(("admin:" + env["ADMINPASS"]).encode()).decode()
opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))


def req(site, path, method="GET", data=None, auth=basic, headers=None, ok=(200,), client=opener):
    headers = dict(headers or {})
    if auth:
        headers["Authorization"] = auth
    if isinstance(data, dict):
        data = json.dumps(data).encode()
        headers["Content-Type"] = "application/json"
    if data is not None:
        headers.setdefault("Content-Type", "application/octet-stream")
    request = urllib.request.Request(site + path, data=data, headers=headers, method=method)
    try:
        r = client.open(request, timeout=30)
    except urllib.error.HTTPError as error:
        r = error
    with r:
        body = r.read()
        if r.status not in ok:
            raise RuntimeError(f'{method} {path.split("?")[0]}: {r.status} {body[:240]}')
        return r.status, r.headers, body


def wait(site, path, codes):
    for _ in range(60):
        try:
            return req(site, path, auth=None, ok=codes)
        except (OSError, RuntimeError):
            time.sleep(1)
    raise RuntimeError(f"{site} not ready")


def setup():
    wait(primary, "/internal/security/session", (200, 401))
    if not mysql:
        if not sql("pg", "select 1 from pg_roles where rolname = 'kkreader'"):
            sql("pg", f"CREATE ROLE kkreader LOGIN PASSWORD '{env['ROPASS']}';")
        sql(
            "pg",
            """GRANT USAGE ON SCHEMA public TO kkreader;
                  GRANT SELECT ON asset_blob, blob_store TO kkreader;
                  ALTER ROLE kkreader SET default_transaction_read_only=on;""",
        )
    else:
        sql(
            "pg",
            "GRANT SELECT ON kkrepo.asset_blob TO 'kkreader'@'%'; GRANT SELECT ON kkrepo.blob_store TO 'kkreader'@'%';",
        )
    if req(primary, "/internal/blob-stores", ok=(200, 401, 403))[0] != 200:
        client = urllib.request.build_opener(
            urllib.request.ProxyHandler({}), urllib.request.HTTPCookieProcessor(CookieJar())
        )
        _, h, _ = req(
            primary, "/internal/security/session", auth=None, client=client, ok=(200, 401)
        )
        req(
            primary,
            "/internal/security/bootstrap/admin",
            "POST",
            dict(
                password=env["ADMINPASS"],
                passwordConfirm=env["ADMINPASS"],
                anonymousAccessEnabled=False,
            ),
            None,
            {"X-Nexus-Plus-CSRF-Token": h["X-Nexus-Plus-CSRF-Token"]},
            (200, 201, 204),
            client,
        )
    for endpoint, items in [
        (
            "blob-stores",
            [dict(name=n, type="file", path="/blobs/" + n) for n in ("default", "packages")],
        ),
        (
            "repositories",
            [
                *[
                    dict(name=n, recipe="raw-hosted", raw=dict(contentDisposition="ATTACHMENT"))
                    for n in ("raw", "raw-alt")
                ],
                dict(name="maven", recipe="maven2-hosted"),
                dict(name="helm", recipe="helm-hosted"),
                dict(name="docker", recipe="docker-hosted", docker=dict(connectorEnabled=False)),
            ],
        ),
    ]:
        path = "/internal/" + endpoint
        current = json.loads(req(primary, path)[2])
        if endpoint == "blob-stores":
            current = current["stores"]
        existing = {v["name"] for v in current}
        for item in items:
            if item["name"] in existing:
                continue
            if endpoint == "repositories":
                item.update(
                    online=True,
                    blobStoreName="packages" if item["name"] == "raw-alt" else "default",
                    strictContentTypeValidation=True,
                    hosted=dict(writePolicy="ALLOW"),
                )
                if item["name"] == "maven":
                    item["hosted"].update(versionPolicy="RELEASE", layoutPolicy="STRICT")
            req(primary, path, "POST", item, ok=(200, 201, 204))
            print("created", endpoint, item["name"])


def tar(name, data):
    buf = io.BytesIO()
    with tarfile.open(fileobj=buf, mode="w:gz") as f:
        info = tarfile.TarInfo(name)
        info.size = len(data)
        f.addfile(info, io.BytesIO(data))
    return buf.getvalue()


def seed():
    jar = io.BytesIO()
    with zipfile.ZipFile(jar, "w") as f:
        f.writestr("demo.txt", "local lab")
    blobs = {
        "raw/hello.txt": b"hello replica\n",
        "maven/org/example/demo/1.0/demo-1.0.jar": jar.getvalue(),
        "maven/org/example/demo/1.0/demo-1.0.pom": b"<project><modelVersion>4.0.0</modelVersion><groupId>org.example</groupId><artifactId>demo</artifactId><version>1.0</version></project>",
        "helm/demo-1.0.0.tgz": tar(
            "demo/Chart.yaml", b"apiVersion: v2\nname: demo\nversion: 1.0.0\n"
        ),
    }
    for path, body in blobs.items():
        p = "/repository/" + path
        if req(primary, p, "HEAD", ok=(200, 404))[0] == 200:
            continue
        req(primary, p, "PUT", body, ok=(200, 201, 204))
        assert req(primary, p)[2] == body
        print(p, len(body))


if __name__ == "__main__":
    setup()
    seed()
