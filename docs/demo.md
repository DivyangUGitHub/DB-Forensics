# Demo scenarios and demonstration script

Three real incidents on the bundled demo database. Each has the steps to follow and what you should see. The "Observed" lines
come from a run on 2026-12-23. Process ids, times and query ids will differ on your machine.

## Before you start (5 minutes)

1. `cp .env.example .env`, fill it in, then `docker compose up -d --build` (from PowerShell on Windows; `docker compose build`
   fails from Git Bash).
2. Open http://127.0.0.1:3000. If another dev server already uses port 3000 on your machine, `localhost:3000` may reach that
   server instead; `127.0.0.1` reaches the compose web container. Register, then create an organisation.
3. Register the demo target: host `target-db`, port `5432`, database `postgres`, user `dbf_monitor`, your `MONITOR_DB_PASSWORD`,
   sslmode `disable`. Press **Test**; it should report `connected, PostgreSQL 18.x`.
4. Press **Start collector**. A snapshot is stored every 15 s.

Run the scripts from the repository root in a POSIX shell (Git Bash works). An incident's window must include at least one
snapshot from before the problem started; start the window about 30 s before you ran the script.

## Scenario 1: a lock chain ("orders stuck")

```
scripts/demo-incident.sh lock-chain 45
```
One session holds a row lock for 45 s while three more queue behind it. When it finishes, wait 15 s, then create an incident
covering the run and open:

- **Graph** (dependency graph): the worst moment is drawn as a chain, a root blocker with three blocked sessions. The table
  "What each waiting session is waiting for" shows the first waiter on a transaction lock and the others on a *tuple* lock:
  PostgreSQL queues later waiters behind the first. "Blockers across the window" shows `waitingSince`, `firstSeen` and
  `lastSeen`.
  *Observed*: root pid 367, chain 367 → 393 → 400 (407 also behind 393). `waitingSince` was 8 s earlier than `firstSeen`,
  matching when the first waiter actually started.
- **Report**: finding `LOCK_CONTENTION` (medium, observed) naming the root blocker. `LONG_TRANSACTION_BLOCKING` stays
  *not matched*, because its threshold is a blocker held for 60 s; run `lock-chain 90` to see it match.
- **Replays → LOCK_CHAIN** with this incident selected: the shape is rebuilt on synthetic data in the isolated replay instance.
  *Observed*: signature `roots=1;blocked=3;chain=4;cycles=0`, the same structure in both runs, so it was marked reproducible.

## Scenario 2: a deadlock ("transfers failing")

```
scripts/demo-incident.sh deadlock
```
Two transfers lock two accounts in opposite order. After about a second PostgreSQL aborts one; the script prints which one.

- **Graph**: the cycle itself is almost never in a snapshot, because it lasts about a second. The deadlock counter section
  shows the increase. *Observed*: counter 0 → 1 at the snapshot taken 8 s after the script started.
- **Report**: finding `DEADLOCK` (high, observed).
- If the window starts after the last snapshot before the deadlock, both counter readings are already 1 and nothing is
  reported. This happened in the first attempt of the recorded run. Start the window earlier.

## Scenario 3: a query regression ("lookup slow")

```
scripts/demo-incident.sh regression
```
It creates a 1-million-row table, runs an indexed lookup for 90 s, drops the index, runs the same lookup for 90 s, then restores
the index. Create an incident covering only the second phase; the comparison window is the equal-length period before it.

- **Queries**: the lookup's query id is marked `regressed`. *Observed*: 3.6 ms per call before, 78.5 ms after (21×), medium
  confidence, with the note that this alone does not say why.
- **Report**: finding `QUERY_REGRESSION` (medium, observed).
- **Capture plan** for that query id needs read access to the table:
  `docker compose exec target-db psql -U postgres -c "grant select on demo_events to dbf_monitor"`.
  The plan is captured now, after the script restored the index, so it shows an `Index Scan`. Capture it during phase 2 to
  see the sequential scan. *Observed*: `Index Scan using demo_events_id`.

## A 10-minute demonstration script

1. **Problem (1 min)**: the evidence of a database stall is gone by the time anyone looks. Show the empty **Activity** panel.
2. **Recording (2 min)**: start the collector and run Scenario 1. While it runs, open **Activity** to show the live blocked
   sessions, then **Verify chain** to show the evidence is hash-chained.
3. **Reconstruction (3 min)**: create the incident, open **Graph** and explain the root blocker, the tuple-lock queue and
   `waitingSince`. Mention the measured accuracy in [research.md](research.md): every observed episode was attributed to the
   right root, and dating with `wait_seconds` is accurate to tens of milliseconds.
4. **Explanation (2 min)**: **Report**. Show the cited evidence ids, the rules that did *not* match and why, and the checksum.
5. **Reproduction (1 min)**: run the LOCK_CHAIN replay and show the matching signature, and that it ran on synthetic data
   on an isolated instance.
6. **Safety (1 min)**: the AI copilot is off, and the page says so. Show [security.md](security.md): what the AI can never do,
   and the role a collector runs as.

## Clean up

`docker compose exec target-db psql -U postgres -c "drop table if exists demo_orders, demo_accounts, demo_events"`
