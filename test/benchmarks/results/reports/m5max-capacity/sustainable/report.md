# V10 end-to-end benchmark (D224) on GitHub Actions

Head: `bench/m5max-capacity-runner` ae85af0c933308d11b9368647b19c5a91c3e6014; V10 baseline: none; harness and load generator from local Apple M5 Max.

Tier: ?; coverage: m5max-capacity-sustainable-pg@100k, m5max-capacity-sustainable-mongo@100k, m5max-capacity-sustainable-pg-e2-trial@100k.

Measurement modes: clean: m5max-capacity-sustainable-pg@100k, m5max-capacity-sustainable-mongo@100k, m5max-capacity-sustainable-pg-e2-trial@100k. A clean run reads nothing beside its measurement in the warm-up and the measured phase but its edges; a diagnostic one runs the samplers each second. In both, every arm's servers count their overload and fallback signals and their query bounds once a second (bench.signals); measured on and off on one build, they cost nothing beyond noise (node CPU and allocation per operation within 1%). A ratio beyond its threshold in a clean run is repeated with `"mode": "diagnostic"` in bench-run.json on the same refs before its causes are read.

Each suite ran on one runner of its own (a sessions suite of several sweeps, each sweep in fresh sessions on one of its own), so only its ratios compare across suites; absolute numbers are that runner's. Ratios are b/a per pair (head/base): median (min–max, n pairs). Lower is better except throughput.

## Anomalies

None: no partition paused, no tail read the store after a gap or an overflow, no published stream left unsampled, no error spike, dip or p99 above 10× p50, no head allocating more than its baseline.

## Sustainable rates (capacity guidance)

### m5max-capacity-sustainable-pg@100k

| Scenario | Sustainable rate (≤1% errors, p99 ≤ 200 ms) | p50 | p99 | CPU ms/op | Saturation (closed loop) | Bracket |
| --- | --- | --- | --- | --- | --- | --- |
| E4-state | **24600.1/s** | 7.0 ms | 50.9 ms | 0.21 | 26240.1/s | 24600.1–25420.1/s |

### m5max-capacity-sustainable-mongo@100k

| Scenario | Sustainable rate (≤1% errors, p99 ≤ 200 ms) | p50 | p99 | CPU ms/op | Saturation (closed loop) | Bracket |
| --- | --- | --- | --- | --- | --- | --- |
| E2 | **9354.7/s** | 19.5 ms | 89.6 ms | 0.75 | ≥ 15755.3/s | 9354.7–9847.0/s |
| E4-state | **35167.7/s** | 34.6 ms | 117.2 ms | 0.24 | 43283.4/s | 35167.7–36520.3/s |

### m5max-capacity-sustainable-pg-e2-trial@100k

| Scenario | Sustainable rate (≤1% errors, p99 ≤ 200 ms) | p50 | p99 | CPU ms/op | Saturation (closed loop) | Bracket |
| --- | --- | --- | --- | --- | --- | --- |
| E2 | **15857.1/s** | 86.5 ms | 151.6 ms | 0.49 | ≥ 16368.6/s | 15857.1–16368.6/s |

## Runners

| Suite | CPU | Cores | Memory | JDK | CPU layout | JDBC pool |
| --- | --- | --- | --- | --- | --- | --- |
| m5max-capacity-sustainable-pg@100k | unknown | ? | ? GB | Eclipse Adoptium 25.0.5+8-LTS | unpinned | head 10 |
| m5max-capacity-sustainable-mongo@100k | unknown | ? | ? GB | Eclipse Adoptium 25.0.5+8-LTS | unpinned | - |
| m5max-capacity-sustainable-pg-e2-trial@100k | unknown | ? | ? GB | Eclipse Adoptium 25.0.5+8-LTS | unpinned | head 10 |

## Saturation points (closed loop)

| Suite | Arm | Saturation | Concurrency | Open-loop rate | Share of saturation |
| --- | --- | --- | --- | --- | --- |

---

### m5max-capacity-sustainable-pg@100k

E4's sustainable rate on PostgreSQL on the M5 Max, by bisection.

Mode: clean.

scenarios below, uniform keys over 100000 accounts; warm-up 30 s, measured 40 s. Runner: unknown, ? cores.

Primed: every run touched each of the 100000 accounts once before its warm-up, untimed (4–5 s), then waited until the nodes were quiet again (4–5 s).

- `head`: build ae85af0c93

| Arm | Saturation (closed loop) | Concurrency | Open-loop rate | Share of saturation |
| --- | --- | --- | --- | --- |
| head | **missing** | - | -/s | - |

Open-loop calibration probes (not part of the results):

