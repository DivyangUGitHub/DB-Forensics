# Operating DBForensics

Runbooks for the alerts in `deploy/helm/dbforensics/files/alerts.yaml`, backup and restore, and capacity. Commands
assume the Helm release `dbf` in namespace `dbforensics`; resource names are then `dbf-dbforensics-…`.

```sh
NS=dbforensics; R=dbf-dbforensics
```

Security alerts (`DBForensicsSecurityAlert`, `DBForensicsLoginLockouts`) and key rotation are in
[security.md](security.md#operations).

## Health and metrics

- Liveness and readiness: `GET :8081/actuator/health/liveness` and `/readiness` on each API pod (Spring's application
  state only; a lost metadata database does not make pods unready, it makes requests fail, see [errors](#errors)).
- Metrics: `GET :8081/actuator/prometheus`. Application metrics:
  - `dbf_collections_total{result="ok|failed"}`: scheduled evidence collections.
  - `dbf_security_events_total{kind=...}`: security log entries by kind.
  - `dbf_collect_seconds`, `dbf_report_seconds`, `dbf_replay_seconds{dbf_scenario=...}`, `dbf_evidence_maintenance_seconds`:
    duration histograms of a collection, a report, a replay run and the partition/retention job (from the same
    observations as the trace spans below).
  - Also `http_server_requests_seconds_*` (with histogram buckets), `hikaricp_connections_*`, `jvm_*`.
- Web: `GET :3000/healthz`.

## Dashboards and traces

- Grafana dashboard "DBForensics API" (`deploy/helm/dbforensics/files/grafana-dashboard.json`): request rate by outcome,
  5xx share, latency percentiles and slowest routes; collections by result and duration; report and replay durations;
  security events by kind; database pool, heap and CPU. It takes the Prometheus data source and job as variables.
  In Kubernetes set `metrics.grafanaDashboard.enabled=true`: a ConfigMap labelled `grafana_dashboard: "1"` is picked up by
  the Grafana sidecar of kube-prometheus-stack.
- Traces (OpenTelemetry, OTLP/HTTP): every HTTP request with its Spring Security steps, scheduled jobs, and the spans
  `collect snapshot`, `generate report`, `replay <scenario>` (a child of the request that queued it, across the replay
  thread) and `evidence partitions and retention`. Off by default. Turn on with `DBF_TRACING_ENABLED=true`,
  `DBF_OTLP_TRACES_ENDPOINT` (for example `http://otel-collector:4318/v1/traces`) and `DBF_TRACE_SAMPLE_RATE` (0.0 to 1.0,
  default 0.1); in Helm, `tracing.enabled`, `tracing.endpoint`, `tracing.sampleRate`. Management-port requests (scrapes,
  probes) are not traced. Log lines carry the trace and span id while a span is active.
- What spans contain: route templates, status, outcome, organisation/instance/incident/replay ids and Spring Security
  decision details. Not request bodies, headers, tokens, SQL text or evidence payloads. A collector or tracing backend
  still learns which tenant did what and when, so treat it as part of the deployment's trusted base.
- Local stack: `docker compose --profile observability up -d` starts Prometheus (http://127.0.0.1:9090, with the alert
  rules loaded), Jaeger (http://127.0.0.1:16686) and Grafana (http://127.0.0.1:3001, user `admin`, password
  `GRAFANA_ADMIN_PASSWORD` from `.env`; it refuses to start without one). Add `DBF_TRACING_ENABLED=true` to `.env` and
  recreate the API to send traces to Jaeger.

## Runbooks

### api-down

`DBForensicsApiDown`: Prometheus cannot scrape an API pod.

1. `kubectl -n $NS get pods -l app.kubernetes.io/component=api`: look for restarts, CrashLoopBackOff or Pending.
2. `kubectl -n $NS logs deploy/$R-api -c api --previous`: the reason for the last exit. Common ones:
   - Flyway migration failure: the schema in the database is newer than the image, or a migration failed half way.
     Do not edit `flyway_schema_history` by hand; restore or roll the image forward.
   - `DBF_REQUIRE_DB_TLS` refused the database URL.
   - Missing or short secret (`DBF_JWT_SECRET` under 32 bytes, `DBF_ENCRYPTION_KEY` not 32 bytes).
   - `OutOfMemoryError`: the JVM exits on purpose (`-XX:+ExitOnOutOfMemoryError`); see [memory](#memory).
3. Pod Running but not scraped: check `networkPolicy.metricsNamespaceSelector` allows Prometheus's namespace to reach
   port 8081, and that the ServiceMonitor (or scrape config) targets the `management` port.

### errors

`DBForensicsHighErrorRate`: more than 5 % of `/api/*` requests returned 5xx for 10 minutes.

1. Find which endpoints: `sum by (uri, status) (rate(http_server_requests_seconds_count{status=~"5.."}[5m]))`.
2. Read the API log around the same time for stack traces.
3. If every endpoint fails, check the database (see [database](#database)) and OPA when `policy.engine=opa`. Note that
   an OPA outage gives 403 (refused, fail-closed), not 5xx, so it shows as users being refused, not in this alert.
4. Errors on `/api/v1/replays` or `/api/v1/ai/...` alone point at the replay database or the AI provider.

### latency

`DBForensicsSlowRequests`: 95th percentile of `/api/*` above 2 s for 15 minutes.

1. Per endpoint: `histogram_quantile(0.95, sum by (le, uri) (rate(http_server_requests_seconds_bucket[5m])))`.
2. `hikaricp_connections_pending > 0` means requests wait for database connections ([database](#database)).
3. CPU throttling: `kubectl -n $NS top pod` (needs metrics-server) or the container's `cpu.stat`. The web pods proxy
   every API call; in the load test a 500m web CPU limit was the first bottleneck ([capacity](#capacity)).
4. Logins are deliberately expensive (Argon2 password hashing; median 110–130 ms in the load test); a burst of logins raises CPU.
5. Scale out (`api.replicas`, `web.replicas` or `autoscaling.enabled`) once the cause is known.

### collection

`DBForensicsCollectionFailing`: more than 5 failed evidence collections in 15 minutes. Incidents in that window will
have gaps; the product records gaps, it does not fill them.

1. API log lines from `CollectorJob` name the instance and the error.
2. Usual causes: the monitored database is down or unreachable from the cluster (egress, firewall, DNS); the
   `dbf_monitor` password was changed (update it with `POST /api/v1/instances/{id}/credentials`); its TLS certificate
   changed; `pg_stat_statements` was removed.
3. Private addresses are refused unless `api.allowPrivateTargets=true`.
4. To stop collection from one instance while fixing it, turn its collection off in the UI.

### database

`DBForensicsDbPoolExhausted`: requests waited for a metadata-database connection for 5 minutes.

1. Long-running statements: `select pid, now()-query_start, state, left(query,80) from pg_stat_activity where datname='dbforensics' order by 2 desc;`
   (bundled database: `kubectl -n $NS exec $R-postgresql-0 -- psql -U dbf -d dbforensics -c "..."`).
2. Locks: the same view's `wait_event_type = 'Lock'`.
3. Database CPU, I/O or disk full (`df` in the database pod; the data volume is 10 GiB by default).
4. More API replicas each open their own pool (default 10 connections); check `max_connections` before scaling out.

### memory

`DBForensicsJvmHeapHigh`: an API pod's heap above 90 % for 10 minutes.

1. The heap is 70 % of the container limit (`-XX:MaxRAMPercentage=70`; 1 GiB limit gives about 700 MiB).
2. Large evidence exports or many concurrent AI investigations use the most memory. Check which endpoints are busy.
3. Raise `api.resources.limits.memory` (the heap follows), or add replicas. The JVM exits on `OutOfMemoryError` and
   Kubernetes restarts the pod; collection resumes on the next interval.

## Evidence retention

Evidence is stored in one PostgreSQL partition per month of collection (`evidence_yYYYYmMM`). The API creates partitions
two months ahead at start and every hour (`DBF_EVIDENCE_MAINTENANCE_INTERVAL_MS`, default one hour). If that has not run for
two months, new evidence cannot be stored and collection fails with "no partition of relation evidence found".

- **Set the period**: `DBF_EVIDENCE_RETENTION_DAYS` (Helm `api.evidenceRetentionDays`), 0 to keep everything (the default).
  It is applied by Flyway as the database owner when the API starts, so changing it needs a restart. The API's own database
  role can read the period but not change it.
- **What is removed**: a whole month once its last day is older than the period. Before the month is dropped, the last
  removed record of each instance is copied into `evidence_checkpoints`, and an `EVIDENCE_EXPIRED` event (instance, last
  removed sequence number, its hash, record count) goes into the organisation's security log. `GET .../evidence/verify` then
  checks the remaining chain from that checkpoint and reports `prunedThroughSeq`.
- **What is held**: a month that overlaps any incident window (with a day of margin) is kept, and so are all newer months,
  because removing a later month while keeping an earlier one would cut a chain in the middle.
- **Check it**: `GET /api/v1/security/status` shows `evidenceRetention` (period, partition count, oldest and newest
  partition, this organisation's checkpoint count).

Upgrading from a version before migration V10 converts the existing table once, inside the migration: rows are copied into
monthly partitions and their `collected_at` is made strictly increasing along each chain (it is not part of the hash). Take a
backup first; the copy needs about as much free disk space as the evidence table.

## Backup and restore

### What is backed up

With the bundled PostgreSQL, the CronJob `$R-postgresql-backup` runs `pg_dump --format=custom` at 02:00 UTC
(`backup.schedule`). It writes `/backups/dbforensics-<UTC time>.dump` and a `.sha256` next to it, after checking the
dump can be read with `pg_restore --list`. Files older than `backup.keepDays` (7) are deleted. The backups volume is a
separate PVC (`backups-$R-postgresql-0`).

**This volume is on the same cluster, usually the same node, as the database.** Copy the dumps somewhere else
(object storage, another site) for disaster recovery; the chart does not do that. Also keep `DBF_ENCRYPTION_KEY`
(and any previous keys) outside the cluster: without it, restored instance credentials cannot be decrypted.

With an external database, use the provider's backups and point-in-time recovery instead; the evidence tables are
append-only and can be restored like any other.

For Docker Compose installs: `scripts/backup.sh` and `scripts/restore-check.sh` (README).

### Take a backup now

```sh
kubectl -n $NS create job --from=cronjob/$R-postgresql-backup backup-manual-$(date +%s)
kubectl -n $NS get jobs                      # wait for COMPLETIONS 1/1
```

### Copy a dump off the cluster

```sh
kubectl -n $NS exec $R-postgresql-0 -- ls -l /backups
kubectl -n $NS cp $R-postgresql-0:/backups/dbforensics-20260101T020000Z.dump ./dbforensics-20260101T020000Z.dump
kubectl -n $NS cp $R-postgresql-0:/backups/dbforensics-20260101T020000Z.dump.sha256 ./dbforensics-20260101T020000Z.dump.sha256
```

### Restore

This replaces the whole metadata database with the dump. Everything written after the dump was taken is lost.

```sh
set -euo pipefail
NS=dbforensics; R=dbf-dbforensics; DB=$R-postgresql-0
F=$(kubectl -n $NS exec $DB -- sh -c 'ls -1t /backups/dbforensics-*.dump | head -1')   # or name the dump you want
kubectl -n $NS exec $DB -- sha256sum -c "$F.sha256"                                     # must print OK

kubectl -n $NS scale deploy/$R-api --replicas=0                    # stop writers (suspend the HPA first if enabled)
kubectl -n $NS wait --for=delete pod -l app.kubernetes.io/component=api --timeout=2m

kubectl -n $NS exec $DB -- dropdb -U dbf --force dbforensics
kubectl -n $NS exec $DB -- createdb -U dbf dbforensics
kubectl -n $NS exec $DB -- pg_restore -U dbf -d dbforensics --no-owner --exit-on-error "$F"

kubectl -n $NS scale deploy/$R-api --replicas=2
kubectl -n $NS rollout status deploy/$R-api --timeout=5m
helm test dbf -n $NS
```

A dump copied off the cluster is restored the same way after `kubectl cp`-ing it into a writable path of the
database pod (for example `/tmp`), since `/backups` is mounted read-only there.

Then, as an organisation administrator, check the evidence and security chains:
`GET /api/v1/security/events/verify` (and verify the incidents you care about in the UI). A restored chain verifies
as intact; it ends at the backup time.

### Recovery objectives (measured, not promised)

Drill on 2026-12-23, k3s v1.34.1 in Docker Desktop (one node, 12 CPUs), metadata database of a few MB: an account and
organisation were created, a backup taken, the database dropped and restored with the steps above, and the API
restarted. Backup + restore + API restart took **67 s**. The account could log in, its organisation was there, and
the security chain verified intact. Earlier drills on the same cluster gave 35 s for the restore part alone.

Restore time grows with database size; measure it on your own data. With the nightly schedule, up to 24 hours of
evidence can be lost (RPO); run the CronJob more often or use an external database with point-in-time recovery to
shorten that.

## Capacity

Load test: `deploy/loadtest/api.js` (k6). It creates one throwaway account and organisation, then sends a fixed rate
of authenticated reads (organisations, instances, incidents, replays, AI status) through the web proxy, plus one login
per second. Run it only against a test deployment:

```sh
docker run --rm -i -e BASE_URL=https://dbforensics-staging.example.com -e RATE=50 -e DURATION=1m \
  grafana/k6 run - < deploy/loadtest/api.js
```

Measured on 2026-12-23 with k6 v2.4.0, through the k3s Traefik ingress, chart defaults (2 API replicas with a 1 CPU
limit, 2 web replicas, bundled PostgreSQL, OPA sidecar), one node in Docker Desktop (12 CPUs, 7.6 GiB shared by
everything including k6). Each run lasted 1 minute; the database held only test data.

| Reads/s + logins/s | Web CPU limit | Read p50 | Read p95 | Read p99 | Login p95 | Failed requests |
|---|---|---|---|---|---|---|
| 20 + 1 | 500m | 16 ms | 38 ms | 157 ms | 319 ms | 0 of 1265 |
| 50 + 1 | 500m | 80 ms | 2.24 s | 3.17 s | 2.69 s | 2 of 2977 |
| 50 + 1 | 1 CPU | 13 ms | 42 ms | 204 ms | 281 ms | 0 of 3064 |
| 100 + 1 | 1 CPU | 11 ms | 368 ms | 905 ms | 704 ms | 0 of 5995 |

At 50 reads/s with a 500m limit the web pods (which proxy every API call) were at their CPU limit while the API pods
were not, so the chart's default web limit is now 1 CPU. At 100 reads/s the thresholds in the script (p95 under
500 ms for reads, under 2 s for logins, under 1 % errors) still passed, but the tail grew; this single-node setup
was not pushed further.

These numbers describe this test setup only. They do not include evidence collection load from many monitored
instances, replays, or AI investigations, and a laptop is not production hardware. Measure on your own cluster.
