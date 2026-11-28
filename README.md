# DBForensics

Production database forensics for PostgreSQL. **Status: Phases 1 to 6** (foundation, live snapshot, evidence recorder, lock graphs, query performance, replay). No root-cause
engine or AI exists yet; none of it is claimed.

Research motivation: *Where LLM Agents Get Stuck Debugging Databases: Access More Than Reasoning*
(arXiv 2611.17304). Not independently verified or reproduced here.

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

## Run it
```
cp .env.example .env     # fill every value; the file lists the openssl commands (Phase 6 added REPLAY_DB_PASSWORD and REPLAY_ROLE_PASSWORD)
(cd apps/web && npm install)   # once, to create package-lock.json, then commit it
docker compose up --build
```
Open http://localhost:3000, register, create an organisation, then register the demo target:
host `target-db`, port `5432`, database `postgres`, user `dbf_monitor`, your `MONITOR_DB_PASSWORD`, sslmode `disable`.
Health: http://localhost:8080/actuator/health

## Test
```
cd apps/api && mvn -B verify     # needs Java 25 and Docker (Testcontainers starts postgres:18)
```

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
- Not built yet: retention policy, redaction metadata, event types other than `snapshot`, incident auto-detection.

## Known gaps (do not deploy to production yet)
- No login throttling, refresh tokens, MFA, roles beyond one admin per organisation. Open self-registration.
- Tenant isolation is application-level only; PostgreSQL row-level security is not enabled yet.
- One env-supplied encryption key; no rotation or KMS. JWT signing key is symmetric and env-supplied.
- DNS rebinding between the SSRF check and the connection is not closed (see `TargetValidator`).
- Flyway migrations live in `apps/api/src/main/resources/db/migration`, not the top-level `database/` folder.
- No Kubernetes, Helm, OPA, metrics or tracing.