| Run | Arm | Rate | Throughput | OK | Failed | p50 | p95 | p99 | p999 | Worst-second p99 | Server CPU | Container CPU | Load generator | Busiest | CPU ms/op | Alloc/op | wow.query.busy (bulkhead) | Query bound | Published stream | Store maintenance | Store latency | Errors |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| e4-state-probe1 | head | 13120.1/s | 13120.1/s | 393603 | 0 | 0.3 ms | 0.5 ms | 1.0 ms | n/a | 12.9 ms | 1.29 cores | kafka 31% · postgres 43% | 2.43 of 18 | load generator 2.43 | 0.15 | 43.3 KB | - | datasets 8 of 8 · default 2 of 5, lowered 0, pressed 1 s | sampled | PostgreSQL autovacuums 5, PostgreSQL autoanalyzes 6 | 1.56 ms/sync | - |
| e4-state-probe2 | head | 19680.1/s | 19680.1/s | 590403 | 0 | 0.9 ms | 2.7 ms | 4.5 ms | n/a | 17.3 ms | 2.60 cores | kafka 34% · postgres 82% | 3.44 of 18 | load generator 3.44 | 0.19 | 43.5 KB | - | datasets 8 of 8 · default 2 of 5, lowered 0, pressed 5 s | sampled | PostgreSQL autovacuums 5, PostgreSQL autoanalyzes 6 | 1.69 ms/sync | - |
| e4-state-probe3 | head | 22960.1/s | 22960.1/s | 688803 | 0 | 3.2 ms | 16.2 ms | 22.9 ms | n/a | 38.9 ms | 3.44 cores | kafka 34% · postgres 94% | 3.13 of 18 | server 3.44 | 0.21 | 44.4 KB | - | datasets 8 of 8 · default 2 of 5, lowered 0, pressed 28 s | sampled | PostgreSQL autovacuums 5, PostgreSQL autoanalyzes 6 | 2.03 ms/sync | - |
| e4-state-probe4 | head | 24600.1/s | 24600.1/s | 738003 | 0 | 7.0 ms | 32.0 ms | 50.9 ms | n/a | 75.8 ms | 3.79 cores | kafka 33% · postgres 103% | 3.24 of 18 | server 3.79 | 0.21 | 44.5 KB | - | datasets 8 of 8 · default 2 of 5, lowered 0, pressed 29 s | sampled | PostgreSQL autovacuums 5, PostgreSQL autoanalyzes 6 | 1.95 ms/sync | - |
| e4-state-probe5 | head | 25420.1/s | 25238.5/s | 757155 | 5448 | 74.8 ms | 155.6 ms | 227.3 ms | n/a | 255.0 ms | 4.31 cores | kafka 36% · postgres 113% | 3.64 of 18 | server 4.31 | 0.23 | 44.3 KB | - | datasets 8 of 8 · default 2 of 5, lowered 0, pressed 31 s | sampled | PostgreSQL autovacuums 5, PostgreSQL autoanalyzes 6 | 1.94 ms/sync | generator-overload 5448 |

| Scenario | Sustainable rate (≤1% errors, p99 ≤ 200 ms) | p50 | p99 | CPU ms/op | Saturation (closed loop) | Bracket |
| --- | --- | --- | --- | --- | --- | --- |
| E4-state | **24600.1/s** | 7.0 ms | 50.9 ms | 0.21 | 26240.1/s | 24600.1–25420.1/s |

| Run | Arm | Rate | Throughput | OK | Failed | p50 | p95 | p99 | p999 | Worst-second p99 | Server CPU | Container CPU | Load generator | Busiest | CPU ms/op | Alloc/op | wow.query.busy (bulkhead) | Query bound | Published stream | Store maintenance | Store latency | Errors |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |


### m5max-capacity-sustainable-mongo@100k

E2's and E4's sustainable rates on MongoDB on the M5 Max, by bisection.

Mode: clean.

scenarios below, uniform keys over 100000 accounts; warm-up 30 s, measured 40 s. Runner: unknown, ? cores.

Primed: every run touched each of the 100000 accounts once before its warm-up, untimed (5–6 s), then waited until the nodes were quiet again (4–5 s).

- `head`: build ae85af0c93

| Arm | Saturation (closed loop) | Concurrency | Open-loop rate | Share of saturation |
| --- | --- | --- | --- | --- |
| head | **missing** | - | -/s | - |

Open-loop calibration probes (not part of the results):

