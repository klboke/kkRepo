#!/usr/bin/env python3
"""Exercise hosted and group REST on both runtimes, or provision a disposable native Windows job."""
import argparse
import base64
import hashlib
from http.cookiejar import CookieJar
import json
import os
from pathlib import Path
import subprocess
import urllib.error
import urllib.request
import uuid


def check_signed_out_client(source, identifier):
    """A disposable Windows VM must request Entra authentication before installing from this source."""
    name = "private-" + uuid.uuid4().hex
    subprocess.run(["winget", "source", "add", "--name", name, "--arg", source, "--type", "Microsoft.Rest",
                    "--disable-interactivity"], check=True, timeout=90)
    try:
        result = subprocess.run(["winget", "install", "--source", name, "--id", identifier, "--exact",
                                 "--authentication-mode", "silent", "--disable-interactivity",
                                 "--accept-package-agreements", "--accept-source-agreements"], timeout=90)
        # AppInstallerErrors.h uses 0x8A150075 for provider failure and 0x8A150076 for interaction required.
        status = result.returncode & 0xffffffff
        print(f"Signed-out WinGet install from the Entra source returned 0x{status:08X}", flush=True)
        if status not in (0x8A150075, 0x8A150076):
            raise AssertionError("Expected a Windows authentication error with no signed-in work account")
    finally:
        subprocess.run(["winget", "source", "remove", "--name", name], check=True, timeout=60)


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

    hosted, second, group = prefix + "hosted", prefix + "second", prefix + "group"
    create(hosted, "winget-hosted", hosted={"writePolicy": "ALLOW"})
    create(second, "winget-hosted", hosted={"writePolicy": "ALLOW"})
    create(group, "winget-group", group={"memberNames": [hosted, second]})
    url = "https://example.org/kkrepo-winget-test.exe"
    content = fixture.read_bytes() if fixture else b"kkrepo-portable-fixture"
    digest = hashlib.sha256(content).hexdigest()
    identifier = "kkRepo.PortableTest"
    manifest = {"PackageIdentifier": identifier, "Versions": [{
        "PackageVersion": "1.2.3",
        "DefaultLocale": {"PackageLocale": "en-US", "Publisher": "kkRepo", "PackageName": "kkRepo Portable Test",
                          "License": "MIT", "ShortDescription": "WinGet client acceptance fixture"},
        "Installers": [{"Architecture": "x64", "InstallerType": "portable", "Scope": "user",
                        "Markets": {"ExcludedMarkets": ["AQ"]},
                        "Commands": ["kkrepo-winget-test"], "InstallerSha256": digest, "InstallerUrl": url}]}]}

    def publish(payload, expected, login=True, headers=None, repository=hosted, document=manifest, extra=()):
        boundary = uuid.uuid4().hex
        parts = []
        for field, filename, data in (("asset", "manifest.json", json.dumps(document).encode()),
                                      ("installer", "kkrepo-winget-test.exe", payload), *extra):
            parts.append((f'--{boundary}\r\nContent-Disposition: form-data; name="winget.{field}"; '
                          f'filename="{filename}"\r\nContent-Type: application/octet-stream\r\n\r\n').encode())
            parts.extend([data, b"\r\n"])
        parts.append(f"--{boundary}--\r\n".encode())
        call("/service/rest/v1/components?repository=" + repository, "POST", b"".join(parts), expected, login=login,
             headers={"Content-Type": "multipart/form-data; boundary=" + boundary, **(headers or {})})

    publish(b"mismatched bytes", 400)
    publish(content, 401, login=False)
    call("/repository/" + hosted + "/packageManifests", "POST", manifest, 401, login=False)
    assert not get("/internal/browse/" + hosted)["entries"]

    source = "/repository/" + group
    search = source + "/manifestSearch"
    query = {"FetchAllManifests": True}
    package = source + "/packageManifests/" + identifier
    installer_path = "/" + identifier + "/1.2.3/kkrepo-winget-test.exe"
    download = source + installer_path + "?sha256=" + digest
    keys = "/internal/security/api-keys/current"
    issued = json.loads(call(keys, "POST", {"domain": "GenericToken", "displayName": prefix + "publish"}))
    bearer = {"Authorization": "Bearer " + issued["token"]}
    try:
        publish(content, 204, login=False, headers=bearer)
        if fixture:
            # Only the disposable Windows server changes its anonymous access setting.
            anonymous_path = "/internal/security/anonymous"
            anonymous = get(anonymous_path)
            call(anonymous_path, "PUT", {**anonymous, "enabled": False})
            call(source + "/information", login=False)
            call(search, "POST", query, 401, login=False)
            for path in (package, download):
                call(path, expected=401, login=False)
            private = os.environ["KKREPO_WINGET_ENTRA_SOURCES"]
            create(private, "winget-group", group={"memberNames": [hosted]})
            root = "/repository/" + private
            expected = {"AuthenticationType": "microsoftEntraId", "MicrosoftEntraIdAuthenticationInfo": {
                "Resource": os.environ["KKREPO_WINGET_ENTRA_RESOURCE"],
                "Scope": os.environ["KKREPO_WINGET_ENTRA_SCOPE"]}}
            assert json.loads(call(root + "/information", login=False))["Data"]["Authentication"] == expected
            private_package = root + "/packageManifests/" + identifier
            private_download = root + installer_path + "?sha256=" + digest
            for path in (private_package, private_download):
                call(path, expected=401, login=False)
            # HTTP Basic works in a script. Native WinGet authenticates through the Windows account manager.
            installer = get(private_package)["Data"]["Versions"][0]["Installers"][0]
            assert installer["Authentication"] == expected
            assert installer["InstallerUrl"] == base + private_download
            assert get(private_package + "?Market=US")["Data"]["Versions"][0]["Installers"] == [installer]
            assert call(private_download) == content
            print("Basic authenticated both private manifest and installer requests", flush=True)
            check_signed_out_client(base + root, identifier)
        hits = json.loads(call(search, "POST", query, login=False, headers=bearer))
        assert [hit["PackageIdentifier"] for hit in hits["Data"]] == [identifier]
        result = json.loads(call(package, login=False, headers=bearer))
        assert result["Data"]["Versions"][0]["Installers"][0]["InstallerUrl"] == base + download
        assert call(download, login=False, headers=bearer) == content
    finally:
        call(keys + "/" + str(issued["apiKey"]["id"]), "DELETE")
    publish(content, 401, login=False, headers=bearer)
    call(download, expected=401, login=False, headers=bearer)
    if fixture:
        call(anonymous_path, "PUT", anonymous)
        call(search, "POST", query, login=False)
        call(package, login=False)
        assert call(download, login=False) == content
        publish(content, 401, login=False)
        print("WinGet anonymous access on/off and GenericToken publication, download and revocation passed")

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
        assert installer["InstallerUrl"] == base + (download if name == group else root + installer_path), installer
        assert get(root + "/packageManifests/" + identifier + "?Market=US")["Data"]["Versions"][0]["Installers"] == [installer]
        call(root + "/packageManifests/" + identifier + "?Market=AQ", expected=204)

    # The second member has a long name shared by two architectures, plus an AQ-only
    # installer whose path collides with the first member but whose bytes differ.
    version = manifest["Versions"][0]
    name = "x" * 130 + ".exe"
    x64 = dict(version["Installers"][0], InstallerUrl="https://example.org/x64/" + name)
    arm = dict(x64, Architecture="arm64", InstallerUrl="https://example.org/arm64/" + name,
               InstallerSha256="0" * 64, Markets={"AllowedMarkets": ["GB"]})
    other = b"market-specific fixture"
    other_digest = hashlib.sha256(other).hexdigest()
    aq = dict(version["Installers"][0], InstallerSha256=other_digest, Markets={"AllowedMarkets": ["AQ"]})
    publish(content, 204, repository=second, extra=[("installer", "market.exe", other)], document={
        "PackageIdentifier": identifier, "Versions": [dict(version, Installers=[x64, arm, aq])]})
    second_package = "/repository/" + second + "/packageManifests/" + identifier
    local = get(second_package + "?Version=1.2.3&Market=US")["Data"]["Versions"][0]["Installers"]
    assert len(local) == 1 and local[0]["InstallerSha256"].lower() == digest
    directory = get("/internal/browse/" + group + "?path=" + identifier + "/1.2.3")["entries"]
    attachment, = [entry for entry in directory if entry["name"].startswith(digest + "-")]
    assert local[0]["InstallerUrl"] == base + "/repository/" + second + "/" + attachment["path"]
    assert attachment["downloadUrl"] == source + "/" + attachment["path"]
    call(attachment["downloadUrl"], "HEAD")
    assert call(attachment["downloadUrl"]) == content
    assert get(package)["Data"]["Versions"][0]["Installers"][0]["InstallerUrl"] == base + download
    selected, = get(package + "?Market=AQ")["Data"]["Versions"][0]["Installers"]
    alternate = source + installer_path + "?sha256=" + other_digest
    assert selected["InstallerUrl"] == base + alternate
    call(alternate, "HEAD")
    assert call(alternate) == other
    assert call(source + installer_path) == content
    call(source + installer_path + "?sha256=" + "f" * 64, expected=404)
    print("WinGet market selection, disambiguated installer and group Browse download passed", flush=True)

    # Use unique bytes so a reference in another repository cannot hide a lost blob.
    rename_id = "kkRepo.RenameTest"
    rename_api = "/repository/" + hosted + "/packageManifests/" + rename_id
    directory = "/repository/" + hosted + "/" + rename_id + "/1.2.3/"
    payloads = {"x64": uuid.uuid4().bytes, "arm64": uuid.uuid4().bytes}

    def renamed(left, right):
        items = [dict(version["Installers"][0], Architecture=arch, InstallerSha256=hashlib.sha256(data).hexdigest(),
                      InstallerUrl=f"https://example.org/{arch}/{file}.exe")
                 for (arch, data), file in zip(payloads.items(), (left, right))]
        return {"PackageIdentifier": rename_id, "Versions": [dict(version, Installers=items)]}

    publish(payloads["x64"], 204, document=renamed("one", "two"),
            extra=[("installer", "two.exe", payloads["arm64"])])
    for left, right in [("two", "three"), ("three", "two")]:
        call(rename_api, "PUT", renamed(left, right), 201)
        assert call(directory + left + ".exe") == payloads["x64"]
        assert call(directory + right + ".exe") == payloads["arm64"]
    call(directory + "one.exe", expected=404)

    # Two installer records can point to one file while retaining different origin URLs.
    shared = renamed("three", "three")
    items = shared["Versions"][0]["Installers"]
    items[1]["InstallerSha256"] = items[0]["InstallerSha256"]
    call(rename_api, "PUT", shared, 201)
    returned = get(rename_api)["Data"]
    returned["Versions"][0]["Installers"].reverse()
    call(rename_api, "PUT", returned, 201)
    saved = get(directory + "manifest.json")["Versions"][0]["Installers"]
    assert [i["InstallerUrl"] for i in saved] == [i["InstallerUrl"] for i in reversed(items)]
    assert call(directory + "three.exe") == payloads["x64"]
    call(rename_api, "DELETE", expected=204)
    print("WinGet installer moves, swaps and per-installer origin URLs passed", flush=True)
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
