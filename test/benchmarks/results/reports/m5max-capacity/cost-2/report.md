# V10 end-to-end benchmark (D224) on GitHub Actions

Head: `bench/m5max-capacity-runner` ae85af0c933308d11b9368647b19c5a91c3e6014; V10 baseline: none; harness and load generator from local Apple M5 Max.

Tier: ?; coverage: m5max-capacity-cost-pg@100k, m5max-capacity-cost-mixed-pg@100k, m5max-capacity-cost-mongo@100k, m5max-capacity-cost-mixed-mongo@100k, m5max-capacity-cost-pg-e2-trial@100k.

Measurement modes: clean: m5max-capacity-cost-pg@100k, m5max-capacity-cost-mixed-pg@100k, m5max-capacity-cost-mongo@100k, m5max-capacity-cost-mixed-mongo@100k, m5max-capacity-cost-pg-e2-trial@100k. A clean run reads nothing beside its measurement in the warm-up and the measured phase but its edges; a diagnostic one runs the samplers each second. In both, every arm's servers count their overload and fallback signals and their query bounds once a second (bench.signals); measured on and off on one build, they cost nothing beyond noise (node CPU and allocation per operation within 1%). A ratio beyond its threshold in a clean run is repeated with `"mode": "diagnostic"` in bench-run.json on the same refs before its causes are read.

Each suite ran on one runner of its own (a sessions suite of several sweeps, each sweep in fresh sessions on one of its own), so only its ratios compare across suites; absolute numbers are that runner's. Ratios are b/a per pair (head/base): median (min–max, n pairs). Lower is better except throughput.

## Anomalies

Checks: a partition paused (D243), a tail read the store after a gap or an overflow (D249), a published stream asked for and never read, more than 1% errors, a measured second below half the rate, p99 above 10× p50 (when p99 ≥ 50 ms), a head allocating more than 5.0% more bytes per operation than its baseline. Errors, dips and tails are not checked where a run went past what the node keeps up with by design (probes, cliff steps that did not keep up).

| Suite | Run | Context | Anomaly | Detail |
| --- | --- | --- | --- | --- |
| m5max-capacity-cost-pg@100k | d1-head-e1-4020 | steady | **p99 > 10× p50** | p50 4.9 ms, p99 102.4 ms |
| m5max-capacity-cost-pg@100k | d2-head-e1-12070 | steady | **p99 > 10× p50** | p50 4.3 ms, p99 68.6 ms |
| m5max-capacity-cost-pg@100k | d3-head-e3-890 | steady | **p99 > 10× p50** | p50 3.5 ms, p99 56.3 ms |
| m5max-capacity-cost-pg@100k | d4-head-e3-2680 | steady | **unstable** | second half against first, beyond the default limits: p50 +161.3% (±25.0%) |
| m5max-capacity-cost-pg@100k | d4-head-e3-2680 | steady | **p99 > 10× p50** | p50 5.5 ms, p99 107.5 ms |
| m5max-capacity-cost-pg@100k | d5-head-e1-large-2010 | steady | **p99 > 10× p50** | p50 1.8 ms, p99 51.7 ms |
| m5max-capacity-cost-pg@100k | d6-head-e1-large-6040 | steady | **unstable** | second half against first, beyond the default limits: p50 +38.4% (±25.0%), p99 +311.1% (±50.0%) |
| m5max-capacity-cost-pg@100k | d6-head-e1-large-6040 | steady | **generator-bound** | 3618 of 241600 not sent: the load generator's in-flight cap (2048, per-target ceiling) was full, not the node's error; the round is left out of the intervals |
| m5max-capacity-cost-pg@100k | d6-head-e1-large-6040 | steady | **p99 > 10× p50** | p50 6.7 ms, p99 479.2 ms |
| m5max-capacity-cost-mixed-pg@100k | d2-head-mixed-12070 | steady | **p99 > 10× p50** | p50 2.2 ms, p99 55.8 ms |
| m5max-capacity-cost-mongo@100k | d4-head-e3-1950 | steady | **p99 > 10× p50** | p50 12.2 ms, p99 132.1 ms |
| m5max-capacity-cost-mongo@100k | d5-head-e1-large-1390 | steady | **p99 > 10× p50** | p50 3.4 ms, p99 64.0 ms |
| m5max-capacity-cost-mongo@100k | d6-head-e1-large-4160 | steady | **p99 > 10× p50** | p50 5.4 ms, p99 165.9 ms |
| m5max-capacity-cost-mongo@100k | d7-head-e2-1390 | steady | **unstable** | second half against first, beyond the default limits: p50 -43.3% (±25.0%) |
| m5max-capacity-cost-mongo@100k | d7-head-e2-1390 | steady | **p99 > 10× p50** | p50 7.9 ms, p99 108.0 ms |
| m5max-capacity-cost-mongo@100k | d8-head-e2-4160 | steady | **p99 > 10× p50** | p50 11.5 ms, p99 224.3 ms |
| m5max-capacity-cost-mixed-mongo@100k | d1-head-mixed-2770 | steady | **p99 > 10× p50** | p50 1.0 ms, p99 78.3 ms |
| m5max-capacity-cost-pg-e2-trial@100k | d1-head-e2-2010 | steady | **unstable** | second half against first, beyond the default limits: p50 +155.5% (±25.0%) |
| m5max-capacity-cost-pg-e2-trial@100k | d1-head-e2-2010 | steady | **p99 > 10× p50** | p50 2.4 ms, p99 93.2 ms |
| m5max-capacity-cost-pg-e2-trial@100k | d2-head-e2-6040 | steady | **p99 > 10× p50** | p50 7.8 ms, p99 119.3 ms |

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

