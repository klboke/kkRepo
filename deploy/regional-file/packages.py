"""Publish native archives through the primary and compare regional bytes."""
import hashlib
import io
import json
import secrets
import struct
import tarfile
import time
from urllib.parse import urlsplit
import zipfile

from database import catchup
from proxy import populate
from lab import req, primary, regional, tar, basic


def binary(data):
    return json.dumps(data).encode()


def packed(items, fmt="gz"):
    data = io.BytesIO()
    if fmt == "zip":
        with zipfile.ZipFile(data, "w") as archive:
            for n, b in items.items():
                archive.writestr(n, b)
    else:
        with tarfile.open(fileobj=data, mode="w:" + fmt) as archive:
            for n, b in items.items():
                info = tarfile.TarInfo(n)
                info.size = len(b)
                archive.addfile(info, io.BytesIO(b))
    return data.getvalue()


def multipart(name, filename, data, fields=None, ctype="application/octet-stream"):
    boundary = secrets.token_hex(16)
    buf = bytearray()
    for k, v in (fields or {}).items():
        buf.extend(
            f'--{boundary}\r\nContent-Disposition: form-data; name="{k}"\r\n\r\n{v}\r\n'.encode()
        )
    buf.extend(
        f'--{boundary}\r\nContent-Disposition: form-data; name="{name}"; filename="{filename}"\r\nContent-Type: {ctype}\r\n\r\n'.encode()
    )
    buf.extend(data)
    buf.extend(f"\r\n--{boundary}--\r\n".encode())
    return bytes(buf), {"Content-Type": "multipart/form-data; boundary=" + boundary}


