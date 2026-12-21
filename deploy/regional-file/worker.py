"""Regional cache and synchronous write-through to the authoritative file store."""
from contextlib import closing, contextmanager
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

from objects import ROOT, STORES, resolve

store_names = ",".join("'" + name + "'" for name in STORES)
QUERY = f"""SELECT json_build_array(b.id, b.object_key, b.size, b.sha256, s.name)
FROM asset_blob b JOIN blob_store s ON b.blob_store_id = s.id
WHERE s.type='file' AND s.name IN ({store_names})
AND s.attributes_json::jsonb->>'path'=CONCAT('/blobs/',s.name)
AND b.deleted_at IS NULL AND b.delete_claimed_at IS NULL """
SETTINGS = Path("/blobs/.regional-settings.json")
DEFAULTS = {
    "transport": "https",
    "interval": 0,
    "concurrency": 4,
    "batchSize": 256,
    "bandwidth": 0,
    "verifyAll": False,
}
LIMITS = {
    "interval": (0, 86400),
    "concurrency": (1, 16),
    "batchSize": (1, 4096),
    "bandwidth": (0, 10240),
}
ENV = {
    "transport": "TRANSPORT",
    "interval": "INTERVAL",
    "concurrency": "SYNC_CONCURRENCY",
    "batchSize": "SYNC_BATCH_SIZE",
    "bandwidth": "SYNC_BANDWIDTH_MIB",
    "verifyAll": "SYNC_VERIFY_ALL",
}
state_lock = threading.Lock()
changed = threading.Event()
state = {
    "running": False,
    "lastRun": None,
    "lastFailure": None,
    "currentRun": None,
    "nextRun": None,
}


def validate(values):
    if not isinstance(values, dict) or set(values) - DEFAULTS.keys():
        raise ValueError
    if values.get("transport", "https") not in ("https", "sftp"):
        raise ValueError
    for name, (low, high) in LIMITS.items():
        if name in values and (type(values[name]) is not int or not low <= values[name] <= high):
            raise ValueError
    if type(values.get("verifyAll", False)) is not bool:
        raise ValueError
    return values


def external_values():
    result = {}
    for key, name in ENV.items():
        if value := os.getenv(name):
            if key == "verifyAll":
                value = json.loads(value.lower())
            result[key] = int(value) if key in LIMITS else value
    return validate(result)


external = external_values()
saved = validate(json.loads(SETTINGS.read_text())) if SETTINGS.exists() else {}


def options():
    return DEFAULTS | saved | external