Primed: every run touched each of the 100000 accounts once before its warm-up, untimed (4–5 s), then waited until the nodes were quiet again (5–5 s).

- `head`: build ae85af0c93

| Run | Arm | Rate | Throughput | OK | Failed | p50 | p95 | p99 | p999 | Worst-second p99 | Server CPU | Container CPU | Load generator | Busiest | CPU ms/op | Alloc/op | wow.query.busy (bulkhead) | Query bound | Published stream | Store maintenance | Store latency | Errors |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| d1-head-e1-4020 | head | 4020.0/s | 4020.0/s | 160800 | 0 | 4.9 ms | 57.6 ms | 102.4 ms | n/a | 116.7 ms | 1.60 cores | kafka 32% · postgres 50% | 0.74 of 18 | server 1.60 | 0.60 | 96.0 KB | - | datasets 8 of 8 · default 2 of 5, lowered 0, pressed 0 s | sampled | PostgreSQL autovacuums 5, PostgreSQL autoanalyzes 6 | 1.38 ms/sync | - |
| d2-head-e1-12070 | head | 12070.0/s | 12070.0/s | 482800 | 0 | 4.3 ms | 11.8 ms | 68.6 ms | n/a | 130.6 ms | 3.68 cores | kafka 39% · postgres 104% | 2.51 of 18 | server 3.68 | 0.42 | 87.3 KB | - | datasets 8 of 8 · default 2 of 5, lowered 0, pressed 0 s | sampled | PostgreSQL autovacuums 5, PostgreSQL autoanalyzes 6 | 0.85 ms/sync | - |
| d3-head-e3-890 | head | 890.0/s | 890.0/s | 35600 | 0 | 3.5 ms | 13.2 ms | 56.3 ms | n/a | 128.0 ms | 1.38 cores | kafka 32% · postgres 58% | 0.15 of 18 | server 1.38 | 2.57 | 298.1 KB | - | datasets 8 of 8 · default 2 of 5, lowered 0, pressed 1 s | sampled | PostgreSQL autovacuums 5, PostgreSQL autoanalyzes 6 | 0.63 ms/sync | - |
| d4-head-e3-2680 | head | 2680.0/s | 2680.0/s | 107200 | 0 | 5.5 ms | 23.4 ms | 107.5 ms | n/a | 165.9 ms | 2.48 cores | kafka 35% · postgres 87% | 0.44 of 18 | server 2.48 | 1.38 | 245.5 KB | - | datasets 8 of 8 · default 2 of 5, lowered 0, pressed 0 s | sampled | PostgreSQL autovacuums 5, PostgreSQL autoanalyzes 6 | 0.75 ms/sync | - |
| d5-head-e1-large-2010 | head | 2010.0/s | 2010.0/s | 80400 | 0 | 1.8 ms | 6.0 ms | 51.7 ms | n/a | 191.5 ms | 1.26 cores | kafka 34% · postgres 69% | 0.31 of 18 | server 1.26 | 1.14 | 228.4 KB | - | datasets 8 of 8 · default 2 of 5, lowered 0, pressed 0 s | sampled | PostgreSQL autovacuums 5, PostgreSQL autoanalyzes 6 | 0.61 ms/sync | - |
| d6-head-e1-large-6040 | head | 6040.0/s | 5949.6/s | 237982 | 3618 | 6.7 ms | 110.6 ms | 479.2 ms | n/a | 966.7 ms | 2.48 cores | kafka 44% · postgres 118% | 1.26 of 18 | server 2.48 | 0.69 | 209.1 KB | - | datasets 8 of 8 · default 2 of 5, lowered 0, pressed 1 s | sampled | PostgreSQL checkpoints (requested) 1, PostgreSQL autovacuums 5, PostgreSQL autoanalyzes 6 | 0.91 ms/sync | generator-overload 3618 |