def run():
    packages = {}
    verified = set()
    name = "lab" + secrets.token_hex(3)

    def push(fmt, path, body, read=None, expected=None, headers=None, auth=basic, method="PUT"):
        url = path if path.startswith("/") else "/repository/" + fmt + "/" + path
        req(primary, url, method, body, auth=auth, headers=headers, ok=(200, 201, 202, 204))
        packages[fmt] = (read or path, expected or body)

    def component(fmt, filename, data, read, fields=None):
        body, headers = multipart(fmt + ".asset", filename, data, fields)
        push(
            fmt,
            "/service/rest/v1/components?repository=" + fmt,
            body,
            read,
            data,
            headers,
            method="POST",
        )

    cargo = tar(
        name + "-1.0.0/Cargo.toml", f'[package]\nname = "{name}"\nversion = "1.0.0"\n'.encode()
    )
    meta = binary(dict(name=name, vers="1.0.0", deps=[], features={}, description="lab"))
    push(
        "cargo",
        "api/v1/crates/new",
        b"".join(struct.pack("<I", len(b)) + b for b in (meta, cargo)),
        f"api/v1/crates/{name}/1.0.0/download",
        cargo,
    )
    component(
        "pub",
        name + "-1.0.0.tar.gz",
        tar("pubspec.yaml", f"name: {name}\nversion: 1.0.0\n".encode()),
        f"api/archives/{name}-1.0.0.tar.gz",
    )
    component(
        "composer",
        name + ".zip",
        packed({"composer.json": binary(dict(name="team/" + name, version="1.0.0"))}, "zip"),
        f"team/{name}/1.0.0/team-{name}-1.0.0.zip",
        {"composer.name": "team/" + name, "composer.version": "1.0.0"},
    )
    push(
        "terraform",
        f"v1/modules/team/{name}/aws/1.0.0/fixture.zip",
        packed({"main.tf": b'output "example" { value = "lab" }'}, "zip"),
        headers={"Content-Type": "application/zip"},
    )
    index = dict(
        name=name, version="1.0.0", build="py312_0", build_number=0, subdir="linux-64", depends=[]
    )
    push(
        "conda",
        f"linux-64/{name}-1.0.0-py312_0.tar.bz2",
        packed({"info/index.json": binary(index)}, "bz2"),
    )
    swift = packed(
        {
            name
            + "/Package.swift": b"// swift-tools-version: 5.7\nimport PackageDescription\n"
            + f'let package = Package(name: "{name}")'.encode()
        },
        "zip",
    )
    body, headers = multipart("source-archive", name + ".zip", swift, ctype="application/zip")
    headers["Accept"] = "application/vnd.swift.registry.v1+json"
    push("swift", "team/" + name + "/1.0.0", body, "team/" + name + "/1.0.0.zip", swift, headers)
    files = binary(dict(files=[], format=1))
    manifest = dict(
        collection_info=dict(
            namespace="team",
            name=name,
            version="1.0.0",
            authors=["Lab"],
            description="fixture",
            license=["Apache-2.0"],
            tags=["lab"],
            dependencies={},
        ),
        file_manifest_file=dict(
            name="FILES.json",
            ftype="file",
            chksum_type="sha256",
            chksum_sha256=hashlib.sha256(files).hexdigest(),
        ),
        format=1,
    )
    data = packed({"MANIFEST.json": binary(manifest), "FILES.json": files})
    filename = f"team-{name}-1.0.0.tar.gz"
    body, headers = multipart("file", filename, data, {"sha256": hashlib.sha256(data).hexdigest()})
    push(
        "ansiblegalaxy",
        "api/v3/artifacts/collections/",
        body,
        "api/v3/plugin/ansible/content/published/collections/artifacts/" + filename,
        data,
        headers,
        method="POST",
    )
    auth = "Bearer " + req(primary, "/repository/conan/v2/users/authenticate")[2].decode()
    recipe = b"# test"
    manifest = f"conanfile.py: {hashlib.md5(recipe).hexdigest()}\n".encode()
    revision = hashlib.md5(manifest).hexdigest()
    root = f"v2/conans/{name}/1.0/team/dev/revisions/{revision}/files/"
    exp = tar("conanfile.py", recipe)
    for filename, data in [("conan_export.tgz", exp), ("conanmanifest.txt", b"0\n" + manifest)]:
        push(
            "conan",
            root + filename,
            data,
            root + "conan_export.tgz",
            exp,
            headers={"X-Checksum-Sha1": hashlib.sha1(data).hexdigest()},
            auth=auth,
        )
    data = tar("file", b"x")
    apk = (
        tar(
            ".PKGINFO",
            f"pkgname = {name}\npkgver = 1.0.0-r0\npkgdesc = test\nsize = 1\narch = noarch\nlicense = MIT\nurl = https://example.org\nbuilddate = 1786665600\norigin = {name}\ndatahash = {hashlib.sha256(data).hexdigest()}\n".encode(),
        )
        + data
    )
    push(
        "alpine",
        f"v3.23/main/x86_64/{name}-1.0.0-r0.apk",
        apk,
        headers={"Content-Type": "application/vnd.alpine.apk"},
    )
    for _ in range(60):
        if (
            req(
                primary, "/repository/ansiblegalaxy/" + packages["ansiblegalaxy"][0], ok=(200, 404)
            )[0]
            == 200
        ):
            break
        time.sleep(0.25)
    rname = name.capitalize()
    rdata = tar(
        rname + "/DESCRIPTION",
        f"Package: {rname}\nVersion: 1.0.0\nTitle: Example Package\nDescription: Example\nLicense: MIT\nAuthor: A\nMaintainer: M\n".encode(),
    )
    push("r", "src/contrib/" + rname + "_1.0.0.tar.gz", rdata)
    ohpm = packed(
        {
            "package/oh-package.json5": binary(
                dict(
                    name=name,
                    version="1.0.0",
                    description="Lab",
                    license="MIT",
                    main="Index.ets",
                    author=dict(name="lab"),
                    dependencies={},
                )
            ),
            "package/Index.ets": b"export const value = 42;",
        }
    )
    component("ohpm", name + ".har", ohpm, name)
    key = json.loads(
        req(
            primary,
            "/internal/security/api-keys",
            "POST",
            dict(
                domain="GenericToken",
                ownerSource="Local",
                ownerUserId="admin",
                displayName="lab-" + name,
                status="ACTIVE",
                scopes=[],
            ),
        )[2]
    )
    try:
        # These groups publish an index and bind its members on the primary.
        req(primary, "/repository/alpine-group/" + packages["alpine"][0])
        req(primary, "/repository/r-group/src/contrib/PACKAGES.gz")
        populate(name)
        for fmt, (path, expected) in packages.items():
            for suffix in ("", "-group", "-proxy"):
                url = "/repository/" + fmt + suffix + "/" + path
                if fmt == "ohpm":
                    meta = json.loads(req(regional, url, auth=key["token"])[2])
                    location = urlsplit(meta["versions"]["1.0.0"]["dist"]["tarball"])
                    url = location.path + ("?" + location.query if location.query else "")
                    assert url.startswith("/repository/" + fmt + suffix + "/")
                credential = key["token"] if fmt == "ohpm" else basic
                assert req(regional, url, auth=credential)[2] == expected, fmt + suffix
                verified.add(fmt + (suffix or "-hosted"))
                if suffix == "-proxy":
                    req(
                        regional, url, "HEAD", auth=credential, ok=(404 if fmt == "conan" else 200,)
                    )
                    continue
                # Some stock handlers implement GET only, compare the exact HEAD status.
                status = req(primary, url, "HEAD", auth=credential, ok=(200, 404, 405))[0]
                req(regional, url, "HEAD", auth=credential, ok=(status,))
            print(fmt, "hosted + group + proxy match")
        digest = req(primary, "/v2/docker/lab/demo/manifests/1.0", "HEAD")[1][
            "Docker-Content-Digest"
        ]
        for fmt, url, source in (
            ("helm", f"/repository/helm-proxy/{name}-1.0.0.tgz", "/repository/helm/demo-1.0.0.tgz"),
            (
                "docker",
                "/v2/docker-proxy/lab/demo/manifests/" + digest,
                "/v2/docker/lab/demo/manifests/" + digest,
            ),
        ):
            assert req(regional, url)[2] == req(primary, source)[2], fmt
            req(regional, url, "HEAD")
            verified.add(fmt + "-proxy")
    finally:
        req(
            primary,
            "/internal/security/api-keys/" + str(key["apiKey"]["id"]),
            "DELETE",
            ok=(200, 204),
        )
    return verified


if __name__ == "__main__":
    run()
