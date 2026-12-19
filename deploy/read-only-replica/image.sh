#!/bin/sh
set -eu
cd "$(dirname "$0")/../.."
umask 077
mkdir -p .local/docker-payload .local/docker
PYTHONPATH=deploy/read-only-replica python3 -B - <<'PY'
from lab import basic, json, Path
auths = {'127.0.0.1:' + port: {'auth': basic.split()[1]} for port in ['39170', '39171']}
Path('.local/docker/config.json').write_text(json.dumps({'auths': auths}))
PY
image=127.0.0.1:39170/docker/lab/demo:1.0
openssl rand -hex 32 >.local/docker-payload/message
tar -cf - -C .local/docker-payload message |docker --config .local/docker import - "$image"
docker --config .local/docker push "$image"
