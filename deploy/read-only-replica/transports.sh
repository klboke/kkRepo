#!/bin/sh
set -eu
cd "$(dirname "$0")/../.."
deploy/read-only-replica/dc exec -T worker python3 - <<'PY'
from http.client import HTTPSConnection
import ssl
import paramiko
import uuid

conn = HTTPSConnection("origin", 8443, context=ssl.create_default_context(cafile="/keys/ca.pem"), timeout=5)
conn.request("GET", "/default/repositories/")
assert conn.getresponse().status in (400, 403)
conn.close()
print("HTTPS without client certificate rejected")

with paramiko.SSHClient() as ssh:
    ssh.load_host_keys("/keys/known_hosts")
    ssh.connect("origin-ssh", username="mirror", key_filename="/keys/id_mirror",
                look_for_keys=False, allow_agent=False, timeout=5)
    with ssh.open_sftp() as sftp:
        assert "repositories" in sftp.listdir("/blobs/default")
        try:
            sftp.open("/blobs/default/" + uuid.uuid4().hex, "wb").close()
        except PermissionError:
            print("SFTP read allowed, write denied")
        else:
            raise AssertionError("writable origin")
PY
reset_worker() {
  deploy/read-only-replica/dc up -d --wait --force-recreate --no-deps worker
}
trap reset_worker EXIT
for mode in https sftp; do
  for interval in 0 2; do
    TRANSPORT=$mode INTERVAL=$interval deploy/read-only-replica/dc up -d --wait --force-recreate --no-deps worker
    PYTHONPATH=deploy/read-only-replica python3 -B - "$mode" "$interval" <<'PY'
import os, sys, time
from verify import publish, catchup, lookup, req, reader, dc
mode, interval = sys.argv[1:]
data = os.urandom(65537)
start = time.monotonic()
url = publish(data)
catchup()
file = lookup(data)
if interval != "0":
    while not file.exists() and time.monotonic() - start < 30:
        time.sleep(0.1)
    assert file.read_bytes() == data, "background copy failed"
else:
    assert not file.exists()
    assert req(reader, url)[2] == data
assert file.read_bytes() == data
assert req(reader, url)[2] == data
assert mode + " verified" in dc("logs", "worker")
print(mode, "on demand" if interval == "0" else "background", "OK")
PY
  done
done
