# V10 end-to-end benchmark (D224) on GitHub Actions

Head: `d64fb61ad0aed5bdc21811d9956df5b8b9ebd131` d64fb61ad0aed5bdc21811d9956df5b8b9ebd131; V10 baseline: none; harness and load generator from head.

Tier: L4; coverage: cold-mongo@1M, cold-pg@1M, sustainable-mongo@100k, sustainable-pg@100k, e5-mongo@100k, e5-pg@100k, cliff-e3-pg@100k, cliff-e3-mongo@100k.

Each suite ran on one runner of its own (a sessions suite of several sweeps, each sweep in fresh sessions on one of its own), so only its ratios compare across suites; absolute numbers are that runner's. Ratios are b/a per pair (head/base): median (min–max, n pairs). Lower is better except throughput.

## Anomalies

Checks: a partition paused (D243), a tail read the store after a gap or an overflow (D249), more than 1% errors, a measured second below half the rate, p99 above 10× p50 (when p99 ≥ 50 ms), a head allocating more than 5.0% more bytes per operation than its baseline. Errors, dips and tails are not checked where a run went past what the node keeps up with by design (probes, cliff steps that did not keep up).

| Suite | Run | Context | Anomaly | Detail |
| --- | --- | --- | --- | --- |
| e5-mongo@100k | e1-steady | steady | **p99 > 10× p50** | p50 3.8 ms, p99 74.2 ms |
| e5-mongo@100k | e1-handover | hand-over | **tail read the store** | gap=18 |
| e5-mongo@100k | e1-handover | hand-over | **unstable** | second half against first, beyond the default limits: p50 +93.0% (±25.0%) |
| e5-mongo@100k | e1-handover | hand-over | **p99 > 10× p50** | p50 6.8 ms, p99 516.1 ms |
| e5-mongo@100k | e3-steady | steady | **unstable** | second half against first, beyond the default limits: p50 -46.9% (±25.0%) |
| e5-mongo@100k | e3-steady | steady | **p99 > 10× p50** | p50 10.2 ms, p99 228.4 ms |
| e5-mongo@100k | e3-handover | hand-over | **tail read the store** | gap=8 |
| e5-mongo@100k | e3-handover | hand-over | **p99 > 10× p50** | p50 16.0 ms, p99 1433.6 ms |
| e5-pg@100k | e1-handover | hand-over | **unstable** | second half against first, beyond the default limits: p50 +57.0% (±25.0%) |
| e5-pg@100k | e1-handover | hand-over | **p99 > 10× p50** | p50 4.9 ms, p99 901.1 ms |
| e5-pg@100k | e3-steady | steady | **unstable** | second half against first, beyond the default limits: p50 -26.7% (±25.0%) |
| e5-pg@100k | e3-handover | hand-over | **unstable** | second half against first, beyond the default limits: p50 +25.3% (±25.0%) |
| e5-pg@100k | e3-handover | hand-over | **p99 > 10× p50** | p50 10.8 ms, p99 1003.5 ms |
| cliff-e3-pg@100k | s4-300 | steady | **unstable** | second half against first, beyond the default limits: p50 -49.8% (±25.0%) |
| cliff-e3-pg@100k | s5-400 | steady | **unstable** | second half against first, beyond the default limits: p50 -38.1% (±25.0%) |
| cliff-e3-pg@100k | s6-500 | steady | **unstable** | second half against first, beyond the default limits: p50 -59.9% (±25.0%) |
| cliff-e3-pg@100k | s6-500 | steady | **p99 > 10× p50** | p50 10.4 ms, p99 105.5 ms |
| cliff-e3-mongo@100k | s3-200 | steady | **unstable** | second half against first, beyond the default limits: p50 -43.3% (±25.0%) |
| cliff-e3-mongo@100k | s4-300 | steady | **unstable** | second half against first, beyond the default limits: p50 -35.8% (±25.0%) |
| cliff-e3-mongo@100k | s5-400 | steady | **unstable** | second half against first, beyond the default limits: p50 -29.9% (±25.0%) |
| cliff-e3-mongo@100k | s5-400 | steady | **p99 > 10× p50** | p50 26.8 ms, p99 440.3 ms |
| cliff-e3-mongo@100k | s6-500 | steady | **unstable** | second half against first, beyond the default limits: p50 -68.1% (±25.0%) |
| cliff-e3-mongo@100k | s6-500 | steady | **p99 > 10× p50** | p50 54.8 ms, p99 2228.2 ms |

## Sustainable rates (capacity guidance)

### sustainable-mongo@100k

| Scenario | Sustainable rate (≤1% errors, p99 ≤ 200 ms) | p50 | p99 | CPU ms/op | Saturation (closed loop) | Bracket |
| --- | --- | --- | --- | --- | --- | --- |
| E1 | **2448.8/s** | 7.9 ms | 142.3 ms | 1.08 | 4897.5/s | 2448.8–2601.8/s |
| E2 | **1381.3/s** | 23.9 ms | 177.2 ms | 1.94 | 2762.5/s | 1381.3–1467.6/s |
| E3 | **571.9/s** | 6.8 ms | 147.5 ms | 4.42 | 1830.0/s | 571.9–629.1/s |

### sustainable-pg@100k

| Scenario | Sustainable rate (≤1% errors, p99 ≤ 200 ms) | p50 | p99 | CPU ms/op | Saturation (closed loop) | Bracket |
| --- | --- | --- | --- | --- | --- | --- |
| E1 | **1838.5/s** | 11.3 ms | 89.1 ms | 1.45 | 3677.0/s | 1838.5–1953.4/s |
| E3 | **792.4/s** | 23.2 ms | 153.6 ms | 3.58 | ≥ 1584.9/s | 792.4–842.0/s |

## E5 cluster: steady and hand-over

### e5-mongo@100k

