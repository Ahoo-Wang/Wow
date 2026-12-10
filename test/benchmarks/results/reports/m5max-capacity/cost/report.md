# V10 end-to-end benchmark (D224) on GitHub Actions

Head: `bench/m5max-capacity-runner` ae85af0c933308d11b9368647b19c5a91c3e6014; V10 baseline: none; harness and load generator from local Apple M5 Max.

Tier: ?; coverage: m5max-capacity-cost-pg@100k, m5max-capacity-cost-mixed-pg@100k, m5max-capacity-cost-mongo@100k, m5max-capacity-cost-mixed-mongo@100k, m5max-capacity-cost-pg-e2-trial@100k.

Measurement modes: clean: m5max-capacity-cost-pg@100k, m5max-capacity-cost-mixed-pg@100k, m5max-capacity-cost-mongo@100k, m5max-capacity-cost-mixed-mongo@100k, m5max-capacity-cost-pg-e2-trial@100k. A clean run reads nothing beside its measurement in the warm-up and the measured phase but its edges; a diagnostic one runs the samplers each second. In both, every arm's servers count their overload and fallback signals and their query bounds once a second (bench.signals); measured on and off on one build, they cost nothing beyond noise (node CPU and allocation per operation within 1%). A ratio beyond its threshold in a clean run is repeated with `"mode": "diagnostic"` in bench-run.json on the same refs before its causes are read.

Each suite ran on one runner of its own (a sessions suite of several sweeps, each sweep in fresh sessions on one of its own), so only its ratios compare across suites; absolute numbers are that runner's. Ratios are b/a per pair (head/base): median (min–max, n pairs). Lower is better except throughput.

## Anomalies

Checks: a partition paused (D243), a tail read the store after a gap or an overflow (D249), a published stream asked for and never read, more than 1% errors, a measured second below half the rate, p99 above 10× p50 (when p99 ≥ 50 ms), a head allocating more than 5.0% more bytes per operation than its baseline. Errors, dips and tails are not checked where a run went past what the node keeps up with by design (probes, cliff steps that did not keep up).

| Suite | Run | Context | Anomaly | Detail |
| --- | --- | --- | --- | --- |
| m5max-capacity-cost-pg@100k | d2-head-e1-12070 | steady | **p99 > 10× p50** | p50 6.4 ms, p99 114.7 ms |
| m5max-capacity-cost-pg@100k | d3-head-e3-890 | steady | **p99 > 10× p50** | p50 8.4 ms, p99 111.1 ms |
| m5max-capacity-cost-pg@100k | d4-head-e3-2680 | steady | **p99 > 10× p50** | p50 5.0 ms, p99 72.2 ms |
| m5max-capacity-cost-pg@100k | d5-head-e1-large-2010 | steady | **p99 > 10× p50** | p50 1.9 ms, p99 91.6 ms |
| m5max-capacity-cost-pg@100k | d6-head-e1-large-6040 | steady | **unstable** | second half against first, beyond the default limits: p50 +25.8% (±25.0%), p99 +258.4% (±50.0%) |
| m5max-capacity-cost-pg@100k | d6-head-e1-large-6040 | steady | **p99 > 10× p50** | p50 6.3 ms, p99 331.8 ms |
| m5max-capacity-cost-mixed-pg@100k | d1-head-mixed-4020 | steady | **unstable** | second half against first, beyond the default limits: p50 +45.2% (±25.0%) |
| m5max-capacity-cost-mixed-pg@100k | d2-head-mixed-12070 | steady | **unstable** | second half against first, beyond the default limits: p50 +27.0% (±25.0%), p99 +1273.2% (±50.0%) |
| m5max-capacity-cost-mixed-pg@100k | d2-head-mixed-12070 | steady | **p99 > 10× p50** | p50 2.2 ms, p99 54.5 ms |
| m5max-capacity-cost-mongo@100k | d4-head-e3-1950 | steady | **unstable** | second half against first, beyond the default limits: p50 -27.8% (±25.0%) |
| m5max-capacity-cost-mongo@100k | d4-head-e3-1950 | steady | **p99 > 10× p50** | p50 9.6 ms, p99 109.1 ms |
| m5max-capacity-cost-mongo@100k | d5-head-e1-large-1390 | steady | **p99 > 10× p50** | p50 3.6 ms, p99 164.9 ms |
| m5max-capacity-cost-mongo@100k | d6-head-e1-large-4160 | steady | **unstable** | second half against first, beyond the default limits: p50 -26.0% (±25.0%) |
| m5max-capacity-cost-mongo@100k | d6-head-e1-large-4160 | steady | **p99 > 10× p50** | p50 5.2 ms, p99 108.0 ms |
| m5max-capacity-cost-mixed-mongo@100k | d1-head-mixed-2770 | steady | **unstable** | second half against first, beyond the default limits: p50 +27.3% (±25.0%) |
| m5max-capacity-cost-mixed-mongo@100k | d2-head-mixed-8320 | steady | **unstable** | second half against first, beyond the default limits: p99 -87.8% (±50.0%) |
| m5max-capacity-cost-mixed-mongo@100k | d2-head-mixed-8320 | steady | **p99 > 10× p50** | p50 1.9 ms, p99 95.2 ms |
| m5max-capacity-cost-pg-e2-trial@100k | d1-head-e2-2010 | steady | **p99 > 10× p50** | p50 2.3 ms, p99 75.8 ms |
| m5max-capacity-cost-pg-e2-trial@100k | d2-head-e2-6040 | steady | **unstable** | second half against first, beyond the default limits: p50 +54.1% (±25.0%), p99 +1105.5% (±50.0%) |
| m5max-capacity-cost-pg-e2-trial@100k | d2-head-e2-6040 | steady | **p99 > 10× p50** | p50 5.7 ms, p99 108.0 ms |

