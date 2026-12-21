"""Lab-only mTLS endpoint beside the primary. No catalog, credentials or public ports."""
import hashlib
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import os
import re
import shutil
import ssl
import tempfile

from objects import resolve

BLOCK = 512 * 1024


class Origin(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def reply(self, status, size=0, content_range=None):
        self.send_response(status)
        self.send_header("Content-Length", str(size))
        if content_range:
            self.send_header("Content-Range", content_range)
        self.end_headers()

    def handle_object(self):
        self.connection.settimeout(30)
        try:
            if not self.path.startswith("/") or self.headers.get("Transfer-Encoding"):
                return self.send_error(400)
            store, key = self.path[1:].split("/", 1)
            path, digest = resolve(store, key)
            if self.command == "PUT":
                return self.publish(path, digest)
            if self.command == "DELETE":
                path.unlink(missing_ok=True)
                return self.reply(204)
            with path.open("rb") as src:
                size = os.fstat(src.fileno()).st_size
                if header := self.headers.get("Range"):
                    m = re.fullmatch(r"bytes=([0-9]+)-", header)
                    if not m or (offset := int(m[1])) >= size:
                        return self.send_error(416)
                    src.seek(offset)
                    self.reply(206, size - offset, f"bytes {offset}-{size-1}/{size}")
                else:
                    self.reply(200, size)
                if self.command == "GET":
                    shutil.copyfileobj(src, self.wfile, BLOCK)
        except FileNotFoundError:
            self.send_error(404)
        except (ValueError, TypeError):
            self.send_error(400)
        except OSError:
            self.close_connection = True
            self.send_error(503)

    do_GET = do_HEAD = do_PUT = do_DELETE = handle_object

    def publish(self, path, digest):
        remaining = int(self.headers["Content-Length"])
        if remaining < 0:
            return self.send_error(400)
        path.parent.mkdir(parents=True, exist_ok=True)
        hasher = hashlib.sha256()
        with tempfile.NamedTemporaryFile(dir=path.parent) as tmp:
            while remaining:
                chunk = self.rfile.read(min(remaining, BLOCK))
                if not chunk:
                    return self.send_error(400)
                hasher.update(chunk)
                tmp.write(chunk)
                remaining -= len(chunk)
            if hasher.hexdigest() != digest:
                return self.send_error(422)
            tmp.flush()
            os.fsync(tmp.fileno())
            try:
                os.link(tmp.name, path)
            except FileExistsError:
                with path.open("rb") as existing:
                    if hashlib.file_digest(existing, "sha256").hexdigest() != digest:
                        return self.send_error(409)
            directory = os.open(path.parent, os.O_DIRECTORY)
            try:
                os.fsync(directory)
            finally:
                os.close(directory)
        self.reply(201)


if __name__ == "__main__":
    ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    ctx.load_cert_chain("/keys/origin.pem", "/keys/origin.key")
    ctx.load_verify_locations("/keys/ca.pem")
    ctx.verify_mode = ssl.CERT_REQUIRED
    os.setgroups([])
    os.setgid(1000)
    os.setuid(1000)
    with ThreadingHTTPServer(("0.0.0.0", 8443), Origin) as server:
        server.socket = ctx.wrap_socket(server.socket, server_side=True)
        server.serve_forever()