| Run | Rate | Throughput | Failed | p50 | p99 | Worst-second p99 | Seconds below half the rate | Lowest second | Errors | Node signals (all nodes, measured phase) |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| e1-steady | 150.0/s | 150.0/s | 0 | 3.8 ms | 74.2 ms | 166.9 ms | 0 | 150/s | - | none |
| e1-handover | 150.0/s | 150.0/s | 0 | 6.8 ms | 516.1 ms | 3194.9 ms | 0 | 150/s | - | forwardFailed local=12 · routeLookedUp none=12,none-read=13,owner-read=8,owner=1 · stateRebuilt ungated-ran=35 · tailRead gap=18,start=16,idle=2 |
| e3-steady | 50.0/s | 50.0/s | 0 | 10.2 ms | 228.4 ms | 428.2 ms | 0 | 50/s | - | none |
| e3-handover | 50.0/s | 50.0/s | 0 | 16.0 ms | 1433.6 ms | 4040.3 ms | 0 | 50/s | - | forwardFailed local=13 · routeLookedUp none=17,none-read=20,owner-read=4,owner=1,failed=6,failed-read=1 · stateRebuilt ungated-ran=71 · tailRead gap=8,start=28 |

### e5-pg@100k

| Run | Rate | Throughput | Failed | p50 | p99 | Worst-second p99 | Seconds below half the rate | Lowest second | Errors | Node signals (all nodes, measured phase) |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| e1-steady | 150.0/s | 150.0/s | 0 | 2.9 ms | 13.9 ms | 59.4 ms | 0 | 150/s | - | none |
| e1-handover | 150.0/s | 150.0/s | 0 | 4.9 ms | 901.1 ms | 2965.5 ms | 0 | 150/s | - | forwardFailed local=8 · routeLookedUp none=40,none-read=32,owner-read=4,failed=31,failed-read=1 · stateRebuilt ungated-ran=89 · tailRead start=36 |
| e3-steady | 50.0/s | 50.0/s | 0 | 7.3 ms | 28.7 ms | 62.5 ms | 0 | 50/s | - | none |
| e3-handover | 50.0/s | 50.0/s | 0 | 10.8 ms | 1003.5 ms | 2918.9 ms | 0 | 50/s | - | forwardFailed local=5 · routeLookedUp none=14,none-read=15,owner-read=5,owner=1,failed-read=1 · stateRebuilt ungated-ran=48 · tailRead start=22 |

## Runners

| Suite | CPU | Cores | Memory | JDK | CPU layout | JDBC pool |
| --- | --- | --- | --- | --- | --- | --- |
| cold-mongo@1M | AMD EPYC 9V74 80-Core Processor | 4 | 16 GB | Eclipse Adoptium 25.0.5.1+2-LTS | generator 3 · node 0-2 | - |
| cold-pg@1M | AMD EPYC 9V74 80-Core Processor | 4 | 16 GB | Eclipse Adoptium 25.0.5.1+2-LTS | generator 3 · node 0-2 | head 10 |
| sustainable-mongo@100k | AMD EPYC 9V45 96-Core Processor | 4 | 16 GB | Eclipse Adoptium 25.0.5.1+2-LTS | generator 3 · node 0-2 | - |
| sustainable-pg@100k | AMD EPYC 7763 64-Core Processor | 4 | 16 GB | Eclipse Adoptium 25.0.5.1+2-LTS | generator 3 · node 0-2 | head 10 |
| e5-mongo@100k | AMD EPYC 9V74 80-Core Processor | 4 | 16 GB | Eclipse Adoptium 25.0.5.1+2-LTS | generator 3 · node 0-2 | - |
| e5-pg@100k | AMD EPYC 7763 64-Core Processor | 4 | 16 GB | Eclipse Adoptium 25.0.5.1+2-LTS | generator 3 · node 0-2 | head 10 |
| cliff-e3-pg@100k | AMD EPYC 7763 64-Core Processor | 4 | 16 GB | Eclipse Adoptium 25.0.5.1+2-LTS | generator 3 · node 0-2 | head 10 |
| cliff-e3-mongo@100k | AMD EPYC 7763 64-Core Processor | 4 | 16 GB | Eclipse Adoptium 25.0.5.1+2-LTS | generator 3 · node 0-2 | - |

## Saturation points (closed loop)

| Suite | Arm | Saturation | Concurrency | Open-loop rate | Share of saturation |
| --- | --- | --- | --- | --- | --- |

## E3 cliff steps

Fixed open-loop steps, a minute each on fresh containers. "Kept up": at most 1% failed and at least 97% of the rate completed. V10 signals count from the server start (seeding included): `tailRead` reasons other than `start` mean the tails fell back to the store, `refused wow.command.busy` that the node shed load.

### cliff-e3-pg@100k

| Step | Rate | Throughput | Kept up | Failed | p50 | p99 | Worst-second p99 | Errors | Node signals (measured phase) |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| s1-50 | 50.0/s | 50.0/s | yes | 0 | 3.2 ms | 10.9 ms | 35.4 ms | - | none |
| s2-100 | 100.0/s | 100.0/s | yes | 0 | 2.8 ms | 9.8 ms | 56.1 ms | - | none |
| s3-200 | 200.0/s | 200.0/s | yes | 0 | 2.7 ms | 14.0 ms | 88.1 ms | - | none |
| s4-300 | 300.0/s | 300.0/s | yes | 0 | 3.7 ms | 35.6 ms | 112.6 ms | - | none |
| s5-400 | 400.0/s | 400.0/s | yes | 0 | 5.7 ms | 52.2 ms | 120.3 ms | - | none |
| s6-500 | 500.0/s | 500.0/s | yes | 0 | 10.4 ms | 105.5 ms | 192.5 ms | - | none |

### cliff-e3-mongo@100k