## Runners

| Suite | CPU | Cores | Memory | JDK | CPU layout | JDBC pool |
| --- | --- | --- | --- | --- | --- | --- |
| m5max-capacity-cost-pg@100k | unknown | ? | ? GB | Eclipse Adoptium 25.0.5+8-LTS | unpinned | head 10 |
| m5max-capacity-cost-mixed-pg@100k | unknown | ? | ? GB | Eclipse Adoptium 25.0.5+8-LTS | unpinned | head 10 |
| m5max-capacity-cost-mongo@100k | unknown | ? | ? GB | Eclipse Adoptium 25.0.5+8-LTS | unpinned | - |
| m5max-capacity-cost-mixed-mongo@100k | unknown | ? | ? GB | Eclipse Adoptium 25.0.5+8-LTS | unpinned | - |
| m5max-capacity-cost-pg-e2-trial@100k | unknown | ? | ? GB | Eclipse Adoptium 25.0.5+8-LTS | unpinned | head 10 |

## Saturation points (closed loop)

| Suite | Arm | Saturation | Concurrency | Open-loop rate | Share of saturation |
| --- | --- | --- | --- | --- | --- |

---

### m5max-capacity-cost-pg@100k

E1, E3, E1-large at stated rates on the M5 Max, postgres: CPU per command by container, the store's commits and bytes per command.

Mode: clean.

scenarios below, uniform keys over 100000 accounts; warm-up 30 s, measured 40 s. Runner: unknown, ? cores.

Primed: every run touched each of the 100000 accounts once before its warm-up, untimed (4–5 s), then waited until the nodes were quiet again (4–5 s).

- `head`: build ae85af0c93

