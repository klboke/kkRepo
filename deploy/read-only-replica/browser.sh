#!/bin/sh
set -eu
cd "$(dirname "$0")/../.."
unset INTERVAL TRANSPORT ON_DEMAND
node deploy/read-only-replica/browser.cjs
trap 'deploy/read-only-replica/dc up -d --wait --force-recreate --no-deps worker' EXIT
env TRANSPORT=sftp INTERVAL=0 ON_DEMAND=true deploy/read-only-replica/dc up -d --wait --force-recreate --no-deps worker
node deploy/read-only-replica/browser.cjs locked
deploy/read-only-replica/dc stop -t 5 worker
node deploy/read-only-replica/browser.cjs offline