| Step | Rate | Throughput | Kept up | Failed | p50 | p99 | Worst-second p99 | Errors | Node signals (measured phase) |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| s1-50 | 50.0/s | 50.0/s | yes | 0 | 6.5 ms | 26.5 ms | 83.3 ms | - | none |
| s2-100 | 100.0/s | 100.0/s | yes | 0 | 6.5 ms | 37.6 ms | 100.4 ms | - | none |
| s3-200 | 200.0/s | 200.0/s | yes | 0 | 11.0 ms | 61.2 ms | 144.4 ms | - | none |
| s4-300 | 300.0/s | 300.0/s | yes | 0 | 15.7 ms | 87.6 ms | 155.6 ms | - | none |
| s5-400 | 400.0/s | 400.0/s | yes | 0 | 26.8 ms | 440.3 ms | 815.1 ms | - | none |
| s6-500 | 500.0/s | 500.0/s | yes | 0 | 54.8 ms | 2228.2 ms | 2719.7 ms | - | stateRebuilt ungated-ran=84 |

---

### cold-mongo@1M

A million accounts on MongoDB, uniform keys, so the caches miss (cold): E1 writes and E4 point reads at fixed rates.

scenarios below, uniform keys over 1000000 accounts; warm-up 30 s, measured 40 s. Runner: AMD EPYC 9V74 80-Core Processor, 4 cores.

Cold: not primed on purpose; the caches start empty and the keys are uniform over 1000000 accounts.
The accounts exceed the node's state cache (a tenth of the 1 GB heap, about 104857 states of few requests): the steady state is a full cache with evictions.

- `head`: build d64fb61ad0

| Run | Arm | Rate | Throughput | OK | Failed | p50 | p95 | p99 | p999 | Worst-second p99 | Server CPU | Container CPU | Load generator | Busiest | CPU ms/op | Alloc/op | wow.query.busy (bulkhead) | Query bound | Errors |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| d1-head-e1-200 | head | 200.0/s | 200.0/s | 8000 | 0 | 3.7 ms | 19.7 ms | 45.3 ms | n/a | 140.3 ms | 0.39 cores | kafka 47% · mongo 92% | 0.14 of 1 | mongo 0.92 | 8.91 | 280.5 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 0 s | - |
| d2-head-e4-state-500 | head | 500.0/s | 500.0/s | 20000 | 0 | 0.7 ms | 2.9 ms | 5.2 ms | n/a | 23.3 ms | 0.20 cores | kafka 42% · mongo 44% | 0.15 of 1 | mongo 0.44 | 2.10 | 71.3 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 0 s | - |


### cold-pg@1M

A million accounts on PostgreSQL, as cold-mongo.

scenarios below, uniform keys over 1000000 accounts; warm-up 30 s, measured 40 s. Runner: AMD EPYC 9V74 80-Core Processor, 4 cores.

Cold: not primed on purpose; the caches start empty and the keys are uniform over 1000000 accounts.
The accounts exceed the node's state cache (a tenth of the 1 GB heap, about 104857 states of few requests): the steady state is a full cache with evictions.

- `head`: build d64fb61ad0

| Run | Arm | Rate | Throughput | OK | Failed | p50 | p95 | p99 | p999 | Worst-second p99 | Server CPU | Container CPU | Load generator | Busiest | CPU ms/op | Alloc/op | wow.query.busy (bulkhead) | Query bound | Errors |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| d1-head-e1-200 | head | 200.0/s | 200.0/s | 8000 | 0 | 1.5 ms | 4.2 ms | 10.8 ms | n/a | 82.9 ms | 0.29 cores | kafka 46% · postgres 19% | 0.12 of 1 | kafka 0.46 | 4.70 | 130.7 KB | - | datasets 8 of 8 · default 2 of 5, lowered 0, pressed 0 s | - |
| d2-head-e4-state-500 | head | 500.0/s | 500.0/s | 20000 | 0 | 0.5 ms | 1.9 ms | 3.5 ms | n/a | 12.0 ms | 0.15 cores | kafka 47% · postgres 8% | 0.13 of 1 | kafka 0.47 | 1.40 | 38.0 KB | - | datasets 8 of 8 · default 2 of 5, lowered 0, pressed 0 s | - |


### sustainable-mongo@100k

Capacity guidance on MongoDB: per scenario, the highest open-loop rate with at most 1% errors and p99 within the limit, by bisection.

scenarios below, uniform keys over 100000 accounts; warm-up 30 s, measured 40 s. Runner: AMD EPYC 9V45 96-Core Processor, 4 cores.

Primed: every run touched each of the 100000 accounts once before its warm-up, untimed (23–26 s), then waited until the nodes were quiet again (3–5 s).

- `head`: build d64fb61ad0

| Arm | Saturation (closed loop) | Concurrency | Open-loop rate | Share of saturation |
| --- | --- | --- | --- | --- |
| head | **missing** | - | -/s | - |

Open-loop calibration probes (not part of the results):