| Run | Arm | Rate | Throughput | OK | Failed | p50 | p95 | p99 | p999 | Worst-second p99 | Server CPU | Container CPU | Load generator | Busiest | CPU ms/op | Alloc/op | wow.query.busy (bulkhead) | Query bound | Published stream | Store maintenance | Store latency | Errors |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| e2-probe1 | head | 7877.6/s | 7877.6/s | 236328 | 0 | 15.7 ms | 31.7 ms | 122.4 ms | n/a | 305.2 ms | 3.67 cores | kafka 38% · mongo 229% | 2.32 of 18 | server 3.67 | 0.80 | 183.2 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 0 s | sampled | - | 1.04 ms/sync, 2.55 ms/write | - |
| e2-probe2 | head | 11816.4/s | 11592.9/s | 347787 | 6705 | 37.4 ms | 143.4 ms | 309.2 ms | n/a | 626.7 ms | 4.29 cores | kafka 36% · mongo 290% | 2.76 of 18 | server 4.29 | 0.65 | 175.4 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 1 s | sampled | - | 1.48 ms/sync, 3.90 ms/write | generator-overload 6705 |
| e2-probe3 | head | 9847.0/s | 9819.4/s | 294582 | 828 | 22.9 ms | 67.1 ms | 252.9 ms | n/a | 684.0 ms | 4.06 cores | kafka 38% · mongo 260% | 2.68 of 18 | server 4.06 | 0.72 | 179.1 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 0 s | sampled | - | 1.16 ms/sync, 2.94 ms/write | generator-overload 828 |
| e2-probe4 | head | 8862.3/s | 8862.3/s | 265869 | 0 | 16.8 ms | 29.6 ms | 41.2 ms | n/a | 148.5 ms | 3.92 cores | kafka 39% · mongo 258% | 2.53 of 18 | server 3.92 | 0.78 | 182.0 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 0 s | sampled | - | 1.11 ms/sync, 2.78 ms/write | - |
| e2-probe5 | head | 9354.7/s | 9354.7/s | 280640 | 0 | 19.5 ms | 40.7 ms | 89.6 ms | n/a | 153.6 ms | 4.03 cores | kafka 38% · mongo 260% | 2.57 of 18 | server 4.03 | 0.75 | 180.2 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 2 s | sampled | - | 1.22 ms/sync, 3.04 ms/write | - |
| e4-state-probe1 | head | 21641.7/s | 21641.7/s | 649251 | 0 | 3.2 ms | 5.7 ms | 8.3 ms | n/a | 19.6 ms | 3.19 cores | kafka 28% · mongo 192% | 2.77 of 18 | server 3.19 | 0.25 | 80.2 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 0 s | sampled | - | 1.89 ms/sync, 2.75 ms/write | - |
| e4-state-probe2 | head | 32462.5/s | 32427.1/s | 972813 | 1062 | 30.6 ms | 45.6 ms | 102.9 ms | n/a | 220.2 ms | 4.59 cores | kafka 30% · mongo 274% | 3.07 of 18 | server 4.59 | 0.24 | 81.2 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 11 s | sampled | - | 3.57 ms/sync, 4.10 ms/write | generator-overload 1062 |
| e4-state-probe3 | head | 37873.0/s | 37313.4/s | 1119401 | 16789 | 39.7 ms | 65.0 ms | 134.1 ms | 249.9 ms | 206.8 ms | 5.34 cores | kafka 30% · mongo 302% | 3.31 of 18 | server 5.34 | 0.23 | 79.6 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 19 s | sampled | - | 3.86 ms/sync, 4.78 ms/write | generator-overload 16789 |
| e4-state-probe4 | head | 35167.7/s | 35058.1/s | 1051742 | 3289 | 34.6 ms | 54.3 ms | 117.2 ms | 240.6 ms | 187.4 ms | 5.11 cores | kafka 31% · mongo 286% | 3.20 of 18 | server 5.11 | 0.24 | 81.0 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 16 s | sampled | - | 3.39 ms/sync, 3.37 ms/write | generator-overload 3289 |
| e4-state-probe5 | head | 36520.3/s | 36140.0/s | 1084200 | 11409 | 38.4 ms | 61.4 ms | 131.1 ms | 245.8 ms | 197.6 ms | 5.11 cores | kafka 33% · mongo 294% | 3.31 of 18 | server 5.11 | 0.23 | 80.3 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 16 s | sampled | - | 3.78 ms/sync, 4.06 ms/write | generator-overload 11409 |

| Scenario | Sustainable rate (≤1% errors, p99 ≤ 200 ms) | p50 | p99 | CPU ms/op | Saturation (closed loop) | Bracket |
| --- | --- | --- | --- | --- | --- | --- |
| E2 | **9354.7/s** | 19.5 ms | 89.6 ms | 0.75 | ≥ 15755.3/s | 9354.7–9847.0/s |
| E4-state | **35167.7/s** | 34.6 ms | 117.2 ms | 0.24 | 43283.4/s | 35167.7–36520.3/s |

