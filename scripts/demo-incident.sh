#!/bin/sh
# Creates a real incident on the bundled demo target (compose service target-db) so DBForensics has something to record.
# Only for the demo database: it creates tables and holds locks. Never point it at a database you care about.
#
#   scripts/demo-incident.sh lock-chain [seconds]   one session holds a row lock, three queue behind it (default 60 s)
#   scripts/demo-incident.sh deadlock               two sessions lock two rows in opposite order; PostgreSQL aborts one
#   scripts/demo-incident.sh regression             the same query, first with an index, then without it (about 3 minutes)
#
# Run from the repository root with the compose stack up. Start the instance's collector first (or press Collect now during
# the incident), then create an incident whose window covers the run. See docs/demo.md.
set -eu

q() { docker compose exec -T -e PGOPTIONS=--client-min-messages=warning target-db psql -q -v ON_ERROR_STOP=1 -U postgres -d postgres "$@"; }

case "${1:-}" in
  lock-chain)
    hold="${2:-60}"
    case "$hold" in ''|*[!0-9]*) echo "seconds must be a whole number" >&2; exit 2;; esac
    q -c "create table if not exists demo_orders (id int primary key, status text not null)" \
      -c "insert into demo_orders values (1, 'new') on conflict (id) do nothing"
    echo "holding a row lock on demo_orders for ${hold}s; three sessions will queue behind it"
    q -c "begin" -c "update demo_orders set status = 'held' where id = 1" -c "select pg_sleep(${hold})" -c "commit" >/dev/null &
    sleep 2
    for n in 1 2 3; do
      q -c "update demo_orders set status = 'waiter ${n}' where id = 1" &
      sleep 1
    done
    wait
    echo "done: lock released"
    ;;
  deadlock)
    q -c "create table if not exists demo_accounts (id int primary key, balance int not null)" \
      -c "insert into demo_accounts values (1, 100), (2, 100) on conflict (id) do nothing"
    echo "two transfers lock accounts 1 and 2 in opposite order; PostgreSQL will abort one of them"
    q -c "begin" -c "update demo_accounts set balance = balance - 10 where id = 1" -c "select pg_sleep(2)" \
      -c "update demo_accounts set balance = balance + 10 where id = 2" -c "commit" >/dev/null 2>&1 && echo "transfer A committed" || echo "transfer A aborted" &
    q -c "begin" -c "update demo_accounts set balance = balance - 10 where id = 2" -c "select pg_sleep(2)" \
      -c "update demo_accounts set balance = balance + 10 where id = 1" -c "commit" >/dev/null 2>&1 && echo "transfer B committed" || echo "transfer B aborted" &
    wait
    ;;
  regression)
    q -c "drop table if exists demo_events" \
      -c "create table demo_events as select g as id, md5(g::text) as payload from generate_series(1, 1000000) g" \
      -c "create index demo_events_id on demo_events (id)" -c "analyze demo_events"
    echo "phase 1 (90 s): indexed lookups"
    end=$(( $(date +%s) + 90 ))
    while [ "$(date +%s)" -lt "$end" ]; do
      q -c "select payload from demo_events where id = 4242" >/dev/null
    done
    echo "phase 2 (90 s): the index is dropped, the same lookup now scans the table"
    q -c "drop index demo_events_id"
    end=$(( $(date +%s) + 90 ))
    while [ "$(date +%s)" -lt "$end" ]; do
      q -c "select payload from demo_events where id = 4242" >/dev/null
    done
    q -c "create index demo_events_id on demo_events (id)"
    echo "done: index restored; create an incident covering phase 2"
    ;;
  *)
    sed -n '2,10p' "$0"
    exit 2
    ;;
esac
