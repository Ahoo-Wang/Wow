# V10 end-to-end benchmark (D224) on GitHub Actions

Head: `bench/m5max-capacity-runner` ae85af0c933308d11b9368647b19c5a91c3e6014; V10 baseline: none; harness and load generator from local Apple M5 Max.

Tier: ?; coverage: cold-mongo@1M, cold-pg@1M.

Measurement modes: clean: cold-mongo@1M, cold-pg@1M. A clean run reads nothing beside its measurement in the warm-up and the measured phase but its edges; a diagnostic one runs the samplers each second. In both, every arm's servers count their overload and fallback signals and their query bounds once a second (bench.signals); measured on and off on one build, they cost nothing beyond noise (node CPU and allocation per operation within 1%). A ratio beyond its threshold in a clean run is repeated with `"mode": "diagnostic"` in bench-run.json on the same refs before its causes are read.

Each suite ran on one runner of its own (a sessions suite of several sweeps, each sweep in fresh sessions on one of its own), so only its ratios compare across suites; absolute numbers are that runner's. Ratios are b/a per pair (head/base): median (min–max, n pairs). Lower is better except throughput.

## Anomalies

None: no partition paused, no tail read the store after a gap or an overflow, no published stream left unsampled, no error spike, dip or p99 above 10× p50, no head allocating more than its baseline.

## Runners

| Suite | CPU | Cores | Memory | JDK | CPU layout | JDBC pool |
| --- | --- | --- | --- | --- | --- | --- |
| cold-mongo@1M | unknown | ? | ? GB | Eclipse Adoptium 25.0.5+8-LTS | unpinned | - |
| cold-pg@1M | unknown | ? | ? GB | Eclipse Adoptium 25.0.5+8-LTS | unpinned | head 10 |

## Saturation points (closed loop)

| Suite | Arm | Saturation | Concurrency | Open-loop rate | Share of saturation |
| --- | --- | --- | --- | --- | --- |

---

### cold-mongo@1M

A million accounts on MongoDB, uniform keys, so the caches miss (cold): E1 writes and E4 point reads at fixed rates.

Mode: clean.

scenarios below, uniform keys over 1000000 accounts; warm-up 30 s, measured 40 s. Runner: unknown, ? cores.

Cold: not primed on purpose; the caches start empty and the keys are uniform over 1000000 accounts.
The accounts exceed the node's state cache (a tenth of the 1 GB heap, about 104857 states of few requests): the steady state is a full cache with evictions.

- `head`: build ae85af0c93

| Run | Arm | Rate | Throughput | OK | Failed | p50 | p95 | p99 | p999 | Worst-second p99 | Server CPU | Container CPU | Load generator | Busiest | CPU ms/op | Alloc/op | wow.query.busy (bulkhead) | Query bound | Published stream | Store maintenance | Store latency | Errors |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| d1-head-e1-200 | head | 200.0/s | 200.0/s | 8000 | 0 | 3.7 ms | 6.2 ms | 7.8 ms | n/a | 22.5 ms | 0.38 cores | kafka 23% · mongo 33% | 0.10 of 18 | server 0.38 | 4.67 | 315.3 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 0 s | sampled | - | 1.02 ms/sync, 1.65 ms/write | - |
| d2-head-e4-state-500 | head | 500.0/s | 500.0/s | 20000 | 0 | 1.1 ms | 1.4 ms | 1.9 ms | n/a | 7.0 ms | 0.17 cores | kafka 23% · mongo 21% | 0.11 of 18 | kafka 0.23 | 1.23 | 80.5 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 0 s | sampled | - | 2.21 ms/sync, 4.04 ms/write | - |


### cold-pg@1M

A million accounts on PostgreSQL, as cold-mongo.

Mode: clean.

scenarios below, uniform keys over 1000000 accounts; warm-up 30 s, measured 40 s. Runner: unknown, ? cores.

Cold: not primed on purpose; the caches start empty and the keys are uniform over 1000000 accounts.
The accounts exceed the node's state cache (a tenth of the 1 GB heap, about 104857 states of few requests): the steady state is a full cache with evictions.

- `head`: build ae85af0c93

| Run | Arm | Rate | Throughput | OK | Failed | p50 | p95 | p99 | p999 | Worst-second p99 | Server CPU | Container CPU | Load generator | Busiest | CPU ms/op | Alloc/op | wow.query.busy (bulkhead) | Query bound | Published stream | Store maintenance | Store latency | Errors |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| d1-head-e1-200 | head | 200.0/s | 200.0/s | 8000 | 0 | 3.7 ms | 5.0 ms | 7.0 ms | n/a | 33.5 ms | 0.38 cores | kafka 27% · postgres 23% | 0.12 of 18 | server 0.38 | 4.38 | 150.2 KB | - | datasets 8 of 8 · default 2 of 5, lowered 0, pressed 0 s | sampled | PostgreSQL autovacuums 3, PostgreSQL autoanalyzes 3 | 1.25 ms/sync | - |
| d2-head-e4-state-500 | head | 500.0/s | 500.0/s | 20000 | 0 | 0.9 ms | 1.1 ms | 1.6 ms | n/a | 18.4 ms | 0.15 cores | kafka 23% · postgres 7% | 0.10 of 18 | kafka 0.23 | 0.89 | 42.4 KB | - | datasets 8 of 8 · default 2 of 5, lowered 0, pressed 0 s | sampled | PostgreSQL autovacuums 3, PostgreSQL autoanalyzes 3 | 2.71 ms/sync | - |


