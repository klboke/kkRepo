"""One-way replication for the replica's file stores. No deletion."""
import concurrent.futures
import fcntl
import hashlib
import hmac
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import os
from pathlib import Path
import re
import signal
import sqlite3
import ssl
import stat
import paramiko
import subprocess as sp
import sys
import threading
import time
import urllib.parse
from http.client import HTTPSConnection, HTTPException

ROOT = Path("/blobs")
STORES = tuple(os.getenv("FILE_STORES", "default").split(","))
if not all(re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9._-]*", name) for name in STORES):
    raise ValueError("invalid file store name")
store_names = ",".join("'" + name + "'" for name in STORES)
ALLOWED = re.compile(
    r"repositories/[a-zA-Z0-9._-]+/blobs/v2/[0-9a-f]{2}/[0-9a-f]{2}/([0-9a-f]{64})/[0-9a-f-]{36}"
)
QUERY = f"""SELECT json_build_array(b.id, b.object_key, b.size, b.sha256, s.name)
FROM asset_blob b JOIN blob_store s ON b.blob_store_id = s.id
WHERE s.type='file' AND s.name IN ({store_names})
AND s.attributes_json::jsonb->>'path'=CONCAT('/blobs/',s.name)
AND b.deleted_at IS NULL AND b.delete_claimed_at IS NULL """
SETTINGS = Path("/blobs/.replica-settings.json")
DEFAULTS = {"transport": "https", "interval": 0, "onDemand": True}
state_lock = threading.Lock()
changed = threading.Event()
state = {"running": False, "lastRun": None, "lastFailure": None}


def validate(values):
    if not isinstance(values, dict) or set(values) - DEFAULTS.keys():
        raise ValueError
    if values.get("transport", "https") not in ("https", "sftp"):
        raise ValueError
    interval = values.get("interval", 0)
    if type(interval) is not int or not 0 <= interval <= 86400:
        raise ValueError
    if type(values.get("onDemand", True)) is not bool:
        raise ValueError
    return values


def external_values():
    result = {}
    if mode := os.getenv("TRANSPORT"):
        result["transport"] = mode
    if seconds := os.getenv("INTERVAL"):
        result["interval"] = int(seconds)
    if enabled := os.getenv("ON_DEMAND"):
        result["onDemand"] = {"true": True, "false": False}[enabled.lower()]
    return validate(result)


external = external_values()
saved = validate(json.loads(SETTINGS.read_text())) if SETTINGS.exists() else {}


def settings():
    with state_lock:
        return dict(
            values=DEFAULTS | saved | external,
            stores=STORES,
            locked=sorted(external),
            configured=sorted(saved.keys() - external.keys()),
            **state,
        )


def update(values):
    validate(values)
    if values.keys() & external.keys():
        raise PermissionError
    with state_lock:
        pending = saved | values
        tmp = SETTINGS.with_suffix(".tmp")
        with tmp.open("w") as stream:
            json.dump(pending, stream)
            stream.flush()
            os.fsync(stream.fileno())
        os.replace(tmp, SETTINGS)
        saved.update(values)
        changed.set()


tls = ssl.create_default_context(cafile="/keys/ca.pem")
tls.load_cert_chain("/keys/worker.pem", "/keys/worker.key")
os.umask(0o077)
locks = [threading.Lock() for _ in range(256)]
pool = concurrent.futures.ThreadPoolExecutor(max_workers=4)


channels = threading.local()
stopping = threading.Event()


def rows(condition, **params):
    if os.environ.get("DB_ENGINE") == "mysql":
        import pymysql

        query = QUERY.replace("json_build_array", "JSON_ARRAY").replace(
            "s.attributes_json::jsonb->>'path'",
            "JSON_UNQUOTE(JSON_EXTRACT(s.attributes_json,'$.path'))",
        )
        query += re.sub(r":'([a-z]+)'", r"%(\1)s", condition)
        with pymysql.connect(
            host=os.environ["PGHOST"],
            user=os.environ["PGUSER"],
            password=os.environ["PGPASSWORD"],
            database=os.environ["PGDATABASE"],
            connect_timeout=4,
            read_timeout=8,
        ) as conn, conn.cursor() as cur:
            cur.execute(query, params)
            return [json.loads(row[0]) for row in cur.fetchall()]
    cmd = ["psql", "-XAtq", "-v", "ON_ERROR_STOP=1"]
    for k, v in params.items():
        cmd.extend(["-v", f"{k}={v}"])
    result = sp.check_output(cmd, input=QUERY + condition, timeout=8, text=True)
    return [json.loads(line) for line in result.splitlines()]


