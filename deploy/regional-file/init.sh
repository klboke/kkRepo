#!/bin/sh
set -eu
cd "$(dirname "$0")/../.."
umask 077
mkdir -p .local/dst-mysql .local/dst .local/logs .local/keys
if [ ! -s .local/lab.env ]; then
  for key in DBPASS ROPASS CREDENTIAL PAYLOAD ADMINPASS; do
    echo "$key=$(openssl rand -hex 24)"
  done >.local/lab.env
fi
if ! grep -q '^FETCH_TOKEN=' .local/lab.env; then
  echo "FETCH_TOKEN=$(openssl rand -hex 32)" >>.local/lab.env
fi
sh deploy/regional-file/keys.sh 2>.local/logs/keys.log
if ! grep -q '^REPLPASS=' .local/lab.env; then
  echo "REPLPASS=$(openssl rand -hex 16)" >>.local/lab.env
fi
