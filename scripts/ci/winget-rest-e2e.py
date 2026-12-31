#!/usr/bin/env python3
"""Run against two isolated, initialized kkRepo instances sharing a database. Requires requests."""
import argparse
from concurrent.futures import ThreadPoolExecutor
import hashlib
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import os
from threading import Barrier, Thread
import time
from urllib.parse import urlsplit
import uuid

import requests

INSTALLER = b"WinGet cross-replica download fixture"


def manifest(name="Contoso.Tool", version="1.2.3", publisher="Contoso"):
    return {"PackageIdentifier": name, "Versions": [{
        "PackageVersion": version,
        "DefaultLocale": {"PackageLocale": "en-US", "Publisher": publisher, "PackageName": name,
                          "License": "MIT", "ShortDescription": "Fixture", "Tags": ["cli"]},
        "Installers": [{"Architecture": "x64", "InstallerType": "msi", "InstallerSha256": "a" * 64,
                        "InstallerUrl": "https://downloads.example.com/tool.msi", "ProductCode": "pc",
                        "Markets": {"AllowedMarkets": ["US"]}}]}]}


class Source(BaseHTTPRequestHandler):
    disable_nagle_algorithm = True
    protocol_version = "HTTP/1.1"

    def log_message(self, *_):
        pass

    def reply(self, data, status=200, ttl=3600):
        body = b"" if data is None else json.dumps(data).encode()
        self.send_response(status)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        self.send_header("Cache-Control", "no-store" if ttl is None else "max-age=" + str(ttl))
        self.send_header("ETag", '"revision-1"')
        self.end_headers()
        if body:
            self.wfile.write(body)

    def do_GET(self):
        assert "Authorization" not in self.headers and "Cookie" not in self.headers
        if self.path == "/api/information":
            return self.reply({"Data": {"SourceIdentifier": "fixture", "ServerSupportedVersions": ["1.10.0"]}})
        if self.path == "/api/files/setup.msi":
            self.server.events.append((self.path, None))
            time.sleep(.15)
            self.send_response(200)
            self.send_header("Content-Type", "application/octet-stream")
            self.send_header("Content-Length", str(len(INSTALLER)))
            self.send_header("Cache-Control", "max-age=3600")
            self.end_headers()
            return self.wfile.write(INSTALLER)
        assert self.headers["Version"] == "1.10.0"
        assert self.path.startswith("/api/packageManifests/")
        name = urlsplit(self.path).path.split("/")[-1]
        validator = self.headers.get("If-None-Match")
        self.server.events.append((self.path, validator))
        if name == "Fault.Test":
            return self.reply({"detail": "private remote diagnostic"}, 500)
        if name == "Absent.Test":
            return self.reply(None, 204)
        if name == "Burst.Absent":
            time.sleep(.15)
            return self.reply(None, 204)
        if name == "Burst.Private":
            start = time.monotonic()
            time.sleep(.15)
            self.server.private_reads.append((start, time.monotonic()))
            return self.reply({"Data": manifest(name, publisher=uuid.uuid4().hex)}, ttl=None)
        if name == "Invalid.Test":
            return self.reply({"Data": {"Versions": []}})
        if name == "Refresh.Test" and validator == '"revision-1"':
            return self.reply(None, 304)
        if name.startswith("Bench."):
            time.sleep(0.02)
        data = manifest(name, publisher="Remote")
        if name == "Burst.Tool":
            time.sleep(.15)
            data["Versions"][0]["Installers"][0].update(
                InstallerUrl=f"http://127.0.0.1:{self.server.server_port}/api/files/setup.msi",
                InstallerSha256=hashlib.sha256(INSTALLER).hexdigest())
        if name == "Contoso.Tool":
            data["Versions"].extend(manifest(name, "2.0", "Remote")["Versions"])
        if name in ("Contoso.Tool", "Cold.Tool"):
            # Keep eligible installers on the configured origin, within the default redirect policy.
            for part in data["Versions"]:
                part["Installers"][0]["InstallerUrl"] = f"http://127.0.0.1:{self.server.server_port}/api/tool.msi"
        self.reply({"Data": data}, ttl=None if name == "Private.Test" else 1 if name == "Refresh.Test" else 3600)

    def do_POST(self):
        assert self.path == "/api/manifestSearch"
        assert "Authorization" not in self.headers and self.headers["Version"] == "1.10.0"
        token = self.headers.get("ContinuationToken")
        body = self.rfile.read(int(self.headers["Content-Length"]))
        self.server.searches.append((token, body))
        page = {"Data": []}
        if token is None:
            page["ContinuationToken"] = "opaque+/=="
            names = ["Sample.P%03d" % i for i in reversed(range(125))]
        else:
            assert token == "opaque+/=="
            if json.loads(body).get("Query", {}).get("KeyWord") == "fail":
                return self.reply(None, 500)
            names = ["Contoso.Tool", "Sample.P012"]
        for name in names:
            versions = ["1.2.3", "2.0"] if name == "Contoso.Tool" else ["1.0"]
            page["Data"].append({"PackageIdentifier": name, "PackageName": name, "Publisher": "Remote",
                                 "Versions": [{"PackageVersion": v} for v in versions]})
        self.reply(page)


