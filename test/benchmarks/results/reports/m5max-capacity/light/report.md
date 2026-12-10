# V10 end-to-end benchmark (D224) on GitHub Actions

Head: `bench/m5max-capacity-runner` ae85af0c933308d11b9368647b19c5a91c3e6014; V10 baseline: none; harness and load generator from local Apple M5 Max.

Tier: ?; coverage: cliff-e3-pg@100k, cliff-e3-mongo@100k.

Measurement modes: clean: cliff-e3-pg@100k, cliff-e3-mongo@100k. A clean run reads nothing beside its measurement in the warm-up and the measured phase but its edges; a diagnostic one runs the samplers each second. In both, every arm's servers count their overload and fallback signals and their query bounds once a second (bench.signals); measured on and off on one build, they cost nothing beyond noise (node CPU and allocation per operation within 1%). A ratio beyond its threshold in a clean run is repeated with `"mode": "diagnostic"` in bench-run.json on the same refs before its causes are read.

Each suite ran on one runner of its own (a sessions suite of several sweeps, each sweep in fresh sessions on one of its own), so only its ratios compare across suites; absolute numbers are that runner's. Ratios are b/a per pair (head/base): median (min–max, n pairs). Lower is better except throughput.

## Anomalies

Checks: a partition paused (D243), a tail read the store after a gap or an overflow (D249), a published stream asked for and never read, more than 1% errors, a measured second below half the rate, p99 above 10× p50 (when p99 ≥ 50 ms), a head allocating more than 5.0% more bytes per operation than its baseline. Errors, dips and tails are not checked where a run went past what the node keeps up with by design (probes, cliff steps that did not keep up).

| Suite | Run | Context | Anomaly | Detail |
| --- | --- | --- | --- | --- |
| cliff-e3-pg@100k | s5-400 | steady | **p99 > 10× p50** | p50 2.1 ms, p99 101.9 ms |
| cliff-e3-mongo@100k | s3-200 | steady | **unstable** | second half against first, beyond the default limits: p50 +54.2% (±25.0%) |
| cliff-e3-mongo@100k | s3-200 | steady | **p99 > 10× p50** | p50 5.0 ms, p99 95.2 ms |

## Runners

| Suite | CPU | Cores | Memory | JDK | CPU layout | JDBC pool |
| --- | --- | --- | --- | --- | --- | --- |
| cliff-e3-pg@100k | unknown | ? | ? GB | Eclipse Adoptium 25.0.5+8-LTS | unpinned | head 10 |
| cliff-e3-mongo@100k | unknown | ? | ? GB | Eclipse Adoptium 25.0.5+8-LTS | unpinned | - |

## Saturation points (closed loop)

| Suite | Arm | Saturation | Concurrency | Open-loop rate | Share of saturation |
| --- | --- | --- | --- | --- | --- |

## E3 cliff steps

Fixed open-loop steps, a minute each on fresh containers. "Kept up": at most 1% failed and at least 97% of the rate completed. V10 signals count from the server start (seeding included): `tailRead` reasons other than `start` mean the tails fell back to the store, `refused wow.command.busy` that the node shed load.

### cliff-e3-pg@100k

| Step | Rate | Throughput | Kept up | Failed | p50 | p99 | Worst-second p99 | Errors | Node signals (measured phase) |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| s1-50 | 50.0/s | 50.0/s | yes | 0 | 8.9 ms | 16.1 ms | 59.1 ms | - | none |
| s2-100 | 100.0/s | 100.0/s | yes | 0 | 5.8 ms | 11.6 ms | 22.9 ms | - | none |
| s3-200 | 200.0/s | 200.0/s | yes | 0 | 3.5 ms | 17.7 ms | 64.8 ms | - | none |
| s4-300 | 300.0/s | 300.0/s | yes | 0 | 2.4 ms | 16.1 ms | 132.1 ms | - | none |
| s5-400 | 400.0/s | 400.0/s | yes | 0 | 2.1 ms | 101.9 ms | 140.3 ms | - | none |
| s6-500 | 500.0/s | 500.0/s | yes | 0 | 2.0 ms | 34.8 ms | 131.1 ms | - | none |

### cliff-e3-mongo@100k

| Step | Rate | Throughput | Kept up | Failed | p50 | p99 | Worst-second p99 | Errors | Node signals (measured phase) |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| s1-50 | 50.0/s | 50.0/s | yes | 0 | 10.2 ms | 18.0 ms | 46.2 ms | - | none |
| s2-100 | 100.0/s | 100.0/s | yes | 0 | 6.2 ms | 11.8 ms | 35.6 ms | - | none |
| s3-200 | 200.0/s | 200.0/s | yes | 0 | 5.0 ms | 95.2 ms | 124.4 ms | - | none |
| s4-300 | 300.0/s | 300.0/s | yes | 0 | 4.3 ms | 19.8 ms | 124.9 ms | - | none |
| s5-400 | 400.0/s | 400.0/s | yes | 0 | 4.8 ms | 18.7 ms | 148.5 ms | - | none |
| s6-500 | 500.0/s | 500.0/s | yes | 0 | 5.3 ms | 20.2 ms | 134.1 ms | - | none |