def download(mode, key, part, size):
    offset = part.stat().st_size if part.exists() else 0
    if mode == "sftp":
        if not hasattr(channels, "ssh"):
            client = paramiko.SSHClient()
            client.load_host_keys("/keys/known_hosts")
            client.connect(
                "origin-ssh",
                username="mirror",
                key_filename="/keys/id_mirror",
                allow_agent=False,
                look_for_keys=False,
                timeout=4,
                auth_timeout=4,
                banner_timeout=4,
            )
            channels.sftp = client.open_sftp()
            channels.sftp.get_channel().settimeout(10)
            channels.ssh = client
        try:
            with channels.sftp.open("/blobs/" + key, "rb") as src, part.open("ab") as out:
                src.seek(offset)
                src.prefetch(file_size=size, max_concurrent_requests=64)
                while data := src.read(min(512 * 1024, size - out.tell() + 1)):
                    if out.tell() + len(data) > size:
                        raise ValueError("unexpected SFTP length")
                    out.write(data)
        except Exception:
            channels.ssh.close()
            del channels.ssh
            raise
    elif mode == "https":
        headers = {"Range": f"bytes={offset}-"} if offset else {}
        if not hasattr(channels, "conn"):
            channels.conn = HTTPSConnection("origin", 8443, timeout=10, context=tls)
        conn = channels.conn
        try:
            conn.request("GET", "/" + key, headers=headers)
            with conn.getresponse() as response:
                if (
                    response.status != (206 if offset else 200)
                    or int(response.headers["Content-Length"]) != size - offset
                ):
                    raise ValueError("bad origin response")
                with part.open("ab") as out:
                    while data := response.read(1024 * 512):
                        out.write(data)
        except Exception:
            conn.close()
            raise
    else:
        raise ValueError("unsupported transport")
    return offset


def valid(path, size, digest):
    if not path.is_file() or path.stat().st_size != size:
        return False
    with path.open("rb") as f:
        return hashlib.file_digest(f, "sha256").hexdigest() == digest


def signature(path):
    try:
        info = path.lstat()
    except FileNotFoundError:
        return None
    if not stat.S_ISREG(info.st_mode):
        raise ValueError("expected regular file")
    return f"{info.st_dev}:{info.st_ino}:{info.st_size}:{info.st_mtime_ns}:{info.st_ctime_ns}"


def copy(row, mode, verified=None):
    _, key, size, digest, store = row
    match = ALLOWED.fullmatch(key)
    if (
        store not in STORES
        or not match
        or match[1] != digest
        or size < 0
        or ".." in Path(key).parts
        or "/./" in key
    ):
        raise ValueError("unsafe object key or inconsistent digest")
    relative = store + "/" + key
    path = ROOT / relative
    if path.resolve() != ROOT.resolve() / relative:
        raise ValueError("invalid root")
    current = signature(path)
    if current and current == verified:
        return "skipped", 0, current
    path.parent.mkdir(parents=True, exist_ok=True)
    part = path.with_suffix(".part")
    with locks[int(digest[:2], 16)], (ROOT / (".lock-" + digest[:2])).open("a") as lock:
        fcntl.flock(lock, fcntl.LOCK_EX)
        current = signature(path)
        if current and valid(path, size, digest) and signature(path) == current:
            return "present", 0, current
        if part.is_symlink():
            raise ValueError("invalid partial file")
        if part.exists() and part.stat().st_size >= size:
            part.unlink()
        try:
            offset = download(mode, relative, part, size)
        except (OSError, EOFError, HTTPException, paramiko.SSHException):
            offset = download(mode, relative, part, size)
        if not valid(part, size, digest):
            part.unlink(missing_ok=True)
            raise ValueError("digest mismatch")
        with part.open("rb") as f:
            os.fsync(f.fileno())
        os.replace(part, path)
        print(mode, "verified", digest[:12], size, "resumed", offset)
        return "copied", size - offset, signature(path)


def index_key(row):
    _, key, size, digest, store = row
    return (store, key, size, digest)


