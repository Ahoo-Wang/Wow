# V10 end-to-end benchmark (D224) on GitHub Actions

Head: `385f3accbf51ef253547ae51a687a1b44f2e87f0` 385f3accbf51ef253547ae51a687a1b44f2e87f0; V10 baseline: none; harness and load generator from head.

Tier: L4; coverage: cold-mongo@1M, cold-pg@1M, sustainable-mongo@100k, sustainable-pg@100k, e5-mongo@100k, e5-pg@100k, cliff-e3-pg@100k, cliff-e3-mongo@100k.

Each suite ran on one runner of its own (a sessions suite of several sweeps, each sweep in fresh sessions on one of its own), so only its ratios compare across suites; absolute numbers are that runner's. Ratios are b/a per pair (head/base): median (min–max, n pairs). Lower is better except throughput.

## Anomalies

Checks: a partition paused (D243), a tail read the store after a gap or an overflow (D249), more than 1% errors, a measured second below half the rate, p99 above 10× p50 (when p99 ≥ 50 ms), a head allocating more than 5.0% more bytes per operation than its baseline. Errors, dips and tails are not checked where a run went past what the node keeps up with by design (probes, cliff steps that did not keep up).

| Suite | Run | Context | Anomaly | Detail |
| --- | --- | --- | --- | --- |
| e5-mongo@100k | e1-handover | hand-over | **tail read the store** | gap=12 |
| e5-mongo@100k | e1-handover | hand-over | **unstable** | second half against first, beyond the default limits: p50 +40.2% (±25.0%) |
| e5-mongo@100k | e1-handover | hand-over | **p99 > 10× p50** | p50 5.5 ms, p99 1040.4 ms |
| e5-mongo@100k | e3-steady | steady | **unstable** | second half against first, beyond the default limits: p50 -26.9% (±25.0%) |
| e5-mongo@100k | e3-handover | hand-over | **tail read the store** | gap=15 |
| e5-mongo@100k | e3-handover | hand-over | **p99 > 10× p50** | p50 11.8 ms, p99 720.9 ms |
| e5-pg@100k | e1-steady | steady | **p99 > 10× p50** | p50 3.1 ms, p99 156.7 ms |
| e5-pg@100k | e1-handover | hand-over | **unstable** | second half against first, beyond the default limits: p50 +63.2% (±25.0%) |
| e5-pg@100k | e1-handover | hand-over | **p99 > 10× p50** | p50 5.8 ms, p99 489.5 ms |
| e5-pg@100k | e3-steady | steady | **unstable** | second half against first, beyond the default limits: p50 -43.6% (±25.0%) |
| e5-pg@100k | e3-steady | steady | **p99 > 10× p50** | p50 7.2 ms, p99 311.3 ms |
| e5-pg@100k | e3-handover | hand-over | **unstable** | second half against first, beyond the default limits: p50 +79.6% (±25.0%) |
| e5-pg@100k | e3-handover | hand-over | **p99 > 10× p50** | p50 17.0 ms, p99 745.5 ms |
| cliff-e3-pg@100k | s2-100 | steady | **unstable** | second half against first, beyond the default limits: p50 +27.1% (±25.0%) |
| cliff-e3-pg@100k | s4-300 | steady | **p99 > 10× p50** | p50 1.9 ms, p99 67.1 ms |
| cliff-e3-pg@100k | s5-400 | steady | **p99 > 10× p50** | p50 1.8 ms, p99 98.3 ms |
| cliff-e3-pg@100k | s6-500 | steady | **p99 > 10× p50** | p50 2.1 ms, p99 150.5 ms |
| cliff-e3-mongo@100k | s3-200 | steady | **unstable** | second half against first, beyond the default limits: p50 -45.3% (±25.0%) |
| cliff-e3-mongo@100k | s5-400 | steady | **unstable** | second half against first, beyond the default limits: p50 -54.2% (±25.0%) |
| cliff-e3-mongo@100k | s5-400 | steady | **p99 > 10× p50** | p50 27.1 ms, p99 294.9 ms |
| cliff-e3-mongo@100k | s6-500 | steady | **unstable** | second half against first, beyond the default limits: p50 -78.2% (±25.0%) |
| cliff-e3-mongo@100k | s6-500 | steady | **p99 > 10× p50** | p50 57.6 ms, p99 1744.9 ms |

## Sustainable rates (capacity guidance)

### sustainable-mongo@100k

| Scenario | Sustainable rate (≤1% errors, p99 ≤ 200 ms) | p50 | p99 | CPU ms/op | Saturation (closed loop) | Bracket |
| --- | --- | --- | --- | --- | --- | --- |
| E1 | **303.8/s** | 2.2 ms | 59.4 ms | 5.22 | 3240.6/s | 303.8–405.1/s |
| E2 | **114.7/s** | 5.8 ms | 162.8 ms | 11.32 | ≥ 1835.1/s | 114.7–172.0/s |
| E3 | **103.4/s** | 5.2 ms | 186.4 ms | 14.90 | 1103.1/s | 103.4–137.9/s |

### sustainable-pg@100k

| Scenario | Sustainable rate (≤1% errors, p99 ≤ 200 ms) | p50 | p99 | CPU ms/op | Saturation (closed loop) | Bracket |
| --- | --- | --- | --- | --- | --- | --- |
| E1 | **1700.5/s** | 3.4 ms | 193.5 ms | 1.32 | 3401.0/s | 1700.5–1806.8/s |
| E3 | **113.6/s** | 2.5 ms | 165.9 ms | 8.89 | 1818.1/s | 113.6–170.4/s |

## E5 cluster: steady and hand-over

### e5-mongo@100k

