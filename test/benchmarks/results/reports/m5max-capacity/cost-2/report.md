# V10 end-to-end benchmark (D224) on GitHub Actions

Head: `bench/m5max-capacity-runner` b17c55fb31e0277288e16e77086c78279a172da7; V10 baseline: none; harness and load generator from local Apple M5 Max.

Tier: ?; coverage: m5max-capacity-cost-pg@100k, m5max-capacity-cost-mixed-pg@100k, m5max-capacity-cost-mongo@100k, m5max-capacity-cost-mixed-mongo@100k, m5max-capacity-cost-pg-e2-trial@100k.

Measurement modes: clean: m5max-capacity-cost-pg@100k, m5max-capacity-cost-mixed-pg@100k, m5max-capacity-cost-mongo@100k, m5max-capacity-cost-mixed-mongo@100k, m5max-capacity-cost-pg-e2-trial@100k. A clean run reads nothing beside its measurement in the warm-up and the measured phase but its edges; a diagnostic one runs the samplers each second. In both, every arm's servers count their overload and fallback signals and their query bounds once a second (bench.signals); measured on and off on one build, they cost nothing beyond noise (node CPU and allocation per operation within 1%). A ratio beyond its threshold in a clean run is repeated with `"mode": "diagnostic"` in bench-run.json on the same refs before its causes are read.

Each suite ran on one runner of its own (a sessions suite of several sweeps, each sweep in fresh sessions on one of its own), so only its ratios compare across suites; absolute numbers are that runner's. Ratios are b/a per pair (head/base): median (min–max, n pairs). Lower is better except throughput.

## Anomalies

Checks: a partition paused (D243), a tail read the store after a gap or an overflow (D249), a published stream asked for and never read, more than 1% errors, a measured second below half the rate, p99 above 10× p50 (when p99 ≥ 50 ms), a head allocating more than 5.0% more bytes per operation than its baseline. Errors, dips and tails are not checked where a run went past what the node keeps up with by design (probes, cliff steps that did not keep up).