def settings():
    with state_lock:
        return dict(
            values=options(),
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
        previous = options()["interval"]
        saved.update(values)
        wait = options()["interval"]
        if wait != previous and not state["running"]:
            state["nextRun"] = int(time.time()) if wait else None
            changed.set()


tls = ssl.create_default_context(cafile="/keys/ca.pem")
tls.load_cert_chain("/keys/worker.pem", "/keys/worker.key")
os.umask(0o077)
locks = [threading.Lock() for _ in range(256)]
pool = concurrent.futures.ThreadPoolExecutor(max_workers=LIMITS["concurrency"][1])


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


class Bandwidth:
    """Pace a single sync across all of its background transfers."""

    def __init__(self, mib):
        self.rate = mib * 1024 * 1024
        self.lock = threading.Lock()
        self.until = 0

    def pace(self, size):
        with self.lock:
            self.until = max(time.monotonic(), self.until) + size / self.rate
            delay = self.until - time.monotonic()
        if stopping.wait(delay):
            raise InterruptedError


def download(mode, key, part, size, limit=None):
    block = 64 * 1024 if limit else 512 * 1024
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
                if not limit:
                    src.prefetch(file_size=size, max_concurrent_requests=64)
                while data := src.read(min(block, size - out.tell() + 1)):
                    if out.tell() + len(data) > size:
                        raise ValueError("unexpected SFTP length")
                    if limit:
                        limit.pace(len(data))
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
                    while data := response.read(block):
                        if limit:
                            limit.pace(len(data))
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


@contextmanager
def exclusive(digest):
    with locks[int(digest[:2], 16)], (ROOT / (".lock-" + digest[:2])).open("a") as lock:
        fcntl.flock(lock, fcntl.LOCK_EX)
        yield


def copy(row, mode, verified=None, limit=None):
    _, key, size, digest, store = row
    path, expected = resolve(store, key)
    if digest != expected or size < 0:
        raise ValueError("invalid digest or length")
    relative = store + "/" + key
    current = signature(path)
    if current and current == verified:
        return "skipped", 0, current
    path.parent.mkdir(parents=True, exist_ok=True)
    part = path.with_suffix(".part")
    with exclusive(digest):
        current = signature(path)
        if current and valid(path, size, digest) and signature(path) == current:
            return "present", 0, current
        if part.is_symlink():
            raise ValueError("invalid partial file")
        if part.exists() and part.stat().st_size >= size:
            part.unlink()
        try:
            offset = download(mode, relative, part, size, limit)
        except (OSError, EOFError, HTTPException, paramiko.SSHException):
            offset = download(mode, relative, part, size, limit)
        complete = valid(part, size, digest)
        if offset and not complete:
            part.unlink(missing_ok=True)
            offset = download(mode, relative, part, size, limit)
            complete = valid(part, size, digest)
        if not complete:
            part.unlink(missing_ok=True)
            raise ValueError("digest mismatch")
        with part.open("rb") as f:
            os.fsync(f.fileno())
        os.replace(part, path)
        directory = os.open(path.parent, os.O_DIRECTORY)
        try:
            os.fsync(directory)
        finally:
            os.close(directory)
        print(mode, "verified", digest[:12], size, "resumed", offset)
        return "copied", size - offset, signature(path)


def index_key(row):
    _, key, size, digest, store = row
    return (store, key, size, digest)


def sync(mode, config=None):
    config = config or options()
    limit = Bandwidth(config["bandwidth"]) if config["bandwidth"] else None
    # Revisit the catalog to catch late commits and missing files. Only a
    # verified file with identical metadata may skip the digest pass.
    last = 0
    copied = present = skipped = transferred = 0
    start = time.monotonic()
    index = None
    try:
        try:
            index = sqlite3.connect(ROOT / ".verified.sqlite", timeout=1)
            index.execute(CREATE_INDEX)
        except sqlite3.Error:
            if index:
                index.close()
            index = None
            print("verification index unavailable, checking all digests")
        while not stopping.is_set() and (
            batch := rows(
                "AND b.id > :'last' ORDER BY b.id LIMIT " + str(config["batchSize"]), last=last
            )
        ):
            cached = {}
            if index and not config["verifyAll"]:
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

            def transfer(row):
                return copy(row, mode, cached.get(row[0]), limit)

            # Keep the executor and authenticated connections across runs. Drain
            # every submitted task before reporting failure or starting a new run.
            width = config["concurrency"]
            for i in range(0, len(batch), width):
                if stopping.is_set():
                    raise InterruptedError
                chunk = batch[i : i + width]
                tasks = [pool.submit(transfer, row) for row in chunk]
                concurrent.futures.wait(tasks)
                for row, task in zip(chunk, tasks):
                    result, size, stamp = task.result()
                    copied += result == "copied"
                    present += result == "present"
                    skipped += result == "skipped"
                    transferred += size
                    if stamp and result != "skipped":
                        updates.append((*index_key(row), stamp))
                with state_lock:
                    if state["running"]:
                        state["currentRun"] = dict(
                            state["currentRun"],
                            copied=copied,
                            present=present,
                            skipped=skipped,
                            bytes=transferred,
                            elapsed=round(time.monotonic() - start, 3),
                        )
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
    if stopping.is_set():
        raise InterruptedError("sync stopped before end of catalog")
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


def remote(op, relative, path=None):
    with closing(HTTPSConnection("origin", 8443, timeout=30, context=tls)) as conn:
        if path is not None:
            with path.open("rb") as src:
                conn.request(
                    op,
                    "/" + relative,
                    body=src,
                    headers={"Content-Length": str(os.fstat(src.fileno()).st_size)},
                )
        else:
            conn.request(op, "/" + relative)
        with conn.getresponse() as response:
            if response.status == 404 and op == "HEAD":
                return None
            if response.status != {"HEAD": 200, "PUT": 201, "DELETE": 204}[op]:
                raise IOError(f"origin {op} failed ({response.status})")
            return int(response.headers["Content-Length"])


CREATE_INDEX = """CREATE TABLE IF NOT EXISTS verified (
    store TEXT, path TEXT, size INTEGER, digest TEXT, signature TEXT,
    PRIMARY KEY (store, path)) WITHOUT ROWID"""


def verified_hit(path, store, key, digest):
    stamp = signature(path)
    if not stamp:
        return None
    size = path.stat().st_size
    try:
        with closing(sqlite3.connect(ROOT / ".verified.sqlite", timeout=0.1)) as db:
            db.execute(CREATE_INDEX)
            if db.execute(
                "SELECT 1 FROM verified WHERE store=? AND path=? AND size=? AND digest=? AND signature=?",
                (store, key, size, digest, stamp),
            ).fetchone():
                return size
            if valid(path, size, digest) and signature(path) == stamp:
                with db:
                    db.execute(
                        "INSERT OR REPLACE INTO verified VALUES (?,?,?,?,?)",
                        (store, key, size, digest, stamp),
                    )
                return size
    except sqlite3.Error:
        if valid(path, size, digest) and signature(path) == stamp:
            return size
    return None


def execute(op, store, key, size, mode):
    path, digest = resolve(store, key)
    relative = store + "/" + key
    if op in ("publish", "delete"):
        with exclusive(digest):
            if op == "delete":
                remote("DELETE", relative)
                path.unlink(missing_ok=True)
                return 0
            if path.stat().st_size != size:
                raise ValueError("unexpected staged length")
            remote("PUT", relative, path)
            return size
    hit = verified_hit(path, store, key, digest)
    if hit is not None:
        return hit
    length = remote("HEAD", relative)
    if op == "stat":
        return length
    if length is None:
        raise IOError("origin object missing")
    if size >= 0 and length != size:
        raise IOError("origin and reference size mismatch")
    copy((None, key, length, digest, store), mode)
    return length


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
        if self.authorized("/settings"):
            with state_lock:
                if state["running"] or stopping.is_set():
                    return self.send_error(409)
                begin()
                changed.set()
            return self.do_GET()
        self.connection.settimeout(5)
        if not hmac.compare_digest(
            self.headers.get("Authorization", ""), "Bearer " + os.environ["FETCH_TOKEN"]
        ):
            return self.send_error(403)
        if self.path not in ("/publish", "/delete", "/fetch", "/stat"):
            return self.send_error(404)
        try:
            n = int(self.headers.get("Content-Length", 0))
            if not 0 < n <= 2048:
                return self.send_error(400)
            params = urllib.parse.parse_qs(self.rfile.read(n).decode(), strict_parsing=True)
            result = execute(
                self.path[1:],
                params["store"][0],
                params["key"][0],
                int(params["size"][0]),
                settings()["values"]["transport"],
            )
            if result is None:
                return self.send_error(404)
        except Exception as error:
            print("worker failed", type(error).__name__, str(error)[:100])
            return self.send_error(503)
        self.send_response(204)
        self.send_header("X-Object-Size", str(result))
        self.end_headers()


def begin():
    config = options()
    state.update(
        running=True,
        nextRun=None,
        currentRun=dict(
            startedAt=int(time.time()),
            mode=config["transport"],
            copied=0,
            present=0,
            skipped=0,
            bytes=0,
            elapsed=0,
            config=config,
        ),
    )


def schedule():
    with state_lock:
        if options()["interval"] and not state["running"]:
            state["nextRun"] = int(time.time())
    while not stopping.is_set():
        with state_lock:
            changed.clear()
            due = state["nextRun"]
            if not state["running"] and due is not None and due <= time.time():
                begin()
            config = state["currentRun"]["config"] if state["running"] else None
        if not config:
            changed.wait(None if due is None else max(0, due - time.time()))
            continue
        try:
            result = sync(config["transport"], config)
            with state_lock:
                state.update(lastRun=result, lastFailure=None)
        except Exception as error:
            with state_lock:
                state["lastFailure"] = type(error).__name__
            print("sync failed", type(error).__name__)
        finally:
            with state_lock:
                wait = options()["interval"]
                state.update(
                    running=False, currentRun=None, nextRun=time.time() + wait if wait else None
                )


if __name__ == "__main__":
    if sys.argv[1] == "serve":
        signal.signal(signal.SIGTERM, lambda *_: (stopping.set(), changed.set()))
        with ThreadingHTTPServer(("127.0.0.1", 8999), Fetch) as server:
            server.timeout = 0.25
            threading.Thread(target=schedule, daemon=True).start()
            while not stopping.is_set():
                server.handle_request()
        pool.shutdown(wait=True, cancel_futures=True)
    else:
        sync(sys.argv[1])