class SourceServer(ThreadingHTTPServer):
    # The listen backlog is applied when the server is constructed.
    request_queue_size = 64


def source(port):
    server = SourceServer(("127.0.0.1", port), Source)
    server.events = []
    server.private_reads = []
    server.searches = []
    Thread(target=server.serve_forever, daemon=True).start()
    return server


def verify(urls, server):
    auth = (os.getenv("KKREPO_USER", "admin"), os.environ["KKREPO_PASSWORD"])
    prefix = "wg-" + uuid.uuid4().hex[:9] + "-"
    repositories = []
    a, b = urls
    api = a + "/internal/repositories"

    def check(response, expected):
        if expected is not None and response.status_code != expected:
            raise AssertionError((response.request.method, response.url, response.status_code, response.text[:256]))
        return response

    def call(host, path, method="GET", body=None, expected=200, **kw):
        return check(requests.request(method, host + "/repository/" + prefix + path,
                                      json=body, timeout=45, auth=kw.pop("auth", auth), **kw), expected)

    def create(name, kind, options):
        data = {"name": prefix + name, "recipe": "winget-" + kind, "blobStoreName": "default",
                "online": True, "strictContentTypeValidation": False, kind: options}
        check(requests.post(api, json=data, auth=auth, timeout=15), 201)
        repositories.append(name)

    try:
        create("local", "hosted", {"writePolicy": "ALLOW"})
        create("remote", "proxy", {"remoteUrl": "http://127.0.0.1:%s/api" % server.server_port,
                                   "metadataMaxAgeMinutes": 60, "autoBlock": False})
        for name, members in [("group", ["local", "remote"]), ("reverse", ["remote", "local"])]:
            create(name, "group", {"memberNames": [prefix + m for m in members]})
        # Catalog broadcasts are asynchronous.
        for _ in range(50):
            if call(b, "reverse/information", expected=None).status_code == 200:
                break
            time.sleep(.1)
        path = "local/packageManifests"
        item = path + "/Contoso.Tool"
        assert call(a, "local/information", auth=None).json() == call(b, "local/information").json()
        call(a, item, headers={"Version": "0.1.0"}, expected=400)
        with ThreadPoolExecutor(2) as pool:
            codes = list(pool.map(lambda h: call(h, path, "POST", manifest(), None).status_code, urls))
        assert sorted(codes) == [201, 409], codes
        call(b, item + "?Version=1.2.3&Market=US")
        call(a, item + "?Version=missing", expected=204)
        call(a, item + "?Market=CN", expected=204)
        call(a, item + "?Version=1.2.3", "DELETE", expected=400)
        bad = manifest()
        bad["Versions"].append(manifest(version="2.0")["Versions"][0])
        bad["Versions"][1]["Installers"][0]["InstallerSha256"] = "short"
        call(b, item, "PUT", bad, 400)
        assert len(call(a, item).json()["Data"]["Versions"]) == 1
        call(a, "local/manifestSearch", "POST", {"FetchAllManifests": True}, auth=None)
        # A keyword may occur in just one version. Reuse only names from the current
        # repository revision and keep the complete ordered family for final matching.
        keyword = {"Filters": [{"PackageMatchField": "Tag", "RequestMatch": {
            "KeyWord": "100%!_例", "MatchType": "Exact"}}]}
        call(b, "local/manifestSearch", "POST", keyword, 204)
        edited = manifest()
        edited["Versions"][0]["DefaultLocale"].update(PackageName="Replacement", Tags=["100%!_例"])
        call(a, item, "PUT", edited, 201)
        replacement, = call(b, "local/manifestSearch", "POST", keyword).json()["Data"]
        assert replacement["PackageName"] == "Replacement"
        cli = {"PackageMatchField": "Tag", "RequestMatch": {"KeyWord": "cli", "MatchType": "Exact"}}
        call(b, "local/manifestSearch", "POST", {"Filters": [cli]}, 204)
        extended = manifest()
        extra = manifest(version="2.0")["Versions"][0]
        extra["DefaultLocale"]["Tags"] = ["100%!_例"]
        extended["Versions"].append(extra)
        call(a, item, "PUT", extended, 201)
        hit, = call(b, "local/manifestSearch", "POST", keyword).json()["Data"]
        assert [v["PackageVersion"] for v in hit["Versions"]] == ["1.2.3", "2.0"]
        assert hit["PackageName"] == "Contoso.Tool"
        # Inclusions may match another version, but all Filters must match the same installer.
        tag, = keyword["Filters"]
        publisher = {"PackageMatchField": "Publisher", "RequestMatch": {"KeyWord": "Contoso", "MatchType": "Exact"}}
        for filters in ([publisher, tag], [tag, publisher]):
            body = {"Inclusions": [cli], "Filters": filters}
            assert call(b, "local/manifestSearch", "POST", body).json()["Data"] == [hit]
        call(b, "local/manifestSearch", "POST", {"Filters": [cli, tag]}, 204)
        missing = {"PackageMatchField": "Tag", "RequestMatch": {"KeyWord": "absent", "MatchType": "Exact"}}
        assert call(b, "local/manifestSearch", "POST", {"Inclusions": [missing, tag]}).json()["Data"] == [hit]
        for field, word in [("PackageIdentifier", "contoso."), ("PackageName", "Contoso")]:
            prefix_query = {"Filters": [{"PackageMatchField": field, "RequestMatch": {
                "KeyWord": word, "MatchType": "StartsWith"}}]}
            assert call(b, "local/manifestSearch", "POST", prefix_query).json()["Data"] == [hit]
        call(a, item, "PUT", manifest(), 201)
        call(b, "local/manifestSearch", "POST", keyword, 204)
        call(a, item, auth=("invalid", "invalid"), expected=401)
        remote = "remote/packageManifests/"
        for query in ["", "?Version=1.2.3", "?Version=1.2.3&Market=US"]:
            before = len(server.events)
            for host in urls:
                r = call(host, remote + "Contoso.Tool" + query)
                assert len(r.json()["Data"]["Versions"]) == (1 if query else 2)
                installer = r.json()["Data"]["Versions"][0]["Installers"][0]
                assert installer["InstallerUrl"] == host + "/repository/" + prefix + "remote/Contoso.Tool/1.2.3/tool.msi"
            assert len(server.events) - before == 1 and server.events[-1][0].endswith("Contoso.Tool" + query)
        before = len(server.events)
        for host in urls:
            for query in ["?Market=US", ""]:
                r = call(host, remote + "Cold.Tool" + query)
                url = r.json()["Data"]["Versions"][0]["Installers"][0]["InstallerUrl"]
                assert url == host + "/repository/" + prefix + "remote/Cold.Tool/1.2.3/tool.msi"
        assert [path for path, _ in server.events[before:]] == [
            "/api/packageManifests/Cold.Tool?Market=US", "/api/packageManifests/Cold.Tool"]
        for name, code in [("Absent.Test", 204), ("Fault.Test", 502), ("Invalid.Test", 502)]:
            before = len(server.events)
            for host in [a, a, b]:
                assert "private" not in call(host, remote + name, expected=code).text
            assert len(server.events) - before == (2 if code == 204 else 3), (name, server.events[before:])
        for respect, expected in [(True, 2), (False, 1), (True, 2)]:
            settings = {"name": prefix + "remote", "recipe": "winget-proxy", "online": True,
                        "proxy": {"remoteUrl": "http://127.0.0.1:%s/api" % server.server_port,
                                  "metadataMaxAgeMinutes": 60, "autoBlock": False,
                                  "respectUpstreamCacheControl": respect}}
            check(requests.put(api + "/" + prefix + "remote", json=settings, auth=auth, timeout=15), 200)
            for _ in range(50):
                if call(b, "remote/information", expected=None).status_code == 200:
                    break
                time.sleep(.1)
            before = len(server.events)
            for host in urls:
                call(host, remote + "Private.Test")
            assert len(server.events) - before == expected, server.events[before:]
        call(a, remote + "Refresh.Test")
        time.sleep(1.1)
        call(b, remote + "Refresh.Test")
        assert server.events[-1][1] == '"revision-1"'
        check(requests.post(a + "/service/rest/v1/repositories/" + prefix + "remote/invalidate-cache",
                            auth=auth, timeout=20), 204)
        after_reset = call(b, remote + "Cold.Tool?Market=US").json()["Data"]["Versions"][0]["Installers"][0]
        assert after_reset["InstallerUrl"] == b + "/repository/" + prefix + "remote/Cold.Tool/1.2.3/tool.msi"
        call(b, remote + "Contoso.Tool")
        assert server.events[-1][0].endswith("/Contoso.Tool")
        for path_suffix, origin_path in [("packageManifests/Burst.Tool", "/api/packageManifests/Burst.Tool"),
                                         ("Burst.Tool/1.2.3/setup.msi", "/api/files/setup.msi")]:
            barrier = Barrier(16)

            def cold(host):
                barrier.wait(timeout=10)
                response = call(host, "remote/" + path_suffix, auth=None)
                if path_suffix.endswith(".msi"):
                    assert response.content == INSTALLER
                else:
                    attachment = response.json()["Data"]["Versions"][0]["Installers"][0]
                    assert attachment["InstallerUrl"].endswith("/Burst.Tool/1.2.3/setup.msi")

            before = len(server.events)
            with ThreadPoolExecutor(16) as pool:
                list(pool.map(cold, [a, b] * 8))
            assert server.events[before:] == [(origin_path, None)], server.events[before:]
        for name, code in [("Burst.Absent", 204), ("Burst.Private", 200)]:
            barrier = Barrier(16)

            def uncached(host):
                barrier.wait(timeout=10)
                return call(host, remote + name, auth=None, expected=code)

            before = len(server.events)
            with ThreadPoolExecutor(16) as pool:
                replies = list(pool.map(uncached, [a, b] * 8))
            if code == 204:
                # Confirmed misses are cached once per replica.
                assert len(server.events) - before == 2, server.events[before:]
            else:
                # Private responses must remain independent and allow overlapping upstream reads.
                assert len({r.json()["Data"]["Versions"][0]["DefaultLocale"]["Publisher"] for r in replies}) == 16
                spans = sorted(server.private_reads)
                assert any(right[0] < left[1] for left, right in zip(spans, spans[1:])), spans
        limited = call(a, "remote/manifestSearch", "POST", {"FetchAllManifests": True, "MaximumResults": 1}).json()
        assert len(limited["Data"]) == 1 and "ContinuationToken" not in limited
        assert "MaximumResults" not in json.loads(server.searches[-1][1])
        for group, winner in [("group", "Contoso"), ("reverse", "Remote")]:
            versions = call(a, group + "/packageManifests/Contoso.Tool").json()["Data"]["Versions"]
            assert [v["PackageVersion"] for v in versions] == ["1.2.3", "2.0"]
            assert versions[0]["DefaultLocale"]["Publisher"] == winner
            search = group + "/manifestSearch"
            query = {"FetchAllManifests": True}
            first = call(a, search, "POST", query).json()
            token = first["ContinuationToken"]
            assert 0 < len(token) <= 4096 and "opaque" not in token
            before = len(server.searches)
            assert server.searches[-1][1] == server.searches[-2][1]
            headers = {"ContinuationToken": token}
            last = call(b, search, "POST", query, headers=headers).json()
            assert call(a, search, "POST", query, headers=headers).json() == last
            assert "ContinuationToken" not in last and len(server.searches) == before + 2
            assert call(b, search, "POST", query, headers=headers).json() == last
            assert len(server.searches) == before + 2  # Once per cold replica, never per page.
            items = first["Data"] + last["Data"]
            assert len(items) == len({i["PackageIdentifier"] for i in items}) == 126
            assert items[0]["Publisher"] == winner and len(items[0]["Versions"]) == 2
            query["MaximumResults"] = 1
            call(b, search, "POST", query, 409, headers=headers)
            limited = call(b, search, "POST", query).json()
            assert len(limited["Data"]) == 1 and "ContinuationToken" not in limited
            assert "MaximumResults" not in json.loads(server.searches[-1][1])
            call(a, item, "PUT", manifest(), 201)
            call(b, search, "POST", {"FetchAllManifests": True}, 409, headers=headers)
            call(a, search, "POST", {"Query": {"KeyWord": "fail", "MatchType": "Exact"}}, 502)
        package = "local/packages/Example.Custom"
        call(a, "local/packages", "POST", {"PackageIdentifier": "Example.Custom"}, 201)
        version = manifest()["Versions"][0]
        installer = version.pop("Installers")[0]
        call(b, package + "/versions", "POST", version, 201)
        unpublished = path + "/Example.Custom"
        call(a, unpublished, expected=204)
        version_path = package + "/versions/1.2.3"
        for suffix, value, field in [("locales", {"PackageLocale": "fr-FR"}, "PackageLocale"),
                                     ("installers", installer, "InstallerIdentifier")]:
            collection = version_path + "/" + suffix
            result = call(a, collection, "POST", value, 201).json()["Data"]
            member = collection + "/" + result[field]
            assert call(b, member).json()["Data"] == result
            assert result in call(b, collection).json()["Data"]
            call(a, member, "PUT", result, 201)
            if suffix == "installers":
                call(b, unpublished)
            call(b, member, "DELETE", expected=204)
            call(a, unpublished, expected=204)
        call(b, version_path, "DELETE", expected=204)

        # Prewarm just one version. An unversioned market query must still put both
        # installers behind the proxy, even when the upstream group binds URLs by digest.
        payloads = {"1.0.0": uuid.uuid4().bytes, "2.0.0": uuid.uuid4().bytes}
        document = {"PackageIdentifier": "Cache.Tool", "Versions": []}
        for version, payload in payloads.items():
            part = manifest("Cache.Tool", version)["Versions"][0]
            part["Installers"][0]["InstallerSha256"] = hashlib.sha256(payload).hexdigest()
            document["Versions"].append(part)
        check(requests.post(a + "/service/rest/v1/components", params={"repository": prefix + "local"},
                            files=[("winget.asset", ("manifest.json", json.dumps(document), "application/json")),
                                   *(("winget.installer", ("tool.msi", data)) for data in payloads.values())],
                            auth=auth, timeout=20), 204)
        create("origin", "group", {"memberNames": [prefix + "local"]})
        lookup = "packageManifests/Cache.Tool"
        origin = a + "/repository/" + prefix + "origin"
        for part in call(a, "origin/" + lookup).json()["Data"]["Versions"]:
            version = part["PackageVersion"]
            digest = hashlib.sha256(payloads[version]).hexdigest()
            assert part["Installers"][0]["InstallerUrl"] == f"{origin}/Cache.Tool/{version}/tool.msi?sha256={digest}"
        edges = {"edge": "origin", "direct": "local"}
        for edge, upstream in edges.items():
            create(edge, "proxy", {"remoteUrl": a + "/repository/" + prefix + upstream, "autoBlock": False,
                                   "metadataMaxAgeMinutes": 60, "contentMaxAgeMinutes": 60,
                                   "respectUpstreamCacheControl": False})
            first = edge + "/" + lookup + "?Version=1.0.0"
            assert call(a, first).json() == call(a, first + "&Market=US").json()

        def check_market(host, edge):
            parts = call(host, edge + "/" + lookup + "?Market=US").json()["Data"]["Versions"]
            assert {part["PackageVersion"] for part in parts} == set(payloads)
            for part in parts:
                version = part["PackageVersion"]
                payload = payloads[version]
                installer, = part["Installers"]
                path = edge + "/Cache.Tool/" + version + "/tool.msi"
                assert installer["InstallerUrl"] == host + "/repository/" + prefix + path
                assert installer["InstallerSha256"] == hashlib.sha256(payload).hexdigest()
                assert call(host, path).content == payload
                assert int(call(host, path, "HEAD").headers["Content-Length"]) == len(payload)

        for edge in edges:
            check_market(a, edge)
        call(a, "local/" + lookup, "DELETE", expected=204)
        for version in payloads:
            call(a, f"origin/Cache.Tool/{version}/tool.msi", expected=404)
        for edge in edges:
            check_market(b, edge)
        print("WinGet two-replica assertions passed", flush=True)
    finally:
        for ident in ["Contoso.Tool", "Example.Custom", "Cache.Tool"]:
            call(a, "local/packageManifests/" + ident, "DELETE", expected=None)
        # A cached proxy is a normal nonempty repository. Delete its files before the repository.
        for proxy in ("edge", "direct", "remote"):
            if proxy not in repositories:
                continue
            browse = a + "/internal/browse/" + prefix + proxy

            def remove_files(parent):
                children = check(requests.get(browse, params={"path": parent}, auth=auth, timeout=20), 200)
                # Removing a complete manifest also removes its attachments.
                for child in sorted(children.json()["entries"], key=lambda c: c["name"] == "manifest.json"):
                    if child["leaf"]:
                        check(requests.delete(browse, params={"path": child["path"]}, auth=auth, timeout=20), 200)
                    else:
                        remove_files(child["path"])

            remove_files("")
        for name in reversed(repositories):
            check(requests.delete(api + "/" + prefix + name, auth=auth, timeout=15), 204)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("urls", nargs=2)
    parser.add_argument("--port", type=int, default=0)
    args = parser.parse_args()
    fixture = source(args.port)
    try:
        verify(args.urls, fixture)
    finally:
        fixture.shutdown()