| Run | Arm | Rate | Throughput | OK | Failed | p50 | p95 | p99 | p999 | Worst-second p99 | Server CPU | Container CPU | Load generator | Busiest | CPU ms/op | Alloc/op | wow.query.busy (bulkhead) | Query bound | Published stream | Store maintenance | Store latency | Errors |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| d1-head-e1-4020 | head | 4020.0/s | 4020.0/s | 160800 | 0 | 1.9 ms | 6.5 ms | 34.0 ms | n/a | 114.2 ms | 1.94 cores | kafka 34% · postgres 73% | 0.76 of 18 | server 1.94 | 0.75 | 108.1 KB | - | datasets 8 of 8 · default 2 of 5, lowered 0, pressed 0 s | sampled | PostgreSQL autovacuums 5, PostgreSQL autoanalyzes 6 | 0.63 ms/sync | - |
| d2-head-e1-12070 | head | 12070.0/s | 12070.0/s | 482800 | 0 | 6.4 ms | 62.7 ms | 114.7 ms | n/a | 167.9 ms | 3.20 cores | kafka 39% · postgres 89% | 2.35 of 18 | server 3.20 | 0.37 | 85.6 KB | - | datasets 8 of 8 · default 2 of 5, lowered 0, pressed 0 s | sampled | PostgreSQL autovacuums 5, PostgreSQL autoanalyzes 6 | 1.28 ms/sync | - |
| d3-head-e3-890 | head | 890.0/s | 890.0/s | 35600 | 0 | 8.4 ms | 49.2 ms | 111.1 ms | n/a | 135.2 ms | 1.28 cores | kafka 28% · postgres 46% | 0.17 of 18 | server 1.28 | 2.27 | 281.2 KB | - | datasets 8 of 8 · default 2 of 5, lowered 0, pressed 0 s | sampled | PostgreSQL autovacuums 5, PostgreSQL autoanalyzes 6 | 0.91 ms/sync | - |
| d4-head-e3-2680 | head | 2680.0/s | 2680.0/s | 107200 | 0 | 5.0 ms | 16.4 ms | 72.2 ms | n/a | 127.5 ms | 2.59 cores | kafka 36% · postgres 89% | 0.49 of 18 | server 2.59 | 1.43 | 249.4 KB | - | datasets 8 of 8 · default 2 of 5, lowered 0, pressed 0 s | sampled | PostgreSQL autovacuums 5, PostgreSQL autoanalyzes 6 | 0.68 ms/sync | - |
| d5-head-e1-large-2010 | head | 2010.0/s | 2010.0/s | 80400 | 0 | 1.9 ms | 11.1 ms | 91.6 ms | n/a | 182.3 ms | 1.22 cores | kafka 32% · postgres 66% | 0.31 of 18 | server 1.22 | 1.09 | 227.3 KB | - | datasets 8 of 8 · default 2 of 5, lowered 0, pressed 0 s | sampled | PostgreSQL autovacuums 5, PostgreSQL autoanalyzes 6 | 0.68 ms/sync | - |
| d6-head-e1-large-6040 | head | 6040.0/s | 5980.2/s | 239207 | 2393 | 6.3 ms | 81.4 ms | 331.8 ms | n/a | 794.6 ms | 2.56 cores | kafka 45% · postgres 119% | 1.31 of 18 | server 2.56 | 0.70 | 209.7 KB | - | datasets 8 of 8 · default 2 of 5, lowered 0, pressed 0 s | sampled | PostgreSQL checkpoints (requested) 1, PostgreSQL autovacuums 5, PostgreSQL autoanalyzes 6 | 0.86 ms/sync | generator-overload 2393 |

Anomalies:

| Suite | Run | Context | Anomaly | Detail |
| --- | --- | --- | --- | --- |
| m5max-capacity-cost-pg@100k | d2-head-e1-12070 | steady | **p99 > 10× p50** | p50 6.4 ms, p99 114.7 ms |
| m5max-capacity-cost-pg@100k | d3-head-e3-890 | steady | **p99 > 10× p50** | p50 8.4 ms, p99 111.1 ms |
| m5max-capacity-cost-pg@100k | d4-head-e3-2680 | steady | **p99 > 10× p50** | p50 5.0 ms, p99 72.2 ms |
| m5max-capacity-cost-pg@100k | d5-head-e1-large-2010 | steady | **p99 > 10× p50** | p50 1.9 ms, p99 91.6 ms |
| m5max-capacity-cost-pg@100k | d6-head-e1-large-6040 | steady | **unstable** | second half against first, beyond the default limits: p50 +25.8% (±25.0%), p99 +258.4% (±50.0%) |
| m5max-capacity-cost-pg@100k | d6-head-e1-large-6040 | steady | **p99 > 10× p50** | p50 6.3 ms, p99 331.8 ms |


### m5max-capacity-cost-mixed-pg@100k

The mix (E1:50,E4-state:40,E4-list:10) at 10% and 30% of E1's sustainable rate on the M5 Max, postgres.

Mode: clean.

mixed (E1:50,E4-state:40,E4-list:10), uniform keys over 100000 accounts; warm-up 30 s, measured 40 s. Runner: unknown, ? cores.

Primed: every run touched each of the 100000 accounts once before its warm-up, untimed (4–5 s), then waited until the nodes were quiet again (5–5 s).

- `head`: build ae85af0c93