| Suite | Run | Context | Anomaly | Detail |
| --- | --- | --- | --- | --- |
| m5max-capacity-cost-pg@100k | d2-head-e1-12070 | steady | **unstable** | second half against first, beyond the default limits: p50 -36.3% (±25.0%) |
| m5max-capacity-cost-pg@100k | d2-head-e1-12070 | steady | **p99 > 10× p50** | p50 9.9 ms, p99 136.2 ms |
| m5max-capacity-cost-pg@100k | d3-head-e3-890 | steady | **unstable** | second half against first, beyond the default limits: p50 +211.4% (±25.0%) |
| m5max-capacity-cost-pg@100k | d3-head-e3-890 | steady | **p99 > 10× p50** | p50 3.7 ms, p99 97.8 ms |
| m5max-capacity-cost-pg@100k | d4-head-e3-2680 | steady | **unstable** | second half against first, beyond the default limits: p50 -61.0% (±25.0%) |
| m5max-capacity-cost-pg@100k | d4-head-e3-2680 | steady | **p99 > 10× p50** | p50 11.3 ms, p99 191.5 ms |
| m5max-capacity-cost-pg@100k | d5-head-e1-large-2010 | steady | **unstable** | second half against first, beyond the default limits: p50 +134.1% (±25.0%) |
| m5max-capacity-cost-pg@100k | d5-head-e1-large-2010 | steady | **p99 > 10× p50** | p50 2.5 ms, p99 111.1 ms |
| m5max-capacity-cost-pg@100k | d6-head-e1-large-6040 | steady | **unstable** | second half against first, beyond the default limits: p50 +40.7% (±25.0%), p99 +383.9% (±50.0%) |
| m5max-capacity-cost-pg@100k | d6-head-e1-large-6040 | steady | **p99 > 10× p50** | p50 6.2 ms, p99 372.7 ms |
| m5max-capacity-cost-mixed-pg@100k | d1-head-mixed-4020 | steady | **unstable** | second half against first, beyond the default limits: p50 -28.7% (±25.0%) |
| m5max-capacity-cost-mixed-pg@100k | d1-head-mixed-4020 | steady | **p99 > 10× p50** | p50 1.1 ms, p99 85.0 ms |
| m5max-capacity-cost-mixed-pg@100k | d2-head-mixed-12070 | steady | **unstable** | second half against first, beyond the default limits: p50 +28.2% (±25.0%), p99 +1276.8% (±50.0%) |
| m5max-capacity-cost-mixed-pg@100k | d2-head-mixed-12070 | steady | **p99 > 10× p50** | p50 2.3 ms, p99 62.7 ms |
| m5max-capacity-cost-mongo@100k | d1-head-e1-2770 | steady | **p99 > 10× p50** | p50 3.2 ms, p99 54.0 ms |
| m5max-capacity-cost-mongo@100k | d2-head-e1-8320 | steady | **p99 > 10× p50** | p50 6.0 ms, p99 218.1 ms |
| m5max-capacity-cost-mongo@100k | d3-head-e3-650 | steady | **unstable** | second half against first, beyond the default limits: p50 +69.6% (±25.0%) |
| m5max-capacity-cost-mongo@100k | d3-head-e3-650 | steady | **p99 > 10× p50** | p50 8.0 ms, p99 174.1 ms |
| m5max-capacity-cost-mongo@100k | d4-head-e3-1950 | steady | **unstable** | second half against first, beyond the default limits: p50 -27.0% (±25.0%) |
| m5max-capacity-cost-mongo@100k | d4-head-e3-1950 | steady | **p99 > 10× p50** | p50 9.9 ms, p99 175.1 ms |
| m5max-capacity-cost-mongo@100k | d5-head-e1-large-1390 | steady | **p99 > 10× p50** | p50 3.6 ms, p99 87.0 ms |
| m5max-capacity-cost-mongo@100k | d7-head-e2-1390 | steady | **p99 > 10× p50** | p50 5.7 ms, p99 71.2 ms |
| m5max-capacity-cost-mixed-mongo@100k | d2-head-mixed-8320 | steady | **p99 > 10× p50** | p50 1.8 ms, p99 74.2 ms |
| m5max-capacity-cost-pg-e2-trial@100k | d1-head-e2-2010 | steady | **unstable** | second half against first, beyond the default limits: p50 +147.4% (±25.0%) |
| m5max-capacity-cost-pg-e2-trial@100k | d1-head-e2-2010 | steady | **p99 > 10× p50** | p50 2.6 ms, p99 93.2 ms |
| m5max-capacity-cost-pg-e2-trial@100k | d2-head-e2-6040 | steady | **unstable** | second half against first, beyond the default limits: p50 -32.1% (±25.0%), p99 -89.5% (±50.0%) |
| m5max-capacity-cost-pg-e2-trial@100k | d2-head-e2-6040 | steady | **p99 > 10× p50** | p50 6.8 ms, p99 117.2 ms |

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
| d1-head-e1-4020 | head | 4020.0/s | 4020.0/s | 160800 | 0 | 1.8 ms | 4.9 ms | 12.0 ms | n/a | 132.1 ms | 2.02 cores | kafka 34% · postgres 74% | 0.78 of 18 | server 2.02 | 0.77 | 108.7 KB | - | datasets 8 of 8 · default 2 of 5, lowered 0, pressed 0 s | sampled | PostgreSQL autovacuums 5, PostgreSQL autoanalyzes 6 | 0.60 ms/sync | - |
| d2-head-e1-12070 | head | 12070.0/s | 12065.4/s | 482617 | 183 | 9.9 ms | 88.6 ms | 136.2 ms | n/a | 196.6 ms | 2.95 cores | kafka 37% · postgres 80% | 2.29 of 18 | server 2.95 | 0.34 | 84.3 KB | - | datasets 8 of 8 · default 2 of 5, lowered 0, pressed 0 s | sampled | PostgreSQL autovacuums 5, PostgreSQL autoanalyzes 6 | 1.62 ms/sync | generator-overload 183 |
| d3-head-e3-890 | head | 890.0/s | 890.0/s | 35600 | 0 | 3.7 ms | 19.1 ms | 97.8 ms | n/a | 139.3 ms | 1.35 cores | kafka 31% · postgres 55% | 0.15 of 18 | server 1.35 | 2.48 | 293.6 KB | - | datasets 8 of 8 · default 2 of 5, lowered 0, pressed 0 s | sampled | PostgreSQL autovacuums 5, PostgreSQL autoanalyzes 6 | 0.67 ms/sync | - |
| d4-head-e3-2680 | head | 2680.0/s | 2680.0/s | 107200 | 0 | 11.3 ms | 135.2 ms | 191.5 ms | n/a | 219.1 ms | 2.14 cores | kafka 34% · postgres 70% | 0.43 of 18 | server 2.14 | 1.18 | 235.6 KB | - | datasets 8 of 8 · default 2 of 5, lowered 0, pressed 0 s | sampled | PostgreSQL autovacuums 5, PostgreSQL autoanalyzes 6 | 1.21 ms/sync | - |
| d5-head-e1-large-2010 | head | 2010.0/s | 2010.0/s | 80400 | 0 | 2.5 ms | 42.0 ms | 111.1 ms | n/a | 190.5 ms | 1.17 cores | kafka 32% · postgres 62% | 0.30 of 18 | server 1.17 | 1.05 | 225.5 KB | - | datasets 8 of 8 · default 2 of 5, lowered 0, pressed 0 s | sampled | PostgreSQL autovacuums 5, PostgreSQL autoanalyzes 6 | 0.87 ms/sync | - |
| d6-head-e1-large-6040 | head | 6040.0/s | 6006.1/s | 240243 | 1357 | 6.2 ms | 140.3 ms | 372.7 ms | n/a | 667.6 ms | 2.53 cores | kafka 44% · postgres 120% | 1.27 of 18 | server 2.53 | 0.69 | 210.4 KB | - | datasets 8 of 8 · default 2 of 5, lowered 0, pressed 3 s | sampled | PostgreSQL checkpoints (requested) 1, PostgreSQL autovacuums 5, PostgreSQL autoanalyzes 6 | 0.81 ms/sync | generator-overload 1357 |