| Run | Rate | Throughput | Failed | p50 | p99 | Worst-second p99 | Seconds below half the rate | Lowest second | Errors | Node signals (all nodes, measured phase) |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| e1-steady | 150.0/s | 150.0/s | 0 | 3.5 ms | 21.1 ms | 79.4 ms | 0 | 150/s | - | none |
| e1-handover | 150.0/s | 150.0/s | 0 | 5.5 ms | 1040.4 ms | 3571.7 ms | 0 | 150/s | - | forwardFailed local=16 · routeLookedUp none=27,none-read=21,owner-read=5,owner=1,failed=18,failed-read=1 · stateRebuilt ungated-ran=60 · tailRead gap=12,start=26,idle=1,scheduled=1 |
| e3-steady | 50.0/s | 50.0/s | 0 | 7.6 ms | 35.8 ms | 171.4 ms | 0 | 50/s | - | none |
| e3-handover | 50.0/s | 50.0/s | 0 | 11.8 ms | 720.9 ms | 2831.9 ms | 0 | 50/s | - | forwardFailed local=9 · routeLookedUp none=6,none-read=11,owner-read=6,failed=4,failed-read=1 · stateRebuilt ungated-ran=28 · tailRead gap=15,start=20,idle=1 |

### e5-pg@100k

| Run | Rate | Throughput | Failed | p50 | p99 | Worst-second p99 | Seconds below half the rate | Lowest second | Errors | Node signals (all nodes, measured phase) |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| e1-steady | 150.0/s | 150.0/s | 0 | 3.1 ms | 156.7 ms | 305.2 ms | 0 | 150/s | - | none |
| e1-handover | 150.0/s | 150.0/s | 0 | 5.8 ms | 489.5 ms | 2113.5 ms | 0 | 150/s | - | forwardFailed local=20 · routeLookedUp none=11,none-read=5,owner=3,owner-read=5 · stateRebuilt ungated-ran=26 · tailRead start=19 |
| e3-steady | 50.0/s | 50.0/s | 0 | 7.2 ms | 311.3 ms | 649.8 ms | 0 | 50/s | - | none |
| e3-handover | 50.0/s | 50.0/s | 0 | 17.0 ms | 745.5 ms | 1839.9 ms | 0 | 50/s | - | forwardFailed local=16 · routeLookedUp none-read=14,owner-read=6,none=8,failed=1,failed-read=1 · stateRebuilt ungated-ran=44 · tailRead start=23 |

## Runners

| Suite | CPU | Cores | Memory | JDK | CPU layout | JDBC pool |
| --- | --- | --- | --- | --- | --- | --- |
| cold-mongo@1M | Intel(R) Xeon(R) 6975P-C | 4 | 15 GB | Eclipse Adoptium 25.0.5.1+2-LTS | generator 3 · node 0-2 | - |
| cold-pg@1M | AMD EPYC 9V74 80-Core Processor | 4 | 16 GB | Eclipse Adoptium 25.0.5.1+2-LTS | generator 3 · node 0-2 | head 10 |
| sustainable-mongo@100k | AMD EPYC 9V74 80-Core Processor | 4 | 16 GB | Eclipse Adoptium 25.0.5.1+2-LTS | generator 3 · node 0-2 | - |
| sustainable-pg@100k | AMD EPYC 9V74 80-Core Processor | 4 | 16 GB | Eclipse Adoptium 25.0.5.1+2-LTS | generator 3 · node 0-2 | head 10 |
| e5-mongo@100k | INTEL(R) XEON(R) PLATINUM 8573C | 4 | 16 GB | Eclipse Adoptium 25.0.5.1+2-LTS | generator 3 · node 0-2 | - |
| e5-pg@100k | AMD EPYC 9V74 80-Core Processor | 4 | 16 GB | Eclipse Adoptium 25.0.5.1+2-LTS | generator 3 · node 0-2 | head 10 |
| cliff-e3-pg@100k | AMD EPYC 9V45 96-Core Processor | 4 | 16 GB | Eclipse Adoptium 25.0.5.1+2-LTS | generator 3 · node 0-2 | head 10 |
| cliff-e3-mongo@100k | AMD EPYC 7763 64-Core Processor | 4 | 16 GB | Eclipse Adoptium 25.0.5.1+2-LTS | generator 3 · node 0-2 | - |

## Saturation points (closed loop)

| Suite | Arm | Saturation | Concurrency | Open-loop rate | Share of saturation |
| --- | --- | --- | --- | --- | --- |

## E3 cliff steps

Fixed open-loop steps, a minute each on fresh containers. "Kept up": at most 1% failed and at least 97% of the rate completed. V10 signals count from the server start (seeding included): `tailRead` reasons other than `start` mean the tails fell back to the store, `refused wow.command.busy` that the node shed load.

### cliff-e3-pg@100k

| Step | Rate | Throughput | Kept up | Failed | p50 | p99 | Worst-second p99 | Errors | Node signals (measured phase) |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| s1-50 | 50.0/s | 50.0/s | yes | 0 | 3.3 ms | 26.2 ms | 73.3 ms | - | none |
| s2-100 | 100.0/s | 100.0/s | yes | 0 | 2.6 ms | 18.8 ms | 81.9 ms | - | none |
| s3-200 | 200.0/s | 200.0/s | yes | 0 | 1.9 ms | 34.8 ms | 87.6 ms | - | none |
| s4-300 | 300.0/s | 300.0/s | yes | 0 | 1.9 ms | 67.1 ms | 223.2 ms | - | none |
| s5-400 | 400.0/s | 400.0/s | yes | 0 | 1.8 ms | 98.3 ms | 354.3 ms | - | none |
| s6-500 | 500.0/s | 500.0/s | yes | 0 | 2.1 ms | 150.5 ms | 423.9 ms | - | none |

### cliff-e3-mongo@100k