| Run | Arm | Rate | Throughput | OK | Failed | p50 | p95 | p99 | p999 | Worst-second p99 | Server CPU | Container CPU | Load generator | Busiest | CPU ms/op | Alloc/op | wow.query.busy (bulkhead) | Query bound | Published stream | Store maintenance | Store latency | Errors |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |


### m5max-capacity-sustainable-pg-e2-trial@100k

A trial: E2's sustainable rate on PostgreSQL, which no suite of bench.mjs runs.

Mode: clean.

scenarios below, uniform keys over 100000 accounts; warm-up 30 s, measured 40 s. Runner: unknown, ? cores.

Primed: every run touched each of the 100000 accounts once before its warm-up, untimed (4–5 s), then waited until the nodes were quiet again (4–5 s).

- `head`: build ae85af0c93

| Arm | Saturation (closed loop) | Concurrency | Open-loop rate | Share of saturation |
| --- | --- | --- | --- | --- |
| head | **missing** | - | -/s | - |

Open-loop calibration probes (not part of the results):

| Run | Arm | Rate | Throughput | OK | Failed | p50 | p95 | p99 | p999 | Worst-second p99 | Server CPU | Container CPU | Load generator | Busiest | CPU ms/op | Alloc/op | wow.query.busy (bulkhead) | Query bound | Published stream | Store maintenance | Store latency | Errors |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| e2-probe1 | head | 8184.3/s | 8184.3/s | 245528 | 0 | 8.1 ms | 16.1 ms | 101.4 ms | n/a | 230.4 ms | 4.74 cores | kafka 44% · postgres 132% | 2.86 of 18 | server 4.74 | 0.79 | 142.9 KB | - | datasets 8 of 8 · default 2 of 5, lowered 0, pressed 12 s | sampled | PostgreSQL autovacuums 5, PostgreSQL autoanalyzes 6 | 1.01 ms/sync | - |
| e2-probe2 | head | 12276.5/s | 12276.5/s | 368295 | 0 | 32.8 ms | 48.9 ms | 60.9 ms | n/a | 100.9 ms | 5.28 cores | kafka 41% · postgres 147% | 3.07 of 18 | server 5.28 | 0.58 | 138.5 KB | - | datasets 8 of 8 · default 2 of 5, lowered 0, pressed 25 s | sampled | PostgreSQL autovacuums 5, PostgreSQL autoanalyzes 6 | 1.12 ms/sync | - |
| e2-probe3 | head | 14322.5/s | 14309.0/s | 429269 | 406 | 54.8 ms | 79.4 ms | 105.5 ms | n/a | 199.7 ms | 5.50 cores | kafka 41% · postgres 151% | 3.33 of 18 | server 5.50 | 0.52 | 137.3 KB | - | datasets 8 of 8 · default 2 of 5, lowered 0, pressed 28 s | sampled | PostgreSQL autovacuums 5, PostgreSQL autoanalyzes 6 | 1.31 ms/sync | generator-overload 406 |
| e2-probe4 | head | 15345.6/s | 15345.6/s | 460368 | 0 | 71.2 ms | 107.0 ms | 128.0 ms | n/a | 159.7 ms | 5.67 cores | kafka 38% · postgres 152% | 3.54 of 18 | server 5.67 | 0.49 | 137.2 KB | - | datasets 8 of 8 · default 2 of 5, lowered 0, pressed 28 s | sampled | PostgreSQL autovacuums 5, PostgreSQL autoanalyzes 6 | 1.45 ms/sync | - |
| e2-probe5 | head | 15857.1/s | 15803.4/s | 474101 | 1612 | 86.5 ms | 127.5 ms | 151.6 ms | n/a | 250.9 ms | 5.82 cores | kafka 37% · postgres 153% | 3.71 of 18 | server 5.82 | 0.49 | 135.4 KB | - | datasets 8 of 8 · default 2 of 5, lowered 0, pressed 30 s | sampled | PostgreSQL autovacuums 5, PostgreSQL autoanalyzes 6 | 1.58 ms/sync | generator-overload 1612 |

| Scenario | Sustainable rate (≤1% errors, p99 ≤ 200 ms) | p50 | p99 | CPU ms/op | Saturation (closed loop) | Bracket |
| --- | --- | --- | --- | --- | --- | --- |
| E2 | **15857.1/s** | 86.5 ms | 151.6 ms | 0.49 | ≥ 16368.6/s | 15857.1–16368.6/s |

| Run | Arm | Rate | Throughput | OK | Failed | p50 | p95 | p99 | p999 | Worst-second p99 | Server CPU | Container CPU | Load generator | Busiest | CPU ms/op | Alloc/op | wow.query.busy (bulkhead) | Query bound | Published stream | Store maintenance | Store latency | Errors |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |


