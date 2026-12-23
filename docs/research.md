# Research report: reconstructing lock dependencies from periodic runtime evidence

**Status**: one experiment, run once on 2026-12-23 on one laptop. Raw data are in
[research/results-2026-12-23/](research/results-2026-12-23/). The numbers below are copied from those files, not rounded up
or selected.

## Motivation

The paper that inspired DBForensics, *Where LLM Agents Get Stuck Debugging Databases: Access More Than Reasoning*
(arXiv 2611.17304), argues that incident diagnosis is limited by access to the right runtime state, not only by reasoning.
DBForensics does not reproduce that paper or its results. It asks a narrower engineering question that its own design depends on:
the evidence it records is a series of periodic snapshots, so how much of the lock-blocking history can be rebuilt from them later?

The specification listed seven candidate contributions (section 16). This report evaluates **(1) transaction dependency
reconstruction from historical runtime evidence**, with **(4) monitoring overhead** as the cost side of the same trade-off.
The other five are built as features (deterministic replay, the evidence chain, rule-based root cause, read-only diagnostic
access, and AI guard rails). Each has tests, but none has a comparable evaluation.

## Research question and hypotheses

**Question**: how many lock-blocking episodes can the production collector's snapshots rebuild, as a function of the snapshot
interval Δ? How accurately can they date an episode, and what does collection cost the monitored database?

- **H1 (coverage)**: with a random phase, a snapshot taken every Δ sees an episode that blocks for B with probability
  min(1, B/Δ). The measured recall should follow that model, minus losses from snapshots that take time or skip a tick.
- **H2 (dating)**: dating an episode by the first snapshot that shows it is late by up to Δ. Subtracting the recorded
  `wait_seconds` (time since the blocked statement started) from the snapshot time should date it to within tens of
  milliseconds, whatever Δ is.
- **H3 (attribution)**: when a snapshot sees an episode, the wait-for graph (`WaitGraph`) names the session that actually holds
  the lock as the single root, including when several waiters queue in a chain.
- **H4 (cost)**: polling as often as every 100 ms has no measurable effect on the throughput of a write-heavy workload
  (pgbench TPC-B-like).

## Baseline

PostgreSQL's built-in `log_lock_waits` with the default `deadlock_timeout` of 1 s. It writes one log line when a wait outlasts
the timeout, naming the waiting process and the lock holders. It costs nothing to collect, so it is the natural thing to compare
a collector with.

## Method

The harness is in `apps/api/src/test/java/io/dbforensics/ReconstructionExperiment.java`.

- **Target**: a PostgreSQL 18 container started by Testcontainers, with `log_lock_waits=on`, `deadlock_timeout=1s` and
  `max_connections=200`. The collector connects as a login role with only `pg_monitor`, the same privilege the product requires.
- **Collector under test**: the production code, `Collector.collect(Connection)`, unchanged. It runs all its sections, not only
  the blocking query.
- **Generated workload with ground truth**: 3 seeds × 150 episodes. Each episode opens fresh connections, so process ids are
  unique and identify the episode. A blocker updates its own row (one row per episode, so episodes never block each other)
  and holds the lock for a log-uniform time between 20 ms and 5 s. Then 1 to 3 waiters update the same row, 20 ms apart, so
  the second waiter queues behind the first. The harness records when the first waiter starts, when the last one finishes and
  when the blocker commits. B, the true blocked duration, runs from the first waiter's start to the last waiter's end. Episodes
  arrive as a Poisson process with a mean gap of 250 ms, with at most 8 in flight.
- **Sampling**: six collectors run during the same workload, with Δ = 100, 250, 500, 1000, 2000 and 5000 ms. Each starts at a
  random phase and keeps a fixed schedule; a snapshot that runs late skips ticks instead of bunching up. All six methods
  therefore see the same episodes (a paired comparison).
- **Matching**: a snapshot edge (blocked pid → blocking pid) belongs to an episode when both pids belong to it. An edge that
  matches no episode counts as unmatched, a false positive.
- **Metrics**:
  - *recall*: the episode appears in at least one snapshot;
  - *predicted recall*: the mean of min(1, B/Δ);
  - *root correct*: in every snapshot taken before the blocker committed, the episode's graph has exactly one root, that root is
    the blocker, and there is no cycle;
  - *start error*: estimated minus true start, for two estimators, the first snapshot time and that time minus the maximum
    `wait_seconds`;
  - *snapshot time*: as seen by the client.
- **Overhead**: `pgbench -i -s 10`, one discarded 30 s warm-up, then 5 repetitions of 5 settings: collector off, or every 5000,
  1000, 250 or 100 ms. Settings are shuffled within each repetition with a fixed seed, so drift over time does not favour one
  setting. Each run is `pgbench -n -c 8 -j 4 -T 30`, with pgbench inside the database container.
- **Environment**: Windows 11 laptop, Docker Desktop 29.8.2 (Linux VM with 12 CPUs and 7.6 GiB), Maven 3.9 and Java 25 in a
  container. The JVM reaches PostgreSQL through Docker Desktop's port forwarding (`host.docker.internal`), so every round
  trip crosses the VM boundary. Database settings are left at their defaults apart from those above; `fsync` is on.