Anomalies:

| Suite | Run | Context | Anomaly | Detail |
| --- | --- | --- | --- | --- |
| m5max-capacity-cost-pg@100k | d2-head-e1-12070 | steady | **unstable** | second half against first, beyond the default limits: p50 -36.3% (±25.0%) |
| m5max-capacity-cost-pg@100k | d2-head-e1-12070 | steady | **p99 > 10× p50** | p50 9.9 ms, p99 136.2 ms |
| m5max-capacity-cost-pg@100k | d3-head-e3-890 | steady | **unstable** | second half against first, beyond the default limits: p50 +211.4% (±25.0%) |
| m5max-capacity-cost-pg@100k | d3-head-e3-890 | steady | **p99 > 10× p50** | p50 3.7 ms, p99 97.8 ms |
| m5max-capacity-cost-pg@100k | d4-head-e3-2680 | steady | **unstable** | second half against first, beyond the default limits: p50 -61.0% (±25.0%) |
| m5max-capacity-cost-pg@100k | d4-head-e3-2680 | steady | **p99 > 10× p50** | p50 11.3 ms, p99 191.5 ms |
| m5max-capacity-cost-pg@100k | d5-head-e1-large-2010 | steady | **unstable** | second half against first, beyond the default limits: p50 +134.1% (±25.0%) |
| m5max-capacity-cost-pg@100k | d5-head-e1-large-2010 | steady | **p99 > 10× p50** | p50 2.5 ms, p99 111.1 ms |
| m5max-capacity-cost-pg@100k | d6-head-e1-large-6040 | steady | **unstable** | second half against first, beyond the default limits: p50 +40.7% (±25.0%), p99 +383.9% (±50.0%) |
| m5max-capacity-cost-pg@100k | d6-head-e1-large-6040 | steady | **p99 > 10× p50** | p50 6.2 ms, p99 372.7 ms |


### m5max-capacity-cost-mixed-pg@100k

The mix (E1:50,E4-state:40,E4-list:10) at 10% and 30% of E1's sustainable rate on the M5 Max, postgres.

Mode: clean.

mixed (E1:50,E4-state:40,E4-list:10), uniform keys over 100000 accounts; warm-up 30 s, measured 40 s. Runner: unknown, ? cores.

Primed: every run touched each of the 100000 accounts once before its warm-up, untimed (5–5 s), then waited until the nodes were quiet again (4–5 s).

- `head`: build ae85af0c93