Anomalies:

| Suite | Run | Context | Anomaly | Detail |
| --- | --- | --- | --- | --- |
| m5max-capacity-cost-pg@100k | d1-head-e1-4020 | steady | **p99 > 10× p50** | p50 4.9 ms, p99 102.4 ms |
| m5max-capacity-cost-pg@100k | d2-head-e1-12070 | steady | **p99 > 10× p50** | p50 4.3 ms, p99 68.6 ms |
| m5max-capacity-cost-pg@100k | d3-head-e3-890 | steady | **p99 > 10× p50** | p50 3.5 ms, p99 56.3 ms |
| m5max-capacity-cost-pg@100k | d4-head-e3-2680 | steady | **unstable** | second half against first, beyond the default limits: p50 +161.3% (±25.0%) |
| m5max-capacity-cost-pg@100k | d4-head-e3-2680 | steady | **p99 > 10× p50** | p50 5.5 ms, p99 107.5 ms |
| m5max-capacity-cost-pg@100k | d5-head-e1-large-2010 | steady | **p99 > 10× p50** | p50 1.8 ms, p99 51.7 ms |
| m5max-capacity-cost-pg@100k | d6-head-e1-large-6040 | steady | **unstable** | second half against first, beyond the default limits: p50 +38.4% (±25.0%), p99 +311.1% (±50.0%) |
| m5max-capacity-cost-pg@100k | d6-head-e1-large-6040 | steady | **generator-bound** | 3618 of 241600 not sent: the load generator's in-flight cap (2048, per-target ceiling) was full, not the node's error; the round is left out of the intervals |
| m5max-capacity-cost-pg@100k | d6-head-e1-large-6040 | steady | **p99 > 10× p50** | p50 6.7 ms, p99 479.2 ms |


### m5max-capacity-cost-mixed-pg@100k

The mix (E1:50,E4-state:40,E4-list:10) at 10% and 30% of E1's sustainable rate on the M5 Max, postgres.

Mode: clean.

mixed (E1:50,E4-state:40,E4-list:10), uniform keys over 100000 accounts; warm-up 30 s, measured 40 s. Runner: unknown, ? cores.

Primed: every run touched each of the 100000 accounts once before its warm-up, untimed (4–5 s), then waited until the nodes were quiet again (4–5 s).

- `head`: build ae85af0c93 with changes

