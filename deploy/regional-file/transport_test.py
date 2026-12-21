"""Run inside the regional sidecar with disposable lab-only identities."""
from contextlib import closing
from http.client import HTTPConnection, HTTPSConnection
import hashlib
import secrets
import ssl
import uuid

from worker import tls

data = secrets.token_bytes(128)
sha = hashlib.sha256(data).hexdigest()
key = f"/default/repositories/lab/blobs/v2/{sha[:2]}/{sha[2:4]}/{sha}/{uuid.uuid4()}"


def origin(method, path, body=None, context=tls):
    with closing(HTTPSConnection("origin", 8443, timeout=5, context=context)) as conn:
        conn.request(method, path, body=body)
        with conn.getresponse() as response:
            return response.status, response.read()


with closing(HTTPConnection("127.0.0.1", 8999, timeout=3)) as worker:
    worker.request("GET", "/settings")
    assert worker.getresponse().status == 403
try:
    origin("GET", key, context=ssl.create_default_context(cafile="/keys/ca.pem"))
except ssl.SSLError:
    pass
else:
    raise AssertionError("origin accepted a client without a certificate")

assert origin("GET", "/unknown" + key)[0] == 400
assert origin("PUT", key.replace("/lab/", "/../"), data)[0] == 400
assert origin("PUT", key, b"x" * len(data))[0] == 422
assert origin("HEAD", key)[0] == 404
assert origin("PUT", key, data)[0] == 201
assert origin("PUT", key, data)[0] == 201
assert origin("PUT", key, data[::-1])[0] == 422
assert origin("GET", key) == (200, data)
assert origin("DELETE", key)[0] == 204
assert origin("HEAD", key)[0] == 404
print("mTLS, worker auth, store scope, digest rejection, idempotent retry and delete OK")