def sync(mode):
    # Revisit the catalog to catch late commits and missing files. Only a
    # verified file with identical metadata may skip the digest pass.
    last = 0
    copied = present = skipped = transferred = 0
    start = time.monotonic()
    index = None
    try:
        try:
            index = sqlite3.connect(ROOT / ".verified.sqlite", timeout=1)
            index.execute(
                """CREATE TABLE IF NOT EXISTS verified (
                store TEXT, path TEXT, size INTEGER, digest TEXT, signature TEXT,
                PRIMARY KEY (store, path)) WITHOUT ROWID"""
            )
        except sqlite3.Error:
            if index:
                index.close()
            index = None
            print("verification index unavailable, checking all digests")
        while not stopping.is_set() and (
            batch := rows("AND b.id > :'last' ORDER BY b.id LIMIT 256", last=last)
        ):
            cached = {}
            if index:
                try:
                    index.execute("BEGIN")
                    for row in batch:
                        hit = index.execute(
                            """SELECT signature FROM verified
                            WHERE store=? AND path=? AND size=? AND digest=?""",
                            index_key(row),
                        ).fetchone()
                        if hit:
                            cached[row[0]] = hit[0]
                    index.commit()
                except sqlite3.Error:
                    index.close()
                    index = None
                    cached.clear()
                    print("verification index read failed, checking all digests")
            updates = []
            results = pool.map(lambda row: copy(row, mode, cached.get(row[0])), batch)
            for row, (result, size, stamp) in zip(batch, results):
                copied += result == "copied"
                present += result == "present"
                skipped += result == "skipped"
                transferred += size
                if stamp and result != "skipped":
                    updates.append((*index_key(row), stamp))
            if index and updates:
                try:
                    with index:
                        index.executemany(
                            "INSERT OR REPLACE INTO verified VALUES (?,?,?,?,?)", updates
                        )
                except sqlite3.Error:
                    index.close()
                    index = None
                    print("verification index update failed, checking all digests")
            last = batch[-1][0]
    finally:
        if index:
            index.close()
    result = dict(
        mode=mode,
        copied=copied,
        present=present,
        skipped=skipped,
        bytes=transferred,
        elapsed=round(time.monotonic() - start, 3),
        completedAt=int(time.time()),
    )
    print(json.dumps(result))
    return result


class Fetch(BaseHTTPRequestHandler):
    def authorized(self, endpoint):
        return self.path == endpoint and hmac.compare_digest(
            self.headers.get("Authorization", ""), "Bearer " + os.environ["FETCH_TOKEN"]
        )

    def do_GET(self):
        if not self.authorized("/settings"):
            return self.send_error(403)
        content = json.dumps(settings()).encode()
        self.send_response(200)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(content)))
        self.end_headers()
        self.wfile.write(content)

    def do_PUT(self):
        if not self.authorized("/settings"):
            return self.send_error(403)
        try:
            n = int(self.headers.get("Content-Length", 0))
            if not 0 < n <= 1024:
                return self.send_error(400)
            update(json.loads(self.rfile.read(n)))
        except (ValueError, TypeError):
            return self.send_error(400)
        except PermissionError:
            return self.send_error(409)
        except OSError:
            return self.send_error(503)
        self.do_GET()

    def do_POST(self):
        if not self.authorized("/fetch"):
            return self.send_error(403)
        options = settings()["values"]
        if not options["onDemand"]:
            return self.send_error(503)
        try:
            n = int(self.headers.get("Content-Length", 0))
            if not 0 < n <= 1024:
                return self.send_error(400)
            params = urllib.parse.parse_qs(self.rfile.read(n).decode(), strict_parsing=True)
            key = params["key"][0]
            store = int(params["store"][0])
            if not ALLOWED.fullmatch(key):
                return self.send_error(400)
            batch = rows(
                "AND s.id = :'store' AND b.object_key = :'key' LIMIT 2", store=store, key=key
            )
            if len(batch) != 1:
                return self.send_error(404)
            pool.submit(copy, batch[0], options["transport"]).result(timeout=29)
        except Exception as error:
            print("fetch failed", type(error).__name__, str(error)[:100])
            return self.send_error(503)
        self.send_response(204)
        self.end_headers()


def schedule():
    while not stopping.is_set():
        changed.clear()
        options = settings()["values"]
        if not options["interval"]:
            changed.wait()
            continue
        with state_lock:
            state["running"] = True
        try:
            result = sync(options["transport"])
            with state_lock:
                state.update(lastRun=result, lastFailure=None)
        except Exception as error:
            with state_lock:
                state["lastFailure"] = type(error).__name__
            print("sync failed", type(error).__name__)
        finally:
            with state_lock:
                state["running"] = False
        changed.wait(options["interval"])


if __name__ == "__main__":
    if sys.argv[1] == "serve":
        signal.signal(signal.SIGTERM, lambda *_: (stopping.set(), changed.set()))
        with ThreadingHTTPServer(("0.0.0.0", 8999), Fetch) as server:
            server.timeout = 0.25
            thread = threading.Thread(target=schedule, daemon=True)
            thread.start()
            while not stopping.is_set():
                server.handle_request()
        thread.join(timeout=5)
        pool.shutdown(wait=True, cancel_futures=True)
    else:
        sync(sys.argv[1])
