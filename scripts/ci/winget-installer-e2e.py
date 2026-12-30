#!/usr/bin/env python3
"""Verify an opt-in Raw mirror with a local HTTPS fixture on two disposable kkRepo replicas."""
import argparse
import hashlib
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import os
from pathlib import Path
import runpy
import ssl
from threading import Thread
import uuid

import requests

manifest = runpy.run_path(str(Path(__file__).with_name("winget-rest-e2e.py")))["manifest"]
CONTENT = b"kkRepo installer fixture, not executable\n" * 8192


class Installer(BaseHTTPRequestHandler):
    def do_GET(self):
        if self.path != self.server.path:
            return self.send_error(404)
        self.server.downloads += 1
        self.send_response(200)
        self.send_header("Content-Type", "application/octet-stream")
        self.send_header("Content-Length", str(len(CONTENT)))
        self.end_headers()
        self.wfile.write(CONTENT)


def verify(args, server):
    first, second = [url.rstrip("/") for url in args.urls]
    suffix = uuid.uuid4().hex[:16]
    name = "Mirror.P" + suffix
    file = f"fixture-{suffix}.msi"
    server.path = "/downloads/" + file
    server.downloads = 0
    digest = hashlib.sha256(CONTENT).hexdigest()
    upstream = f"https://127.0.0.1:{server.server_port}" + server.path
    data = manifest(name)
    data["Versions"][0]["Installers"][0].update(InstallerUrl=upstream, InstallerSha256=digest)
    collection = f"/repository/{args.hosted}/packageManifests"
    path = collection + "/" + name
    download = f"/repository/{args.raw}/" + file
    auth = (os.getenv("KKREPO_USER", "admin"), os.environ["KKREPO_PASSWORD"])
    response = requests.post(first + collection, json=data, auth=auth, timeout=30)
    assert response.status_code == 201, response.status_code
    try:
        for host in (first, second):
            r = requests.get(host + path, timeout=30)
            r.raise_for_status()
            installer = r.json()["Data"]["Versions"][0]["Installers"][0]
            assert installer["InstallerUrl"] == args.external.rstrip("/") + download
            assert installer["InstallerSha256"] == digest
            # Pin the public path to each replica in turn, without the publisher's credentials.
            r = requests.get(host + download, timeout=30, allow_redirects=False)
            assert r.status_code == 200 and hashlib.sha256(r.content).hexdigest() == digest
            assert server.downloads == 1, server.downloads
        print(f"Two replicas, one HTTPS download, {len(CONTENT)} bytes, SHA-256 {digest}")
    finally:
        requests.delete(first + path, auth=auth, timeout=30).raise_for_status()


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("urls", nargs=2)
    for option in ("hosted", "raw", "external", "cert", "key"):
        parser.add_argument("--" + option, required=True)
    parser.add_argument("--port", type=int, required=True)
    args = parser.parse_args()
    context = ssl.create_default_context(ssl.Purpose.CLIENT_AUTH)
    context.minimum_version = ssl.TLSVersion.TLSv1_2
    context.load_cert_chain(args.cert, args.key)
    with ThreadingHTTPServer(("127.0.0.1", args.port), Installer) as server:
        server.socket = context.wrap_socket(server.socket, server_side=True)
        Thread(target=server.serve_forever, daemon=True).start()
        try:
            verify(args, server)
        finally:
            server.shutdown()
