# Changelog

Notable changes, newest first. Dates are commit dates.

## 2026-12-26
- README rewritten with screenshots, quick start and an architecture diagram.

## 2026-12-24
- **Tracing and Grafana:** OpenTelemetry traces (off by default), a Grafana dashboard and an optional local Prometheus, Jaeger and Grafana stack.
- **Dashboard rebuild:** accessible Next.js dashboard (Tailwind CSS, shadcn/ui), browser sessions with an httpOnly refresh cookie, two-step sign-in setup, Playwright end-to-end tests with axe accessibility scans.
- **Evidence retention:** monthly partitions; old months are dropped after a checkpoint, so the hash chain still verifies.
- **Security hardening:** PostgreSQL row-level security, TOTP two-step sign-in, rotating refresh tokens, rate limits, CSP with nonces, secret and vulnerability scanning in CI.

## 2026-12-23
- **Research:** lock-reconstruction experiment, demo incident scripts and final documentation.
- **Phase 10, production readiness:** Helm chart, metrics and alert rules with runbooks, backups, load test, CI.
- **Phase 9, enterprise security:** roles, default-deny policy (built in or OPA), service accounts, secret rotation, hash-chained security log, mTLS to the database.
- **Phase 8, AI investigation copilot:** read-only tools bound to one incident, citation checks, SQL review, full audit trail. Off by default.

## 2026-12-21
- **Phase 7, root-cause reports:** fixed rules over stored evidence, stored with a checksum.

## 2026-11-28
- **Phase 6, replay:** lock chain, deadlock and plan-change scenarios rebuilt in an isolated database.

## 2026-11-23
- **Phase 5, query performance:** before/after comparison by `queryid`, plan capture.

## 2026-11-19
- **Phase 4, lock graphs:** wait-for graphs, root blockers, chains and cycles from stored snapshots.

## 2026-11-16
- **Phase 3, evidence recorder:** hash-chained snapshots per instance.
- **Phase 2:** live activity view.
- **Phase 1:** accounts, organisations, encrypted instance registration, connection test.
