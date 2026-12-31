#!/usr/bin/env python3
"""Replay the large-catalog and two-replica cache probes on disposable WinGet repositories."""
import argparse
from collections import Counter
from concurrent.futures import ThreadPoolExecutor
import hashlib
import json
from pathlib import Path
import re
import runpy
import threading
import time
import uuid
from urllib.parse import urlsplit

import requests

driver = runpy.run_path(str(Path(__file__).with_name("winget-rest.py")))
fixture, send = driver["fixture"], driver["send"]
payload = bytes(range(256)) * 8192
digest = hashlib.sha256(payload).hexdigest()


class Origin(fixture["Source"]):
    def do_POST(self):
        assert self.path == "/api/manifestSearch"
        self.rfile.read(int(self.headers["Content-Length"]))
        page = int(self.headers.get("ContinuationToken", 0))
        self.server.events.append("search")
        names = [f"Remote.App{i:06d}" for i in range(page * 100, page * 100 + 100)]
        result = {"Data": [{"PackageIdentifier": name, "PackageName": name, "Publisher": "Remote",
                            "Versions": [{"PackageVersion": "1.0"}]} for name in names]}
        if page + 1 < self.server.pages:
            result["ContinuationToken"] = str(page + 1)
        time.sleep(.015)
        self.reply(result)

    def do_GET(self):
        if self.path == "/api/information":
            return super().do_GET()
        if self.path.endswith("/setup.msi"):
            self.server.events.append("file")
            time.sleep(.30)
            self.send_response(200)
            self.send_header("Cache-Control", "max-age=3600")
            self.send_header("Content-Type", "application/octet-stream")
            self.send_header("Content-Length", str(len(payload)))
            self.end_headers()
            return self.wfile.write(payload)
        assert self.path.startswith("/api/packageManifests/")
        self.server.events.append("manifest")
        name = urlsplit(self.path).path.split("/")[-1]
        versions = []
        for i in range(self.server.versions):
            part = fixture["manifest"](name, "1.2.3" if i == 0 else f"2.0.{i}")["Versions"][0]
            part["Installers"][0].update(InstallerSha256=digest, InstallerUrl=(
                f"http://127.0.0.1:{self.server.server_port}/api/files/{name}/setup.msi"))
            versions.append(part)
        time.sleep(.15)
        self.reply({"Data": {"PackageIdentifier": name, "Versions": versions}})


def counters(endpoint):
    if not endpoint:
        return Counter()
    response = requests.get(endpoint.rstrip("/") + "/minio/metrics/v3/api/requests", timeout=5)
    response.raise_for_status()
    return Counter({name: int(float(value)) for name, value in re.findall(
        r'^minio_api_requests_total\{name="([^"]+)".*?\} ([\d.e+]+)', response.text, re.M)})


def run(args, source):
    a = args.urls[0]
    hosted = f"/repository/{args.hosted}/manifestSearch"
    remote = f"/repository/{args.proxy}/"

    def measure(label, count, action, workers=1):
        source.events.clear()
        before = counters(args.minio)
        barrier = threading.Barrier(workers)

        def timed(i):
            if i < workers:
                barrier.wait(timeout=10)
            start = time.perf_counter()
            action(i)
            return round((time.perf_counter() - start) * 1000, 2)

        with ThreadPoolExecutor(workers) as pool:
            start = time.perf_counter()
            times = list(pool.map(timed, range(count)))
            elapsed = time.perf_counter() - start
        print(json.dumps(dict(op=label, ms=times, rps=round(count / elapsed, 2),
                              origin=Counter(source.events), objects=counters(args.minio) - before)), flush=True)

    for host in args.urls:
        send(host, remote + "information")
    for _ in range(args.rounds):
        word = "absent-" + uuid.uuid4().hex
        query = {"Filters": [{"PackageMatchField": "Tag", "RequestMatch": {
            "KeyWord": word, "MatchType": "Exact"}}], "MaximumResults": 20}

        def miss(_):
            assert send(a, hosted, query).status_code == 204

        measure("new-tag", 16, miss, 16)
        measure("same-tag", 16, miss, 16)

    def traverse(_):
        items = []
        token = None
        for i in range(source.pages):
            page = send(args.urls[i % 2], remote + "manifestSearch", {"FetchAllManifests": True}, token).json()
            items.extend(item["PackageIdentifier"] for item in page["Data"])
            token = page.get("ContinuationToken")
            if not token:
                break
        assert not token and items == [f"Remote.App{i:06d}" for i in range(source.pages * 100)]

    for source.pages in (5, 10, 20):
        measure(f"pages-{source.pages}", 1, traverse)

    def manifest(i, suffix=""):
        data = send(args.urls[i % 2], remote + "packageManifests/" + name + suffix).json()["Data"]
        assert data["PackageIdentifier"] == name and len(data["Versions"]) == source.versions
        for part in data["Versions"]:
            installer, = part["Installers"]
            assert installer["InstallerSha256"].lower() == digest
            assert urlsplit(installer["InstallerUrl"]).path == remote + name + "/" + part["PackageVersion"] + "/setup.msi"

    def download(i):
        response = send(args.urls[i % 2], remote + name + "/1.2.3/setup.msi")
        assert hashlib.sha256(response.content).hexdigest() == digest

    source.versions = 1
    for _ in range(args.rounds):
        name = "Test.P" + uuid.uuid4().hex[:12]
        measure("cold-manifest", 16, manifest, 16)
        measure("warm-manifest", 16, manifest, 16)
        measure("cold-file", 16, download, 16)
        measure("warm-file", 16, download, 16)

    for source.versions in (1, 10, 50):
        name = "Test.P" + uuid.uuid4().hex[:12]
        for suffix in ("", "?Market=US"):
            manifest(0, suffix)
            measure(f"versions-{source.versions}{suffix}", 8, lambda i: manifest(i + 1, suffix))


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("urls", nargs=2)
    parser.add_argument("--hosted", default="perf")
    parser.add_argument("--proxy", default="remote")
    parser.add_argument("--port", required=True, type=int)
    parser.add_argument("--minio", help="Optional isolated MinIO metrics origin")
    parser.add_argument("--rounds", type=int, default=3)
    args = parser.parse_args()
    with fixture["SourceServer"](("127.0.0.1", args.port), Origin) as server:
        server.events = []
        threading.Thread(target=server.serve_forever, daemon=True).start()
        try:
            run(args, server)
        finally:
            server.shutdown()
