# DBForensics

Production database forensics for PostgreSQL. **Status: all ten build phases are implemented, and one research experiment has
been run** ([docs/research.md](docs/research.md)). Every claim below names the test or measurement behind it; what is not built
or not verified is listed under "Evidence limits" and "Known gaps".

## The problem
When a PostgreSQL database stalls, the useful evidence disappears within seconds: lock waits end, sessions disconnect, counters
move on. DBForensics records read-only runtime evidence while an incident happens and keeps it tamper-evident. From that record
it rebuilds who blocked whom and which queries changed, reproduces the incident's shape in isolation, and writes root-cause
reports that cite the exact evidence they rest on. An optional AI assistant reads the same evidence but never gets credentials,
SQL or network access.

## How it works
A Next.js dashboard and a Spring Boot API (Java 25) on a PostgreSQL 18 metadata database. Collectors poll monitored databases
with fixed read-only SQL as a `pg_monitor` role, and each snapshot is appended to a per-instance hash chain. Everything after
that (lock graphs, query comparisons, replays, reports, AI tools) reads the stored evidence, not the live database.
Components, data flow, architecture decision records and the threat model are in [docs/architecture.md](docs/architecture.md).
Endpoints and roles are in [docs/api.md](docs/api.md).

## What is original here
- The per-instance hash-chained evidence record, with deterministic root-cause reports that pin the evidence digest they used.
- Lock dependency reconstruction from stored snapshots (wait-for graphs, root blockers, chains, cycles). It was measured against
  generated ground truth and against PostgreSQL's own `log_lock_waits` ([docs/research.md](docs/research.md)):
  - Recall follows min(1, B/Δ) for episode duration B and snapshot interval Δ.
  - Every observed episode was attributed to the right root blocker.
  - Dating an episode with the recorded `wait_seconds` is accurate to tens of milliseconds at any interval, against up to
    seconds for first-seen dating. The product now uses this (`waitingSince`).
- Structural incident replay: a lock chain, deadlock or plan change is rebuilt on synthetic data in an isolated instance.
  Reproducibility is checked by structural signature, not by timing.
- An AI copilot treated as an untrusted component. Its tools are bound to one incident, its citations are checked, suggested SQL
  is reviewed and never run, and every step is audited.

## Inspiration
*Where LLM Agents Get Stuck Debugging Databases: Access More Than Reasoning* (arXiv 2611.17304) argues that database diagnosis is
limited by access to the right runtime state. DBForensics builds that access safely. It does not reproduce the paper's incidents
or results, and nothing here claims to.

## What Phase 1 does
Register, log in (Argon2id, 15-minute JWT), create an organisation, register a PostgreSQL instance (password encrypted
with AES-256-GCM, never returned), test the connection. The test is read-only, time-limited, SSRF-checked and refuses
superuser roles. Every instance query is scoped to the caller's organisation, resolved server-side.

## What Phases 2 and 3 add
- **Activity** (live, not stored): sessions by state, open transactions, blocked and blocking sessions, database counters,
  top statements by `queryid` (no raw query text is collected).
- **Evidence**: each snapshot is appended to a per-instance hash chain (`evidence` table, append-only trigger). Switch a
  collector on (every 15 s) or press **Collect now**. **Verify chain** recomputes it.
- **Incidents**: a title and a time window on one instance. The timeline lists the stored snapshots in that window.

- **Lock graphs** (Phase 4): each snapshot also records what every waiting session waits for. From stored evidence you get a
  wait-for graph per snapshot (root blockers, how many sessions sit behind each, longest chain, cycles) and, per incident, every
  blocking episode in its window, the worst moment drawn as a graph, and the deadlock counter's movement.

- **Query performance** (Phase 5): an incident's window is compared with the window of equal length before it. Queries are
  identified by PostgreSQL's `queryid`; no query text is stored. A query whose average time per call at least doubled and rose
  by at least 5 ms is marked `regressed`. **Capture plan** runs `EXPLAIN (GENERIC_PLAN)` for one statement the server itself
  recorded (the caller sends only a queryid, never SQL). It does not run the statement, but planning can briefly take locks on the
  tables involved (bounded by `lock_timeout` 2 s and `statement_timeout` 5 s). Only the plan is stored, not the text.