| Run | Arm | Rate | Throughput | OK | Failed | p50 | p95 | p99 | p999 | Worst-second p99 | Server CPU | Container CPU | Load generator | Busiest | CPU ms/op | Alloc/op | wow.query.busy (bulkhead) | Query bound | Published stream | Store maintenance | Store latency | Errors |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| d1-head-mixed-4020 | head | 4020.0/s | 4020.0/s | 160800 | 0 | 0.9 ms | 4.9 ms | 17.3 ms | n/a | 111.1 ms | 1.43 cores | kafka 32% · postgres 61% | 0.60 of 18 | server 1.43 | 0.59 | 82.0 KB | - | datasets 8 of 8 · default 5 of 5, lowered 0, pressed 0 s | sampled | PostgreSQL autovacuums 5, PostgreSQL autoanalyzes 6 | 0.61 ms/sync | - |
| d2-head-mixed-12070 | head | 12070.0/s | 12068.8/s | 482751 | 49 | 2.2 ms | 8.1 ms | 55.8 ms | n/a | 113.7 ms | 3.58 cores | kafka 41% · postgres 128% | 2.74 of 18 | server 3.58 | 0.44 | 73.9 KB | 49 | datasets 8 of 8 · default 5 of 5, lowered 0, pressed 2 s | sampled | PostgreSQL autovacuums 5, PostgreSQL autoanalyzes 6 | 0.99 ms/sync | - |

Each scenario of the mix (the writes under the reads):

| Run | Arm | E1 p50 | E1 p99 | E1 failed | E4-list p50 | E4-list p99 | E4-list failed | E4-state p50 | E4-state p99 | E4-state failed |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| d1-head-mixed-4020 | head | 1.6 ms | 61.7 ms | 0 | 0.6 ms | 1.4 ms | 0 | 0.3 ms | 0.8 ms | 0 |
| d2-head-mixed-12070 | head | 3.6 ms | 87.0 ms | 0 | 1.2 ms | 3.5 ms | 49 | 0.7 ms | 2.8 ms | 0 |

Anomalies:

| Suite | Run | Context | Anomaly | Detail |
| --- | --- | --- | --- | --- |
| m5max-capacity-cost-mixed-pg@100k | d2-head-mixed-12070 | steady | **p99 > 10× p50** | p50 2.2 ms, p99 55.8 ms |


### m5max-capacity-cost-mongo@100k

E1, E3, E1-large and E2 at stated rates on the M5 Max, mongo: CPU per command by container, the store's commits and bytes per command.

Mode: clean.

scenarios below, uniform keys over 100000 accounts; warm-up 30 s, measured 40 s. Runner: unknown, ? cores.

Primed: every run touched each of the 100000 accounts once before its warm-up, untimed (5–6 s), then waited until the nodes were quiet again (4–8 s).

- `head`: build ae85af0c93 with changes

| Run | Arm | Rate | Throughput | OK | Failed | p50 | p95 | p99 | p999 | Worst-second p99 | Server CPU | Container CPU | Load generator | Busiest | CPU ms/op | Alloc/op | wow.query.busy (bulkhead) | Query bound | Published stream | Store maintenance | Store latency | Errors |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| d1-head-e1-2770 | head | 2770.0/s | 2770.0/s | 110800 | 0 | 3.0 ms | 7.0 ms | 11.6 ms | n/a | 113.2 ms | 1.15 cores | kafka 29% · mongo 72% | 0.37 of 18 | server 1.15 | 0.78 | 111.0 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 0 s | sampled | - | 0.62 ms/sync, 1.68 ms/write | - |
| d2-head-e1-8320 | head | 8320.0/s | 8320.0/s | 332800 | 0 | 5.5 ms | 11.8 ms | 17.0 ms | n/a | 105.0 ms | 2.15 cores | kafka 34% · mongo 134% | 1.67 of 18 | server 2.15 | 0.46 | 92.4 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 0 s | sampled | - | 0.76 ms/sync, 2.05 ms/write | - |
| d3-head-e3-650 | head | 650.0/s | 650.0/s | 26000 | 0 | 6.9 ms | 14.8 ms | 60.9 ms | n/a | 117.2 ms | 1.01 cores | kafka 26% · mongo 57% | 0.13 of 18 | server 1.01 | 2.82 | 336.0 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 0 s | sampled | - | 0.65 ms/sync, 1.64 ms/write | - |
| d4-head-e3-1950 | head | 1950.0/s | 1950.0/s | 78000 | 0 | 12.2 ms | 85.0 ms | 132.1 ms | n/a | 235.5 ms | 1.42 cores | kafka 28% · mongo 88% | 0.30 of 18 | server 1.42 | 1.32 | 252.6 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 0 s | sampled | - | 1.22 ms/sync, 2.61 ms/write | - |
| d5-head-e1-large-1390 | head | 1390.0/s | 1390.0/s | 55600 | 0 | 3.4 ms | 7.6 ms | 64.0 ms | n/a | 228.4 ms | 1.00 cores | kafka 27% · mongo 60% | 0.24 of 18 | server 1.00 | 1.34 | 229.0 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 0 s | sampled | - | 0.62 ms/sync, 1.75 ms/write | - |
| d6-head-e1-large-4160 | head | 4160.0/s | 4160.0/s | 166400 | 0 | 5.4 ms | 58.1 ms | 165.9 ms | n/a | 469.0 ms | 1.60 cores | kafka 38% · mongo 104% | 0.67 of 18 | server 1.60 | 0.73 | 196.5 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 0 s | sampled | - | 1.07 ms/sync, 2.45 ms/write | - |
| d7-head-e2-1390 | head | 1390.0/s | 1390.0/s | 55600 | 0 | 7.9 ms | 42.0 ms | 108.0 ms | n/a | 127.5 ms | 1.04 cores | kafka 29% · mongo 68% | 0.37 of 18 | server 1.04 | 1.45 | 209.5 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 1 s | sampled | - | 0.99 ms/sync, 2.20 ms/write | - |
| d8-head-e2-4160 | head | 4160.0/s | 4160.0/s | 166400 | 0 | 11.5 ms | 165.9 ms | 224.3 ms | n/a | 421.9 ms | 2.12 cores | kafka 32% · mongo 134% | 1.08 of 18 | server 2.12 | 0.91 | 180.6 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 2 s | sampled | - | 1.29 ms/sync, 2.86 ms/write | - |

