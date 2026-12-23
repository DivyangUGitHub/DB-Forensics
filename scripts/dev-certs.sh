#!/usr/bin/env bash
# Development certificates for mutual TLS between the API and the metadata database (docker-compose.tls.yml).
# Creates a throwaway CA, a server certificate for meta-db, and a client certificate whose CN is the database user.
# For production, issue these from your own CA or cert-manager; never reuse these files outside local development.
set -euo pipefail
out="${1:-certs}"
user="${DB_USER:-dbf}"
mkdir -p "$out"
cd "$out"
export MSYS_NO_PATHCONV=1 # Git Bash: keep "/CN=..." subjects as written

openssl req -x509 -newkey rsa:3072 -nodes -days 365 -keyout ca.key -out ca.crt -subj "/CN=dbforensics-dev-ca" \
  -addext "basicConstraints=critical,CA:TRUE" -addext "keyUsage=critical,keyCertSign,cRLSign"

openssl req -newkey rsa:2048 -nodes -keyout server.key -out server.csr -subj "/CN=meta-db"
# Extension files rather than <(...): Windows builds of openssl cannot open /dev/fd paths.
printf "subjectAltName=DNS:meta-db,DNS:localhost\nbasicConstraints=CA:FALSE\nextendedKeyUsage=serverAuth\n" > server.ext
openssl x509 -req -in server.csr -CA ca.crt -CAkey ca.key -CAcreateserial -days 365 -out server.crt -extfile server.ext

openssl req -newkey rsa:2048 -nodes -keyout client.key -out client.csr -subj "/CN=${user}"
printf "basicConstraints=CA:FALSE\nextendedKeyUsage=clientAuth\n" > client.ext
openssl x509 -req -in client.csr -CA ca.crt -CAkey ca.key -CAcreateserial -days 365 -out client.crt -extfile client.ext
# The PostgreSQL JDBC driver reads client keys as PKCS#8 DER.
openssl pkcs8 -topk8 -inform PEM -outform DER -nocrypt -in client.key -out client.pk8

rm -f server.csr client.csr server.ext client.ext ca.srl client.key
chmod 600 ca.key server.key client.pk8 2>/dev/null || true
echo "wrote $(pwd): ca.crt ca.key server.crt server.key client.crt client.pk8 (client CN=${user})"
