#!/usr/bin/env python3
"""Controlled HTTP baseline. See docs/en/dev/winget-performance-baseline.md before running."""
import argparse
from concurrent.futures import ThreadPoolExecutor
import json
import math
import os
from pathlib import Path
import runpy
import subprocess
import threading
import time
import uuid

import requests

fixture = runpy.run_path(str(Path(__file__).parents[1] / "ci" / "winget-rest-e2e.py"))
local = threading.local()


def send(base, path, query=None, token=None):
    if not hasattr(local, "session"):
        local.session = requests.Session()
    headers = {"Version": "1.10.0"}
    if token:
        headers["ContinuationToken"] = token
    r = local.session.request("GET" if query is None else "POST", base + path, json=query,
                              headers=headers, timeout=45)
    r.raise_for_status()
    return r


def seed(host, size):
    """Use normal writes so the component, blob, search and browse paths are all populated."""
    with requests.Session() as session:
        session.auth = (os.getenv("KKREPO_USER", "admin"), os.environ["KKREPO_PASSWORD"])
        endpoint = host + "/repository/perf/packageManifests"
        for i in range(size):
            identifier = f"Bench.P{i:06d}"
            model = fixture["manifest"](identifier)
            for version in ["1.2.4", "1.2.5"]:
                model["Versions"].extend(fixture["manifest"](identifier, version)["Versions"])
            for v in model["Versions"]:
                v["DefaultLocale"]["PackageName"] = f"Bench P{i:06d}"
            response = session.post(endpoint, json=model, timeout=45)
            if response.status_code == 409:
                current = session.get(endpoint + "/" + identifier, timeout=45)
                current.raise_for_status()
                stored = current.json()["Data"]
                # The source assigns IDs on publication. Check every field supplied by the seed.
                for version in stored["Versions"]:
                    for installer in version["Installers"]:
                        installer.pop("InstallerIdentifier", None)
                assert stored == model, identifier
            else:
                response.raise_for_status()


def sample(pool, count, action):
    def timed(i):
        start = time.perf_counter()
        action(i)
        return (time.perf_counter() - start) * 1000
    start = time.perf_counter()
    times = sorted(pool.map(timed, range(count)))
    wall = time.perf_counter() - start
    return dict(n=count, p50=round(times[math.ceil(count * .5) - 1], 2),
                p95=round(times[math.ceil(count * .95) - 1], 2), rps=round(count / wall, 2))


def benchmark(args, source):
    a, b = args.urls
    upstream = f"http://127.0.0.1:{source.server_port}/api"
    run = uuid.uuid4().hex[:10]
    sha = subprocess.check_output(["git", "rev-parse", "HEAD"], text=True).strip()
    print(json.dumps(dict(commit=sha, size=args.size, delayMs=20, runtime=args.runtime, database=args.database)))
    for workers in args.workers:
        with ThreadPoolExecutor(workers) as pool:
            for rnd in range(args.rounds):
                name = f"Bench.P{run}-{workers}-{rnd}-"

                def read(base, i):
                    data = send(base, "/packageManifests/" + name + str(i) + args.query).json()["Data"]
                    assert data["PackageIdentifier"] == name + str(i)
                    assert data["Versions"][0]["PackageVersion"] == "1.2.3"
                    assert data["Versions"][0]["Installers"][0]["InstallerSha256"] == "a" * 64

                hit = a + "/repository/remote"
                bypass = a + "/repository/nocache"
                for base in (upstream, hit, bypass, b + "/repository/remote"):
                    read(base, -1)
                scenarios = [("direct", upstream), ("disabled", bypass)]
                if rnd % 2:
                    scenarios.reverse()
                scenarios += [("cold", hit)]
                warm = [("local", hit), ("peer", b + "/repository/remote")]
                scenarios += warm[::-1] if rnd % 2 else warm
                for label, base in scenarios:
                    before = len(source.events)
                    stats = sample(pool, args.samples, lambda i: read(base, i))
                    requests_made = len(source.events) - before
                    assert requests_made == (0 if label in ["local", "peer"] else args.samples)
                    print(json.dumps(dict(round=rnd, workers=workers, op=label, manifestGets=requests_made,
                                          query=args.query, **stats)), flush=True)
                for op, field, mode, word, count in [
                        ("id", "PackageIdentifier", "Exact", "Bench.P%06d" % (args.size - 1), 1),
                        ("prefix", "PackageName", "StartsWith", "Bench P00", 20),
                        ("substring", "PackageName", "Substring", "P0000", 20),
                        ("empty", "Tag", "Exact", "missing", 0)]:
                    query = {"Filters": [{"PackageMatchField": field,
                                          "RequestMatch": {"KeyWord": word, "MatchType": mode}}],
                             "MaximumResults": 20}

                    def search(_):
                        r = send(a, "/repository/perf/manifestSearch", query)
                        if count == 0:
                            assert r.status_code == 204
                            return
                        data = r.json()["Data"]
                        assert len(data) == count and all(len(d["Versions"]) == 3 for d in data)
                        first = word if op == "id" else "Bench.P000000"
                        assert data[0]["PackageIdentifier"] == first

                    search(0)
                    stats = sample(pool, args.search_samples, search)
                    print(json.dumps(dict(round=rnd, workers=workers, op=op, **stats)), flush=True)
    for repo, expected in [("perf", args.size), ("remote", 126), ("big", args.size + 126)]:
        ids = []
        tokens = set()
        token = None
        start = time.perf_counter()
        while True:
            host = args.urls[len(tokens) % 2]
            page = send(host, "/repository/" + repo + "/manifestSearch", {"FetchAllManifests": True}, token).json()
            if not tokens:
                first_ms = (time.perf_counter() - start) * 1000
            ids.extend(i["PackageIdentifier"] for i in page["Data"])
            token = page.get("ContinuationToken")
            if not token:
                break
            assert token not in tokens
            tokens.add(token)
        elapsed = (time.perf_counter() - start) * 1000
        assert len(ids) == len(set(ids)) == expected
        print(json.dumps(dict(op="pages-" + repo, pages=len(tokens) + 1, ids=expected,
                              firstMs=round(first_ms, 2), totalMs=round(elapsed, 2))), flush=True)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("urls", nargs=2)
    parser.add_argument("--database", required=True, choices=("mysql", "postgresql"))
    parser.add_argument("--runtime", default="jvm")
    parser.add_argument("--port", type=int, required=True)
    parser.add_argument("--size", type=int, default=10000)
    parser.add_argument("--samples", type=int, default=250)
    parser.add_argument("--search-samples", type=int, default=250)
    parser.add_argument("--rounds", type=int, default=3)
    parser.add_argument("--workers", type=int, nargs="+", default=[1, 16])
    parser.add_argument("--query", default="")
    parser.add_argument("--seed", action="store_true")
    args = parser.parse_args()
    if args.seed:
        seed(args.urls[0], args.size)
    else:
        server = fixture["source"](args.port)
        try:
            benchmark(args, server)
        finally:
            server.shutdown()