| Run | Arm | Rate | Throughput | OK | Failed | p50 | p95 | p99 | p999 | Worst-second p99 | Server CPU | Container CPU | Load generator | Busiest | CPU ms/op | Alloc/op | wow.query.busy (bulkhead) | Query bound | Published stream | Store maintenance | Store latency | Errors |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| d1-head-mixed-4020 | head | 4020.0/s | 4019.8/s | 160794 | 6 | 1.1 ms | 8.8 ms | 85.0 ms | n/a | 120.8 ms | 1.31 cores | kafka 31% · postgres 52% | 0.57 of 18 | server 1.31 | 0.53 | 80.7 KB | 6 | datasets 8 of 8 · default 5 of 5, lowered 0, pressed 0 s | sampled | PostgreSQL autovacuums 5, PostgreSQL autoanalyzes 6 | 1.02 ms/sync | - |
| d2-head-mixed-12070 | head | 12070.0/s | 12068.3/s | 482732 | 68 | 2.3 ms | 8.4 ms | 62.7 ms | n/a | 113.2 ms | 3.64 cores | kafka 40% · postgres 130% | 2.74 of 18 | server 3.64 | 0.44 | 74.0 KB | 68 | datasets 8 of 8 · default 2–5 of 5, lowered 1, pressed 2 s | sampled | PostgreSQL autovacuums 5, PostgreSQL autoanalyzes 6 | 0.98 ms/sync | - |

Each scenario of the mix (the writes under the reads):

| Run | Arm | E1 p50 | E1 p99 | E1 failed | E4-list p50 | E4-list p99 | E4-list failed | E4-state p50 | E4-state p99 | E4-state failed |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| d1-head-mixed-4020 | head | 3.7 ms | 98.3 ms | 0 | 0.6 ms | 1.6 ms | 6 | 0.3 ms | 1.0 ms | 0 |
| d2-head-mixed-12070 | head | 3.8 ms | 91.6 ms | 0 | 1.2 ms | 3.9 ms | 68 | 0.7 ms | 3.3 ms | 0 |

Anomalies:

| Suite | Run | Context | Anomaly | Detail |
| --- | --- | --- | --- | --- |
| m5max-capacity-cost-mixed-pg@100k | d1-head-mixed-4020 | steady | **unstable** | second half against first, beyond the default limits: p50 -28.7% (±25.0%) |
| m5max-capacity-cost-mixed-pg@100k | d1-head-mixed-4020 | steady | **p99 > 10× p50** | p50 1.1 ms, p99 85.0 ms |
| m5max-capacity-cost-mixed-pg@100k | d2-head-mixed-12070 | steady | **unstable** | second half against first, beyond the default limits: p50 +28.2% (±25.0%), p99 +1276.8% (±50.0%) |
| m5max-capacity-cost-mixed-pg@100k | d2-head-mixed-12070 | steady | **p99 > 10× p50** | p50 2.3 ms, p99 62.7 ms |


### m5max-capacity-cost-mongo@100k

E1, E3, E1-large and E2 at stated rates on the M5 Max, mongo: CPU per command by container, the store's commits and bytes per command.

Mode: clean.

scenarios below, uniform keys over 100000 accounts; warm-up 30 s, measured 40 s. Runner: unknown, ? cores.

Primed: every run touched each of the 100000 accounts once before its warm-up, untimed (5–6 s), then waited until the nodes were quiet again (4–5 s).

- `head`: build ae85af0c93

