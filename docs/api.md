# DBForensics API reference

Base path `/api/v1`, JSON in and out. The web app forwards `/api/*` to the API, so the same paths work at
`http://localhost:3000/api/v1/...` and directly against the API on port 8080.

This list was written from the controller sources (`apps/api/src/main/java/io/dbforensics/*Controller.java`). There is no
generated OpenAPI document yet; when a controller changes, update this file.

## Conventions

- **Authentication**: `Authorization: Bearer <token>`. People get a 15-minute token from `POST /auth/login`. Service accounts
  exchange a key at `POST /auth/token`.
- **Organisation**: never sent by the caller. The server reads it from the caller's membership on every request, so one caller
  can only ever reach their own organisation's data. An id that belongs to another organisation returns 404, not 403.
- **Authorisation**: every handler declares one action (`@Policy.Requires`). The policy in
  `apps/api/src/main/resources/policy/data.json` decides which roles may perform it. A handler that declares no action is refused.
  The Roles column below abbreviates: A = `ORGANISATION_ADMIN`, I = `INVESTIGATOR`, V = `VIEWER`, Au = `AUDITOR`.
  Some actions are for people only, never for service accounts; they are marked "person".
- **Errors**: RFC 9457 problem details (`{"status":400,"detail":"..."}`). Validation failures return 400, a missing login
  returns 401, a refused action returns 403, and another organisation's id returns 404. Login lockout, a rate limit and a second concurrent AI investigation return 429 (with `Retry-After` in seconds). A request body over 1 MiB returns 413.
- **Rate limits**: per client address, 30 requests a minute to `/api/v1/auth/*` and 600 a minute to the rest of the API
  (`DBF_RATE_LIMIT_AUTH_PER_MINUTE`, `DBF_RATE_LIMIT_API_PER_MINUTE`). The address is the one the web app's proxy forwards
  (see [security.md](security.md)).
- **Limits**: lists are capped server-side (for example 50 incidents, 50 rows per snapshot section). There is no pagination
  cursor yet.

## Authentication

| Method | Path | Body | Notes |
|---|---|---|---|
| POST | `/auth/register` | `{email, password}` (password 12 to 128 characters) | Open self-registration. The new account can do nothing until it creates or joins an organisation. |
| POST | `/auth/login` | `{email, password, otp?}` | Returns `{accessToken, expiresIn, refreshToken, refreshExpiresIn}` (seconds). With MFA on and no `otp`, a correct password gets 401 `mfa_required`; send the same request again with the 6-digit code. A wrong code counts as a failed login. After 5 failures in 15 minutes the account is locked for 15 minutes. |
| POST | `/auth/refresh` | `{refreshToken}` | Returns a new access token and a new refresh token; the old refresh token stops working. Each refresh token lasts 8 hours and a sign-in at most 7 days. Presenting a refresh token a second time revokes the whole sign-in and records a `SECURITY_ALERT`. 401 for an unknown, expired, reused or revoked token, or a disabled account. |
| POST | `/auth/logout` | `{refreshToken}` | Revokes the sign-in the token belongs to. Always 204. Access tokens already issued stay valid until they expire (15 minutes). |
| POST | `/auth/token` | `{key}` | Exchanges a service-account key for a 15-minute token bound to that key (no refresh token). |
| GET | `/auth/mfa` | | `{enabled, pending}` for the signed-in person. |
| POST | `/auth/mfa/setup` | | Returns `{secret, otpauthUri}` for an authenticator app. Not used for sign-in until confirmed. 409 if MFA is already on. |
| POST | `/auth/mfa/enable` | `{otp}` | Confirms the pending secret with a current code (422 if wrong). Signs out every other sign-in of this person. |
| POST | `/auth/mfa/disable` | `{password, otp}` | Needs both; 422 if either is wrong. Signs out every sign-in of this person. |

The MFA endpoints are for people only (a service-account token gets 403). Each code is accepted once: a code already used
for this account (or an older one) is refused even within its 30-second window. The secret is stored encrypted with the
same key ring as target passwords.

## Organisation and people

