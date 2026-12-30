#!/usr/bin/env python3
"""Exercise hosted and group REST on both runtimes, or provision a disposable native Windows job."""
import argparse
import base64
import hashlib
from http.cookiejar import CookieJar
import json
import os
from pathlib import Path
import urllib.error
import urllib.request
import uuid


def run(fixture, prefix):
    base = os.environ["KKREPO_COMPAT_BASE_URL"].rstrip("/")
    password = os.environ["KKREPO_COMPAT_PASSWORD"]
    auth = base64.b64encode((os.environ["KKREPO_COMPAT_USERNAME"] + ":" + password).encode()).decode()
    browser = urllib.request.build_opener(urllib.request.HTTPCookieProcessor(CookieJar()))

    def call(path, method="GET", data=None, expected=200, login=True, headers=None):
        request_headers = {"Authorization": "Basic " + auth} if login else {}
        if data is not None and not isinstance(data, bytes):
            data = json.dumps(data).encode()
            request_headers["Content-Type"] = "application/json"
        request_headers.update(headers or {})
        req = urllib.request.Request(base + path, data, request_headers, method=method)
        try:
            result = browser.open(req, timeout=30)
        except urllib.error.HTTPError as error:
            result = error
        with result:
            body = result.read()
            if result.status != expected:
                raise AssertionError((method, path, result.status, body[:256]))
            return body

    def get(path):
        return json.loads(call(path))

    api = "/internal/repositories"
    if fixture:
        assert base == "https://localhost:18090"
        assert json.loads(call("/internal/security/bootstrap", login=False))["required"]
        try:
            session = browser.open(base + "/internal/security/session", timeout=20)
        except urllib.error.HTTPError as error:
            if error.code != 401:
                raise
            session = error
        with session:
            csrf = session.headers["X-Nexus-Plus-CSRF-Token"]
        if not csrf:
            raise RuntimeError("No bootstrap CSRF token on the anonymous session")
        call("/internal/security/bootstrap/admin", "POST",
             {"password": password, "passwordConfirm": password, "anonymousAccessEnabled": True},
             login=False, headers={"X-Nexus-Plus-CSRF-Token": csrf})
        browser = urllib.request.build_opener()
        call("/internal/blob-stores", "POST", {"name": "default", "type": "file", "path": "default"})

    def create(name, recipe, **options):
        call(api, "POST", dict(name=name, recipe=recipe, online=True, blobStoreName="default",
                               strictContentTypeValidation=False, **options), 201)

    hosted, group = prefix + "hosted", prefix + "group"
    create(hosted, "winget-hosted", hosted={"writePolicy": "ALLOW"})
    create(group, "winget-group", group={"memberNames": [hosted]})
    url = "https://example.org/kkrepo-winget-test.exe"
    content = fixture.read_bytes() if fixture else b"kkrepo-portable-fixture"
    digest = hashlib.sha256(content).hexdigest()
    identifier = "kkRepo.PortableTest"
    manifest = {"PackageIdentifier": identifier, "Versions": [{
        "PackageVersion": "1.2.3",
        "DefaultLocale": {"PackageLocale": "en-US", "Publisher": "kkRepo", "PackageName": "kkRepo Portable Test",
                          "License": "MIT", "ShortDescription": "WinGet client acceptance fixture"},
        "Installers": [{"Architecture": "x64", "InstallerType": "portable", "Scope": "user",
                        "Commands": ["kkrepo-winget-test"], "InstallerSha256": digest, "InstallerUrl": url}]}]}
    def publish(payload, expected):
        boundary = uuid.uuid4().hex
        parts = []
        for field, filename, data in (("asset", "manifest.json", json.dumps(manifest).encode()),
                                      ("installer", "kkrepo-winget-test.exe", payload)):
            parts.append((f'--{boundary}\r\nContent-Disposition: form-data; name="winget.{field}"; '
                          f'filename="{filename}"\r\nContent-Type: application/octet-stream\r\n\r\n').encode())
            parts.extend([data, b"\r\n"])
        parts.append(f"--{boundary}--\r\n".encode())
        call("/service/rest/v1/components?repository=" + hosted, "POST", b"".join(parts), expected,
             headers={"Content-Type": "multipart/form-data; boundary=" + boundary})

    publish(b"mismatched bytes", 400)
    assert not get("/internal/browse/" + hosted)["entries"]
    publish(content, 204)
    publish(content, 409)
    for name in (hosted, group):
        root = "/repository/" + name
        assert "1.10.0" in get(root + "/information")["Data"]["ServerSupportedVersions"]
        query = {"Query": {"KeyWord": "PortableTest", "MatchType": "Substring"}}
        found = json.loads(call(root + "/manifestSearch", "POST", query))["Data"]
        assert [item["PackageIdentifier"] for item in found] == [identifier]
        entries = get("/internal/browse/" + name)["entries"]
        assert [(entry["name"], entry["leaf"]) for entry in entries] == [(identifier, False)]
        directory = get("/internal/browse/" + name + "?path=" + identifier + "/1.2.3")["entries"]
        assets = {entry["name"]: entry["downloadUrl"] for entry in directory}
        assert set(assets) == {"manifest.json", "kkrepo-winget-test.exe"}, directory
        assert call(assets["kkrepo-winget-test.exe"]) == content
        stored = get(assets["manifest.json"])
        assert stored["PackageIdentifier"] == identifier
        assert stored["Versions"][0]["Installers"][0]["InstallerSha256"].lower() == digest
        installer = get(root + "/packageManifests/" + identifier + "?Version=1.2.3")["Data"]["Versions"][0]["Installers"][0]
        assert installer["InstallerSha256"].lower() == digest
        assert installer["InstallerUrl"] == base + root + "/kkRepo.PortableTest/1.2.3/kkrepo-winget-test.exe", installer
    if fixture:
        return  # The PowerShell caller now installs the fixture from this group.
    call(api + "/" + group, "DELETE", expected=204)
    print("WinGet hosted and group REST and Browse passed")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--windows-fixture", type=Path)
    parser.add_argument("--prefix", default="winget-")
    args = parser.parse_args()
    run(args.windows_fixture, args.prefix)
