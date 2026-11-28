#!/bin/sh
# Throwaway replay instance: one limited role that may create databases but is not a superuser.
psql -v ON_ERROR_STOP=1 -v pw="$REPLAY_PASSWORD" -U "$POSTGRES_USER" -d "$POSTGRES_DB" <<'SQL'
create role replay login nosuperuser createdb connection limit 20 password :'pw';
grant pg_monitor to replay;
SQL