| Step | Rate | Throughput | Kept up | Failed | p50 | p99 | Worst-second p99 | Errors | Node signals (measured phase) |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| s1-50 | 50.0/s | 50.0/s | yes | 0 | 6.0 ms | 21.5 ms | 105.5 ms | - | none |
| s2-100 | 100.0/s | 100.0/s | yes | 0 | 5.6 ms | 37.4 ms | 131.1 ms | - | none |
| s3-200 | 200.0/s | 200.0/s | yes | 0 | 8.8 ms | 57.1 ms | 136.2 ms | - | none |
| s4-300 | 300.0/s | 300.0/s | yes | 0 | 15.2 ms | 107.0 ms | 166.9 ms | - | none |
| s5-400 | 400.0/s | 400.0/s | yes | 0 | 27.1 ms | 294.9 ms | 553.0 ms | - | stateRebuilt ungated-ran=1 |
| s6-500 | 500.0/s | 500.0/s | yes | 0 | 57.6 ms | 1744.9 ms | 2277.4 ms | - | stateRebuilt ungated-ran=164 |

---

### cold-mongo@1M

A million accounts on MongoDB, uniform keys, so the caches miss (cold): E1 writes and E4 point reads at fixed rates.

scenarios below, uniform keys over 1000000 accounts; warm-up 30 s, measured 40 s. Runner: Intel(R) Xeon(R) 6975P-C, 4 cores.

Cold: not primed on purpose; the caches start empty and the keys are uniform over 1000000 accounts.
The accounts exceed the node's state cache (a tenth of the 1 GB heap, about 104857 states of few requests): the steady state is a full cache with evictions.

- `head`: build 385f3accbf

| Run | Arm | Rate | Throughput | OK | Failed | p50 | p95 | p99 | p999 | Worst-second p99 | Server CPU | Container CPU | Load generator | Busiest | CPU ms/op | Alloc/op | wow.query.busy (bulkhead) | Query bound | Errors |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| d1-head-e1-200 | head | 200.0/s | 200.0/s | 8000 | 0 | 3.2 ms | 12.0 ms | 25.3 ms | n/a | 54.8 ms | 0.37 cores | kafka 42% · mongo 94% | 0.10 of 1 | mongo 0.94 | 8.62 | 271.5 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 0 s | - |
| d2-head-e4-state-500 | head | 500.0/s | 500.0/s | 20000 | 0 | 0.8 ms | 2.7 ms | 4.6 ms | n/a | 22.9 ms | 0.20 cores | kafka 39% · mongo 47% | 0.13 of 1 | mongo 0.47 | 2.12 | 72.0 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 0 s | - |


### cold-pg@1M

A million accounts on PostgreSQL, as cold-mongo.

scenarios below, uniform keys over 1000000 accounts; warm-up 30 s, measured 40 s. Runner: AMD EPYC 9V74 80-Core Processor, 4 cores.

Cold: not primed on purpose; the caches start empty and the keys are uniform over 1000000 accounts.
The accounts exceed the node's state cache (a tenth of the 1 GB heap, about 104857 states of few requests): the steady state is a full cache with evictions.

- `head`: build 385f3accbf

| Run | Arm | Rate | Throughput | OK | Failed | p50 | p95 | p99 | p999 | Worst-second p99 | Server CPU | Container CPU | Load generator | Busiest | CPU ms/op | Alloc/op | wow.query.busy (bulkhead) | Query bound | Errors |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| d1-head-e1-200 | head | 200.0/s | 200.0/s | 8000 | 0 | 1.5 ms | 3.6 ms | 6.2 ms | n/a | 72.2 ms | 0.29 cores | kafka 45% · postgres 18% | 0.12 of 1 | kafka 0.45 | 4.57 | 127.7 KB | - | datasets 8 of 8 · default 2 of 5, lowered 0, pressed 0 s | - |
| d2-head-e4-state-500 | head | 500.0/s | 500.0/s | 20000 | 0 | 0.5 ms | 1.6 ms | 3.2 ms | n/a | 10.9 ms | 0.15 cores | kafka 44% · postgres 7% | 0.14 of 1 | kafka 0.44 | 1.33 | 37.5 KB | - | datasets 8 of 8 · default 2 of 5, lowered 0, pressed 0 s | - |


### sustainable-mongo@100k

Capacity guidance on MongoDB: per scenario, the highest open-loop rate with at most 1% errors and p99 within the limit, by bisection.

scenarios below, uniform keys over 100000 accounts; warm-up 30 s, measured 40 s. Runner: AMD EPYC 9V74 80-Core Processor, 4 cores.

Primed: every run touched each of the 100000 accounts once before its warm-up, untimed (32–42 s), then waited until the nodes were quiet again (3–4 s).

- `head`: build 385f3accbf

| Arm | Saturation (closed loop) | Concurrency | Open-loop rate | Share of saturation |
| --- | --- | --- | --- | --- |
| head | **missing** | - | -/s | - |

Open-loop calibration probes (not part of the results):

