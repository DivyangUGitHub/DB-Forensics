# DBForensics security

What the deployment promises, how each promise is enforced, and the test that checks it. Run every test with
`mvn -B verify` in `apps/api` (see the README for the Docker command). A requirement with no automated test says so.

## Stated requirements

| # | Requirement | Enforced by | Checked by |
|---|---|---|---|
| S1 | Every API call except sign-in needs a valid token signed by the deployment. | Spring resource server (HS256), `Config` | `AcceptanceTest` (401 without a token), `SecurityAcceptanceTest` (token signed with an unknown secret is 401) |
| S2 | Every API handler declares the action it needs; an undeclared handler is refused. | `Authorization` interceptor, `@Policy.Requires` | `SecurityAcceptanceTest.everyHandlerDeclaresAKnownAction` |
| S3 | Roles grant only their listed actions: viewers cannot write, investigators cannot manage people or instances, auditors read security data but change nothing. | `policy/data.json`, `Policy.Builtin` / OPA | `PolicyTest`, Rego tests in `authz_test.rego` (16), `SecurityAcceptanceTest` (HTTP 403 for each role) |
| S4 | The built-in engine and OPA make the same decision for every role, kind and action; an unreachable OPA denies. | `Policy.Opa` fails closed | `OpaPolicyTest` (all ~500 combinations; OPA 1.23.3 in Testcontainers), and the whole `SecurityAcceptanceTest` runs with OPA as the live engine |
| S5 | One organisation cannot see or change another's data. | `org_id` in every query (`Tenants`), and PostgreSQL row-level security underneath (S19) | `AcceptanceTest` (404 across organisations for each resource type) |
| S6 | Role changes, removals, disabled accounts and revoked service keys apply on the next request. | `Tenants` reads the caller from the database per request | `SecurityAcceptanceTest` (removed member 403; revoked key 401; disabled account 401) |
| S7 | An organisation always keeps an administrator. | `MemberController.requireAnotherAdmin` (row locks) | `SecurityAcceptanceTest` (409 on demoting or removing the last admin) |
| S8 | Service accounts are never administrators and cannot approve AI-suggested SQL or manage people. | DB constraint `users_service_not_admin`; `human_only` in policy | `PolicyTest`, `SecurityAcceptanceTest` (400 for admin role; 403 on SQL decision) |
| S9 | Service-account keys are shown once, stored only as SHA-256, expire, and can be rotated (two live keys) and revoked. | `ServiceAccountController`, `AuthController.exchange` | `SecurityAcceptanceTest` (key absent from list and database; third key 409; revoked key refused) |
| S10 | Five failed logins for one email lock it for 15 minutes, even with the right password. | `AuthController.login` | `SecurityAcceptanceTest` (429 with `Retry-After: 900`) |
| S11 | Security-relevant actions are recorded in a per-organisation hash chain that cannot be edited through the database user's normal path, and edits made around the trigger are detected. | `SecurityLog`, trigger `security_events_append_only` | `SecurityAcceptanceTest` (expected event kinds present, no secrets in the log, delete refused, edit detected at the right sequence number, chain verifies again when restored) |
| S12 | Repeated refusals for one caller raise an alert. | `SecurityLog.denied` (10 in 5 minutes) | `SecurityAcceptanceTest` (`SECURITY_ALERT` present) |
| S13 | Stored target passwords are encrypted (AES-256-GCM) under a key ring; rotating the key re-encrypts every row and old values stay readable until then. | `CredentialCipher`, `SecretRotation` | `CredentialCipherTest` (6), `SecurityAcceptanceTest` (row under old key re-encrypted; collection still works) |
| S14 | During a JWT secret rotation, tokens signed with the previous secret keep working until they expire. | `Config.jwtDecoder` | `SecurityAcceptanceTest` |
| S15 | The metadata database connection can require mutual TLS: certificate-only authentication, server certificate and host name verified, unencrypted and certificate-less connections refused. | `docker-compose.tls.yml`; `DBF_REQUIRE_DB_TLS` start check | `TlsTest` (5 cases against PostgreSQL 18), `PolicyTest.metadataDbTlsCheckAcceptsOnlyVerifiedModes` |
| S16 | A backup restores to an identical database whose evidence and security chains verify and whose append-only triggers still hold. | `scripts/backup.sh`, `scripts/restore-check.sh` | `SecurityAcceptanceTest.backupAndRestore` (pg_dump/pg_restore, every table compared row for row) |
| S17 | Secrets never leave the API: no password, key or token appears in responses or the security log. | Response records omit them; events store prefixes only | `AcceptanceTest`, `SecurityAcceptanceTest` |
| S18 | The AI copilot never receives credentials or execution tools (Phase 8). | `Copilot`, `SqlReview` | `CopilotTest`, `AcceptanceTest` (hijacked-model run) |
| S19 | Tenant isolation holds even if an application query forgets its `org_id` filter: PostgreSQL itself hides and refuses other organisations' rows. | Migration `V8`: `FORCE ROW LEVEL SECURITY` with policy `tenant_isolation` on 10 tables; every connection runs as role `dbf_app` with `dbf.org` set from the caller (`ScopedDataSource`, `DbScope`); the API logs in as `dbf_api`, which owns nothing and cannot bypass RLS. The API refuses to start if this is not in force (`DBF_REQUIRE_RLS`, default true). | `SecurityAcceptanceTest.tenantRowsAreIsolatedByTheDatabaseItself` (unscoped reads see 0 rows, cross-tenant insert refused by `WITH CHECK`, `reset role`/`set role` to the owner, `alter table` and `no force row level security` all refused) |
| S20 | Evidence, reports, the security log and the AI audit trail are append-only for the API's database role, not only by trigger. | `V8` grants `dbf_app` only `select, insert` on those tables | same test (update and delete refused with permission denied) |
| S21 | People can turn on TOTP two-factor sign-in; each code works once; turning it on or off needs a current code (and the password to turn off) and signs out every session. | `Totp` (RFC 6238), `MfaController`, `AuthController.login`, `users.mfa_last_step` | `TotpTest` (RFC 6238 test vectors), `SecurityAcceptanceTest.mfaRefreshTokensAndRequestLimits` |
| S22 | Refresh tokens rotate on every use, are stored only as SHA-256, last 8 hours (a sign-in at most 7 days), and a reused token revokes the whole sign-in and raises `SECURITY_ALERT`. Logout revokes it. | `Sessions`, table `refresh_tokens` (`V9`) | same test |
| S23 | Per client address: 30 requests a minute to sign-in endpoints, 600 a minute elsewhere (429 with `Retry-After`); request bodies over 1 MiB are refused (413). | `RequestLimits`; the client address comes from `X-Forwarded-For` written by the web proxy (`server.forward-headers-strategy: native`) | `RequestLimitsTest`, `SecurityAcceptanceTest` (413) |
| S24 | Monitored-database connections cannot be steered at private or special addresses by DNS rebinding: the address checked is the address the socket actually connects to, including IPv4 hidden in IPv6 (mapped, NAT64, 6to4). | `GuardedSocketFactory`, `TargetValidator.checkAddress` | `TargetValidatorTest` |
| S25 | Pages only run scripts the server rendered (per-request CSP nonce, `strict-dynamic`, no `unsafe-inline` for scripts), cannot be framed, and pin HTTPS behind TLS. | `apps/web/proxy.ts`, `next.config.mjs` (HSTS, COOP, CORP, Permissions-Policy, `X-Frame-Options: DENY`) | Playwright `e2e/security.spec.ts` (nonce differs per request and is on every script tag, no `unsafe-inline` for scripts, headers) |
| S26 | No committed secret, no HIGH/CRITICAL dependency vulnerability with a known fix, no Dockerfile misconfiguration, no high npm advisory. | CI job `security-scan` (gitleaks 8.30.1, Trivy 0.77.0, `npm audit`) | Run locally on 2026-12-23: gitleaks found no leaks in 30 commits; Trivy found 4 CRITICAL and 3 HIGH in Spring Boot 4.1.2, Tomcat 11.0.27 and Bouncy Castle 1.81, fixed by moving to Boot 4.1.3, Tomcat 11.0.30 and Bouncy Castle 1.87; `npm audit`: 0 |
| S27 | Expiring old evidence never leaves a chain unverifiable or silent: each removed run is checkpointed (append-only, even for the owner) and logged in the security chain; the application role cannot shorten retention, write checkpoints or drop partitions; evidence of an incident is held. | Migration `V10` (`evidence_apply_retention`, `evidence_ensure_partitions`, owner-only `evidence_policy`), `EvidenceRetention`, `EvidenceService.verify` | `SecurityAcceptanceTest.evidenceRetentionKeepsTheChainVerifiable` (held by an incident; removed after; verifies from the checkpoint with the same head; collection continues; app role refused; owner cannot edit a checkpoint; a forged checkpoint is detected) |
| S28 | Page scripts never hold a refresh token: it lives in an httpOnly, `SameSite=Strict` cookie scoped to `/session`; the access token is kept in memory only. The session endpoints refuse requests without `X-DBF-Session: 1` from the same origin (CSRF), and only one tab refreshes at a time, so token rotation never trips reuse detection. Turning two-step sign-in on or off signs the page out at once. | `apps/web/app/session/[action]/route.ts`, `apps/web/lib/session.tsx` (Web Locks) | Playwright `e2e/auth.spec.ts` (cookie flags, nothing in `document.cookie` or storage, reload, sign-out, `next` cannot leave the site), `e2e/security.spec.ts` (403 without the header or from another origin), `e2e/mfa.spec.ts` |