- **Replay** (Phase 6): three fixed scenarios (`LOCK_CHAIN`, `DEADLOCK`, `SLOW_QUERY`) rebuild the shape of an incident on synthetic data in a
  throwaway database on a separate `replay-db` instance (no internet route, only the API can reach it, CPU, memory and processes capped).
  A replay is always approximate, never exact: statements are not recorded, so only the lock topology, a deadlock, or a plan change is
  reproduced. Each replay runs 1 to 3 times and is `reproducible` when every run gives the same structural signature; timings are shown,
  never compared. A replay refuses to run if the replay instance is also registered as a monitored database.

- **Root-cause reports** (Phase 7): **Report** on an incident runs fixed rules over its stored evidence (the monitored database is
  not contacted) and stores the result, canonical JSON plus SHA-256, in an immutable `reports` table. Rules: `DEADLOCK`,
  `LONG_TRANSACTION_BLOCKING`, `CONNECTION_SATURATION`, `LOCK_CONTENTION`, `QUERY_REGRESSION`, `PLAN_CHANGE`, `LONG_TRANSACTION`
  (`apps/api/.../RootCause.java`, thresholds named at the top). Every finding carries a confidence (high/medium/low), a basis
  (`observed` or `inferred`), the evidence ids it rests on, first and last time seen, alternative explanations, what to investigate
  next and its limitations. Every rule also reports `matched`, `not matched` or `not evaluated` with a reason, so a missing finding
  is never read as "all clear". If the evidence chain fails verification, every finding is lowered to `low` and the report says so.
  An evidence digest pins which snapshots a report used: the same digest and engine version give the same findings.
  API: `POST/GET /api/v1/incidents/{id}/reports`, `GET /api/v1/reports/{id}` (re-checks the checksum on read).
  Snapshots now also record server connection headroom (`connections` section); older snapshots lack it, so saturation reads
  "not evaluated" for them.

- **AI investigation copilot** (Phase 8, off by default): **Investigate with AI** on an incident lets a language model read that
  incident's stored evidence through five read-only tools (`get_incident`, `get_root_cause_report`, `get_lock_dependencies`,
  `get_query_changes`, `get_evidence`) and submit a structured report. The model is treated as untrusted:
  - It never receives database credentials, a shell, network access or a way to run SQL. Every tool is bound to the one incident,
    organisation and instance outside the model; arguments are validated in Java and anything else is refused and audited.
  - Tool results are cleaned of control/format characters, size-capped and marked as data, not instructions.
  - A finding may cite only evidence ids the model actually retrieved; other citations are dropped, and a finding with none left is
    lowered to `low`. Suggested SQL is checked by a read-only allow-list (`SqlReview`) and marked `proposed` or `rejected`.
    DBForensics never runs it: a person can approve or reject each statement, and that decision is only recorded.
  - Every model turn, tool call, refusal and decision is written to an append-only `ai_audit` table. Budgets: 8 turns, 16 tool calls,
    400k tokens, one investigation per organisation at a time.
  API: `GET /api/v1/ai/status`, `POST /api/v1/ai/incidents/{id}/investigate`, `GET /api/v1/ai/incidents/{id}/investigations`,
  `GET /api/v1/ai/investigations/{id}`, `GET .../{id}/audit`, `POST .../{id}/sql/{index}/decision`.
  Enable it with `DBF_AI_PROVIDER=anthropic` (model `DBF_AI_MODEL`, default `claude-opus-5-5`; `DBF_AI_EFFORT`, default `high`) and
  credentials: `ant auth login` for a local run, or `ANTHROPIC_API_KEY` (in `.env` for Docker). This is a paid API and sends the
  incident's evidence (metrics, lock graphs, queryids, plans; no query text or credentials) to Anthropic. Server-side refusal
  fallbacks are switched on. Decision record: the copilot lives in the Java API (not a separate Python service) so it reuses the
  existing tenant checks, evidence chain and audit tables instead of a second service with its own database access.