| Run | Arm | Rate | Throughput | OK | Failed | p50 | p95 | p99 | p999 | Worst-second p99 | Server CPU | Container CPU | Load generator | Busiest | CPU ms/op | Alloc/op | wow.query.busy (bulkhead) | Query bound | Errors |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| e1-probe1 | head | 1620.3/s | 1620.3/s | 48609 | 0 | 51.5 ms | 399.4 ms | 991.2 ms | n/a | 1409.0 ms | 0.69 cores | kafka 44% · mongo 111% | 0.45 of 1 | mongo 1.11 | 1.38 | 85.2 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 8 s | - |
| e1-probe2 | head | 810.2/s | 810.2/s | 24305 | 0 | 12.9 ms | 195.6 ms | 372.7 ms | n/a | 581.6 ms | 0.53 cores | kafka 49% · mongo 98% | 0.26 of 1 | mongo 0.98 | 2.47 | 105.6 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 1 s | - |
| e1-probe3 | head | 405.1/s | 405.1/s | 12152 | 0 | 28.3 ms | 257.0 ms | 362.5 ms | n/a | 454.7 ms | 0.32 cores | kafka 45% · mongo 67% | 0.15 of 1 | mongo 0.67 | 3.56 | 111.8 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 8 s | - |
| e1-probe4 | head | 202.5/s | 202.5/s | 6075 | 0 | 3.1 ms | 111.6 ms | 184.3 ms | n/a | 333.8 ms | 0.27 cores | kafka 48% · mongo 62% | 0.14 of 1 | mongo 0.62 | 6.79 | 146.6 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 3 s | - |
| e1-probe5 | head | 303.8/s | 303.8/s | 9114 | 0 | 2.2 ms | 18.6 ms | 59.4 ms | n/a | 126.0 ms | 0.35 cores | kafka 49% · mongo 75% | 0.15 of 1 | mongo 0.75 | 5.22 | 147.6 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 0 s | - |
| e2-probe1 | head | 917.6/s | 917.6/s | 27528 | 0 | 29.8 ms | 456.7 ms | 749.6 ms | n/a | 946.2 ms | 0.84 cores | kafka 44% · mongo 120% | 0.46 of 1 | mongo 1.20 | 2.71 | 178.3 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 2 s | - |
| e2-probe2 | head | 458.8/s | 458.8/s | 13764 | 0 | 9.8 ms | 98.3 ms | 202.8 ms | n/a | 376.8 ms | 0.68 cores | kafka 50% · mongo 101% | 0.26 of 1 | mongo 1.01 | 4.76 | 205.7 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 0 s | - |
| e2-probe3 | head | 229.4/s | 229.4/s | 6882 | 0 | 6.1 ms | 119.8 ms | 224.3 ms | n/a | 299.0 ms | 0.38 cores | kafka 49% · mongo 71% | 0.16 of 1 | mongo 0.71 | 6.89 | 221.2 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 1 s | - |
| e2-probe4 | head | 114.7/s | 114.7/s | 3441 | 0 | 5.8 ms | 85.0 ms | 162.8 ms | n/a | 210.9 ms | 0.26 cores | kafka 46% · mongo 58% | 0.13 of 1 | mongo 0.58 | 11.32 | 251.3 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 2 s | - |
| e2-probe5 | head | 172.0/s | 172.0/s | 5160 | 0 | 7.1 ms | 112.1 ms | 217.1 ms | n/a | 340.0 ms | 0.31 cores | kafka 45% · mongo 62% | 0.17 of 1 | mongo 0.62 | 7.98 | 232.3 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 3 s | - |
| e3-probe1 | head | 551.6/s | 551.6/s | 16547 | 0 | 27.5 ms | 159.7 ms | 309.2 ms | n/a | 487.4 ms | 0.76 cores | kafka 46% · mongo 130% | 0.25 of 1 | mongo 1.30 | 4.59 | 251.0 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 0 s | - |
| e3-probe2 | head | 275.8/s | 275.8/s | 8273 | 0 | 20.4 ms | 257.0 ms | 436.2 ms | n/a | 643.1 ms | 0.49 cores | kafka 49% · mongo 96% | 0.13 of 1 | mongo 0.96 | 7.06 | 296.8 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 0 s | - |
| e3-probe3 | head | 137.9/s | 137.9/s | 4136 | 0 | 14.6 ms | 232.4 ms | 446.5 ms | n/a | 675.8 ms | 0.35 cores | kafka 51% · mongo 75% | 0.15 of 1 | mongo 0.75 | 11.64 | 345.6 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 2 s | - |
| e3-probe4 | head | 68.9/s | 68.9/s | 2067 | 0 | 5.7 ms | 57.1 ms | 133.1 ms | n/a | 216.9 ms | 0.28 cores | kafka 46% · mongo 61% | 0.09 of 1 | mongo 0.61 | 19.66 | 444.3 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 0 s | - |
| e3-probe5 | head | 103.4/s | 103.4/s | 3102 | 0 | 5.2 ms | 82.4 ms | 186.4 ms | n/a | 358.4 ms | 0.34 cores | kafka 48% · mongo 72% | 0.11 of 1 | mongo 0.72 | 14.90 | 407.0 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 0 s | - |

| Scenario | Sustainable rate (≤1% errors, p99 ≤ 200 ms) | p50 | p99 | CPU ms/op | Saturation (closed loop) | Bracket |
| --- | --- | --- | --- | --- | --- | --- |
| E1 | **303.8/s** | 2.2 ms | 59.4 ms | 5.22 | 3240.6/s | 303.8–405.1/s |
| E2 | **114.7/s** | 5.8 ms | 162.8 ms | 11.32 | ≥ 1835.1/s | 114.7–172.0/s |
| E3 | **103.4/s** | 5.2 ms | 186.4 ms | 14.90 | 1103.1/s | 103.4–137.9/s |

| Run | Arm | Rate | Throughput | OK | Failed | p50 | p95 | p99 | p999 | Worst-second p99 | Server CPU | Container CPU | Load generator | Busiest | CPU ms/op | Alloc/op | wow.query.busy (bulkhead) | Query bound | Errors |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |


### sustainable-pg@100k

Capacity guidance on PostgreSQL: per scenario, the highest open-loop rate with at most 1% errors and p99 within the limit, by bisection.

scenarios below, uniform keys over 100000 accounts; warm-up 30 s, measured 40 s. Runner: AMD EPYC 9V74 80-Core Processor, 4 cores.

Primed: every run touched each of the 100000 accounts once before its warm-up, untimed (28–33 s), then waited until the nodes were quiet again (3–4 s).

- `head`: build 385f3accbf

| Arm | Saturation (closed loop) | Concurrency | Open-loop rate | Share of saturation |
| --- | --- | --- | --- | --- |
| head | **missing** | - | -/s | - |

Open-loop calibration probes (not part of the results):