Checked by hand on 2026-12-23 against the local compose stack (not automated):
- `docker-compose.tls.yml`: the API connected with 10 pooled sessions, all TLSv1.3 with client DN `/CN=dbf`. `psql` without a
  client certificate and over plain TCP were both refused by the server.
- `DBF_POLICY_ENGINE=opa` with `--profile opa`: `/security/status` reported `opa`; with the OPA container stopped every
  request was refused (403).
- `scripts/backup.sh` then `scripts/restore-check.sh` on the development database: every table matched.

## Roles

| Action | ADMIN | INVESTIGATOR | VIEWER | AUDITOR |
|---|---|---|---|---|
| Read instances, evidence, incidents, reports, queries, replays, AI results | yes | yes | yes | yes |
| Test connections, collect evidence, open incidents, reports, capture plans, replays, AI investigations | yes | yes | no | no |
| Approve or reject AI-suggested SQL (people only) | yes | yes | no | no |
| Register instances, rotate their credentials | yes | no | no | no |
| Read members, service accounts, security log and status | yes | no | no | yes |
| Manage members and service accounts (people only) | yes | no | no | no |

The source of truth is `apps/api/src/main/resources/policy/data.json`.

## Operations

- **Rotate the credential encryption key**: generate a key (`openssl rand -base64 32`), set `DBF_ENCRYPTION_KEYS_PREVIOUS` to the
  current `DBF_ENCRYPTION_KEY`, set `DBF_ENCRYPTION_KEY` to the new one, restart the API. Check that `credentialsOnOlderKeys` in
  `GET /api/v1/security/status` is 0 (a `CREDENTIAL_KEY_ROTATED` event is logged per organisation), then clear the previous key.
  Backups taken before the rotation need the old key to read their credentials.
