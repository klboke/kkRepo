#!/bin/sh
set -eu
cd "$(dirname "$0")/../.."
unset INTERVAL TRANSPORT ON_DEMAND
export PYTHONDONTWRITEBYTECODE=1
deploy/read-only-replica/build.sh
deploy/read-only-replica/dc build worker origin-ssh >.local/logs/images 2>&1
deploy/read-only-replica/dc up -d --wait pg replica
python3 deploy/read-only-replica/database.py
deploy/read-only-replica/dc up -d --wait primary
deploy/read-only-replica/dc up -d --force-recreate --no-deps origin origin-ssh
python3 deploy/read-only-replica/lab.py
deploy/read-only-replica/dc up -d --wait --force-recreate --no-deps worker reader
deploy/read-only-replica/dc exec -T worker python3 - < deploy/read-only-replica/worker_test.py
deploy/read-only-replica/image.sh
python3 -u deploy/read-only-replica/verify.py
python3 -u deploy/read-only-replica/incremental.py
python3 -u deploy/read-only-replica/coverage_matrix.py
python3 -u deploy/read-only-replica/settings.py
