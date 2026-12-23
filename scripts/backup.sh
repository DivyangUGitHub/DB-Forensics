#!/usr/bin/env bash
# Backs up the metadata database (organisations, evidence, reports, AI records, security log) from the compose stack
# into backups/dbforensics-<UTC time>.dump (pg_dump custom format) plus a SHA-256 file.
# The dump holds encrypted target credentials, which need DBF_ENCRYPTION_KEY to be readable: store the key
# separately from the backups, and protect the backups like the database itself.
set -euo pipefail
cd "$(dirname "$0")/.."
mkdir -p backups
f="backups/dbforensics-$(date -u +%Y%m%dT%H%M%SZ).dump"
docker compose exec -T meta-db pg_dump -U dbf -d dbforensics --format=custom --no-owner > "$f"
sha256sum "$f" > "$f.sha256"
# A dump that pg_restore cannot list is not a backup.
docker compose exec -T meta-db pg_restore --list < "$f" > /dev/null
echo "backup written: $f ($(wc -c < "$f") bytes)"