| Run | Arm | Rate | Throughput | OK | Failed | p50 | p95 | p99 | p999 | Worst-second p99 | Server CPU | Container CPU | Load generator | Busiest | CPU ms/op | Alloc/op | wow.query.busy (bulkhead) | Query bound | Errors |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| e1-probe1 | head | 1700.5/s | 1700.5/s | 51014 | 0 | 3.4 ms | 84.0 ms | 193.5 ms | n/a | 401.4 ms | 1.06 cores | kafka 50% · postgres 67% | 0.48 of 1 | server 1.06 | 1.32 | 87.5 KB | - | datasets 8 of 8 · default 2 of 5, lowered 0, pressed 0 s | - |
| e1-probe2 | head | 2550.8/s | 2550.8/s | 76524 | 0 | 39.2 ms | 315.4 ms | 462.8 ms | n/a | 643.1 ms | 0.98 cores | kafka 45% · postgres 61% | 0.62 of 1 | server 0.98 | 0.80 | 78.5 KB | - | datasets 8 of 8 · default 2 of 5, lowered 0, pressed 4 s | - |
| e1-probe3 | head | 2125.6/s | 2125.6/s | 63768 | 0 | 6.3 ms | 166.9 ms | 274.4 ms | n/a | 471.0 ms | 1.03 cores | kafka 49% · postgres 70% | 0.57 of 1 | server 1.03 | 1.05 | 84.9 KB | - | datasets 8 of 8 · default 2 of 5, lowered 0, pressed 2 s | - |
| e1-probe4 | head | 1913.1/s | 1913.1/s | 57393 | 0 | 6.6 ms | 148.5 ms | 218.1 ms | n/a | 335.9 ms | 0.99 cores | kafka 47% · postgres 64% | 0.52 of 1 | server 0.99 | 1.10 | 83.1 KB | - | datasets 8 of 8 · default 2 of 5, lowered 0, pressed 0 s | - |
| e1-probe5 | head | 1806.8/s | 1806.8/s | 54204 | 0 | 6.4 ms | 187.4 ms | 442.4 ms | n/a | 581.6 ms | 0.97 cores | kafka 50% · postgres 62% | 0.50 of 1 | server 0.97 | 1.16 | 84.7 KB | - | datasets 8 of 8 · default 2 of 5, lowered 0, pressed 0 s | - |
| e3-probe1 | head | 909.1/s | 909.1/s | 27273 | 0 | 17.0 ms | 246.8 ms | 598.0 ms | n/a | 864.3 ms | 0.98 cores | kafka 50% · postgres 77% | 0.31 of 1 | server 0.98 | 2.48 | 220.3 KB | - | datasets 8 of 8 · default 2 of 5, lowered 0, pressed 1 s | - |
| e3-probe2 | head | 454.5/s | 454.5/s | 13635 | 0 | 3.9 ms | 109.6 ms | 215.0 ms | n/a | 333.8 ms | 0.85 cores | kafka 49% · postgres 57% | 0.18 of 1 | server 0.85 | 4.21 | 239.9 KB | - | datasets 8 of 8 · default 2 of 5, lowered 0, pressed 0 s | - |
| e3-probe3 | head | 227.3/s | 227.3/s | 6819 | 0 | 3.0 ms | 146.4 ms | 274.4 ms | n/a | 356.4 ms | 0.51 cores | kafka 49% · postgres 31% | 0.14 of 1 | server 0.51 | 5.77 | 245.9 KB | - | datasets 8 of 8 · default 2 of 5, lowered 0, pressed 0 s | - |
| e3-probe4 | head | 113.6/s | 113.6/s | 3408 | 0 | 2.5 ms | 87.0 ms | 165.9 ms | n/a | 199.8 ms | 0.33 cores | kafka 49% · postgres 19% | 0.11 of 1 | kafka 0.49 | 8.89 | 267.0 KB | - | datasets 8 of 8 · default 2 of 5, lowered 0, pressed 0 s | - |
| e3-probe5 | head | 170.4/s | 170.4/s | 5111 | 0 | 11.0 ms | 203.8 ms | 325.6 ms | n/a | 602.1 ms | 0.35 cores | kafka 49% · postgres 22% | 0.12 of 1 | kafka 0.49 | 6.25 | 243.2 KB | - | datasets 8 of 8 · default 2 of 5, lowered 0, pressed 0 s | - |

| Scenario | Sustainable rate (≤1% errors, p99 ≤ 200 ms) | p50 | p99 | CPU ms/op | Saturation (closed loop) | Bracket |
| --- | --- | --- | --- | --- | --- | --- |
| E1 | **1700.5/s** | 3.4 ms | 193.5 ms | 1.32 | 3401.0/s | 1700.5–1806.8/s |
| E3 | **113.6/s** | 2.5 ms | 165.9 ms | 8.89 | 1818.1/s | 113.6–170.4/s |

| Run | Arm | Rate | Throughput | OK | Failed | p50 | p95 | p99 | p999 | Worst-second p99 | Server CPU | Container CPU | Load generator | Busiest | CPU ms/op | Alloc/op | wow.query.busy (bulkhead) | Query bound | Errors |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |


### e5-mongo@100k

E5 cluster of three nodes on MongoDB, requests round-robin: E1 and E3 steady, then with one node stopped and restarted mid-measurement (its partitions handed over and back).

scenarios below, uniform keys over 100000 accounts; warm-up 30 s, measured 40 s. Runner: INTEL(R) XEON(R) PLATINUM 8573C, 4 cores.

Primed: every run touched each of the 100000 accounts once before its warm-up, untimed (99–103 s), then waited until the nodes were quiet again (4–6 s).

- `head`: build 385f3accbf

Three nodes, requests round-robin, 90 s measured; in the hand-over runs node 2 is stopped 25 s into the measured phase and restarted 20 s later.