| Method | Path | Action | Roles |
|---|---|---|---|
| POST | `/organisations` `{name}` | `org.create` | a signed-in person with no organisation; they become its admin |
| GET | `/organisations` | `org.read` | all |
| GET | `/organisations/members` | `members.read` | A, Au |
| POST | `/organisations/members` `{email, role}` | `members.manage` | A (person) |
| PUT | `/organisations/members/{id}/role` `{role}` | `members.manage` | A (person) |
| DELETE | `/organisations/members/{id}` | `members.manage` | A (person); the last admin cannot be removed |
| GET | `/service-accounts` | `service_accounts.read` | A, Au |
| POST | `/service-accounts` `{name, role, ttlDays}` | `service_accounts.manage` | A (person); role INVESTIGATOR, VIEWER or AUDITOR; the key is shown once |
| POST | `/service-accounts/{id}/keys` `{ttlDays}` | `service_accounts.manage` | A (person); at most two live keys |
| DELETE | `/service-accounts/{id}/keys/{keyId}` | `service_accounts.manage` | A (person) |
| DELETE | `/service-accounts/{id}` | `service_accounts.manage` | A (person) |
| GET | `/security/events` | `security.read` | A, Au |
| GET | `/security/events/verify` | `security.read` | A, Au; recomputes the hash chain |
| GET | `/security/status` | `security.read` | A, Au |

## Monitored instances and evidence

| Method | Path | Action | Roles |
|---|---|---|---|
| POST | `/instances` `{name, host, port, database, username, password, sslmode}` | `instance.write` | A |
| GET | `/instances`, `/instances/{id}` | `instance.read` | all (the password is never returned) |
| POST | `/instances/{id}/test-connection` | `instance.test` | A, I |
| POST | `/instances/{id}/credentials` `{username?, password}` | `instance.write` | A |
| GET | `/instances/{id}/activity` | `evidence.read` | all; a live snapshot that is not stored |
| POST | `/instances/{id}/collectors/start`, `/collectors/stop` | `collector.control` | A, I |
| POST | `/instances/{id}/collect` | `collector.control` | A, I; takes one snapshot and appends it to the evidence chain |
| GET | `/evidence/{id}` | `evidence.read` | all |
| GET | `/instances/{id}/evidence/verify` | `evidence.read` | all; recomputes the instance's hash chain |
| GET | `/evidence/{id}/lock-graph` | `evidence.read` | all; the wait-for graph of one snapshot |

## Incidents, analysis and replay

| Method | Path | Action | Roles |
|---|---|---|---|
| POST | `/incidents` `{instanceId, title, windowStart, windowEnd}` | `incident.write` | A, I; the window can be at most 24 hours |
| GET | `/incidents` | `incident.read` | all |
| GET | `/incidents/{id}/timeline` | `incident.read` | all |
| GET | `/incidents/{id}/dependency-graph` | `incident.read` | all; every blocking episode in the window |
| GET | `/incidents/{id}/queries` | `query.read` | all; the window compared with the window before it |
| POST | `/instances/{id}/plans` `{queryId}` | `plan.capture` | A, I; `EXPLAIN (GENERIC_PLAN)` of a statement the server recorded |
| GET | `/evidence/{id}/plan-summary` | `query.read` | all |
| POST | `/incidents/{id}/reports` | `report.create` | A, I; runs the deterministic root-cause rules |
| GET | `/incidents/{id}/reports`, `/reports/{id}` | `report.read` | all; the checksum is re-checked on read |
| POST | `/replays` `{scenario, seed?, depth?, repeat?, incidentId?}` | `replay.run` | A, I; scenario LOCK_CHAIN, DEADLOCK or SLOW_QUERY |
| GET | `/replays`, `/replays/{id}` | `replay.read` | all |

## AI copilot (off unless `DBF_AI_PROVIDER` is set)

| Method | Path | Action | Roles |
|---|---|---|---|
| GET | `/ai/status` | `ai.read` | all |
| POST | `/ai/incidents/{id}/investigate` | `ai.investigate` | A, I |
| GET | `/ai/incidents/{id}/investigations`, `/ai/investigations/{id}`, `/ai/investigations/{id}/audit` | `ai.read` | all |
| POST | `/ai/investigations/{id}/sql/{index}/decision` `{decision, note?}` | `ai.sql.decide` | A, I (person); this only records the decision, DBForensics never runs the SQL |

## Management port (8081, not exposed through the web app)

| Path | Notes |
|---|---|
| `/actuator/health`, `/actuator/health/liveness`, `/actuator/health/readiness` | probes |
| `/actuator/prometheus` | metrics; keep port 8081 off the public network (see [operations.md](operations.md)) |