- **Enterprise security** (Phase 9; requirements, threat notes and the test for each claim in [docs/security.md](docs/security.md)):
  - Roles per organisation: `ORGANISATION_ADMIN`, `INVESTIGATOR`, `VIEWER`, `AUDITOR`. Every API handler declares the action it needs
    (`@Policy.Requires`); a handler without one is refused. Admins add registered people, change roles and remove members; the
    last admin cannot be removed. Role and membership are read from the database on every request, so changes apply at once.
  - Policy: `policy/authz.rego` + `policy/data.json` (in `apps/api/src/main/resources`). The built-in engine applies the same table;
    `DBF_POLICY_ENGINE=opa` asks an OPA server instead (`docker compose --profile opa up`). Both fail closed.
  - Service accounts (workload identity): non-admin identities whose keys (shown once, stored as SHA-256, expiring, at most two live
    for rotation) are exchanged at `POST /api/v1/auth/token` for 15-minute tokens bound to the key. Revoking a key ends its tokens
    on the next request. Approving AI-suggested SQL and managing people are person-only actions.
  - Secret rotation: credential encryption key ring (`DBF_ENCRYPTION_KEYS_PREVIOUS`; rows are re-encrypted at startup), JWT secret
    overlap (`DBF_JWT_SECRET_PREVIOUS`), and `POST /api/v1/instances/{id}/credentials` for target passwords.
  - Security log: logins, lockouts, refusals, membership, keys and rotations in a hash-chained, append-only table per organisation,
    also written to the application log (`dbforensics.security`). Login lockout after 5 failures in 15 minutes; 10 refusals for one
    caller in 5 minutes raise a `SECURITY_ALERT`. API: `GET /api/v1/security/events`, `.../events/verify`, `.../status`.
  - mTLS to the metadata database: `scripts/dev-certs.sh` + `docker-compose.tls.yml` (certificate-only authentication,
    `sslmode=verify-full`, `DBF_REQUIRE_DB_TLS` refuses to start otherwise).
  - Backups: `scripts/backup.sh` (pg_dump) and `scripts/restore-check.sh` (restores into a scratch database and compares every table).