Anomalies:

| Suite | Run | Context | Anomaly | Detail |
| --- | --- | --- | --- | --- |
| m5max-capacity-cost-mongo@100k | d4-head-e3-1950 | steady | **p99 > 10× p50** | p50 12.2 ms, p99 132.1 ms |
| m5max-capacity-cost-mongo@100k | d5-head-e1-large-1390 | steady | **p99 > 10× p50** | p50 3.4 ms, p99 64.0 ms |
| m5max-capacity-cost-mongo@100k | d6-head-e1-large-4160 | steady | **p99 > 10× p50** | p50 5.4 ms, p99 165.9 ms |
| m5max-capacity-cost-mongo@100k | d7-head-e2-1390 | steady | **unstable** | second half against first, beyond the default limits: p50 -43.3% (±25.0%) |
| m5max-capacity-cost-mongo@100k | d7-head-e2-1390 | steady | **p99 > 10× p50** | p50 7.9 ms, p99 108.0 ms |
| m5max-capacity-cost-mongo@100k | d8-head-e2-4160 | steady | **p99 > 10× p50** | p50 11.5 ms, p99 224.3 ms |


### m5max-capacity-cost-mixed-mongo@100k

The mix (E1:50,E4-state:40,E4-list:10) at 10% and 30% of E1's sustainable rate on the M5 Max, mongo.

Mode: clean.

mixed (E1:50,E4-state:40,E4-list:10), uniform keys over 100000 accounts; warm-up 30 s, measured 40 s. Runner: unknown, ? cores.

Primed: every run touched each of the 100000 accounts once before its warm-up, untimed (5–6 s), then waited until the nodes were quiet again (5–5 s).

- `head`: build ae85af0c93 with changes

| Run | Arm | Rate | Throughput | OK | Failed | p50 | p95 | p99 | p999 | Worst-second p99 | Server CPU | Container CPU | Load generator | Busiest | CPU ms/op | Alloc/op | wow.query.busy (bulkhead) | Query bound | Published stream | Store maintenance | Store latency | Errors |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| d1-head-mixed-2770 | head | 2770.0/s | 2770.0/s | 110800 | 0 | 1.0 ms | 7.4 ms | 78.3 ms | n/a | 200.7 ms | 0.94 cores | kafka 28% · mongo 65% | 0.39 of 18 | server 0.94 | 0.68 | 110.2 KB | - | datasets 8 of 8 · default 25–26 of 50, lowered 0, pressed 0 s | sampled | - | 0.93 ms/sync, 2.05 ms/write | - |
| d2-head-mixed-8320 | head | 8320.0/s | 8320.0/s | 332800 | 0 | 1.7 ms | 6.6 ms | 12.1 ms | n/a | 288.8 ms | 2.25 cores | kafka 37% · mongo 142% | 1.78 of 18 | server 2.25 | 0.49 | 97.0 KB | - | datasets 8 of 8 · default 25–26 of 50, lowered 0, pressed 0 s | sampled | - | 0.78 ms/sync, 1.82 ms/write | - |

