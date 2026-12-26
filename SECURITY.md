# Security policy

## Reporting a vulnerability

Please **do not open a public issue** for a security problem.

Report it privately through GitHub: open the repository's **Security** tab and choose **Report a vulnerability**.
Include what you found, how to reproduce it, and what an attacker could do with it.

You will get a reply acknowledging the report. Please give a reasonable time to fix it before disclosing it publicly.

## Supported versions

Only the latest commit on `main` receives security fixes.

## Scope

In scope: the API (`apps/api`), the web app (`apps/web`), the Helm chart and the Docker Compose setup.

Especially interesting:

- reading or changing another organisation's data;
- getting the AI copilot to run SQL, reach the network or see credentials;
- editing stored evidence, reports or the security log without detection;
- bypassing two-step sign-in or reusing a refresh token.

## How the project is secured

Every security requirement and the test behind it is listed in [docs/security.md](docs/security.md), together with its known limits.