- **Production readiness** (Phase 10):
  - Helm chart `deploy/helm/dbforensics`: API and web Deployments (2 replicas, resource limits, probes, PodDisruptionBudgets,
    optional HPA), optional bundled PostgreSQL 18 with a nightly backup CronJob, optional OPA sidecar, Ingress, NetworkPolicies,
    pods that pass the Kubernetes "restricted" pod security standard. Guide: [docs/deployment.md](docs/deployment.md).
  - Several API replicas are safe: each scheduled collection is claimed in the database (`collect_claimed_at`), and AI runs are
    only marked interrupted after 30 minutes without finishing, not when another replica starts.
  - Metrics for Prometheus on a separate management port (8081): collections, security events, HTTP latency histograms,
    connection pool, JVM. Eight alert rules (`deploy/helm/dbforensics/files/alerts.yaml`) with runbooks in
    [docs/operations.md](docs/operations.md), which also has the backup/restore procedure and measured restore time.
  - Grafana dashboard and OpenTelemetry traces (off by default); `docker compose --profile observability up -d` adds
    Prometheus, Jaeger and Grafana locally ([docs/operations.md](docs/operations.md#dashboards-and-traces)).
  - The web app forwards `/api/*` to the API at run time (`API_URL`), so one image works in every environment; it sets
    `nosniff`, `X-Frame-Options: DENY` and `Referrer-Policy: no-referrer`.
  - Dashboard (Next.js, Tailwind CSS 4, shadcn/ui on Radix, TanStack Query, Recharts): overview, instances (health, collectors,
    credential rotation, chain verification, live activity), incidents (timeline as three small-multiple charts with a data
    table view, blocking tree, query changes and plans, reports, AI), replays, security (members, service accounts, security
    log) and account (two-step sign-in). Sign-in keeps the refresh token in an httpOnly `SameSite=Strict` cookie and the
    access token in memory only. Light and dark follow the system; colour pairs are checked for WCAG 2.2 AA contrast by
    `apps/web/scripts/check-contrast.mjs`.
  - Load test `deploy/loadtest/api.js` (k6); results from a single-node test cluster in [docs/operations.md](docs/operations.md#capacity).
  - CI (`.github/workflows/ci.yml`): API tests, web type check, build and contrast check, Playwright browser tests against the
    compose stack, OPA policy tests, alert rule check, Helm lint/render,
    install into a kind cluster with `helm test`, images to GHCR on `main`, and a deploy job that stays off until configured.

## Run it
```
cp .env.example .env     # fill every value; the file lists the openssl commands (Phase 6 added REPLAY_DB_PASSWORD and REPLAY_ROLE_PASSWORD)
(cd apps/web && npm install)   # once, to create package-lock.json, then commit it
docker compose up --build
```
Open http://localhost:3000, register, create an organisation, then register the demo target:
host `target-db`, port `5432`, database `postgres`, user `dbf_monitor`, your `MONITOR_DB_PASSWORD`, sslmode `disable`.
Health: `docker compose exec api curl -fsS http://localhost:8081/actuator/health` (the management port is not published).

## Test
```
cd apps/api && mvn -B verify     # needs Java 25 and Docker (Testcontainers starts postgres:18)
```
Without a local Java 25 / Maven (from `apps/api`, Docker Desktop):
```
docker run --rm -v "$PWD:/src" -v m2cache:/root/.m2 -v /var/run/docker.sock:/var/run/docker.sock \
  -e TESTCONTAINERS_HOST_OVERRIDE=host.docker.internal -w /src maven:3.9-eclipse-temurin-25 mvn -B verify
```
Browser tests (Playwright, against a running stack; from `apps/web`):
```
docker compose up -d --build
npx playwright install chromium   # once
npx playwright test               # E2E_BASE_URL defaults to http://127.0.0.1:3000
```
They cover sign-up, the refresh cookie across reloads, sign-out, two-step sign-in with real TOTP codes (including a refused
replay), CSP nonces and headers, CSRF on the session endpoints, axe WCAG 2.2 AA scans of every page in light and dark,
keyboard skip link and focus, and reflow at 320 px. Set `E2E_EMAIL`, `E2E_PASSWORD` and `E2E_INCIDENT_ID` to also scan an
incident with evidence (charts, lock tree, queries, report). axe finds only part of accessibility problems; no manual
screen-reader pass has been done.

**Capture plan** needs the monitoring role to have `SELECT` on the tables a query reads (EXPLAIN checks the same privileges as the
statement). Grant read-only access only; without it the API answers 422 and says so.

## Reproduce an incident
With the compose stack up, register the demo target (above) and start its collector, then from the repository root:
```
scripts/demo-incident.sh lock-chain 60   # one session holds a row lock, three queue behind it
scripts/demo-incident.sh deadlock        # PostgreSQL aborts one of two transfers
scripts/demo-incident.sh regression      # the same query with, then without, an index (about 3 minutes)
```
Then create an incident whose window covers the run and open its timeline, dependency graph, query changes and report. To
rebuild the incident's shape in isolation, run a replay. The full walkthrough, with what you should see at each step, is in
[docs/demo.md](docs/demo.md).

## Benchmarks
- Lock reconstruction accuracy and collector overhead: [docs/research.md](docs/research.md#reproduce). The command is
  `mvn -B test -Dtest=ReconstructionExperiment -Dexperiment.reps=5` from `apps/api` (about 17 minutes).
- API and web load (k6), with results from a single-node cluster: [docs/operations.md](docs/operations.md#capacity).
- Restore time: [docs/operations.md](docs/operations.md#recovery-objectives-measured-not-promised).

Not benchmarked yet: dashboard load time, storage growth over time, and OLTPBench workloads.

## How security is enforced
Default-deny policy per endpoint, organisation resolved on the server, encrypted target credentials, read-only collectors that
refuse superuser roles, SSRF checks, hash-chained evidence and security logs, an isolated replay instance, and an AI with no
privileges. The requirements, and the test behind each one, are in [docs/security.md](docs/security.md).

## Evidence limits
- The chain detects edited, reordered, removed or truncated-from-the-start records. It does not stop someone with full
  write access from rewriting the whole chain, and it cannot detect records removed from the end. Signed checkpoints are not built.
- Snapshots only show what PostgreSQL exposes at each poll. Anything that starts and ends between two polls (15 s by default)
  is not recorded. No transaction history is reconstructed or invented.
- Lock graphs cover only stored snapshots. A deadlock is resolved by PostgreSQL within about a second, so its cycle is rarely
  visible; the counter shows that one happened, the server log (not read yet) holds the detail. Sessions are matched by pid only.
- Query statistics are as good as the stored snapshots: each keeps the 50 statements with the most cumulative time, so a query that
  is only recently slow can be missing until it accumulates. A regression shows that time per call rose, not why.
- Replay uses a throwaway database inside an isolated instance, not a container per replay (that needs control of the Docker daemon,
  which is root on the host). A replay service with its own locked-down runtime belongs to the security phase. Replays run one at a time.
- Root-cause rules are thresholds chosen by judgement (60 s blocker, 300 s transaction, 90 % connections, 2x query time), not
  tuned or validated on production incidents. They have not been evaluated for precision or recall. Server logs are not read, so
  the statements behind a deadlock are not named.
- The AI copilot's safety checks are tested with a scripted model that imitates a prompt-injection takeover (refused tools,
  invented citations, destructive SQL). No real model has been run against them in this repository and no injection evaluation
  against a real model exists. Tool permissions within an investigation are code; who may start or approve one is role policy
  (Phase 9). There are no spending limits beyond the per-run budget.
- Retention (`DBF_EVIDENCE_RETENTION_DAYS`, default 0 = keep everything) removes whole months of evidence, so up to a month
  more than the period is kept; months overlapping an incident are kept, and while one is held newer months wait too.
  See [operations.md](docs/operations.md#evidence-retention).
- Not built yet: redaction metadata, event types other than `snapshot`, incident auto-detection.

## Known gaps (read before a production deployment)
- No MFA recovery codes, SSO or invitation emails; open self-registration (a new
  account can do nothing until it joins or creates an organisation). Login lockout is per email, slowed by per-address limits.
- Tenant isolation is enforced twice: in every query and by PostgreSQL row-level security under a restricted login role. An
  existing database from before migration V8 needs the `dbf_app` and `dbf_api` roles created once ([deployment.md](docs/deployment.md)).
- Keys come from the environment, not a KMS; the JWT signing key is symmetric. Service accounts use DBForensics-issued keys; federation
  with Kubernetes or cloud workload identity (OIDC token exchange) is not built.
- TLS covers API to metadata database. Browser to web, web to API and API to OPA are plain HTTP inside the compose network; terminate
  TLS at an ingress or mesh in front of them.
- Flyway migrations live in `apps/api/src/main/resources/db/migration`, not the top-level `database/` folder.
- Traces cover the API only (HTTP, security, scheduled jobs, collection, reports, replays, retention); database calls
  and the web app are not traced. The bundled PostgreSQL in the Helm chart has no replication; use a managed database in production.
- The CI workflow has not been run on GitHub yet; its steps were run locally where possible (see docs/deployment.md#verified).

## Future research
See [docs/research.md](docs/research.md#future-research):
- adaptive sampling while blocking is present;
- combining snapshots with server lock-wait logs or eBPF;
- workloads with deadlocks and connection poolers;
- evaluating the AI copilot against adversarial database content with a real model (needs approval for a paid API).
