# DBForensics architecture

## What it solves

When a PostgreSQL database slows down or stalls, the evidence is usually gone by the time someone looks: lock waits end, sessions
disconnect, and counters keep moving. DBForensics records read-only runtime evidence while incidents happen and keeps it in a form
whose integrity can be checked later. From that evidence it rebuilds who blocked whom, which queries changed, and the shape of
the incident. It reproduces the shape on synthetic data and writes root-cause reports that cite the exact evidence they rest on.
An optional AI assistant can read the same evidence. It has no credentials, no SQL and no network access.

## Components

```mermaid
flowchart LR
  user([Browser]) -->|HTTPS at ingress| web[web: Next.js 16<br/>UI + /api proxy]
  web -->|/api/*| api[api: Spring Boot 4, Java 25]
  sa([Service account]) -->|/api/v1 + key exchange| api
  api -->|Flyway, JdbcClient<br/>optional mTLS| meta[(meta-db: PostgreSQL 18<br/>users, orgs, evidence chain,<br/>reports, audit, security log)]
  api -->|read-only, pg_monitor role,<br/>statement timeout, SSRF-checked| target[(Monitored PostgreSQL<br/>targets)]
  api -->|internal network only| replay[(replay-db: throwaway<br/>databases per replay)]
  api -.->|optional, localhost| opa[OPA policy server]
  api -.->|optional, off by default| llm[LLM provider]
  prom[Prometheus] -->|:8081 /actuator/prometheus| api
```

| Component | Code | Responsibility |
|---|---|---|
| Web | `apps/web` | Single-page dashboard: instances, live activity, evidence, incidents, lock graphs, query changes, replays, reports, AI investigations, security. Forwards `/api/*` to the API at run time. |
| API | `apps/api` | Authentication, policy, tenant scoping, collection, evidence chain, analysis, replay, reports, AI tool bridge. A single Spring Boot service. |
| Collector | `Collector`, `CollectorJob`, `TargetConnector` | Fixed read-only SQL against `pg_stat_activity`, `pg_locks` (`pg_blocking_pids`), `pg_stat_database` and `pg_stat_statements`. Each section is capped at 50 rows and the statement timeout applies. With several API replicas, each poll is claimed in the database, so a target is read once per interval. |
| Evidence recorder | `EvidenceService`, `EvidenceChain` | Canonical JSON per snapshot, SHA-256, hash-chained per instance, append-only trigger. Verification recomputes the chain. |
| Lock intelligence | `WaitGraph`, `LockGraphService`, `LockKind` | Wait-for graph per snapshot: root blockers, blocked counts, longest chain, cycles (Tarjan). Incident view: blocking episodes across a window. |
| Query intelligence | `QueryService`, `QueryStats`, `PlanAdvisor`, `PlanGuard` | Window-over-window `queryid` comparison. `EXPLAIN (GENERIC_PLAN)` only for statements the server itself recorded. |
| Replay | `ReplayService`, `ReplayScenarios` | Rebuilds a lock chain, a deadlock or a slow query on synthetic data in a throwaway database on `replay-db`, which runs on an internal-only network. The run counts as reproducible when every run gives the same structural signature. |
| Root cause | `RootCause`, `ReportService` | Deterministic rules over stored evidence. Each finding has a confidence, cited evidence ids and alternatives. Reports are immutable, with a checksum. |
| AI copilot | `Copilot`, `AiService`, `Llm`, `ClaudeProvider`, `UntrustedText`, `SqlReview` | Off by default. Five read-only tools bound to one incident. Tool output is sanitised. Citations are checked, suggested SQL is reviewed and never run, and every step is audited. |
| Security | `Policy`, `Authorization`, `Tenants`, `SecurityLog`, `SecretRotation`, `CredentialCipher` | Default-deny actions per handler, enforced by the built-in or OPA engine. Organisation resolved server-side. Hash-chained security log. Key rotation and AES-256-GCM credential encryption. |

## Data flow of one investigation

1. An admin registers a target with a monitoring role. DBForensics refuses superuser roles; the target is checked for SSRF and
   the password is encrypted.
2. A collector polls it every 15 s, or someone presses **Collect now**. Each snapshot becomes one evidence record chained to the
   previous one.
3. Someone opens an incident, a time window on one instance. The timeline, dependency graph and query comparison are computed
   from stored evidence only, so the monitored database is not contacted again.
4. A root-cause report runs the rules over the window's evidence. It pins the evidence digest and engine version, so the same
   inputs give the same findings.
5. Optionally, a replay rebuilds the incident's lock shape or plan change in isolation, and an AI investigation reads the same
   evidence through bounded tools.

## Deployment shapes

- **Docker Compose** (`docker-compose.yml`): meta-db, a demo target-db, replay-db on an internal network, api, web, and OPA
  under the `opa` profile. `docker-compose.tls.yml` adds mTLS to meta-db.
- **Kubernetes** (`deploy/helm/dbforensics`): two API and two web replicas, NetworkPolicies, the restricted pod security
  standard, an optional bundled PostgreSQL with a backup CronJob, an optional OPA sidecar, and monitoring resources. See
  [deployment.md](deployment.md).

## Architecture decision records

Each record states the decision, the reason, and what it costs. They are listed in the order they were made.