| Run | Rate | Throughput | Failed | p50 | p99 | Worst-second p99 | Seconds below half the rate | Lowest second | Errors | Node signals (all nodes, measured phase) |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| e1-steady | 150.0/s | 150.0/s | 0 | 3.5 ms | 21.1 ms | 79.4 ms | 0 | 150/s | - | none |
| e1-handover | 150.0/s | 150.0/s | 0 | 5.5 ms | 1040.4 ms | 3571.7 ms | 0 | 150/s | - | forwardFailed local=16 · routeLookedUp none=27,none-read=21,owner-read=5,owner=1,failed=18,failed-read=1 · stateRebuilt ungated-ran=60 · tailRead gap=12,start=26,idle=1,scheduled=1 |
| e3-steady | 50.0/s | 50.0/s | 0 | 7.6 ms | 35.8 ms | 171.4 ms | 0 | 50/s | - | none |
| e3-handover | 50.0/s | 50.0/s | 0 | 11.8 ms | 720.9 ms | 2831.9 ms | 0 | 50/s | - | forwardFailed local=9 · routeLookedUp none=6,none-read=11,owner-read=6,failed=4,failed-read=1 · stateRebuilt ungated-ran=28 · tailRead gap=15,start=20,idle=1 |

| Run | Arm | Rate | Throughput | OK | Failed | p50 | p95 | p99 | p999 | Worst-second p99 | Server CPU | Container CPU | Load generator | Busiest | CPU ms/op | Alloc/op | wow.query.busy (bulkhead) | Query bound | Errors |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| e1-steady | head | 150.0/s | 150.0/s | 13500 | 0 | 3.5 ms | 12.1 ms | 21.1 ms | n/a | 79.4 ms | 0.62 cores | kafka 47% · mongo 64% | 0.11 of 1 | mongo 0.64 | 11.52 | 229.1 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 0 s | - |
| e1-handover | head | 150.0/s | 150.0/s | 13500 | 0 | 5.5 ms | 31.6 ms | 1040.4 ms | n/a | 3571.7 ms | - | kafka 47% · mongo 70% | 0.14 of 1 | - | - | - | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 3 s | - |
| e3-steady | head | 50.0/s | 50.0/s | 4500 | 0 | 7.6 ms | 22.7 ms | 35.8 ms | n/a | 171.4 ms | 0.69 cores | kafka 45% · mongo 61% | 0.07 of 1 | server 0.69 | 34.94 | 710.9 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 0 s | - |
| e3-handover | head | 50.0/s | 50.0/s | 4500 | 0 | 11.8 ms | 43.8 ms | 720.9 ms | n/a | 2831.9 ms | - | kafka 44% · mongo 67% | 0.08 of 1 | - | - | - | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 1 s | - |

Anomalies:

| Suite | Run | Context | Anomaly | Detail |
| --- | --- | --- | --- | --- |
| e5-mongo@100k | e1-handover | hand-over | **tail read the store** | gap=12 |
| e5-mongo@100k | e1-handover | hand-over | **unstable** | second half against first, beyond the default limits: p50 +40.2% (±25.0%) |
| e5-mongo@100k | e1-handover | hand-over | **p99 > 10× p50** | p50 5.5 ms, p99 1040.4 ms |
| e5-mongo@100k | e3-steady | steady | **unstable** | second half against first, beyond the default limits: p50 -26.9% (±25.0%) |
| e5-mongo@100k | e3-handover | hand-over | **tail read the store** | gap=15 |
| e5-mongo@100k | e3-handover | hand-over | **p99 > 10× p50** | p50 11.8 ms, p99 720.9 ms |


### e5-pg@100k

E5 cluster of three nodes on PostgreSQL, as e5-mongo.

scenarios below, uniform keys over 100000 accounts; warm-up 30 s, measured 40 s. Runner: AMD EPYC 9V74 80-Core Processor, 4 cores.

Primed: every run touched each of the 100000 accounts once before its warm-up, untimed (82–84 s), then waited until the nodes were quiet again (3–4 s).

- `head`: build 385f3accbf

Three nodes, requests round-robin, 90 s measured; in the hand-over runs node 2 is stopped 25 s into the measured phase and restarted 20 s later.

| Run | Rate | Throughput | Failed | p50 | p99 | Worst-second p99 | Seconds below half the rate | Lowest second | Errors | Node signals (all nodes, measured phase) |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| e1-steady | 150.0/s | 150.0/s | 0 | 3.1 ms | 156.7 ms | 305.2 ms | 0 | 150/s | - | none |
| e1-handover | 150.0/s | 150.0/s | 0 | 5.8 ms | 489.5 ms | 2113.5 ms | 0 | 150/s | - | forwardFailed local=20 · routeLookedUp none=11,none-read=5,owner=3,owner-read=5 · stateRebuilt ungated-ran=26 · tailRead start=19 |
| e3-steady | 50.0/s | 50.0/s | 0 | 7.2 ms | 311.3 ms | 649.8 ms | 0 | 50/s | - | none |
| e3-handover | 50.0/s | 50.0/s | 0 | 17.0 ms | 745.5 ms | 1839.9 ms | 0 | 50/s | - | forwardFailed local=16 · routeLookedUp none-read=14,owner-read=6,none=8,failed=1,failed-read=1 · stateRebuilt ungated-ran=44 · tailRead start=23 |