- **Rotate the JWT secret**: set `DBF_JWT_SECRET_PREVIOUS` to the current value and `DBF_JWT_SECRET` to a new one (32+ bytes),
  restart, and clear the previous value after 15 minutes (token lifetime).
- **Rotate a service-account key**: create a second key, deploy it to the workload, revoke the first.
- **Respond to a `SECURITY_ALERT`**: the event names the actor; check their recent `ACCESS_DENIED` events, then change their role,
  remove them or revoke their key. Ship the `dbforensics.security` log category to your SIEM for alerting outside the app.
- **Backups**: `scripts/backup.sh` writes `backups/*.dump` and a SHA-256. Run `scripts/restore-check.sh <dump>` regularly; it
  restores into a scratch database and compares. Store the encryption key apart from the backups.

## Kubernetes deployment

What the Helm chart (`deploy/helm/dbforensics`, guide in [deployment.md](deployment.md)) adds, and how it was checked on k3s v1.34.1:

- **Pod security**: every pod runs as non-root with the `RuntimeDefault` seccomp profile, no privilege escalation, all
  capabilities dropped and a read-only root filesystem (writable `emptyDir` only where needed); no service-account token is
  mounted. A server-side dry run of `pod-security.kubernetes.io/enforce=restricted` on the release namespace raised no
  warnings for any pod (API with OPA sidecar, web, PostgreSQL, backup and test pods).