## Results

### Coverage, attribution and dating (450 episodes)

| Method | Detected | Recall | Predicted min(1, B/Δ) | Root correct | Start error, first-seen: median / p95 \|err\| (ms) | Start error, minus `wait_seconds`: median / p95 \|err\| (ms) | Unmatched edges | Snapshots | Snapshot time p50 / p95 / max (ms) |
|---|---|---|---|---|---|---|---|---|---|
| Δ = 100 ms | 398/450 | 0.884 | 0.918 | 373/373 | 37 / 87 | −7 / 24 | 0 | 1241 | 27.4 / 74.3 / 222.8 |
| Δ = 250 ms | 335/450 | 0.744 | 0.756 | 321/321 | 85 / 220 | −7 / 27 | 0 | 511 | 29.1 / 88.9 / 223.0 |
| Δ = 500 ms | 265/450 | 0.589 | 0.622 | 261/261 | 171 / 450 | −6 / 23 | 0 | 258 | 27.3 / 82.6 / 192.6 |
| Δ = 1000 ms | 217/450 | 0.482 | 0.488 | 212/212 | 352 / 910 | −8 / 32 | 0 | 129 | 30.2 / 106.5 / 223.8 |
| Δ = 2000 ms | 159/450 | 0.353 | 0.358 | 152/152 | 737 / 1743 | −8 / 28 | 0 | 66 | 28.4 / 80.3 / 97.7 |
| Δ = 5000 ms | 73/450 | 0.162 | 0.190 | 73/73 | 1011 / 2821 | −8 / 57 | 0 | 28 | 26.5 / 126.4 / 143.7 |
| `log_lock_waits` (baseline) | 130/450 | 0.289 | 0.291 (share with B > 1 s) | 130/130 | 1002 / 1009 | 2 / 9 | 1 | 262 log lines | n/a |

"Root correct" counts only detected episodes with at least one snapshot taken before the blocker committed. For the baseline it
means the first waiter's log line names the blocker as the only holder.

Recall by true blocked duration B:

| Method | B < 100 ms | 100–500 ms | 500–1000 ms | 1–2 s | ≥ 2 s |
|---|---|---|---|---|---|
| Δ = 100 ms | 48/97 (49%) | 160/163 (98%) | 59/59 (100%) | 50/50 (100%) | 81/81 (100%) |
| Δ = 250 ms | 21/97 (22%) | 124/163 (76%) | 59/59 (100%) | 50/50 (100%) | 81/81 (100%) |
| Δ = 500 ms | 8/97 (8%) | 67/163 (41%) | 59/59 (100%) | 50/50 (100%) | 81/81 (100%) |
| Δ = 1000 ms | 7/97 (7%) | 40/163 (25%) | 39/59 (66%) | 50/50 (100%) | 81/81 (100%) |
| Δ = 2000 ms | 2/97 (2%) | 16/163 (10%) | 24/59 (41%) | 36/50 (72%) | 81/81 (100%) |
| Δ = 5000 ms | 0/97 (0%) | 6/163 (4%) | 6/59 (10%) | 12/50 (24%) | 49/81 (60%) |
| `log_lock_waits` | 0/97 (0%) | 0/163 (0%) | 0/59 (0%) | 49/50 (98%) | 81/81 (100%) |

True B: p5 46 ms, median 343 ms, p95 3738 ms. Harness check: the blocker held its lock longer than planned by a median of
9.9 ms (p95 64.9 ms, max 137.6 ms). Because B is measured rather than planned, this overrun does not bias the metrics.

### Cost on the monitored database (pgbench, 5 × 30 s per setting)

| Collector | TPS mean (sd) | vs off | Average latency mean (sd), ms |
|---|---|---|---|
| off | 660 (112) | — | 12.41 (2.15) |
| every 5000 ms | 671 (81) | +1.6% | 12.08 (1.65) |
| every 1000 ms | 722 (126) | +9.4% | 11.37 (2.12) |
| every 250 ms | 659 (78) | −0.1% | 12.27 (1.43) |
| every 100 ms | 644 (92) | −2.5% | 12.65 (1.91) |

The per-run values are in `overhead.csv`. Throughput drifted between repetitions: repetitions 4 and 5 ran at about 525 to
655 TPS for every setting, against 600 to 835 in repetitions 1 to 3.

## Findings

1. **H1 is supported.** Measured recall is within 0.04 of min(1, B/Δ) at every interval: 0.884 against 0.918 at 100 ms, and
   0.482 against 0.488 at 1 s. The shortfall is largest at short intervals, where a client-observed snapshot time of about
   27 ms median (up to 223 ms) is a large fraction of Δ, so some ticks are late or skipped.
2. **H2 is supported, and this is the most useful result.** Dating an episode by the first snapshot that shows it is late by a
   median of 37 ms at Δ = 100 ms and 1011 ms at Δ = 5 s. Correcting with the recorded `wait_seconds` gives a median error of
   −6 to −8 ms and a p95 below 60 ms *at every interval*. Once an episode is seen, its start time can be recovered almost
   exactly even from sparse snapshots, because PostgreSQL already records when the blocked statement began. The small negative
   bias is expected: the estimate uses the client time taken just before the snapshot, while `wait_seconds` is computed from
   the server's slightly later statement time.
