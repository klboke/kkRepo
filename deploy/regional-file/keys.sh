#!/bin/sh
set -eu
cd "$(dirname "$0")/../../.local/keys"
umask 077
if [ ! -f .complete ] || ! openssl x509 -in ca.pem -noout -checkend 3600 >/dev/null 2>&1; then
  openssl req -new -x509 -newkey rsa:2048 -nodes -days 7 -keyout ca.key -out ca.pem -subj '/CN=kkro-lab' -addext 'basicConstraints=critical,CA:TRUE' -addext 'keyUsage=critical,keyCertSign,cRLSign' -addext 'subjectKeyIdentifier=hash'
  for name in origin worker; do
    openssl req -new -newkey rsa:2048 -nodes -keyout "$name.key" -out "$name.csr" -subj "/CN=$name"
    if [ "$name" = origin ]; then
      printf 'subjectAltName=DNS:origin\nextendedKeyUsage=serverAuth\n' > usage
    else
      echo 'extendedKeyUsage=clientAuth' >usage
    fi
    printf 'authorityKeyIdentifier=keyid:always\nsubjectKeyIdentifier=hash\nbasicConstraints=critical,CA:FALSE\nkeyUsage=critical,digitalSignature,keyEncipherment\n' >>usage
    openssl x509 -req -in "$name.csr" -CA ca.pem -CAkey ca.key -CAcreateserial -days 7 -extfile usage -out "$name.pem"
  done
  for key in server_key id_mirror; do
    test -f "$key" || ssh-keygen -q -t ed25519 -N '' -f "$key"
  done
  echo "origin-ssh $(cat server_key.pub)" >known_hosts
  touch .complete
fi
chmod 644 id_mirror.pub