Each scenario of the mix (the writes under the reads):

| Run | Arm | E1 p50 | E1 p99 | E1 failed | E4-list p50 | E4-list p99 | E4-list failed | E4-state p50 | E4-state p99 | E4-state failed |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| d1-head-mixed-2770 | head | 3.4 ms | 92.7 ms | 0 | 0.4 ms | 1.5 ms | 0 | 0.3 ms | 1.5 ms | 0 |
| d2-head-mixed-8320 | head | 3.6 ms | 35.1 ms | 0 | 0.6 ms | 2.0 ms | 0 | 0.5 ms | 1.9 ms | 0 |

Anomalies:

| Suite | Run | Context | Anomaly | Detail |
| --- | --- | --- | --- | --- |
| m5max-capacity-cost-mixed-mongo@100k | d1-head-mixed-2770 | steady | **p99 > 10× p50** | p50 1.0 ms, p99 78.3 ms |


### m5max-capacity-cost-pg-e2-trial@100k

A trial: E2 at stated rates on PostgreSQL, which no suite of bench.mjs runs.

Mode: clean.

scenarios below, uniform keys over 100000 accounts; warm-up 30 s, measured 40 s. Runner: unknown, ? cores.

Primed: every run touched each of the 100000 accounts once before its warm-up, untimed (4–5 s), then waited until the nodes were quiet again (4–5 s).

- `head`: build ae85af0c93 with changes

| Run | Arm | Rate | Throughput | OK | Failed | p50 | p95 | p99 | p999 | Worst-second p99 | Server CPU | Container CPU | Load generator | Busiest | CPU ms/op | Alloc/op | wow.query.busy (bulkhead) | Query bound | Published stream | Store maintenance | Store latency | Errors |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| d1-head-e2-2010 | head | 2010.0/s | 2010.0/s | 80400 | 0 | 2.4 ms | 11.3 ms | 93.2 ms | n/a | 126.0 ms | 1.40 cores | kafka 32% · postgres 56% | 0.45 of 18 | server 1.40 | 1.14 | 155.5 KB | - | datasets 8 of 8 · default 2 of 5, lowered 0, pressed 1 s | sampled | PostgreSQL autovacuums 5, PostgreSQL autoanalyzes 6 | 0.66 ms/sync | - |
| d2-head-e2-6040 | head | 6040.0/s | 6040.0/s | 241600 | 0 | 7.8 ms | 85.0 ms | 119.3 ms | n/a | 133.1 ms | 3.32 cores | kafka 38% · postgres 96% | 2.07 of 18 | server 3.32 | 0.77 | 138.6 KB | - | datasets 8 of 8 · default 2 of 5, lowered 0, pressed 6 s | sampled | PostgreSQL autovacuums 5, PostgreSQL autoanalyzes 6 | 1.55 ms/sync | - |

Anomalies:

| Suite | Run | Context | Anomaly | Detail |
| --- | --- | --- | --- | --- |
| m5max-capacity-cost-pg-e2-trial@100k | d1-head-e2-2010 | steady | **unstable** | second half against first, beyond the default limits: p50 +155.5% (±25.0%) |
| m5max-capacity-cost-pg-e2-trial@100k | d1-head-e2-2010 | steady | **p99 > 10× p50** | p50 2.4 ms, p99 93.2 ms |
| m5max-capacity-cost-pg-e2-trial@100k | d2-head-e2-6040 | steady | **p99 > 10× p50** | p50 7.8 ms, p99 119.3 ms |


