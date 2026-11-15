#!/bin/sh
# Demo target only: creates the least-privilege role DBForensics should connect with.
psql -v ON_ERROR_STOP=1 -v pw="$MONITOR_PASSWORD" -U "$POSTGRES_USER" -d "$POSTGRES_DB" <<'SQL'
create role dbf_monitor login nosuperuser password :'pw';
grant pg_monitor to dbf_monitor;
create extension if not exists pg_stat_statements;
SQL
