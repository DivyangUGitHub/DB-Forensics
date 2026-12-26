<div align="center">

# DBForensics

**A flight recorder for PostgreSQL incidents.**

It records what your database was doing while it stalled, keeps that record tamper-evident,
and tells you who blocked whom, which query changed and why, with every finding pointing at the evidence behind it.

[![CI](https://github.com/DivyangUGitHub/DB-Forensics/actions/workflows/ci.yml/badge.svg)](https://github.com/DivyangUGitHub/DB-Forensics/actions/workflows/ci.yml)
![Java 25](https://img.shields.io/badge/Java-25-orange)
![Spring Boot 4](https://img.shields.io/badge/Spring%20Boot-4.1-6DB33F)
![Next.js 16](https://img.shields.io/badge/Next.js-16-black)
![PostgreSQL 18](https://img.shields.io/badge/PostgreSQL-18-336791)
![WCAG 2.2 AA](https://img.shields.io/badge/axe-WCAG%202.2%20AA-2e7d32)

[Quick start](#quick-start) · [Features](#features) · [Architecture](#architecture) · [Security](#security) · [Tests](#tests) · [Docs](#documentation) · [Limits](#honest-limits)

![Incident timeline](docs/images/incident-timeline.png)

</div>

## The problem

When a PostgreSQL database stalls, the evidence disappears within seconds. Lock waits end, sessions disconnect, counters move on.
By the time someone opens a terminal, all that's left is "it was slow around 10:52".

DBForensics records read-only runtime evidence *while* the incident happens and chains every snapshot with SHA-256, so the
record can be checked later. Everything after that (lock graphs, query comparisons, replays, root-cause reports, the optional AI)
works on that stored evidence, never on guesses.

## Features

| | |
|---|---|
| 🔗 **Tamper-evident evidence** | Snapshots from `pg_stat_activity`, `pg_locks`, `pg_stat_database` and `pg_stat_statements`, appended to a per-instance hash chain. **Verify chain** recomputes it. |
| 🌳 **Lock dependency graphs** | Who blocked whom, root blockers, chain depth, cycles, and the worst moment of each incident, rebuilt from stored snapshots. |
| 📈 **Query regressions** | The incident window is compared with the window before it, by `queryid`. Query text is never stored. Capture a plan for one statement. |
| 🧪 **Incident replay** | Rebuilds a lock chain, deadlock or plan change on synthetic data in an isolated database, and checks that it reproduces. |
| 📄 **Root-cause reports** | Fixed rules (deadlock, long transaction blocking, connection saturation, lock contention, query regression, plan change), each with confidence, evidence ids and alternative explanations. Stored with a checksum. |
| 🤖 **AI copilot (optional, off)** | A model reads one incident's evidence through five read-only tools. It never gets credentials, SQL, a shell or network access. Every step is audited. |
| 🛡️ **Enterprise security** | Roles, default-deny policy (built in or OPA), PostgreSQL row-level security, TOTP two-step sign-in, rotating refresh tokens, service accounts, a hash-chained security log. |
| 🗓️ **Retention** | Monthly partitions. Old months are dropped after a checkpoint, so the chain still verifies. Months under an incident are kept. |
| 📊 **Observability** | Prometheus metrics, 8 alert rules with runbooks, a Grafana dashboard and OpenTelemetry traces. |

<table>
<tr>
<td width="50%"><img src="docs/images/overview.png" alt="Overview: instances, recent incidents, instance health and protection status"></td>
<td width="50%"><img src="docs/images/incident-locks.png" alt="Lock tree: a root blocker with sessions waiting behind it"></td>
</tr>
<tr>
<td align="center"><sub>Overview</sub></td>
<td align="center"><sub>Blocking tree of an incident</sub></td>
</tr>
</table>

## Quick start

You need Docker (Docker Desktop on Windows or macOS).

```bash
git clone https://github.com/DivyangUGitHub/DB-Forensics.git
cd DB-Forensics
cp .env.example .env        # fill every value; the file lists the openssl commands
docker compose up -d --build
```

Open **http://localhost:3000**, create an account and an organisation, then register the bundled demo database:

| Field | Value |
|---|---|
| Host | `target-db` |
| Port | `5432` |
| Database | `postgres` |
| User | `dbf_monitor` |
| Password | your `MONITOR_DB_PASSWORD` |
| SSL mode | `disable` |

Switch its collector on, then cause a real incident:

```bash
scripts/demo-incident.sh lock-chain 60   # one session holds a row lock, three queue behind it
scripts/demo-incident.sh deadlock        # PostgreSQL aborts one of two transfers
scripts/demo-incident.sh regression      # same query with, then without, an index (~3 min)
```

Open an incident over that time window and look at the timeline, locks, queries and report.
What you should see at each step is in [docs/demo.md](docs/demo.md).

<details>
<summary><b>Optional: Prometheus, Grafana and Jaeger</b></summary>

```bash
# in .env: GRAFANA_ADMIN_PASSWORD=<something long>, and DBF_TRACING_ENABLED=true for traces
docker compose --profile observability up -d
```

Grafana http://127.0.0.1:3001 (user `admin`) · Jaeger http://127.0.0.1:16686 · Prometheus http://127.0.0.1:9090

![Grafana dashboard](docs/images/grafana.png)
</details>

<details>
<summary><b>Optional: OPA policy engine, mTLS to the database, Kubernetes</b></summary>

- OPA: `DBF_POLICY_ENGINE=opa` and `docker compose --profile opa up -d`.
- mTLS to the metadata database: `scripts/dev-certs.sh` and `docker-compose.tls.yml`.
- Kubernetes: Helm chart in `deploy/helm/dbforensics`. Guide: [docs/deployment.md](docs/deployment.md).
</details>

## Architecture

```mermaid
flowchart LR
    U([Browser]) -->|HTTPS at your ingress| W[Next.js dashboard<br/>CSP nonce, session cookie]
    W -->|/api proxy| A[Spring Boot API<br/>Java 25]
    A -->|fixed read-only SQL<br/>pg_monitor role| T[(Monitored<br/>PostgreSQL)]
    A -->|row-level security<br/>restricted login| M[(Metadata DB<br/>hash-chained evidence)]
    A -->|synthetic data only| R[(Isolated<br/>replay DB)]
    A -.->|optional, off| L[AI provider]
    A -.->|optional| O[OPA]
    A -.->|metrics / traces| P[Prometheus · Jaeger · Grafana]
```

1. **Collect**: every 15 s a collector reads one snapshot with fixed SQL and appends it to the instance's hash chain.
2. **Investigate**: an incident is a time window. Its lock graph, query changes and report are computed from the stored chain, not the live database.
3. **Prove**: each report pins a digest of the evidence it used. The same evidence gives the same findings.

| Layer | Stack |
|---|---|
| API | Java 25, Spring Boot 4.1, JdbcClient, Flyway, Micrometer, OpenTelemetry |
| Web | Next.js 16, React 19, TypeScript, Tailwind CSS 4, shadcn/ui (Radix), TanStack Query, Recharts |
| Data | PostgreSQL 18 (metadata, monitored, replay) |
| Deploy | Docker Compose, Helm (restricted pod security, NetworkPolicies, HPA, PDBs), GitHub Actions |
| Tests | JUnit + Testcontainers, Playwright + axe-core, OPA tests, promtool, k6 |

Design decisions and their trade-offs are recorded as 15 ADRs in [docs/architecture.md](docs/architecture.md).

## What's original

- **Evidence that can be checked**: a per-instance hash chain, plus reports that pin the evidence digest they used.
- **Lock reconstruction, measured**: on 450 generated blocking episodes, recall follows min(1, B/Δ) for episode length B and
  snapshot interval Δ, and every observed episode got the right root blocker
  ([docs/research.md](docs/research.md#coverage-attribution-and-dating-450-episodes)).
- **Structural replay**: an incident counts as reproduced when its lock *structure* matches, not its timing.
- **The AI as an untrusted component**: its tools are bound to one incident, citations it didn't fetch are dropped, and suggested
  SQL is reviewed against an allow-list and never run.

Inspired by *Where LLM Agents Get Stuck Debugging Databases: Access More Than Reasoning* (arXiv 2611.17304). DBForensics builds safe
access to runtime state; it does not reproduce that paper's results.

## Security

Every requirement below has a named test in [docs/security.md](docs/security.md) (S1–S28).

- **Tenant isolation, twice**: every query is scoped by organisation, *and* PostgreSQL row-level security applies under a login that owns nothing.
- **Default-deny authorisation**: every endpoint declares the action it needs; one without a declaration is refused.
- **Sign-in**: Argon2id passwords, TOTP two-step sign-in, rotating refresh tokens with reuse detection, lockout and per-address rate limits.
- **Browser**: refresh token in an httpOnly `SameSite=Strict` cookie, access token in memory only, CSRF check, per-request CSP nonce, `X-Frame-Options: DENY`, HSTS.
- **Monitored databases**: encrypted credentials (AES-256-GCM, rotatable), read-only role, superusers refused, SSRF and DNS-rebinding checks.
- **Append-only records**: evidence, reports, the security log and the AI audit trail cannot be changed by the API's own database role.
- **Supply chain**: gitleaks, Trivy and `npm audit` in CI.

No software is unhackable. These controls close the known classes of attack and are tested; no external penetration test has been done.

## Tests

| Suite | What it covers | Command |
|---|---|---|
| API (87 tests) | Unit tests and acceptance tests on real PostgreSQL 18 (Testcontainers): tenant isolation, RLS, MFA, refresh tokens, retention, reports, AI safety checks with a scripted hostile model | `cd apps/api && mvn -B verify` |
| Browser (14 tests) | Against the running stack: sign-up, session cookie across reloads, MFA with real codes, CSP and CSRF, axe WCAG 2.2 AA in light and dark, keyboard, 320 px reflow | `cd apps/web && npx playwright test` |
| Web | Type check, production build, colour contrast of the theme | `npx tsc --noEmit && npm run build && node scripts/check-contrast.mjs` |
| Research | Lock reconstruction accuracy and collector overhead (~17 min) | `mvn -B test -Dtest=ReconstructionExperiment -Dexperiment.reps=5` |

<details>
<summary>Run the API tests without a local Java 25</summary>

From `apps/api`, with Docker Desktop:

```bash
docker run --rm -v "$PWD:/src" -v m2cache:/root/.m2 -v /var/run/docker.sock:/var/run/docker.sock \
  -e TESTCONTAINERS_HOST_OVERRIDE=host.docker.internal -w /src maven:3.9-eclipse-temurin-25 mvn -B verify
```
</details>

## Documentation

| Doc | Read it for |
|---|---|
| [docs/demo.md](docs/demo.md) | A guided walkthrough of three real incidents |
| [docs/architecture.md](docs/architecture.md) | Components, data flow, 15 ADRs, threat model |
| [docs/api.md](docs/api.md) | Endpoints, roles, auth and limits |
| [docs/security.md](docs/security.md) | Every security requirement and the test behind it |
| [docs/deployment.md](docs/deployment.md) | Helm install, values, TLS, what was verified |
| [docs/operations.md](docs/operations.md) | Runbooks, retention, backup and restore, capacity, dashboards and traces |
| [docs/research.md](docs/research.md) | The lock-reconstruction experiment and its results |

## Honest limits

Read these before a production deployment.

- **Snapshots, not a stream.** Anything that starts and ends between two polls (15 s by default) is not recorded. Deadlocks are resolved within about a second, so their cycle is rarely seen; the counter shows one happened.
- **Rules are judgement calls.** Root-cause thresholds (60 s blocker, 300 s transaction, 90 % connections, 2× query time) have not been validated on production incidents.
- **The chain detects edits, not everything.** Someone with full write access can rewrite the whole chain consistently, and removal of the newest records is not detectable. Signed checkpoints are not built.
- **The AI copilot is untested against a real model.** Its safety checks are tested with a scripted hostile model. Enabling it uses a paid API and sends incident evidence (no query text, no credentials) to the provider.
- **Not built:** MFA recovery codes, SSO, invitation emails, KMS-held keys, tracing of database calls and the web app, an S3 evidence archive.
- **TLS** covers API to metadata database. Terminate HTTPS at an ingress for browser, web and API traffic.
- **Not measured:** dashboard load time, storage growth over time. No manual screen-reader pass (axe catches only part of accessibility problems).

## Project structure

```
apps/api/        Spring Boot API, Flyway migrations, policy files, tests
apps/web/        Next.js dashboard and Playwright tests
deploy/helm/     Helm chart, alert rules, Grafana dashboard
deploy/observability/  Prometheus and Grafana provisioning for compose
deploy/loadtest/ k6 load test
database/seed/   init scripts for the compose databases
scripts/         demo incidents, backups, restore check, dev certificates
docs/            everything linked above
```

## Future research

Adaptive sampling while blocking is present, combining snapshots with server lock-wait logs or eBPF, workloads with poolers and
deadlocks, and evaluating the AI copilot against hostile database content with a real model.
Details: [docs/research.md](docs/research.md).
