# Contributing to DBForensics

Thanks for helping. This page covers how to run the project, test a change and open a pull request.

## Run it locally

You need Docker. For work outside containers: Java 25 and Maven for the API, Node.js 22 for the web app.

```bash
cp .env.example .env          # fill every value
docker compose up -d --build  # web on http://localhost:3000
```

## Before you open a pull request

Run the checks that CI runs:

```bash
# API (needs Docker for Testcontainers)
cd apps/api && mvn -B verify

# Web
cd apps/web
npx tsc --noEmit
npm run build
node scripts/check-contrast.mjs

# Browser tests, against the running compose stack
npx playwright install chromium   # once
npx playwright test
```

## Ground rules

- **Keep changes small.** One pull request does one thing.
- **Add a test** for new logic or a fixed bug.
- **Never commit secrets.** `.env` is gitignored; keep it that way.
- **Security-sensitive areas need extra care:** authentication, tenant isolation (row-level security), the evidence chain, the AI copilot's tool boundary. Explain the change in the pull request and point to the test.
- **Database changes** go in a new Flyway migration in `apps/api/src/main/resources/db/migration`. Never edit a migration that has shipped.
- **UI changes** must stay accessible: keyboard use, visible focus, WCAG 2.2 AA contrast, and working at 320 px wide.
- **No fabricated results.** Benchmarks and research numbers in the docs must come from a run you can reproduce.

## Commit messages

Short and in the imperative: `Add retention status to the security page`, not `updated stuff`.

## Reporting a security problem

Don't open a public issue. See [SECURITY.md](SECURITY.md).
