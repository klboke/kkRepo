#!/bin/sh
set -eu
cd "$(dirname "$0")/../.."
PYTHONPATH=deploy/read-only-replica python3 -B - <<'PY'
from verify import publish, catchup, sql
import os
for count, size in ([(256,65536), (16,67108864)] if os.getenv("LARGE")=="1" else [(32, 65536), (8, 8388608)]):
    have = int(sql('pg', f'select count(*) from asset_blob where size={size} and deleted_at is null'))
    for i in range(have,count):
        publish(os.urandom(size))
catchup()
PY
deploy/read-only-replica/dc exec -T -e LARGE="${LARGE:-0}" worker python3 /benchmark.py >.local/logs/bench
grep '^{' .local/logs/bench