- **Network**: NetworkPolicies deny ingress to every pod of the release except web from the ingress controller
  (`networkPolicy.webFrom`), API port 8080 from web (and the `helm test` pod), API port 8081 (health, metrics) from the
  namespaces in `networkPolicy.metricsNamespaceSelector`, and PostgreSQL from the API and backup pods. Checked: an unlabelled pod
  in the same namespace and one in another namespace could not connect to the API; the test pod could. Egress is not restricted,
  because monitored databases can be anywhere.
- **Secrets**: the chart only references an existing Secret (`existingSecret`); it never generates or templates secret values.
  The database client key is mounted with mode 0440.
- **Metrics** are served only on port 8081, which the ingress never routes (checked: `/actuator/prometheus` through the ingress
  is 404).
- **Policy**: with `policy.engine=opa` the sidecar loads the chart's copy of `authz.rego` and `data.json`; CI fails if that copy
  differs from the API's. The API talks to OPA over localhost inside the pod.
- Not covered: image signing and admission control, image vulnerability scanning, egress restrictions, a service mesh for TLS
  between web and API inside the cluster, and Kubernetes RBAC for the people who operate the cluster.

## Known limits

- Nothing is unhackable. These controls close the known classes of attack listed above; they have not been checked by an
  external penetration test.
- The hash chains detect edits made around the database trigger by someone who cannot also recompute the chain. A database
  superuser can rewrite a chain consistently; signed or externally anchored checkpoints are not built. Removal of the newest
  events is not detectable from the chain alone.
- The security event is written in its own transaction just before the change it describes commits; if that commit then fails,
  the log records an action that did not happen.
- Lockout is per email, so an attacker can lock someone out for 15 minutes. The per-address limits (S23) slow this down.
- Per-address limits trust the address the web proxy forwards. The proxy takes the entry `TRUSTED_PROXY_HOPS` (default 1) from
  the right of `X-Forwarded-For`. Behind an ingress that appends the peer address this is the real client. With the web app
  exposed directly, a client can send its own header and pick its own key. The API also trusts `X-Forwarded-For` from private
  addresses, so anything that can reach port 8080 directly on a private network can do the same (Helm's NetworkPolicy lets
  only the web pods reach it; compose binds it to 127.0.0.1).
- MFA has no recovery codes and an administrator cannot reset another person's MFA: a person who loses their authenticator
  needs a database operator to clear `mfa_secret_enc`. No SSO, KMS or OIDC federation for workloads.
- Access tokens (15 minutes) are not revoked by logout; only refresh tokens are.
- Row-level security protects against application query mistakes and SQL injection through the API's own login. It does not
  protect against the database owner or a superuser, which Flyway uses for migrations.
- TLS is only on the API to metadata database connection; terminate TLS at the ingress ([deployment.md](deployment.md)). Web
  to API and API to OPA stay plain HTTP inside the cluster.
- Container images are not yet scanned or signed in CI; the Trivy job scans the repository (dependencies, Dockerfiles, chart).