---

### cliff-e3-pg@100k

E3 on PostgreSQL in fixed open-loop steps: where completions stop following the rate, and whether the tails fell back to the store (a cliff) or the node refused work (overload).

Mode: clean.

E3, uniform keys over 100000 accounts; warm-up 30 s, measured 40 s. Runner: unknown, ? cores.

Primed: every run touched each of the 100000 accounts once before its warm-up, untimed (4–5 s), then waited until the nodes were quiet again (4–5 s).

- `head`: build ae85af0c93

| Step | Rate | Throughput | Kept up | Failed | p50 | p99 | Worst-second p99 | Errors | Node signals (measured phase) |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| s1-50 | 50.0/s | 50.0/s | yes | 0 | 8.9 ms | 16.1 ms | 59.1 ms | - | none |
| s2-100 | 100.0/s | 100.0/s | yes | 0 | 5.8 ms | 11.6 ms | 22.9 ms | - | none |
| s3-200 | 200.0/s | 200.0/s | yes | 0 | 3.5 ms | 17.7 ms | 64.8 ms | - | none |
| s4-300 | 300.0/s | 300.0/s | yes | 0 | 2.4 ms | 16.1 ms | 132.1 ms | - | none |
| s5-400 | 400.0/s | 400.0/s | yes | 0 | 2.1 ms | 101.9 ms | 140.3 ms | - | none |
| s6-500 | 500.0/s | 500.0/s | yes | 0 | 2.0 ms | 34.8 ms | 131.1 ms | - | none |

| Run | Arm | Rate | Throughput | OK | Failed | p50 | p95 | p99 | p999 | Worst-second p99 | Server CPU | Container CPU | Load generator | Busiest | CPU ms/op | Alloc/op | wow.query.busy (bulkhead) | Query bound | Published stream | Store maintenance | Store latency | Errors |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| s1-50 | head | 50.0/s | 50.0/s | 3000 | 0 | 8.9 ms | 12.6 ms | 16.1 ms | n/a | 59.1 ms | 0.29 cores | kafka 28% · postgres 15% | 0.07 of 18 | server 0.29 | 14.35 | 342.6 KB | - | datasets 8 of 8 · default 2 of 5, lowered 0, pressed 0 s | sampled | PostgreSQL autovacuums 5, PostgreSQL autoanalyzes 6 | 1.32 ms/sync | - |
| s2-100 | head | 100.0/s | 100.0/s | 6000 | 0 | 5.8 ms | 7.3 ms | 11.6 ms | n/a | 22.9 ms | 0.41 cores | kafka 25% · postgres 13% | 0.10 of 18 | server 0.41 | 7.96 | 319.5 KB | - | datasets 8 of 8 · default 2 of 5, lowered 0, pressed 0 s | sampled | PostgreSQL autovacuums 5, PostgreSQL autoanalyzes 6 | 1.07 ms/sync | - |
| s3-200 | head | 200.0/s | 200.0/s | 12000 | 0 | 3.5 ms | 4.4 ms | 17.7 ms | n/a | 64.8 ms | 0.56 cores | kafka 25% · postgres 14% | 0.10 of 18 | server 0.56 | 4.74 | 298.4 KB | - | datasets 8 of 8 · default 2 of 5, lowered 0, pressed 0 s | sampled | PostgreSQL autovacuums 5, PostgreSQL autoanalyzes 6 | 0.75 ms/sync | - |
| s4-300 | head | 300.0/s | 300.0/s | 18000 | 0 | 2.4 ms | 5.2 ms | 16.1 ms | n/a | 132.1 ms | 0.86 cores | kafka 25% · postgres 19% | 0.11 of 18 | server 0.86 | 4.32 | 291.2 KB | - | datasets 8 of 8 · default 2 of 5, lowered 0, pressed 0 s | sampled | PostgreSQL autovacuums 5, PostgreSQL autoanalyzes 6 | 0.46 ms/sync | - |
| s5-400 | head | 400.0/s | 400.0/s | 24000 | 0 | 2.1 ms | 19.8 ms | 101.9 ms | n/a | 140.3 ms | 0.89 cores | kafka 26% · postgres 26% | 0.12 of 18 | server 0.89 | 3.52 | 287.0 KB | - | datasets 8 of 8 · default 2 of 5, lowered 0, pressed 0 s | sampled | PostgreSQL autovacuums 5, PostgreSQL autoanalyzes 6 | 0.70 ms/sync | - |
| s6-500 | head | 500.0/s | 500.0/s | 30000 | 0 | 2.0 ms | 12.8 ms | 34.8 ms | n/a | 131.1 ms | 1.01 cores | kafka 27% · postgres 32% | 0.12 of 18 | server 1.01 | 3.19 | 283.4 KB | - | datasets 8 of 8 · default 2 of 5, lowered 0, pressed 0 s | sampled | PostgreSQL autovacuums 5, PostgreSQL autoanalyzes 6 | 0.47 ms/sync | - |

