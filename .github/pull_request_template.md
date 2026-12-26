## What this changes

## Why

## How it was tested
- [ ] `mvn -B verify` (API)
- [ ] `npx tsc --noEmit` and `npm run build` (web)
- [ ] `npx playwright test` (if the dashboard changed)

## Checklist
- [ ] No secrets, `.env` or credentials in the diff
- [ ] New database changes are in a new Flyway migration
- [ ] Docs updated if behaviour changed
