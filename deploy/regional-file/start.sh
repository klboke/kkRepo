#!/bin/sh
set -eu
cd "$(dirname "$0")"
export PYTHONDONTWRITEBYTECODE=1
test -s ../../.local/regional.jar || { echo "Run build.sh first"; exit 1; }
./init.sh
./dc up -d --wait pg replica
python3 -u database.py
./dc up -d --wait primary
python3 -u lab.py
./dc up -d --wait --build origin origin-ssh regional worker
python3 -c 'from lab import regional, wait; wait(regional, "/v2/", (401,))'
echo "Blob Sync at http://127.0.0.1:39271/admin/#admin/system/blob-sync"
