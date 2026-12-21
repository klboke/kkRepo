#!/bin/sh
set -eu
cd "$(dirname "$0")"
export DB_ENGINE=postgresql LATENCY_LAB=1 PYTHONDONTWRITEBYTECODE=1
export COMPOSE_PROJECT_NAME="kkregion-bench-$$"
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
python3 -u measure.py