3. **H3 is supported in this workload.** Of 1392 episode checks across the six intervals, every one gave a single root equal
   to the true blocker, with no false cycle. That includes chains where waiter 2 is blocked by waiter 1 through the tuple lock
   rather than by the blocker directly, so the graph correctly treats queued waiters as part of one chain. No snapshot produced
   an edge between sessions of different episodes.
4. **Snapshots and the baseline cover different episodes.** `log_lock_waits` saw nothing shorter than 1 s (0 of 319 episodes)
   and almost everything longer (130 of 131). A 1 s snapshot interval matched its overall recall and also caught 86 of 319
   shorter episodes. Neither alone sees everything. The log names holders reliably and dates waits precisely (p95 9 ms), but
   it records nothing below `deadlock_timeout`, and lowering that setting makes PostgreSQL run its deadlock check more often.
5. **H4 is not measurable at this precision.** The differences between settings (−2.5% to +9.4%) are smaller than the
   run-to-run standard deviation (12% to 17% of the mean), and the order of the means does not follow the interval. This
   setup cannot detect a collector cost smaller than roughly 10% of throughput. That supports only the weak claim that the
   cost is below that; it does not show the cost is zero.

## Implications for DBForensics

- The default 15 s interval sees an episode with probability about B/15 s, so most blocking shorter than several seconds is
  not recorded. The README already says so; this experiment quantifies it.
- Every stored blocking edge already includes `wait_seconds`. Following this result, the incident dependency graph now reports
  `waitingSince` for each blocker (snapshot time minus the longest direct `wait_seconds`, earliest across the window) next to
  `firstSeen`. The web view shows it as a column (`LockGraphService.waitingSince`, tested in `LockGraphServiceTest` and the
  acceptance test). Root-cause report timings still use snapshot times.
- Reading `log_lock_waits` from the server log would complement snapshots for long waits. It would also name the holder for
  waits that end between polls. This needs log access, which the monitoring role does not have.

## Limitations

- **One machine, one run per seed, synthetic workload.** Row-lock episodes on separate rows only: no deadlocks, no table-level
  or advisory locks, no parallel workers, no connection poolers. With a pooler, process ids are reused, and matching by pid alone
  would mislabel episodes.
- **The episode length distribution was chosen, not measured from production.** Overall recall depends on it. The per-bucket
  table and the min(1, B/Δ) model transfer better than the headline recall figures.
- **Snapshot time includes Docker Desktop's port forwarding.** It is not the database's own cost, and no network-free figure
  was measured. A separate round-trip probe was planned, but the edit that added it failed and the run went ahead without it.
- **Six collectors ran at once during the coverage runs**, so each saw slightly more load than a single collector would.
- **The overhead test lacks power.** pgbench ran in the same VM as everything else, and the drift between repetitions is
  larger than any collector effect. A dedicated host, longer runs and more repetitions would be needed to bound the cost below
  10%.
- **The baseline used only the default `deadlock_timeout`.** Lower timeouts were not tested.
- **Pid matching assumes fresh connections per episode.** The 50-row cap per snapshot section was never reached (at most
  8 episodes × 3 edges).

## Reproduce

From `apps/api`, with Docker running (about 17 minutes on the machine above):

```
docker run --rm -v "$PWD:/src" -v m2cache:/root/.m2 -v /var/run/docker.sock:/var/run/docker.sock \
  -e TESTCONTAINERS_HOST_OVERRIDE=host.docker.internal -w /src maven:3.9-eclipse-temurin-25 \
  mvn -B test -Dtest=ReconstructionExperiment -Dexperiment.reps=5
```

With a local Java 25: `mvn -B test -Dtest=ReconstructionExperiment -Dexperiment.reps=5`. Other properties:
`experiment.seeds` (3), `experiment.episodes` (150 per seed), `experiment.pgbenchSeconds` (30). Results are written to
`apps/api/target/experiment/`:

- `reconstruction-summary.md` and `overhead-summary.md`, the tables above;
- `episodes.csv`, the ground truth per episode;
- `snapshots.csv`, every snapshot with its edges;
- `overhead.csv`, every pgbench run.

Seeds fix the workload plan, but thread timing does not repeat exactly, so a rerun gives close but not identical numbers.

## Future research

- Measure episode-length distributions on real systems, to turn the per-bucket recall into an expected coverage for a
  chosen interval.
- Adaptive sampling: poll faster while blocking is present and slower when idle. Then test whether that recovers short-episode
  recall without the cost of a fixed 100 ms interval.
- Combine snapshots with `log_lock_waits` or an event source such as eBPF probes on lock waits, and evaluate the union.
- Extend the workload to deadlocks, table locks, poolers and replicas.
- Evaluate the remaining candidate contributions the same way. The most open one is AI reliability under adversarial database
  content with a real model, which needs approval to use a paid API.
