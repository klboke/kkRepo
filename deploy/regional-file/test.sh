#!/bin/sh
set -eu
cd "$(dirname "$0")"
export PYTHONDONTWRITEBYTECODE=1
unset INTERVAL TRANSPORT SYNC_CONCURRENCY SYNC_BATCH_SIZE SYNC_BANDWIDTH_MIB SYNC_VERIFY_ALL LATENCY_LAB
if [ -z "${MVN:-}" ] && [ -x ../../.local/client-mvn ]; then
  export MVN="$PWD/../../.local/client-mvn"
fi
case "${DB_ENGINE:-postgresql}" in
  postgresql|mysql) ;;
  *) exit 2 ;;
esac
export COMPOSE_PROJECT_NAME="kkregion-test-${DB_ENGINE:-postgresql}-$$"
export REGIONAL_CACHE="$COMPOSE_PROJECT_NAME"
mkdir -p ../../.local
mkdir "../../.local/$REGIONAL_CACHE"
cleanup() {
  ./dc down -v -t 5 --remove-orphans
  rm -rf "../../.local/$REGIONAL_CACHE"
}
trap cleanup EXIT
./start.sh
python3 -u image.py
python3 -u chunks.py
python3 -u conflict.py
python3 -u coverage_matrix.py
python3 -u clients.py
./dc exec -T worker python3 - <transport_test.py
python3 -u verify.py
python3 -u settings.py
./browser.sh
python3 -u recover.py
echo "Passed $COMPOSE_PROJECT_NAME"