| Run | Arm | Rate | Throughput | OK | Failed | p50 | p95 | p99 | p999 | Worst-second p99 | Server CPU | Container CPU | Load generator | Busiest | CPU ms/op | Alloc/op | wow.query.busy (bulkhead) | Query bound | Published stream | Store maintenance | Store latency | Errors |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| d1-head-e1-2770 | head | 2770.0/s | 2770.0/s | 110800 | 0 | 3.2 ms | 7.9 ms | 54.0 ms | n/a | 122.4 ms | 1.16 cores | kafka 30% · mongo 72% | 0.37 of 18 | server 1.16 | 0.79 | 110.0 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 0 s | sampled | - | 0.68 ms/sync, 1.75 ms/write | - |
| d2-head-e1-8320 | head | 8320.0/s | 8316.1/s | 332645 | 155 | 6.0 ms | 37.4 ms | 218.1 ms | n/a | 270.3 ms | 2.08 cores | kafka 34% · mongo 127% | 1.68 of 18 | server 2.08 | 0.44 | 91.7 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 0 s | sampled | - | 0.91 ms/sync, 2.33 ms/write | generator-overload 155 |
| d3-head-e3-650 | head | 650.0/s | 650.0/s | 26000 | 0 | 8.0 ms | 74.2 ms | 174.1 ms | n/a | 205.8 ms | 0.96 cores | kafka 26% · mongo 54% | 0.14 of 18 | server 0.96 | 2.70 | 317.9 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 0 s | sampled | - | 0.91 ms/sync, 2.04 ms/write | - |
| d4-head-e3-1950 | head | 1950.0/s | 1950.0/s | 78000 | 0 | 9.9 ms | 40.4 ms | 175.1 ms | n/a | 214.0 ms | 1.48 cores | kafka 28% · mongo 92% | 0.31 of 18 | server 1.48 | 1.38 | 257.9 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 0 s | sampled | - | 0.93 ms/sync, 2.18 ms/write | - |
| d5-head-e1-large-1390 | head | 1390.0/s | 1390.0/s | 55600 | 0 | 3.6 ms | 9.1 ms | 87.0 ms | n/a | 148.5 ms | 1.00 cores | kafka 28% · mongo 58% | 0.24 of 18 | server 1.00 | 1.34 | 226.2 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 0 s | sampled | - | 0.74 ms/sync, 1.90 ms/write | - |
| d6-head-e1-large-4160 | head | 4160.0/s | 4160.0/s | 166400 | 0 | 4.5 ms | 10.9 ms | 44.0 ms | n/a | 154.6 ms | 1.68 cores | kafka 37% · mongo 108% | 0.67 of 18 | server 1.68 | 0.75 | 198.3 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 0 s | sampled | - | 0.77 ms/sync, 1.98 ms/write | - |
| d7-head-e2-1390 | head | 1390.0/s | 1390.0/s | 55600 | 0 | 5.7 ms | 12.0 ms | 71.2 ms | n/a | 247.8 ms | 1.02 cores | kafka 28% · mongo 70% | 0.36 of 18 | server 1.02 | 1.45 | 216.4 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 1 s | sampled | - | 0.67 ms/sync, 1.72 ms/write | - |
| d8-head-e2-4160 | head | 4160.0/s | 4160.0/s | 166400 | 0 | 8.9 ms | 15.7 ms | 29.3 ms | n/a | 113.7 ms | 2.32 cores | kafka 34% · mongo 148% | 1.15 of 18 | server 2.32 | 1.00 | 184.6 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 0 s | sampled | - | 0.75 ms/sync, 1.91 ms/write | - |

Anomalies:

| Suite | Run | Context | Anomaly | Detail |
| --- | --- | --- | --- | --- |
| m5max-capacity-cost-mongo@100k | d1-head-e1-2770 | steady | **p99 > 10× p50** | p50 3.2 ms, p99 54.0 ms |
| m5max-capacity-cost-mongo@100k | d2-head-e1-8320 | steady | **p99 > 10× p50** | p50 6.0 ms, p99 218.1 ms |
| m5max-capacity-cost-mongo@100k | d3-head-e3-650 | steady | **unstable** | second half against first, beyond the default limits: p50 +69.6% (±25.0%) |
| m5max-capacity-cost-mongo@100k | d3-head-e3-650 | steady | **p99 > 10× p50** | p50 8.0 ms, p99 174.1 ms |
| m5max-capacity-cost-mongo@100k | d4-head-e3-1950 | steady | **unstable** | second half against first, beyond the default limits: p50 -27.0% (±25.0%) |
| m5max-capacity-cost-mongo@100k | d4-head-e3-1950 | steady | **p99 > 10× p50** | p50 9.9 ms, p99 175.1 ms |
| m5max-capacity-cost-mongo@100k | d5-head-e1-large-1390 | steady | **p99 > 10× p50** | p50 3.6 ms, p99 87.0 ms |
| m5max-capacity-cost-mongo@100k | d7-head-e2-1390 | steady | **p99 > 10× p50** | p50 5.7 ms, p99 71.2 ms |


### m5max-capacity-cost-mixed-mongo@100k

The mix (E1:50,E4-state:40,E4-list:10) at 10% and 30% of E1's sustainable rate on the M5 Max, mongo.

Mode: clean.

mixed (E1:50,E4-state:40,E4-list:10), uniform keys over 100000 accounts; warm-up 30 s, measured 40 s. Runner: unknown, ? cores.

Primed: every run touched each of the 100000 accounts once before its warm-up, untimed (6–6 s), then waited until the nodes were quiet again (4–5 s).

- `head`: build ae85af0c93

