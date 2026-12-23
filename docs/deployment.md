# Deploying DBForensics on Kubernetes

This guide installs DBForensics with the Helm chart in `deploy/helm/dbforensics`. The same steps were run on a fresh
k3s v1.34.1 cluster (single node, in Docker) for this release; see [Verified](#verified) for what that covered.
For a single machine without Kubernetes, use `docker compose` as described in the README.

## What gets installed

| Part | Kind | Notes |
|---|---|---|
| API (Spring Boot) | Deployment, 2 replicas | Port 8080 (API) and 8081 (health, Prometheus metrics). Read-only root filesystem, non-root. Optional OPA sidecar. |
| Web (Next.js) | Deployment, 2 replicas | Port 3000. Serves the UI and forwards `/api/*` to the API service, so the API is never exposed directly. |
| PostgreSQL 18 | StatefulSet, 1 replica | Optional (`postgresql.enabled`). No replication: for evaluation and small installs. |
| Backup | CronJob | Nightly `pg_dump` of the bundled PostgreSQL to its own volume. See [operations.md](operations.md#backup-and-restore). |
| NetworkPolicy | ingress only | Web from the ingress controller, API only from web, PostgreSQL only from API and backup. |
| PodDisruptionBudget, HPA, Ingress, ServiceMonitor, PrometheusRule | optional | See `values.yaml`. |

The API runs Flyway migrations at startup, so a new version's schema change is applied by its first pod. Several
replicas are safe: scheduled collection is claimed per instance in the database, so one instance is polled once per
interval whatever the replica count.

## Prerequisites

- Kubernetes 1.30 or newer (the pods use the `sleep` pre-stop action) and `kubectl` access to a namespace.
- Helm 3.15 or newer (verified with 3.18.4).
- A default StorageClass, if the bundled PostgreSQL is used (two volumes: data 10 GiB, backups 20 GiB by default).
- A CNI that enforces NetworkPolicy (Calico, Cilium, the k3s default). Without one the policies are accepted but do nothing.
- An ingress controller, to reach the UI from outside the cluster.
- A registry your cluster can pull from, or a way to load images into the nodes.
- `openssl` to generate secrets.

## 1. Build the images

From the repository root:

```sh
docker build -t REGISTRY/dbforensics-api:0.1.0 apps/api
docker build -t REGISTRY/dbforensics-web:0.1.0 apps/web
docker push REGISTRY/dbforensics-api:0.1.0
docker push REGISTRY/dbforensics-web:0.1.0
```

The web image has no build-time settings: it reads `API_URL` when it starts (the chart points it at the API service).
On `main`, CI pushes both images to `ghcr.io/<owner>/dbforensics-{api,web}:<commit sha>`.

For a local cluster without a registry, load the images instead: `kind load docker-image ...`, `k3d image import ...`,
or for k3s `docker save IMAGE | ctr -n k8s.io images import -` on the node.

## 2. Create the namespace and the secret

The chart never generates or stores secrets itself. It needs one Secret with these keys:

```sh
kubectl create namespace dbforensics
kubectl -n dbforensics create secret generic dbforensics-secrets \
  --from-literal=DB_PASSWORD="$(openssl rand -hex 24)" \
  --from-literal=DB_APP_PASSWORD="$(openssl rand -hex 24)" \
  --from-literal=DBF_JWT_SECRET="$(openssl rand -base64 48)" \
  --from-literal=DBF_ENCRYPTION_KEY="$(openssl rand -base64 32)"
```

- `DB_PASSWORD`: the schema owner's password, used only for migrations. With the bundled PostgreSQL it is also that
  server's superuser password.
- `DB_APP_PASSWORD`: the API's own database login (`database.appUser`, default `dbf_api`). That role owns nothing and cannot
  bypass row-level security, so tenant isolation and the append-only tables hold even if a session resets its role.
- `DBF_JWT_SECRET`: signs access tokens (at least 32 bytes).
- `DBF_ENCRYPTION_KEY`: encrypts monitored databases' credentials (32 bytes, base64). **Losing it makes the stored
  credentials unreadable**: keep a copy outside the cluster, with the database backups.
- Optional: `DBF_JWT_SECRET_PREVIOUS`, `DBF_ENCRYPTION_KEYS_PREVIOUS` (rotation, see [security.md](security.md#operations)),
  `ANTHROPIC_API_KEY` (only if you turn on the AI copilot, a paid external API).

In production create this Secret from your secret manager (External Secrets Operator, Sealed Secrets, Vault) rather than
from a shell.

## 3. Write a values file

Minimal, with the bundled PostgreSQL and an ingress:

```yaml
# values-production.yaml
existingSecret: dbforensics-secrets
image:
  api: { repository: REGISTRY/dbforensics-api, tag: "0.1.0" }
  web: { repository: REGISTRY/dbforensics-web, tag: "0.1.0" }
ingress:
  enabled: true
  className: nginx                     # your controller
  host: dbforensics.example.com
  tls: [{ secretName: dbforensics-tls, hosts: [dbforensics.example.com] }]
networkPolicy:
  # Only the ingress controller may reach the UI. Adjust to your controller's namespace and labels.
  webFrom:
    - namespaceSelector: { matchLabels: { kubernetes.io/metadata.name: ingress-nginx } }
```

### External database (recommended for production)

Use a managed PostgreSQL 18 with backups and failover, and turn the bundled one off. Create the roles and database first,
with the passwords you put in `DB_PASSWORD` and `DB_APP_PASSWORD`:

```sql
create role dbf login password '...';                       -- schema owner, migrations only
create database dbforensics owner dbf;
create role dbf_app nologin nobypassrls;                    -- table rights are granted to it by the V8 migration
create role dbf_api login nobypassrls in role dbf_app password '...';
grant dbf_app to dbf with admin option;                     -- lets the migration grant table rights to dbf_app
```

```yaml
postgresql: { enabled: false }
backup: { enabled: false }             # use the provider's backups and point-in-time recovery
database:
  url: jdbc:postgresql://db.internal:5432/dbforensics?sslmode=verify-full&sslrootcert=/certs/ca.crt&sslcert=/certs/client.crt&sslkey=/certs/client.pk8
  user: dbf
  tlsSecret: dbforensics-db-tls        # ca.crt, client.crt, client.pk8 (PKCS#8 DER)
  requireTls: true                     # the API refuses to start unless the URL verifies the server certificate
```

`scripts/dev-certs.sh` shows how the three files are made; with a managed database use the provider's CA and, if it
supports client certificates, its client certificate. Without client certificates drop `sslcert`/`sslkey` and
`tlsSecret` but keep `sslmode=verify-full`.

### Other settings

| Setting | Default | Notes |
|---|---|---|
| `policy.engine` | `builtin` | `opa` runs OPA 1.23.3 as a sidecar loaded with the chart's copy of the policy. Both fail closed. |
| `api.allowPrivateTargets` | `false` | Set `true` to monitor databases on private addresses (most installs need this). |
| `api.ai.provider` | `none` | `anthropic` sends incident evidence to a paid external API; needs `ANTHROPIC_API_KEY` in the Secret. |
| `autoscaling.enabled` | `false` | CPU-based HPA for the API (2–6). |
| `metrics.serviceMonitor.enabled`, `metrics.prometheusRule.enabled` | `false` | Need the Prometheus Operator CRDs. |
| `networkPolicy.metricsNamespaceSelector` | `{}` (none) | Namespaces allowed to scrape port 8081, e.g. `{ matchLabels: { kubernetes.io/metadata.name: monitoring } }`. |
| `api.resources`, `web.resources` | see `values.yaml` | Sized from the load test in [operations.md](operations.md#capacity). |

## 4. Install and check

```sh
helm install dbf deploy/helm/dbforensics -n dbforensics -f values-production.yaml --wait --timeout 10m
helm test dbf -n dbforensics
```

`helm test` runs a pod that checks the web health route and page, and that the API answers (with 401, no token given)
both through the web proxy and directly. It creates no data.

Then open the ingress host, register, and create an organisation. The first person to create an organisation is its
administrator; add others from the Security panel after they register.

Without an ingress: `kubectl -n dbforensics port-forward svc/dbf-dbforensics-web 3000:80`, then http://localhost:3000.

## 5. Monitoring

- Metrics: `GET :8081/actuator/prometheus` on each API pod (not reachable through the ingress or on port 8080).
  With the Prometheus Operator set `metrics.serviceMonitor.enabled=true`; otherwise scrape the `dbf-dbforensics-api`
  service's `management` port.
- Alerts: `deploy/helm/dbforensics/files/alerts.yaml` (8 rules; `metrics.prometheusRule.enabled=true` installs them).
  Each alert links to a runbook in [operations.md](operations.md).
- Dashboard: `metrics.grafanaDashboard.enabled=true` ships the Grafana dashboard as a ConfigMap for the Grafana sidecar.
- Traces: `tracing.enabled=true` with `tracing.endpoint` (an OTLP/HTTP traces URL, usually an OpenTelemetry Collector) and
  `tracing.sampleRate`. What spans contain is listed in [operations.md](operations.md#dashboards-and-traces).
- Logs: plain text on stdout. Security events are also logged under the logger `dbforensics.security`.

## 6. Upgrades

```sh
helm upgrade dbf deploy/helm/dbforensics -n dbforensics -f values-production.yaml --wait --timeout 10m
```

Pods are replaced one at a time (rolling update, PodDisruptionBudget of one unavailable). Take a backup before an
upgrade that adds a migration; migrations only move forward, so rolling back the release after a migration needs a
restore ([operations.md](operations.md#backup-and-restore)).

## 7. Uninstall

```sh
helm uninstall dbf -n dbforensics
```

The PostgreSQL volumes (`data-…` and `backups-…`) are kept on purpose. Delete them with `kubectl delete pvc` only when
the data is no longer needed.

## Troubleshooting

- **`helm install --wait` hangs with pods Pending**: no default StorageClass, or volumes cannot be provisioned.
  `kubectl -n dbforensics get pvc` shows them Pending.
- **API pods restart with `requireTls`**: the database URL does not use `sslmode=verify-full`; the log says so.
- **`helm test` fails right after install, then passes**: some CNIs (k3s's network-policy controller among them) take a
  few seconds to admit a new pod; the test retries for about a minute. If it keeps failing, check that the ingress
  controller and test pod match `networkPolicy.webFrom` and the API policy.
- **UI shows "API unreachable" (502)**: the web pod cannot reach `dbf-dbforensics-api:8080`; check the API pods and
  the NetworkPolicy.
- **Building with `docker compose build` from Git Bash on Windows** fails with "additional privileges requested"; run
  it from PowerShell or use plain `docker build` as above.

## Verified

On k3s v1.34.1 (one node in Docker Desktop, 12 CPUs, 7.6 GiB), with images built from this repository:

- Clean install with these steps: all pods Ready in 35 s (default values) and 75 s (the example values file above,
  with `webFrom` set to the ingress controller's namespace), no restarts; `helm test` passed. Following this guide is how
  a NetworkPolicy bug was found and fixed: with `webFrom` set, the test pod could not reach the web pods.
- Through the ingress: UI page, registration, organisation, security status; `/actuator/prometheus` not served.
- NetworkPolicy: a pod without the release's labels was refused by the API and PostgreSQL; the test pod was allowed.
- `policy.engine=opa`: API pods ran with the sidecar and the status endpoint reported `opa`.
- Rolling upgrade, backup job, and the restore procedure in [operations.md](operations.md#backup-and-restore).

Not verified: external managed databases, real ingress TLS certificates, the ServiceMonitor/PrometheusRule against a
running Prometheus Operator, HPA scaling, multi-node clusters, and the CI deploy job (CI has not been run).