| Run | Arm | Rate | Throughput | OK | Failed | p50 | p95 | p99 | p999 | Worst-second p99 | Server CPU | Container CPU | Load generator | Busiest | CPU ms/op | Alloc/op | wow.query.busy (bulkhead) | Query bound | Errors |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| e1-steady | head | 150.0/s | 150.0/s | 13500 | 0 | 3.1 ms | 73.7 ms | 156.7 ms | n/a | 305.2 ms | 0.44 cores | kafka 48% · postgres 13% | 0.12 of 1 | kafka 0.48 | 6.98 | 159.8 KB | - | datasets 8 of 8 · default 2 of 5, lowered 0, pressed 16 s | - |
| e1-handover | head | 150.0/s | 150.0/s | 13500 | 0 | 5.8 ms | 149.5 ms | 489.5 ms | n/a | 2113.5 ms | - | kafka 47% · postgres 17% | 0.15 of 1 | - | - | - | - | datasets 8 of 8 · default 2 of 5, lowered 0, pressed 19 s | - |
| e3-steady | head | 50.0/s | 50.0/s | 4500 | 0 | 7.2 ms | 146.4 ms | 311.3 ms | n/a | 649.8 ms | 0.53 cores | kafka 47% · postgres 13% | 0.08 of 1 | server 0.53 | 22.50 | 509.2 KB | - | datasets 8 of 8 · default 2 of 5, lowered 0, pressed 14 s | - |
| e3-handover | head | 50.0/s | 50.0/s | 4500 | 0 | 17.0 ms | 346.1 ms | 745.5 ms | n/a | 1839.9 ms | - | kafka 47% · postgres 15% | 0.08 of 1 | - | - | - | - | datasets 8 of 8 · default 2 of 5, lowered 0, pressed 25 s | - |

Anomalies:

| Suite | Run | Context | Anomaly | Detail |
| --- | --- | --- | --- | --- |
| e5-pg@100k | e1-steady | steady | **p99 > 10× p50** | p50 3.1 ms, p99 156.7 ms |
| e5-pg@100k | e1-handover | hand-over | **unstable** | second half against first, beyond the default limits: p50 +63.2% (±25.0%) |
| e5-pg@100k | e1-handover | hand-over | **p99 > 10× p50** | p50 5.8 ms, p99 489.5 ms |
| e5-pg@100k | e3-steady | steady | **unstable** | second half against first, beyond the default limits: p50 -43.6% (±25.0%) |
| e5-pg@100k | e3-steady | steady | **p99 > 10× p50** | p50 7.2 ms, p99 311.3 ms |
| e5-pg@100k | e3-handover | hand-over | **unstable** | second half against first, beyond the default limits: p50 +79.6% (±25.0%) |
| e5-pg@100k | e3-handover | hand-over | **p99 > 10× p50** | p50 17.0 ms, p99 745.5 ms |


### cliff-e3-pg@100k

E3 on PostgreSQL in fixed open-loop steps: where completions stop following the rate, and whether the tails fell back to the store (a cliff) or the node refused work (overload).

E3, uniform keys over 100000 accounts; warm-up 30 s, measured 40 s. Runner: AMD EPYC 9V45 96-Core Processor, 4 cores.

Primed: every run touched each of the 100000 accounts once before its warm-up, untimed (21–23 s), then waited until the nodes were quiet again (3–5 s).

- `head`: build 385f3accbf

| Step | Rate | Throughput | Kept up | Failed | p50 | p99 | Worst-second p99 | Errors | Node signals (measured phase) |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| s1-50 | 50.0/s | 50.0/s | yes | 0 | 3.3 ms | 26.2 ms | 73.3 ms | - | none |
| s2-100 | 100.0/s | 100.0/s | yes | 0 | 2.6 ms | 18.8 ms | 81.9 ms | - | none |
| s3-200 | 200.0/s | 200.0/s | yes | 0 | 1.9 ms | 34.8 ms | 87.6 ms | - | none |
| s4-300 | 300.0/s | 300.0/s | yes | 0 | 1.9 ms | 67.1 ms | 223.2 ms | - | none |
| s5-400 | 400.0/s | 400.0/s | yes | 0 | 1.8 ms | 98.3 ms | 354.3 ms | - | none |
| s6-500 | 500.0/s | 500.0/s | yes | 0 | 2.1 ms | 150.5 ms | 423.9 ms | - | none |

| Run | Arm | Rate | Throughput | OK | Failed | p50 | p95 | p99 | p999 | Worst-second p99 | Server CPU | Container CPU | Load generator | Busiest | CPU ms/op | Alloc/op | wow.query.busy (bulkhead) | Query bound | Errors |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| s1-50 | head | 50.0/s | 50.0/s | 3000 | 0 | 3.3 ms | 15.6 ms | 26.2 ms | n/a | 73.3 ms | 0.20 cores | kafka 40% · postgres 10% | 0.07 of 1 | kafka 0.40 | 13.98 | 300.0 KB | - | datasets 8 of 8 · default 2 of 5, lowered 0, pressed 0 s | - |
| s2-100 | head | 100.0/s | 100.0/s | 6000 | 0 | 2.6 ms | 6.4 ms | 18.8 ms | n/a | 81.9 ms | 0.34 cores | kafka 42% · postgres 18% | 0.11 of 1 | kafka 0.42 | 9.45 | 280.1 KB | - | datasets 8 of 8 · default 2 of 5, lowered 0, pressed 0 s | - |
| s3-200 | head | 200.0/s | 200.0/s | 12000 | 0 | 1.9 ms | 5.6 ms | 34.8 ms | n/a | 87.6 ms | 0.52 cores | kafka 45% · postgres 29% | 0.14 of 1 | server 0.52 | 6.33 | 262.3 KB | - | datasets 8 of 8 · default 2 of 5, lowered 0, pressed 0 s | - |
| s4-300 | head | 300.0/s | 300.0/s | 18000 | 0 | 1.9 ms | 34.0 ms | 67.1 ms | n/a | 223.2 ms | 0.64 cores | kafka 46% · postgres 41% | 0.16 of 1 | server 0.64 | 5.02 | 249.4 KB | - | datasets 8 of 8 · default 2 of 5, lowered 0, pressed 0 s | - |
| s5-400 | head | 400.0/s | 400.0/s | 24000 | 0 | 1.8 ms | 11.9 ms | 98.3 ms | n/a | 354.3 ms | 0.82 cores | kafka 47% · postgres 53% | 0.18 of 1 | server 0.82 | 4.54 | 247.5 KB | - | datasets 8 of 8 · default 2 of 5, lowered 0, pressed 0 s | - |
| s6-500 | head | 500.0/s | 500.0/s | 30000 | 0 | 2.1 ms | 44.3 ms | 150.5 ms | n/a | 423.9 ms | 0.89 cores | kafka 44% · postgres 63% | 0.20 of 1 | server 0.89 | 3.93 | 242.6 KB | - | datasets 8 of 8 · default 2 of 5, lowered 0, pressed 0 s | - |

