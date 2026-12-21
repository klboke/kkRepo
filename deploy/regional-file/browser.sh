#!/bin/sh
set -eu
cd "$(dirname "$0")/../.."
unset INTERVAL TRANSPORT SYNC_CONCURRENCY SYNC_BATCH_SIZE SYNC_BANDWIDTH_MIB SYNC_VERIFY_ALL
node deploy/regional-file/browser.cjs
trap 'deploy/regional-file/dc up -d --wait --force-recreate --no-deps worker' EXIT
env TRANSPORT=sftp INTERVAL=0 deploy/regional-file/dc up -d --wait --force-recreate --no-deps worker
node deploy/regional-file/browser.cjs locked
deploy/regional-file/dc stop -t 5 worker
node deploy/regional-file/browser.cjs offline
