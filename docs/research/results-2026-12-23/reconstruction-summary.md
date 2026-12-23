Episodes: 450 (3 seeds x 150)

| Method | Detected | Recall | Predicted min(1,B/interval) | Root correct | Start error, first-seen: median / p95 abs (ms) | Start error, wait_seconds: median / p95 abs (ms) | Unmatched edges | Snapshots | Snapshot time p50 / p95 / max (ms) |
|---|---|---|---|---|---|---|---|---|---|
| 100 ms snapshots | 398/450 | 0.884 | 0.918 | 373/373 | 37 / 87 | -7 / 24 | 0 | 1241 | 27.4 / 74.3 / 222.8 |
| 250 ms snapshots | 335/450 | 0.744 | 0.756 | 321/321 | 85 / 220 | -7 / 27 | 0 | 511 | 29.1 / 88.9 / 223.0 |
| 500 ms snapshots | 265/450 | 0.589 | 0.622 | 261/261 | 171 / 450 | -6 / 23 | 0 | 258 | 27.3 / 82.6 / 192.6 |
| 1000 ms snapshots | 217/450 | 0.482 | 0.488 | 212/212 | 352 / 910 | -8 / 32 | 0 | 129 | 30.2 / 106.5 / 223.8 |
| 2000 ms snapshots | 159/450 | 0.353 | 0.358 | 152/152 | 737 / 1743 | -8 / 28 | 0 | 66 | 28.4 / 80.3 / 97.7 |
| 5000 ms snapshots | 73/450 | 0.162 | 0.190 | 73/73 | 1011 / 2821 | -8 / 57 | 0 | 28 | 26.5 / 126.4 / 143.7 |
| log_lock_waits (baseline) | 130/450 | 0.289 | 0.291 (share with B > 1 s) | 130/130 | 1002 / 1009 | 2 / 9 | 1 | 262 | n/a (log lines) |

Recall by true blocked duration B:

| Method | 0-100 ms | 100-500 ms | 500-1000 ms | 1000-2000 ms | B >= 2000 ms |
|---|---|---|---|---|---|
| 100 ms snapshots | 48/97 (49%) | 160/163 (98%) | 59/59 (100%) | 50/50 (100%) | 81/81 (100%) |
| 250 ms snapshots | 21/97 (22%) | 124/163 (76%) | 59/59 (100%) | 50/50 (100%) | 81/81 (100%) |
| 500 ms snapshots | 8/97 (8%) | 67/163 (41%) | 59/59 (100%) | 50/50 (100%) | 81/81 (100%) |
| 1000 ms snapshots | 7/97 (7%) | 40/163 (25%) | 39/59 (66%) | 50/50 (100%) | 81/81 (100%) |
| 2000 ms snapshots | 2/97 (2%) | 16/163 (10%) | 24/59 (41%) | 36/50 (72%) | 81/81 (100%) |
| 5000 ms snapshots | 0/97 (0%) | 6/163 (4%) | 6/59 (10%) | 12/50 (24%) | 49/81 (60%) |
| log_lock_waits (baseline) | 0/97 (0%) | 0/163 (0%) | 0/59 (0%) | 49/50 (98%) | 81/81 (100%) |

Harness check, actual minus planned lock hold: median 9.9 ms, p95 64.9 ms, max 137.6 ms.
True blocked duration B: p5 46 ms, median 343 ms, p95 3738 ms.