| Run | Arm | Rate | Throughput | OK | Failed | p50 | p95 | p99 | p999 | Worst-second p99 | Server CPU | Container CPU | Load generator | Busiest | CPU ms/op | Alloc/op | wow.query.busy (bulkhead) | Query bound | Published stream | Store maintenance | Store latency | Errors |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| d1-head-mixed-4020 | head | 4020.0/s | 4020.0/s | 160800 | 0 | 1.0 ms | 6.0 ms | 46.1 ms | n/a | 117.2 ms | 1.39 cores | kafka 33% · postgres 59% | 0.68 of 18 | server 1.39 | 0.57 | 81.4 KB | - | datasets 8 of 8 · default 5 of 5, lowered 0, pressed 0 s | sampled | PostgreSQL autovacuums 5, PostgreSQL autoanalyzes 6 | 0.67 ms/sync | - |
| d2-head-mixed-12070 | head | 12070.0/s | 12068.6/s | 482745 | 55 | 2.2 ms | 8.3 ms | 54.5 ms | n/a | 111.6 ms | 3.64 cores | kafka 43% · postgres 129% | 2.71 of 18 | server 3.64 | 0.44 | 74.2 KB | 55 | datasets 8 of 8 · default 5 of 5, lowered 0, pressed 2 s | sampled | PostgreSQL autovacuums 5, PostgreSQL autoanalyzes 6 | 0.95 ms/sync | - |

Each scenario of the mix (the writes under the reads):

| Run | Arm | E1 p50 | E1 p99 | E1 failed | E4-list p50 | E4-list p99 | E4-list failed | E4-state p50 | E4-state p99 | E4-state failed |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| d1-head-mixed-4020 | head | 1.7 ms | 79.9 ms | 0 | 0.6 ms | 1.4 ms | 0 | 0.3 ms | 0.9 ms | 0 |
| d2-head-mixed-12070 | head | 3.7 ms | 89.6 ms | 0 | 1.2 ms | 3.7 ms | 55 | 0.7 ms | 3.0 ms | 0 |

Anomalies:

| Suite | Run | Context | Anomaly | Detail |
| --- | --- | --- | --- | --- |
| m5max-capacity-cost-mixed-pg@100k | d1-head-mixed-4020 | steady | **unstable** | second half against first, beyond the default limits: p50 +45.2% (±25.0%) |
| m5max-capacity-cost-mixed-pg@100k | d2-head-mixed-12070 | steady | **unstable** | second half against first, beyond the default limits: p50 +27.0% (±25.0%), p99 +1273.2% (±50.0%) |
| m5max-capacity-cost-mixed-pg@100k | d2-head-mixed-12070 | steady | **p99 > 10× p50** | p50 2.2 ms, p99 54.5 ms |


### m5max-capacity-cost-mongo@100k

E1, E3, E1-large and E2 at stated rates on the M5 Max, mongo: CPU per command by container, the store's commits and bytes per command.

Mode: clean.

scenarios below, uniform keys over 100000 accounts; warm-up 30 s, measured 40 s. Runner: unknown, ? cores.

Primed: every run touched each of the 100000 accounts once before its warm-up, untimed (6–6 s), then waited until the nodes were quiet again (4–5 s).

- `head`: build ae85af0c93

