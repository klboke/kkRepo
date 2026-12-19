#!/bin/sh
set -eu
cd "$(dirname "$0")/../.."
export PYTHONPATH=deploy/read-only-replica PYTHONDONTWRITEBYTECODE=1
restore() {
  deploy/read-only-replica/dc up -d --force-recreate --no-deps primary
  python3 -c 'from lab import wait,primary; wait(primary,"/internal/security/session",(200,401))'
}
trap restore EXIT
deploy/read-only-replica/dc -f - up -d --force-recreate --no-deps primary <<'YAML'
services:
  primary:
    volumes: ["../../.local/reader.jar:/app.jar:ro"]
YAML
python3 - <<'PY'
import os, json
from database import catchup, check_writes, check_replica
from lab import primary, reader, req, wait
from verify import publish
wait(primary, "/internal/security/session", (200, 401))
info = json.loads(req(primary, "/internal/replication")[2])
assert not info["readOnly"] and not info["editable"] and not info["configured"]
assert b"replication.js" in req(primary, "/admin/replication")[2]
req(primary,"/internal/replication","PUT",{"interval":42},
    headers={"X-KkRepo-Settings":"replication"},ok=(409,))
data = os.urandom(32000)
url = publish(data)
catchup()
assert req(reader, url)[2] == data
check_replica()
check_writes()
print("Patched primary, default RW, replica-only controls disabled, publication OK")
PY