Anomalies:

| Suite | Run | Context | Anomaly | Detail |
| --- | --- | --- | --- | --- |
| cliff-e3-pg@100k | s2-100 | steady | **unstable** | second half against first, beyond the default limits: p50 +27.1% (±25.0%) |
| cliff-e3-pg@100k | s4-300 | steady | **p99 > 10× p50** | p50 1.9 ms, p99 67.1 ms |
| cliff-e3-pg@100k | s5-400 | steady | **p99 > 10× p50** | p50 1.8 ms, p99 98.3 ms |
| cliff-e3-pg@100k | s6-500 | steady | **p99 > 10× p50** | p50 2.1 ms, p99 150.5 ms |


### cliff-e3-mongo@100k

E3 on MongoDB in fixed open-loop steps, as cliff-e3-pg.

E3, uniform keys over 100000 accounts; warm-up 30 s, measured 40 s. Runner: AMD EPYC 7763 64-Core Processor, 4 cores.

Primed: every run touched each of the 100000 accounts once before its warm-up, untimed (51–54 s), then waited until the nodes were quiet again (4–4 s).

- `head`: build 385f3accbf

| Step | Rate | Throughput | Kept up | Failed | p50 | p99 | Worst-second p99 | Errors | Node signals (measured phase) |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| s1-50 | 50.0/s | 50.0/s | yes | 0 | 6.0 ms | 21.5 ms | 105.5 ms | - | none |
| s2-100 | 100.0/s | 100.0/s | yes | 0 | 5.6 ms | 37.4 ms | 131.1 ms | - | none |
| s3-200 | 200.0/s | 200.0/s | yes | 0 | 8.8 ms | 57.1 ms | 136.2 ms | - | none |
| s4-300 | 300.0/s | 300.0/s | yes | 0 | 15.2 ms | 107.0 ms | 166.9 ms | - | none |
| s5-400 | 400.0/s | 400.0/s | yes | 0 | 27.1 ms | 294.9 ms | 553.0 ms | - | stateRebuilt ungated-ran=1 |
| s6-500 | 500.0/s | 500.0/s | yes | 0 | 57.6 ms | 1744.9 ms | 2277.4 ms | - | stateRebuilt ungated-ran=164 |

| Run | Arm | Rate | Throughput | OK | Failed | p50 | p95 | p99 | p999 | Worst-second p99 | Server CPU | Container CPU | Load generator | Busiest | CPU ms/op | Alloc/op | wow.query.busy (bulkhead) | Query bound | Errors |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| s1-50 | head | 50.0/s | 50.0/s | 3000 | 0 | 6.0 ms | 14.5 ms | 21.5 ms | n/a | 105.5 ms | 0.29 cores | kafka 53% · mongo 71% | 0.10 of 1 | mongo 0.71 | 30.70 | 480.7 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 0 s | - |
| s2-100 | head | 100.0/s | 100.0/s | 6000 | 0 | 5.6 ms | 20.1 ms | 37.4 ms | n/a | 131.1 ms | 0.48 cores | kafka 56% · mongo 92% | 0.15 of 1 | mongo 0.92 | 19.58 | 425.7 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 0 s | - |
| s3-200 | head | 200.0/s | 200.0/s | 12000 | 0 | 8.8 ms | 35.3 ms | 57.1 ms | n/a | 136.2 ms | 0.71 cores | kafka 57% · mongo 122% | 0.23 of 1 | mongo 1.22 | 12.47 | 360.5 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 0 s | - |
| s4-300 | head | 300.0/s | 300.0/s | 18000 | 0 | 15.2 ms | 64.8 ms | 107.0 ms | n/a | 166.9 ms | 0.78 cores | kafka 56% · mongo 136% | 0.26 of 1 | mongo 1.36 | 8.98 | 306.9 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 0 s | - |
| s5-400 | head | 400.0/s | 400.0/s | 24000 | 0 | 27.1 ms | 163.8 ms | 294.9 ms | n/a | 553.0 ms | 0.91 cores | kafka 51% · mongo 138% | 0.29 of 1 | mongo 1.38 | 6.99 | 265.6 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 1 s | - |
| s6-500 | head | 500.0/s | 500.0/s | 30000 | 0 | 57.6 ms | 1351.7 ms | 1744.9 ms | n/a | 2277.4 ms | 0.97 cores | kafka 53% · mongo 143% | 0.34 of 1 | mongo 1.43 | 5.87 | 242.8 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 13 s | - |

Anomalies:

| Suite | Run | Context | Anomaly | Detail |
| --- | --- | --- | --- | --- |
| cliff-e3-mongo@100k | s3-200 | steady | **unstable** | second half against first, beyond the default limits: p50 -45.3% (±25.0%) |
| cliff-e3-mongo@100k | s5-400 | steady | **unstable** | second half against first, beyond the default limits: p50 -54.2% (±25.0%) |
| cliff-e3-mongo@100k | s5-400 | steady | **p99 > 10× p50** | p50 27.1 ms, p99 294.9 ms |
| cliff-e3-mongo@100k | s6-500 | steady | **unstable** | second half against first, beyond the default limits: p50 -78.2% (±25.0%) |
| cliff-e3-mongo@100k | s6-500 | steady | **p99 > 10× p50** | p50 57.6 ms, p99 1744.9 ms |