| Run | Arm | Rate | Throughput | OK | Failed | p50 | p95 | p99 | p999 | Worst-second p99 | Server CPU | Container CPU | Load generator | Busiest | CPU ms/op | Alloc/op | wow.query.busy (bulkhead) | Query bound | Published stream | Store maintenance | Store latency | Errors |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| d1-head-e1-2770 | head | 2770.0/s | 2770.0/s | 110800 | 0 | 3.1 ms | 6.8 ms | 11.9 ms | n/a | 85.5 ms | 1.19 cores | kafka 29% · mongo 69% | 0.46 of 18 | server 1.19 | 0.78 | 111.8 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 0 s | sampled | - | 0.59 ms/sync, 1.59 ms/write | - |
| d2-head-e1-8320 | head | 8320.0/s | 8320.0/s | 332800 | 0 | 5.2 ms | 11.9 ms | 25.9 ms | n/a | 116.2 ms | 2.13 cores | kafka 34% · mongo 135% | 1.65 of 18 | server 2.13 | 0.46 | 92.6 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 0 s | sampled | - | 0.81 ms/sync, 2.08 ms/write | - |
| d3-head-e3-650 | head | 650.0/s | 650.0/s | 26000 | 0 | 6.1 ms | 12.0 ms | 25.0 ms | n/a | 152.6 ms | 1.09 cores | kafka 26% · mongo 55% | 0.14 of 18 | server 1.09 | 2.91 | 341.8 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 0 s | sampled | - | 0.62 ms/sync, 1.54 ms/write | - |
| d4-head-e3-1950 | head | 1950.0/s | 1950.0/s | 78000 | 0 | 9.6 ms | 26.1 ms | 109.1 ms | n/a | 143.4 ms | 1.56 cores | kafka 28% · mongo 85% | 0.32 of 18 | server 1.56 | 1.38 | 258.8 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 0 s | sampled | - | 0.87 ms/sync, 2.00 ms/write | - |
| d5-head-e1-large-1390 | head | 1390.0/s | 1390.0/s | 55600 | 0 | 3.6 ms | 8.8 ms | 164.9 ms | n/a | 274.4 ms | 1.16 cores | kafka 28% · mongo 57% | 0.28 of 18 | server 1.16 | 1.44 | 226.6 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 0 s | sampled | - | 0.69 ms/sync, 1.83 ms/write | - |
| d6-head-e1-large-4160 | head | 4160.0/s | 4160.0/s | 166400 | 0 | 5.2 ms | 38.9 ms | 108.0 ms | n/a | 200.7 ms | 1.61 cores | kafka 37% · mongo 105% | 0.77 of 18 | server 1.61 | 0.73 | 196.9 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 1 s | sampled | - | 1.07 ms/sync, 2.37 ms/write | - |
| d7-head-e2-1390 | head | 1390.0/s | 1390.0/s | 55600 | 0 | 4.9 ms | 10.7 ms | 23.8 ms | n/a | 135.2 ms | 1.21 cores | kafka 27% · mongo 61% | 0.39 of 18 | server 1.21 | 1.50 | 221.8 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 0 s | sampled | - | 0.52 ms/sync, 1.42 ms/write | - |
| d8-head-e2-4160 | head | 4160.0/s | 4160.0/s | 166400 | 0 | 8.5 ms | 14.7 ms | 41.7 ms | n/a | 130.6 ms | 2.37 cores | kafka 34% · mongo 147% | 1.26 of 18 | server 2.37 | 1.01 | 185.1 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 0 s | sampled | - | 0.78 ms/sync, 1.89 ms/write | - |

Anomalies:

| Suite | Run | Context | Anomaly | Detail |
| --- | --- | --- | --- | --- |
| m5max-capacity-cost-mongo@100k | d4-head-e3-1950 | steady | **unstable** | second half against first, beyond the default limits: p50 -27.8% (±25.0%) |
| m5max-capacity-cost-mongo@100k | d4-head-e3-1950 | steady | **p99 > 10× p50** | p50 9.6 ms, p99 109.1 ms |
| m5max-capacity-cost-mongo@100k | d5-head-e1-large-1390 | steady | **p99 > 10× p50** | p50 3.6 ms, p99 164.9 ms |
| m5max-capacity-cost-mongo@100k | d6-head-e1-large-4160 | steady | **unstable** | second half against first, beyond the default limits: p50 -26.0% (±25.0%) |
| m5max-capacity-cost-mongo@100k | d6-head-e1-large-4160 | steady | **p99 > 10× p50** | p50 5.2 ms, p99 108.0 ms |


### m5max-capacity-cost-mixed-mongo@100k

The mix (E1:50,E4-state:40,E4-list:10) at 10% and 30% of E1's sustainable rate on the M5 Max, mongo.

Mode: clean.

mixed (E1:50,E4-state:40,E4-list:10), uniform keys over 100000 accounts; warm-up 30 s, measured 40 s. Runner: unknown, ? cores.

Primed: every run touched each of the 100000 accounts once before its warm-up, untimed (6–6 s), then waited until the nodes were quiet again (5–5 s).

- `head`: build ae85af0c93

| Run | Arm | Rate | Throughput | OK | Failed | p50 | p95 | p99 | p999 | Worst-second p99 | Server CPU | Container CPU | Load generator | Busiest | CPU ms/op | Alloc/op | wow.query.busy (bulkhead) | Query bound | Published stream | Store maintenance | Store latency | Errors |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| d1-head-mixed-2770 | head | 2770.0/s | 2770.0/s | 110800 | 0 | 0.9 ms | 6.1 ms | 45.6 ms | n/a | 96.3 ms | 0.93 cores | kafka 28% · mongo 66% | 0.38 of 18 | server 0.93 | 0.67 | 111.9 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 0 s | sampled | - | 0.74 ms/sync, 1.74 ms/write | - |
| d2-head-mixed-8320 | head | 8320.0/s | 8320.0/s | 332800 | 0 | 1.9 ms | 12.8 ms | 95.2 ms | n/a | 239.6 ms | 2.08 cores | kafka 35% · mongo 133% | 1.68 of 18 | server 2.08 | 0.45 | 95.4 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 0 s | sampled | - | 1.15 ms/sync, 2.44 ms/write | - |

Each scenario of the mix (the writes under the reads):

| Run | Arm | E1 p50 | E1 p99 | E1 failed | E4-list p50 | E4-list p99 | E4-list failed | E4-state p50 | E4-state p99 | E4-state failed |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| d1-head-mixed-2770 | head | 2.8 ms | 77.3 ms | 0 | 0.4 ms | 1.1 ms | 0 | 0.3 ms | 1.0 ms | 0 |
| d2-head-mixed-8320 | head | 4.8 ms | 107.0 ms | 0 | 0.6 ms | 2.2 ms | 0 | 0.4 ms | 2.1 ms | 0 |

Anomalies:

| Suite | Run | Context | Anomaly | Detail |
| --- | --- | --- | --- | --- |
| m5max-capacity-cost-mixed-mongo@100k | d1-head-mixed-2770 | steady | **unstable** | second half against first, beyond the default limits: p50 +27.3% (±25.0%) |
| m5max-capacity-cost-mixed-mongo@100k | d2-head-mixed-8320 | steady | **unstable** | second half against first, beyond the default limits: p99 -87.8% (±50.0%) |
| m5max-capacity-cost-mixed-mongo@100k | d2-head-mixed-8320 | steady | **p99 > 10× p50** | p50 1.9 ms, p99 95.2 ms |


### m5max-capacity-cost-pg-e2-trial@100k

A trial: E2 at stated rates on PostgreSQL, which no suite of bench.mjs runs.

Mode: clean.

scenarios below, uniform keys over 100000 accounts; warm-up 30 s, measured 40 s. Runner: unknown, ? cores.

Primed: every run touched each of the 100000 accounts once before its warm-up, untimed (4–4 s), then waited until the nodes were quiet again (5–5 s).

- `head`: build ae85af0c93

| Run | Arm | Rate | Throughput | OK | Failed | p50 | p95 | p99 | p999 | Worst-second p99 | Server CPU | Container CPU | Load generator | Busiest | CPU ms/op | Alloc/op | wow.query.busy (bulkhead) | Query bound | Published stream | Store maintenance | Store latency | Errors |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| d1-head-e2-2010 | head | 2010.0/s | 2010.0/s | 80400 | 0 | 2.3 ms | 8.6 ms | 75.8 ms | n/a | 117.2 ms | 1.36 cores | kafka 32% · postgres 56% | 0.44 of 18 | server 1.36 | 1.12 | 156.4 KB | - | datasets 8 of 8 · default 2 of 5, lowered 0, pressed 0 s | sampled | PostgreSQL autovacuums 5, PostgreSQL autoanalyzes 6 | 0.65 ms/sync | - |
| d2-head-e2-6040 | head | 6040.0/s | 6040.0/s | 241600 | 0 | 5.7 ms | 32.6 ms | 108.0 ms | n/a | 142.3 ms | 3.65 cores | kafka 39% · postgres 111% | 2.07 of 18 | server 3.65 | 0.85 | 141.6 KB | - | datasets 8 of 8 · default 2 of 5, lowered 0, pressed 8 s | sampled | PostgreSQL autovacuums 5, PostgreSQL autoanalyzes 6 | 1.02 ms/sync | - |

Anomalies:

| Suite | Run | Context | Anomaly | Detail |
| --- | --- | --- | --- | --- |
| m5max-capacity-cost-pg-e2-trial@100k | d1-head-e2-2010 | steady | **p99 > 10× p50** | p50 2.3 ms, p99 75.8 ms |
| m5max-capacity-cost-pg-e2-trial@100k | d2-head-e2-6040 | steady | **unstable** | second half against first, beyond the default limits: p50 +54.1% (±25.0%), p99 +1105.5% (±50.0%) |
| m5max-capacity-cost-pg-e2-trial@100k | d2-head-e2-6040 | steady | **p99 > 10× p50** | p50 5.7 ms, p99 108.0 ms |


