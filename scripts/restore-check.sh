#!/usr/bin/env bash
# Restore drill: restores a backup into a scratch database next to the live one, compares every table row for row
# with the live database, checks that append-only triggers survived, then drops the scratch database.
# The live database is only read. Run soon after scripts/backup.sh: rows written after the backup show as differences.
#   ./scripts/restore-check.sh backups/dbforensics-<time>.dump
set -euo pipefail
cd "$(dirname "$0")/.."
f="${1:?usage: restore-check.sh <backup.dump>}"
[ -f "$f.sha256" ] && sha256sum --check --quiet "$f.sha256"
psql() { docker compose exec -T meta-db psql -U dbf -v ON_ERROR_STOP=1 -At "$@"; }
scratch=dbforensics_restore_check
psql -d postgres -c "drop database if exists $scratch" > /dev/null
psql -d postgres -c "create database $scratch" > /dev/null
trap 'psql -d postgres -c "drop database if exists $scratch" > /dev/null' EXIT
docker compose exec -T meta-db pg_restore -U dbf -d "$scratch" --no-owner --exit-on-error < "$f"

fingerprint() {
  psql -d "$1" -c "select table_name from information_schema.tables where table_schema='public' and table_type='BASE TABLE' order by 1" |
  while read -r t; do
    printf '%s %s\n' "$t" "$(psql -d "$1" -c "select count(*) || ':' || coalesce(md5(string_agg(x::text, '|' order by x::text)), '') from \"$t\" x")"
  done
}
if diff <(fingerprint dbforensics) <(fingerprint "$scratch"); then
  echo "restore check: every table matches the live database"
else
  echo "restore check: differences above (expected only for rows written after the backup)" >&2
  status=1
fi
if psql -d "$scratch" -c "delete from security_events" > /dev/null 2>&1; then
  echo "restore check: append-only trigger missing on security_events" >&2
  exit 1
fi
echo "restore check: append-only triggers present"
exit "${status:-0}"