| # | Decision | Why | Consequence |
|---|---|---|---|
| 1 | One Java API instead of the Java + Python split in the original stack | Every feature needs the same tenant checks, evidence access and audit tables. A second service would need its own database access and authorisation. | No Python or FastAPI service. Statistics are deterministic Java code (`QueryStats`), and the AI adapter is in Java (`Llm` interface). |
| 2 | `JdbcClient` with hand-written SQL instead of JPA or jOOQ | The queries are mostly `jsonb` reads over evidence and fixed catalogue queries; plain SQL keeps them reviewable. | No ORM entities, and every query is written and scoped by hand. Tests cover cross-tenant access. |
| 3 | Evidence stored as canonical JSON text in PostgreSQL with a per-instance hash chain | The bytes that were hashed are exactly the bytes stored, so verification needs no re-serialisation rules. | No object storage. Evidence is partitioned by month of collection; retention drops whole months after checkpointing each chain (ADR 14). |
| 4 | Collect no query text, only `queryid` | Query text can contain personal data and secrets. | Reports and the AI name statements by id only. A plan needs the text and is fetched only for an id the server recorded, without storing the text. |
| 5 | Replay in throwaway databases on an isolated PostgreSQL, not a container per replay | Starting containers needs the Docker socket, which is root on the host. | Replays share one instance and run one at a time. Its CPU, memory and process limits are set in compose. |
| 6 | Root cause by fixed rules before any AI | The rules work without a model, can be tested, and always cite evidence. | Thresholds are judgement calls and have not been measured for precision or recall. |
| 7 | AI provider behind an interface, off by default; the model is untrusted | The spec forbids giving the AI credentials or SQL, and the provider is a paid API. | The safety checks are tested with a scripted adversarial model. No real model has been evaluated (README). |
| 8 | Default-deny policy per handler; OPA optional, same policy file | A missing annotation must fail closed, and the policy must be the same under both engines. | Each new endpoint must declare an action. CI checks that the chart's policy copy is identical. |
| 9 | No Redis, Kafka or S3 | At the measured load (see [operations.md](operations.md#capacity)) PostgreSQL and in-process limits were enough. Each would add an operational dependency without a measured need. | No distributed rate limiting. Collection is a scheduled job with a database claim, not a queue with backpressure. |
| 10 | Prometheus metrics on a separate management port | Metrics are not meant for tenants and must not be exposed through the web app. | Port 8081 must be kept off public networks. The chart's NetworkPolicy limits it. |
| 11 | Tenant isolation also in PostgreSQL row-level security, with the organisation in a session setting | A single forgotten `org_id` filter or an injection through the API's login must not reach another tenant. Setting `role` and `dbf.org` on each borrowed connection keeps one pool for all tenants. | The API logs in as `dbf_api` (owns nothing) and migrations run as the owner, so deployments need two database logins. Background jobs must declare their scope (`DbScope.asOrg`/`asSystem`); an unscoped query sees no rows. |
| 12 | TOTP and rotating refresh tokens in the API instead of an external identity provider | No extra service to run, and reuse detection gives a signal a stolen token was replayed. | No SSO or recovery codes. Access tokens stay short (15 minutes) because they cannot be revoked. |
| 13 | Per-address rate limits in memory, per API instance | Stops password spraying and request floods without adding Redis (ADR 9). | With N replicas the effective limit is N times the setting. The client address depends on the proxy chain (security.md). |
| 14 | Retention by dropping month partitions, with a checkpoint per chain, run by owner-defined functions | Dropping a partition is cheap and needs no row deletes through the append-only trigger. Collection time is made strictly increasing along each chain, so a month is always a clean prefix. The application role may trigger retention but not choose the period. | Retention granularity is a month. The checkpoint table and the security log, not the deleted rows, prove what was removed. Partitions must exist ahead of time (created hourly, two months ahead). |
| 15 | Traces through Micrometer Observation with the OpenTelemetry SDK, exported over OTLP; metrics stay on Prometheus scraping | One instrumentation point gives both a span and a duration histogram, and Spring already observes HTTP, security and scheduled jobs. OTLP works with any collector or backend. | Off by default; when on, ids of tenants and incidents leave the API for the tracing backend. JDBC calls and the web app are not traced, so a span shows time spent in an operation, not in which query. The OTLP metrics push that the starter brings is excluded. |

## Threat model

The stated security requirements, threats, controls and the test behind each claim are in [security.md](security.md). In short:

- **Tenant breakout**: the organisation is resolved server-side and every query is scoped by `org_id`; underneath, forced
  row-level security under a non-owner login refuses other tenants' rows. Acceptance tests try cross-tenant reads and writes on
  every resource type and try to escape the database role.
- **Hostile targets and SSRF**: target hosts are resolved and checked: link-local (cloud metadata), wildcard and multicast addresses are always refused, and loopback, private, unique-local and CGNAT ranges are refused unless private targets are allowed.
  The connection is read-only, superuser roles are refused, and timeouts apply. The address check runs again on the socket at connect time, so DNS rebinding cannot swap in a refused address.
- **Evidence tampering**: the append-only trigger and hash chain detect edits, reordering and removals from the start. Someone
  with full database rights can still rewrite the whole chain, and deletions from the end are not detected.
- **Prompt injection through database content**: the AI receives sanitised, size-capped data marked as untrusted. Its tools are
  bound to one incident, its citations are checked, and suggested SQL is never executed.
- **Credential exposure**: target passwords are AES-256-GCM encrypted with a rotating key ring and never returned. JWT and key
  secrets come from the environment. Service-account keys are stored as SHA-256.
- **Replay escape**: replay-db sits on an internal network with resource caps and a dedicated role. A replay refuses to run if
  the replay instance is also registered as a monitored target.