Anomalies:

| Suite | Run | Context | Anomaly | Detail |
| --- | --- | --- | --- | --- |
| cliff-e3-pg@100k | s5-400 | steady | **p99 > 10× p50** | p50 2.1 ms, p99 101.9 ms |


### cliff-e3-mongo@100k

E3 on MongoDB in fixed open-loop steps, as cliff-e3-pg.

Mode: clean.

E3, uniform keys over 100000 accounts; warm-up 30 s, measured 40 s. Runner: unknown, ? cores.

Primed: every run touched each of the 100000 accounts once before its warm-up, untimed (5–6 s), then waited until the nodes were quiet again (5–5 s).

- `head`: build ae85af0c93

| Step | Rate | Throughput | Kept up | Failed | p50 | p99 | Worst-second p99 | Errors | Node signals (measured phase) |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| s1-50 | 50.0/s | 50.0/s | yes | 0 | 10.2 ms | 18.0 ms | 46.2 ms | - | none |
| s2-100 | 100.0/s | 100.0/s | yes | 0 | 6.2 ms | 11.8 ms | 35.6 ms | - | none |
| s3-200 | 200.0/s | 200.0/s | yes | 0 | 5.0 ms | 95.2 ms | 124.4 ms | - | none |
| s4-300 | 300.0/s | 300.0/s | yes | 0 | 4.3 ms | 19.8 ms | 124.9 ms | - | none |
| s5-400 | 400.0/s | 400.0/s | yes | 0 | 4.8 ms | 18.7 ms | 148.5 ms | - | none |
| s6-500 | 500.0/s | 500.0/s | yes | 0 | 5.3 ms | 20.2 ms | 134.1 ms | - | none |

| Run | Arm | Rate | Throughput | OK | Failed | p50 | p95 | p99 | p999 | Worst-second p99 | Server CPU | Container CPU | Load generator | Busiest | CPU ms/op | Alloc/op | wow.query.busy (bulkhead) | Query bound | Published stream | Store maintenance | Store latency | Errors |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| s1-50 | head | 50.0/s | 50.0/s | 3000 | 0 | 10.2 ms | 15.5 ms | 18.0 ms | n/a | 46.2 ms | 0.29 cores | kafka 26% · mongo 31% | 0.07 of 18 | mongo 0.31 | 17.15 | 546.7 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 0 s | sampled | - | 1.23 ms/sync, 2.60 ms/write | - |
| s2-100 | head | 100.0/s | 100.0/s | 6000 | 0 | 6.2 ms | 9.2 ms | 11.8 ms | n/a | 35.6 ms | 0.35 cores | kafka 23% · mongo 24% | 0.08 of 18 | server 0.35 | 8.24 | 486.2 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 0 s | sampled | - | 0.89 ms/sync, 1.70 ms/write | - |
| s3-200 | head | 200.0/s | 200.0/s | 12000 | 0 | 5.0 ms | 16.4 ms | 95.2 ms | n/a | 124.4 ms | 0.56 cores | kafka 24% · mongo 34% | 0.09 of 18 | server 0.56 | 5.67 | 431.3 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 0 s | sampled | - | 0.85 ms/sync, 1.95 ms/write | - |
| s4-300 | head | 300.0/s | 300.0/s | 18000 | 0 | 4.3 ms | 9.9 ms | 19.8 ms | n/a | 124.9 ms | 0.83 cores | kafka 25% · mongo 41% | 0.12 of 18 | server 0.83 | 4.97 | 415.8 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 0 s | sampled | - | 0.52 ms/sync, 1.37 ms/write | - |
| s5-400 | head | 400.0/s | 400.0/s | 24000 | 0 | 4.8 ms | 10.4 ms | 18.7 ms | n/a | 148.5 ms | 1.00 cores | kafka 25% · mongo 47% | 0.13 of 18 | server 1.00 | 4.30 | 387.8 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 0 s | sampled | - | 0.55 ms/sync, 1.42 ms/write | - |
| s6-500 | head | 500.0/s | 500.0/s | 30000 | 0 | 5.3 ms | 11.0 ms | 20.2 ms | n/a | 134.1 ms | 1.08 cores | kafka 26% · mongo 51% | 0.15 of 18 | server 1.08 | 3.69 | 366.5 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 0 s | sampled | - | 0.54 ms/sync, 1.40 ms/write | - |

Anomalies:

| Suite | Run | Context | Anomaly | Detail |
| --- | --- | --- | --- | --- |
| cliff-e3-mongo@100k | s3-200 | steady | **unstable** | second half against first, beyond the default limits: p50 +54.2% (±25.0%) |
| cliff-e3-mongo@100k | s3-200 | steady | **p99 > 10× p50** | p50 5.0 ms, p99 95.2 ms |