| Run | Arm | Rate | Throughput | OK | Failed | p50 | p95 | p99 | p999 | Worst-second p99 | Server CPU | Container CPU | Load generator | Busiest | CPU ms/op | Alloc/op | wow.query.busy (bulkhead) | Query bound | Errors |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| e1-probe1 | head | 2448.8/s | 2448.8/s | 73464 | 0 | 7.9 ms | 62.5 ms | 142.3 ms | n/a | 348.2 ms | 0.88 cores | kafka 43% · mongo 134% | 0.55 of 1 | mongo 1.34 | 1.08 | 92.1 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 0 s | - |
| e1-probe2 | head | 3673.1/s | 3668.0/s | 110041 | 152 | 48.1 ms | 264.2 ms | 440.3 ms | n/a | 675.8 ms | 0.96 cores | kafka 38% · mongo 143% | 0.74 of 1 | mongo 1.43 | 0.76 | 80.8 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 9 s | generator-overload 152 |
| e1-probe3 | head | 3060.9/s | 3060.9/s | 91827 | 0 | 15.7 ms | 101.4 ms | 239.6 ms | n/a | 409.6 ms | 0.93 cores | kafka 43% · mongo 138% | 0.64 of 1 | mongo 1.38 | 0.89 | 85.2 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 2 s | - |
| e1-probe4 | head | 2754.8/s | 2754.8/s | 82643 | 0 | 13.7 ms | 91.1 ms | 232.4 ms | n/a | 426.0 ms | 0.91 cores | kafka 42% · mongo 138% | 0.61 of 1 | mongo 1.38 | 0.98 | 87.7 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 1 s | - |
| e1-probe5 | head | 2601.8/s | 2601.8/s | 78053 | 0 | 10.0 ms | 81.4 ms | 221.2 ms | n/a | 374.8 ms | 0.91 cores | kafka 39% · mongo 137% | 0.57 of 1 | mongo 1.37 | 1.03 | 89.8 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 0 s | - |
| e2-probe1 | head | 1381.3/s | 1381.3/s | 41439 | 0 | 23.9 ms | 116.2 ms | 177.2 ms | n/a | 237.6 ms | 0.94 cores | kafka 41% · mongo 133% | 0.54 of 1 | mongo 1.33 | 1.94 | 174.1 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 0 s | - |
| e2-probe2 | head | 2071.9/s | 2071.9/s | 62157 | 0 | 229.4 ms | 589.8 ms | 720.9 ms | n/a | 897.0 ms | 0.99 cores | kafka 40% · mongo 137% | 0.70 of 1 | mongo 1.37 | 1.33 | 156.4 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 11 s | - |
| e2-probe3 | head | 1726.6/s | 1726.6/s | 51798 | 0 | 50.7 ms | 218.1 ms | 297.0 ms | n/a | 395.3 ms | 0.98 cores | kafka 38% · mongo 136% | 0.60 of 1 | mongo 1.36 | 1.57 | 165.5 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 1 s | - |
| e2-probe4 | head | 1553.9/s | 1553.9/s | 46617 | 0 | 46.3 ms | 178.2 ms | 239.6 ms | n/a | 288.8 ms | 0.96 cores | kafka 41% · mongo 135% | 0.57 of 1 | mongo 1.35 | 1.76 | 166.4 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 1 s | - |
| e2-probe5 | head | 1467.6/s | 1467.6/s | 44028 | 0 | 25.5 ms | 189.4 ms | 272.4 ms | n/a | 419.8 ms | 0.93 cores | kafka 43% · mongo 134% | 0.55 of 1 | mongo 1.34 | 1.84 | 172.6 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 2 s | - |
| e3-probe1 | head | 915.0/s | 915.0/s | 27450 | 0 | 13.3 ms | 137.2 ms | 255.0 ms | n/a | 444.4 ms | 0.81 cores | kafka 42% · mongo 141% | 0.27 of 1 | mongo 1.41 | 2.88 | 248.8 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 1 s | - |
| e3-probe2 | head | 457.5/s | 457.5/s | 13725 | 0 | 5.0 ms | 29.8 ms | 97.3 ms | n/a | 216.1 ms | 0.68 cores | kafka 40% · mongo 131% | 0.15 of 1 | mongo 1.31 | 5.22 | 336.8 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 0 s | - |
| e3-probe3 | head | 686.3/s | 686.3/s | 20589 | 0 | 9.2 ms | 61.2 ms | 205.8 ms | n/a | 350.2 ms | 0.77 cores | kafka 43% · mongo 135% | 0.22 of 1 | mongo 1.35 | 3.71 | 276.7 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 0 s | - |
| e3-probe4 | head | 571.9/s | 571.9/s | 17157 | 0 | 6.8 ms | 39.2 ms | 147.5 ms | n/a | 292.9 ms | 0.74 cores | kafka 45% · mongo 134% | 0.17 of 1 | mongo 1.34 | 4.42 | 305.5 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 0 s | - |
| e3-probe5 | head | 629.1/s | 629.1/s | 18872 | 0 | 8.0 ms | 54.0 ms | 203.8 ms | n/a | 319.5 ms | 0.77 cores | kafka 42% · mongo 134% | 0.18 of 1 | mongo 1.34 | 4.02 | 287.9 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 0 s | - |

| Scenario | Sustainable rate (≤1% errors, p99 ≤ 200 ms) | p50 | p99 | CPU ms/op | Saturation (closed loop) | Bracket |
| --- | --- | --- | --- | --- | --- | --- |
| E1 | **2448.8/s** | 7.9 ms | 142.3 ms | 1.08 | 4897.5/s | 2448.8–2601.8/s |
| E2 | **1381.3/s** | 23.9 ms | 177.2 ms | 1.94 | 2762.5/s | 1381.3–1467.6/s |
| E3 | **571.9/s** | 6.8 ms | 147.5 ms | 4.42 | 1830.0/s | 571.9–629.1/s |

| Run | Arm | Rate | Throughput | OK | Failed | p50 | p95 | p99 | p999 | Worst-second p99 | Server CPU | Container CPU | Load generator | Busiest | CPU ms/op | Alloc/op | wow.query.busy (bulkhead) | Query bound | Errors |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |


### sustainable-pg@100k

Capacity guidance on PostgreSQL: per scenario, the highest open-loop rate with at most 1% errors and p99 within the limit, by bisection.

scenarios below, uniform keys over 100000 accounts; warm-up 30 s, measured 40 s. Runner: AMD EPYC 7763 64-Core Processor, 4 cores.

Primed: every run touched each of the 100000 accounts once before its warm-up, untimed (43–46 s), then waited until the nodes were quiet again (4–4 s).

- `head`: build d64fb61ad0

| Arm | Saturation (closed loop) | Concurrency | Open-loop rate | Share of saturation |
| --- | --- | --- | --- | --- |
| head | **missing** | - | -/s | - |

Open-loop calibration probes (not part of the results):

| Run | Arm | Rate | Throughput | OK | Failed | p50 | p95 | p99 | p999 | Worst-second p99 | Server CPU | Container CPU | Load generator | Busiest | CPU ms/op | Alloc/op | wow.query.busy (bulkhead) | Query bound | Errors |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| e1-probe1 | head | 1838.5/s | 1838.5/s | 55155 | 0 | 11.3 ms | 53.0 ms | 89.1 ms | n/a | 153.6 ms | 1.22 cores | kafka 57% · postgres 88% | 0.68 of 1 | server 1.22 | 1.45 | 86.0 KB | - | datasets 8 of 8 · default 2 of 5, lowered 0, pressed 0 s | - |
| e1-probe2 | head | 2757.8/s | 2746.6/s | 82397 | 336 | 186.4 ms | 598.0 ms | 733.2 ms | n/a | 983.0 ms | 1.53 cores | kafka 57% · postgres 75% | 0.86 of 1 | server 1.53 | 1.04 | 76.1 KB | - | datasets 8 of 8 · default 2 of 5, lowered 0, pressed 10 s | generator-overload 336 |
| e1-probe3 | head | 2298.1/s | 2298.1/s | 68943 | 0 | 37.1 ms | 528.4 ms | 770.0 ms | n/a | 827.4 ms | 1.30 cores | kafka 56% · postgres 83% | 0.81 of 1 | server 1.30 | 1.17 | 80.9 KB | - | datasets 8 of 8 · default 2 of 5, lowered 0, pressed 6 s | - |
| e1-probe4 | head | 2068.3/s | 2068.3/s | 62048 | 0 | 18.9 ms | 158.7 ms | 294.9 ms | n/a | 423.9 ms | 1.27 cores | kafka 57% · postgres 85% | 0.74 of 1 | server 1.27 | 1.30 | 81.9 KB | - | datasets 8 of 8 · default 2 of 5, lowered 0, pressed 1 s | - |
| e1-probe5 | head | 1953.4/s | 1953.4/s | 58602 | 0 | 16.6 ms | 190.5 ms | 284.7 ms | n/a | 401.4 ms | 1.23 cores | kafka 60% · postgres 87% | 0.74 of 1 | server 1.23 | 1.38 | 83.0 KB | - | datasets 8 of 8 · default 2 of 5, lowered 0, pressed 1 s | - |
| e3-probe1 | head | 792.4/s | 792.4/s | 23772 | 0 | 23.2 ms | 107.5 ms | 153.6 ms | n/a | 222.2 ms | 1.32 cores | kafka 56% · postgres 96% | 0.37 of 1 | server 1.32 | 3.58 | 222.7 KB | - | datasets 8 of 8 · default 2 of 5, lowered 0, pressed 0 s | - |
| e3-probe2 | head | 1188.7/s | 986.6/s | 29597 | 6063 | 1884.2 ms | 2687.0 ms | 2998.3 ms | n/a | 3276.8 ms | 1.68 cores | kafka 57% · postgres 72% | 0.40 of 1 | server 1.68 | 3.00 | 173.2 KB | - | datasets 8 of 8 · default 2 of 5, lowered 0, pressed 20 s | generator-overload 6063 |
| e3-probe3 | head | 990.5/s | 949.8/s | 28494 | 1221 | 1695.7 ms | 2539.5 ms | 2785.3 ms | n/a | 3031.0 ms | 1.66 cores | kafka 57% · postgres 70% | 0.40 of 1 | server 1.66 | 3.08 | 197.5 KB | - | datasets 8 of 8 · default 2 of 5, lowered 0, pressed 19 s | generator-overload 1221 |
| e3-probe4 | head | 891.5/s | 891.5/s | 26745 | 0 | 184.3 ms | 1138.7 ms | 1294.3 ms | n/a | 1507.3 ms | 1.56 cores | kafka 57% · postgres 78% | 0.38 of 1 | server 1.56 | 3.26 | 212.3 KB | - | datasets 8 of 8 · default 2 of 5, lowered 0, pressed 11 s | - |
| e3-probe5 | head | 842.0/s | 842.0/s | 25260 | 0 | 77.8 ms | 391.2 ms | 630.8 ms | n/a | 798.7 ms | 1.54 cores | kafka 53% · postgres 80% | 0.37 of 1 | server 1.54 | 3.41 | 214.7 KB | - | datasets 8 of 8 · default 2 of 5, lowered 0, pressed 2 s | - |

| Scenario | Sustainable rate (≤1% errors, p99 ≤ 200 ms) | p50 | p99 | CPU ms/op | Saturation (closed loop) | Bracket |
| --- | --- | --- | --- | --- | --- | --- |
| E1 | **1838.5/s** | 11.3 ms | 89.1 ms | 1.45 | 3677.0/s | 1838.5–1953.4/s |
| E3 | **792.4/s** | 23.2 ms | 153.6 ms | 3.58 | ≥ 1584.9/s | 792.4–842.0/s |

| Run | Arm | Rate | Throughput | OK | Failed | p50 | p95 | p99 | p999 | Worst-second p99 | Server CPU | Container CPU | Load generator | Busiest | CPU ms/op | Alloc/op | wow.query.busy (bulkhead) | Query bound | Errors |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |


### e5-mongo@100k

E5 cluster of three nodes on MongoDB, requests round-robin: E1 and E3 steady, then with one node stopped and restarted mid-measurement (its partitions handed over and back).

scenarios below, uniform keys over 100000 accounts; warm-up 30 s, measured 40 s. Runner: AMD EPYC 9V74 80-Core Processor, 4 cores.

Primed: every run touched each of the 100000 accounts once before its warm-up, untimed (102–115 s), then waited until the nodes were quiet again (3–4 s).

- `head`: build d64fb61ad0

Three nodes, requests round-robin, 90 s measured; in the hand-over runs node 2 is stopped 25 s into the measured phase and restarted 20 s later.

| Run | Rate | Throughput | Failed | p50 | p99 | Worst-second p99 | Seconds below half the rate | Lowest second | Errors | Node signals (all nodes, measured phase) |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| e1-steady | 150.0/s | 150.0/s | 0 | 3.8 ms | 74.2 ms | 166.9 ms | 0 | 150/s | - | none |
| e1-handover | 150.0/s | 150.0/s | 0 | 6.8 ms | 516.1 ms | 3194.9 ms | 0 | 150/s | - | forwardFailed local=12 · routeLookedUp none=12,none-read=13,owner-read=8,owner=1 · stateRebuilt ungated-ran=35 · tailRead gap=18,start=16,idle=2 |
| e3-steady | 50.0/s | 50.0/s | 0 | 10.2 ms | 228.4 ms | 428.2 ms | 0 | 50/s | - | none |
| e3-handover | 50.0/s | 50.0/s | 0 | 16.0 ms | 1433.6 ms | 4040.3 ms | 0 | 50/s | - | forwardFailed local=13 · routeLookedUp none=17,none-read=20,owner-read=4,owner=1,failed=6,failed-read=1 · stateRebuilt ungated-ran=71 · tailRead gap=8,start=28 |

| Run | Arm | Rate | Throughput | OK | Failed | p50 | p95 | p99 | p999 | Worst-second p99 | Server CPU | Container CPU | Load generator | Busiest | CPU ms/op | Alloc/op | wow.query.busy (bulkhead) | Query bound | Errors |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| e1-steady | head | 150.0/s | 150.0/s | 13500 | 0 | 3.8 ms | 20.6 ms | 74.2 ms | n/a | 166.9 ms | 0.51 cores | kafka 48% · mongo 62% | 0.12 of 1 | mongo 0.62 | 10.70 | 236.1 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 4 s | - |
| e1-handover | head | 150.0/s | 150.0/s | 13500 | 0 | 6.8 ms | 62.2 ms | 516.1 ms | n/a | 3194.9 ms | - | kafka 45% · mongo 68% | 0.15 of 1 | - | - | - | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 6 s | - |
| e3-steady | head | 50.0/s | 50.0/s | 4500 | 0 | 10.2 ms | 101.9 ms | 228.4 ms | n/a | 428.2 ms | 0.70 cores | kafka 46% · mongo 60% | 0.09 of 1 | server 0.70 | 35.14 | 738.2 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 11 s | - |
| e3-handover | head | 50.0/s | 50.0/s | 4500 | 0 | 16.0 ms | 156.7 ms | 1433.6 ms | n/a | 4040.3 ms | - | kafka 45% · mongo 64% | 0.09 of 1 | - | - | - | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 3 s | - |

Anomalies:

| Suite | Run | Context | Anomaly | Detail |
| --- | --- | --- | --- | --- |
| e5-mongo@100k | e1-steady | steady | **p99 > 10× p50** | p50 3.8 ms, p99 74.2 ms |
| e5-mongo@100k | e1-handover | hand-over | **tail read the store** | gap=18 |
| e5-mongo@100k | e1-handover | hand-over | **unstable** | second half against first, beyond the default limits: p50 +93.0% (±25.0%) |
| e5-mongo@100k | e1-handover | hand-over | **p99 > 10× p50** | p50 6.8 ms, p99 516.1 ms |
| e5-mongo@100k | e3-steady | steady | **unstable** | second half against first, beyond the default limits: p50 -46.9% (±25.0%) |
| e5-mongo@100k | e3-steady | steady | **p99 > 10× p50** | p50 10.2 ms, p99 228.4 ms |
| e5-mongo@100k | e3-handover | hand-over | **tail read the store** | gap=8 |
| e5-mongo@100k | e3-handover | hand-over | **p99 > 10× p50** | p50 16.0 ms, p99 1433.6 ms |


### e5-pg@100k

E5 cluster of three nodes on PostgreSQL, as e5-mongo.

scenarios below, uniform keys over 100000 accounts; warm-up 30 s, measured 40 s. Runner: AMD EPYC 7763 64-Core Processor, 4 cores.

Primed: every run touched each of the 100000 accounts once before its warm-up, untimed (117–124 s), then waited until the nodes were quiet again (4–4 s).

- `head`: build d64fb61ad0

Three nodes, requests round-robin, 90 s measured; in the hand-over runs node 2 is stopped 25 s into the measured phase and restarted 20 s later.

| Run | Rate | Throughput | Failed | p50 | p99 | Worst-second p99 | Seconds below half the rate | Lowest second | Errors | Node signals (all nodes, measured phase) |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| e1-steady | 150.0/s | 150.0/s | 0 | 2.9 ms | 13.9 ms | 59.4 ms | 0 | 150/s | - | none |
| e1-handover | 150.0/s | 150.0/s | 0 | 4.9 ms | 901.1 ms | 2965.5 ms | 0 | 150/s | - | forwardFailed local=8 · routeLookedUp none=40,none-read=32,owner-read=4,failed=31,failed-read=1 · stateRebuilt ungated-ran=89 · tailRead start=36 |
| e3-steady | 50.0/s | 50.0/s | 0 | 7.3 ms | 28.7 ms | 62.5 ms | 0 | 50/s | - | none |
| e3-handover | 50.0/s | 50.0/s | 0 | 10.8 ms | 1003.5 ms | 2918.9 ms | 0 | 50/s | - | forwardFailed local=5 · routeLookedUp none=14,none-read=15,owner-read=5,owner=1,failed-read=1 · stateRebuilt ungated-ran=48 · tailRead start=22 |

| Run | Arm | Rate | Throughput | OK | Failed | p50 | p95 | p99 | p999 | Worst-second p99 | Server CPU | Container CPU | Load generator | Busiest | CPU ms/op | Alloc/op | wow.query.busy (bulkhead) | Query bound | Errors |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| e1-steady | head | 150.0/s | 150.0/s | 13500 | 0 | 2.9 ms | 8.9 ms | 13.9 ms | n/a | 59.4 ms | 0.68 cores | kafka 57% · postgres 15% | 0.15 of 1 | server 0.68 | 9.33 | 162.1 KB | - | datasets 8 of 8 · default 2 of 5, lowered 0, pressed 0 s | - |
| e1-handover | head | 150.0/s | 150.0/s | 13500 | 0 | 4.9 ms | 26.4 ms | 901.1 ms | n/a | 2965.5 ms | - | kafka 55% · postgres 18% | 0.19 of 1 | - | - | - | - | datasets 8 of 8 · default 2 of 5, lowered 0, pressed 1 s | - |
| e3-steady | head | 50.0/s | 50.0/s | 4500 | 0 | 7.3 ms | 19.5 ms | 28.7 ms | n/a | 62.5 ms | 0.85 cores | kafka 53% · postgres 16% | 0.09 of 1 | server 0.85 | 30.89 | 521.7 KB | - | datasets 8 of 8 · default 2 of 5, lowered 0, pressed 0 s | - |
| e3-handover | head | 50.0/s | 50.0/s | 4500 | 0 | 10.8 ms | 42.5 ms | 1003.5 ms | n/a | 2918.9 ms | - | kafka 55% · postgres 19% | 0.10 of 1 | - | - | - | - | datasets 8 of 8 · default 2 of 5, lowered 0, pressed 0 s | - |

Anomalies:

| Suite | Run | Context | Anomaly | Detail |
| --- | --- | --- | --- | --- |
| e5-pg@100k | e1-handover | hand-over | **unstable** | second half against first, beyond the default limits: p50 +57.0% (±25.0%) |
| e5-pg@100k | e1-handover | hand-over | **p99 > 10× p50** | p50 4.9 ms, p99 901.1 ms |
| e5-pg@100k | e3-steady | steady | **unstable** | second half against first, beyond the default limits: p50 -26.7% (±25.0%) |
| e5-pg@100k | e3-handover | hand-over | **unstable** | second half against first, beyond the default limits: p50 +25.3% (±25.0%) |
| e5-pg@100k | e3-handover | hand-over | **p99 > 10× p50** | p50 10.8 ms, p99 1003.5 ms |


### cliff-e3-pg@100k

E3 on PostgreSQL in fixed open-loop steps: where completions stop following the rate, and whether the tails fell back to the store (a cliff) or the node refused work (overload).

E3, uniform keys over 100000 accounts; warm-up 30 s, measured 40 s. Runner: AMD EPYC 7763 64-Core Processor, 4 cores.

Primed: every run touched each of the 100000 accounts once before its warm-up, untimed (41–42 s), then waited until the nodes were quiet again (4–5 s).

- `head`: build d64fb61ad0

| Step | Rate | Throughput | Kept up | Failed | p50 | p99 | Worst-second p99 | Errors | Node signals (measured phase) |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| s1-50 | 50.0/s | 50.0/s | yes | 0 | 3.2 ms | 10.9 ms | 35.4 ms | - | none |
| s2-100 | 100.0/s | 100.0/s | yes | 0 | 2.8 ms | 9.8 ms | 56.1 ms | - | none |
| s3-200 | 200.0/s | 200.0/s | yes | 0 | 2.7 ms | 14.0 ms | 88.1 ms | - | none |
| s4-300 | 300.0/s | 300.0/s | yes | 0 | 3.7 ms | 35.6 ms | 112.6 ms | - | none |
| s5-400 | 400.0/s | 400.0/s | yes | 0 | 5.7 ms | 52.2 ms | 120.3 ms | - | none |
| s6-500 | 500.0/s | 500.0/s | yes | 0 | 10.4 ms | 105.5 ms | 192.5 ms | - | none |

| Run | Arm | Rate | Throughput | OK | Failed | p50 | p95 | p99 | p999 | Worst-second p99 | Server CPU | Container CPU | Load generator | Busiest | CPU ms/op | Alloc/op | wow.query.busy (bulkhead) | Query bound | Errors |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| s1-50 | head | 50.0/s | 50.0/s | 3000 | 0 | 3.2 ms | 7.2 ms | 10.9 ms | n/a | 35.4 ms | 0.26 cores | kafka 57% · postgres 15% | 0.08 of 1 | kafka 0.57 | 19.45 | 302.5 KB | - | datasets 8 of 8 · default 2 of 5, lowered 0, pressed 0 s | - |
| s2-100 | head | 100.0/s | 100.0/s | 6000 | 0 | 2.8 ms | 6.8 ms | 9.8 ms | n/a | 56.1 ms | 0.46 cores | kafka 57% · postgres 25% | 0.13 of 1 | kafka 0.57 | 12.80 | 283.7 KB | - | datasets 8 of 8 · default 2 of 5, lowered 0, pressed 0 s | - |
| s3-200 | head | 200.0/s | 200.0/s | 12000 | 0 | 2.7 ms | 7.5 ms | 14.0 ms | n/a | 88.1 ms | 0.74 cores | kafka 64% · postgres 46% | 0.18 of 1 | server 0.74 | 9.18 | 263.3 KB | - | datasets 8 of 8 · default 2 of 5, lowered 0, pressed 0 s | - |
| s4-300 | head | 300.0/s | 300.0/s | 18000 | 0 | 3.7 ms | 18.9 ms | 35.6 ms | n/a | 112.6 ms | 1.09 cores | kafka 56% · postgres 66% | 0.22 of 1 | server 1.09 | 7.70 | 254.4 KB | - | datasets 8 of 8 · default 2 of 5, lowered 0, pressed 0 s | - |
| s5-400 | head | 400.0/s | 400.0/s | 24000 | 0 | 5.7 ms | 20.1 ms | 52.2 ms | n/a | 120.3 ms | 1.16 cores | kafka 59% · postgres 80% | 0.26 of 1 | server 1.16 | 6.38 | 249.8 KB | - | datasets 8 of 8 · default 2 of 5, lowered 0, pressed 0 s | - |
| s6-500 | head | 500.0/s | 500.0/s | 30000 | 0 | 10.4 ms | 50.4 ms | 105.5 ms | n/a | 192.5 ms | 1.30 cores | kafka 52% · postgres 83% | 0.29 of 1 | server 1.30 | 5.29 | 247.5 KB | - | datasets 8 of 8 · default 2 of 5, lowered 0, pressed 0 s | - |

Anomalies:

| Suite | Run | Context | Anomaly | Detail |
| --- | --- | --- | --- | --- |
| cliff-e3-pg@100k | s4-300 | steady | **unstable** | second half against first, beyond the default limits: p50 -49.8% (±25.0%) |
| cliff-e3-pg@100k | s5-400 | steady | **unstable** | second half against first, beyond the default limits: p50 -38.1% (±25.0%) |
| cliff-e3-pg@100k | s6-500 | steady | **unstable** | second half against first, beyond the default limits: p50 -59.9% (±25.0%) |
| cliff-e3-pg@100k | s6-500 | steady | **p99 > 10× p50** | p50 10.4 ms, p99 105.5 ms |


### cliff-e3-mongo@100k

E3 on MongoDB in fixed open-loop steps, as cliff-e3-pg.

E3, uniform keys over 100000 accounts; warm-up 30 s, measured 40 s. Runner: AMD EPYC 7763 64-Core Processor, 4 cores.

Primed: every run touched each of the 100000 accounts once before its warm-up, untimed (51–55 s), then waited until the nodes were quiet again (4–4 s).

- `head`: build d64fb61ad0

| Step | Rate | Throughput | Kept up | Failed | p50 | p99 | Worst-second p99 | Errors | Node signals (measured phase) |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| s1-50 | 50.0/s | 50.0/s | yes | 0 | 6.5 ms | 26.5 ms | 83.3 ms | - | none |
| s2-100 | 100.0/s | 100.0/s | yes | 0 | 6.5 ms | 37.6 ms | 100.4 ms | - | none |
| s3-200 | 200.0/s | 200.0/s | yes | 0 | 11.0 ms | 61.2 ms | 144.4 ms | - | none |
| s4-300 | 300.0/s | 300.0/s | yes | 0 | 15.7 ms | 87.6 ms | 155.6 ms | - | none |
| s5-400 | 400.0/s | 400.0/s | yes | 0 | 26.8 ms | 440.3 ms | 815.1 ms | - | none |
| s6-500 | 500.0/s | 500.0/s | yes | 0 | 54.8 ms | 2228.2 ms | 2719.7 ms | - | stateRebuilt ungated-ran=84 |

| Run | Arm | Rate | Throughput | OK | Failed | p50 | p95 | p99 | p999 | Worst-second p99 | Server CPU | Container CPU | Load generator | Busiest | CPU ms/op | Alloc/op | wow.query.busy (bulkhead) | Query bound | Errors |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| s1-50 | head | 50.0/s | 50.0/s | 3000 | 0 | 6.5 ms | 16.0 ms | 26.5 ms | n/a | 83.3 ms | 0.31 cores | kafka 56% · mongo 74% | 0.11 of 1 | mongo 0.74 | 32.14 | 505.8 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 0 s | - |
| s2-100 | head | 100.0/s | 100.0/s | 6000 | 0 | 6.5 ms | 22.3 ms | 37.6 ms | n/a | 100.4 ms | 0.50 cores | kafka 57% · mongo 95% | 0.17 of 1 | mongo 0.95 | 20.25 | 436.1 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 0 s | - |
| s3-200 | head | 200.0/s | 200.0/s | 12000 | 0 | 11.0 ms | 39.2 ms | 61.2 ms | n/a | 144.4 ms | 0.73 cores | kafka 56% · mongo 121% | 0.22 of 1 | mongo 1.21 | 12.46 | 360.3 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 0 s | - |
| s4-300 | head | 300.0/s | 300.0/s | 18000 | 0 | 15.7 ms | 56.6 ms | 87.6 ms | n/a | 155.6 ms | 0.80 cores | kafka 54% · mongo 134% | 0.27 of 1 | mongo 1.34 | 8.94 | 312.7 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 0 s | - |
| s5-400 | head | 400.0/s | 400.0/s | 24000 | 0 | 26.8 ms | 134.1 ms | 440.3 ms | n/a | 815.1 ms | 0.89 cores | kafka 52% · mongo 137% | 0.31 of 1 | mongo 1.37 | 6.95 | 273.3 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 2 s | - |
| s6-500 | head | 500.0/s | 500.0/s | 30000 | 0 | 54.8 ms | 1687.6 ms | 2228.2 ms | n/a | 2719.7 ms | 0.93 cores | kafka 51% · mongo 145% | 0.33 of 1 | mongo 1.45 | 5.79 | 251.2 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 13 s | - |

Anomalies:

| Suite | Run | Context | Anomaly | Detail |
| --- | --- | --- | --- | --- |
| cliff-e3-mongo@100k | s3-200 | steady | **unstable** | second half against first, beyond the default limits: p50 -43.3% (±25.0%) |
| cliff-e3-mongo@100k | s4-300 | steady | **unstable** | second half against first, beyond the default limits: p50 -35.8% (±25.0%) |
| cliff-e3-mongo@100k | s5-400 | steady | **unstable** | second half against first, beyond the default limits: p50 -29.9% (±25.0%) |
| cliff-e3-mongo@100k | s5-400 | steady | **p99 > 10× p50** | p50 26.8 ms, p99 440.3 ms |
| cliff-e3-mongo@100k | s6-500 | steady | **unstable** | second half against first, beyond the default limits: p50 -68.1% (±25.0%) |
| cliff-e3-mongo@100k | s6-500 | steady | **p99 > 10× p50** | p50 54.8 ms, p99 2228.2 ms |