| Run | Arm | Rate | Throughput | OK | Failed | p50 | p95 | p99 | p999 | Worst-second p99 | Server CPU | Container CPU | Load generator | Busiest | CPU ms/op | Alloc/op | wow.query.busy (bulkhead) | Query bound | Published stream | Store maintenance | Store latency | Errors |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| d1-head-mixed-2770 | head | 2770.0/s | 2770.0/s | 110800 | 0 | 0.9 ms | 4.7 ms | 6.7 ms | n/a | 96.3 ms | 0.97 cores | kafka 28% · mongo 69% | 0.32 of 18 | server 0.97 | 0.70 | 114.1 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 0 s | sampled | - | 0.57 ms/sync, 1.54 ms/write | - |
| d2-head-mixed-8320 | head | 8320.0/s | 8320.0/s | 332800 | 0 | 1.8 ms | 7.5 ms | 74.2 ms | n/a | 256.0 ms | 2.21 cores | kafka 36% · mongo 144% | 1.78 of 18 | server 2.21 | 0.48 | 96.5 KB | - | datasets 8 of 8 · default 26 of 50, lowered 0, pressed 0 s | sampled | - | 0.85 ms/sync, 1.96 ms/write | - |

Each scenario of the mix (the writes under the reads):

| Run | Arm | E1 p50 | E1 p99 | E1 failed | E4-list p50 | E4-list p99 | E4-list failed | E4-state p50 | E4-state p99 | E4-state failed |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| d1-head-mixed-2770 | head | 2.2 ms | 8.1 ms | 0 | 0.4 ms | 1.0 ms | 0 | 0.3 ms | 0.9 ms | 0 |
| d2-head-mixed-8320 | head | 3.8 ms | 167.9 ms | 0 | 0.6 ms | 2.3 ms | 0 | 0.5 ms | 2.1 ms | 0 |

Anomalies:

| Suite | Run | Context | Anomaly | Detail |
| --- | --- | --- | --- | --- |
| m5max-capacity-cost-mixed-mongo@100k | d2-head-mixed-8320 | steady | **p99 > 10× p50** | p50 1.8 ms, p99 74.2 ms |


### m5max-capacity-cost-pg-e2-trial@100k

A trial: E2 at stated rates on PostgreSQL, which no suite of bench.mjs runs.

Mode: clean.

scenarios below, uniform keys over 100000 accounts; warm-up 30 s, measured 40 s. Runner: unknown, ? cores.

Primed: every run touched each of the 100000 accounts once before its warm-up, untimed (4–5 s), then waited until the nodes were quiet again (5–5 s).

- `head`: build ae85af0c93

| Run | Arm | Rate | Throughput | OK | Failed | p50 | p95 | p99 | p999 | Worst-second p99 | Server CPU | Container CPU | Load generator | Busiest | CPU ms/op | Alloc/op | wow.query.busy (bulkhead) | Query bound | Published stream | Store maintenance | Store latency | Errors |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| d1-head-e2-2010 | head | 2010.0/s | 2010.0/s | 80400 | 0 | 2.6 ms | 12.8 ms | 93.2 ms | n/a | 119.3 ms | 1.38 cores | kafka 34% · postgres 54% | 0.45 of 18 | server 1.38 | 1.12 | 155.7 KB | - | datasets 8 of 8 · default 2 of 5, lowered 0, pressed 1 s | sampled | PostgreSQL autovacuums 5, PostgreSQL autoanalyzes 6 | 0.73 ms/sync | - |
| d2-head-e2-6040 | head | 6040.0/s | 6040.0/s | 241600 | 0 | 6.8 ms | 66.6 ms | 117.2 ms | n/a | 143.4 ms | 3.47 cores | kafka 39% · postgres 104% | 2.06 of 18 | server 3.47 | 0.81 | 139.7 KB | - | datasets 8 of 8 · default 2 of 5, lowered 0, pressed 4 s | sampled | PostgreSQL autovacuums 5, PostgreSQL autoanalyzes 6 | 1.23 ms/sync | - |

Anomalies:

| Suite | Run | Context | Anomaly | Detail |
| --- | --- | --- | --- | --- |
| m5max-capacity-cost-pg-e2-trial@100k | d1-head-e2-2010 | steady | **unstable** | second half against first, beyond the default limits: p50 +147.4% (±25.0%) |
| m5max-capacity-cost-pg-e2-trial@100k | d1-head-e2-2010 | steady | **p99 > 10× p50** | p50 2.6 ms, p99 93.2 ms |
| m5max-capacity-cost-pg-e2-trial@100k | d2-head-e2-6040 | steady | **unstable** | second half against first, beyond the default limits: p50 -32.1% (±25.0%), p99 -89.5% (±50.0%) |
| m5max-capacity-cost-pg-e2-trial@100k | d2-head-e2-6040 | steady | **p99 > 10× p50** | p50 6.8 ms, p99 117.2 ms |


