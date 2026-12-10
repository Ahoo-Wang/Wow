# V10 end-to-end benchmark (D224) on GitHub Actions

Head: `bench/m5max-capacity-e5` 87533e27d1d864d68828ea7b26cdddc3a24809e8; V10 baseline: none; harness and load generator from local Apple M5 Max.

Tier: ?; coverage: e5-pg@100k.

Measurement modes: clean: e5-pg@100k. A clean run reads nothing beside its measurement in the warm-up and the measured phase but its edges; a diagnostic one runs the samplers each second. In both, every arm's servers count their overload and fallback signals and their query bounds once a second (bench.signals); measured on and off on one build, they cost nothing beyond noise (node CPU and allocation per operation within 1%). A ratio beyond its threshold in a clean run is repeated with `"mode": "diagnostic"` in bench-run.json on the same refs before its causes are read.

Each suite ran on one runner of its own (a sessions suite of several sweeps, each sweep in fresh sessions on one of its own), so only its ratios compare across suites; absolute numbers are that runner's. Ratios are b/a per pair (head/base): median (min–max, n pairs). Lower is better except throughput.

## Anomalies

Checks: a partition paused (D243), a tail read the store after a gap or an overflow (D249), a published stream asked for and never read, more than 1% errors, a measured second below half the rate, p99 above 10× p50 (when p99 ≥ 50 ms), a head allocating more than 5.0% more bytes per operation than its baseline. Errors, dips and tails are not checked where a run went past what the node keeps up with by design (probes, cliff steps that did not keep up).

| Suite | Run | Context | Anomaly | Detail |
| --- | --- | --- | --- | --- |
| e5-pg@100k | e1-handover | hand-over | **tail read the store** | gap=1 |
| e5-pg@100k | e3-handover | hand-over | **tail read the store** | gap=1 |

## E5 cluster: steady and hand-over

### e5-pg@100k

| Run | Rate | Throughput | Failed | p50 | p99 | Worst-second p99 | Seconds below half the rate | Lowest second | Errors | Node signals (all nodes, measured phase) |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| e1-steady | 150.0/s | 150.0/s | 0 | 4.4 ms | 7.3 ms | 35.8 ms | 0 | 150/s | - | none |
| e1-handover | 150.0/s | 150.0/s | 0 | 5.1 ms | 9.3 ms | 137.2 ms | 0 | 150/s | - | forwardFailed local=4 · routeLookedUp none=11,none-read=8,owner-read=4 · stateRebuilt ungated-ran=17 · tailRead start=17,gap=1,idle=1 |
| e3-steady | 50.0/s | 50.0/s | 0 | 10.2 ms | 16.2 ms | 54.6 ms | 0 | 50/s | - | none |
| e3-handover | 50.0/s | 50.0/s | 0 | 10.2 ms | 17.5 ms | 671.2 ms | 0 | 50/s | - | forwardFailed local=5 · routeLookedUp none=7,none-read=11,owner-read=4 · stateRebuilt ungated-ran=23 · tailRead gap=1,start=15 |

## Runners

| Suite | CPU | Cores | Memory | JDK | CPU layout | JDBC pool |
| --- | --- | --- | --- | --- | --- | --- |
| e5-pg@100k | unknown | ? | ? GB | Eclipse Adoptium 25.0.5+8-LTS | unpinned | head 10 |

## Saturation points (closed loop)

| Suite | Arm | Saturation | Concurrency | Open-loop rate | Share of saturation |
| --- | --- | --- | --- | --- | --- |

---

### e5-pg@100k

E5 cluster of three nodes on PostgreSQL, as e5-mongo.

Mode: clean.

scenarios below, uniform keys over 100000 accounts; warm-up 30 s, measured 40 s. Runner: unknown, ? cores.

Primed: every run touched each of the 100000 accounts once before its warm-up, untimed (7–7 s), then waited until the nodes were quiet again (5–5 s).

- `head`: build 87533e27d1

Three nodes, requests round-robin, 90 s measured; in the hand-over runs node 2 is stopped 25 s into the measured phase and restarted 20 s later.

| Run | Rate | Throughput | Failed | p50 | p99 | Worst-second p99 | Seconds below half the rate | Lowest second | Errors | Node signals (all nodes, measured phase) |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| e1-steady | 150.0/s | 150.0/s | 0 | 4.4 ms | 7.3 ms | 35.8 ms | 0 | 150/s | - | none |
| e1-handover | 150.0/s | 150.0/s | 0 | 5.1 ms | 9.3 ms | 137.2 ms | 0 | 150/s | - | forwardFailed local=4 · routeLookedUp none=11,none-read=8,owner-read=4 · stateRebuilt ungated-ran=17 · tailRead start=17,gap=1,idle=1 |
| e3-steady | 50.0/s | 50.0/s | 0 | 10.2 ms | 16.2 ms | 54.6 ms | 0 | 50/s | - | none |
| e3-handover | 50.0/s | 50.0/s | 0 | 10.2 ms | 17.5 ms | 671.2 ms | 0 | 50/s | - | forwardFailed local=5 · routeLookedUp none=7,none-read=11,owner-read=4 · stateRebuilt ungated-ran=23 · tailRead gap=1,start=15 |

| Run | Arm | Rate | Throughput | OK | Failed | p50 | p95 | p99 | p999 | Worst-second p99 | Server CPU | Container CPU | Load generator | Busiest | CPU ms/op | Alloc/op | wow.query.busy (bulkhead) | Query bound | Published stream | Store maintenance | Store latency | Errors |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| e1-steady | head | 150.0/s | 150.0/s | 13500 | 0 | 4.4 ms | 6.3 ms | 7.3 ms | n/a | 35.8 ms | 0.45 cores | kafka 27% · postgres 15% | 0.08 of 18 | server 0.45 | 5.84 | 177.0 KB | - | datasets 8 of 8 · default 2 of 5, lowered 0, pressed 0 s | sampled | PostgreSQL autovacuums 8, PostgreSQL autoanalyzes 10 | 1.25 ms/sync | - |
| e1-handover | head | 150.0/s | 150.0/s | 13500 | 0 | 5.1 ms | 7.6 ms | 9.3 ms | n/a | 137.2 ms | - | kafka 27% · postgres 15% | 0.08 of 18 | - | - | - | - | datasets 8 of 8 · default 2 of 5, lowered 0, pressed 0 s | sampled | PostgreSQL autovacuums 8, PostgreSQL autoanalyzes 10 | 1.21 ms/sync | - |
| e3-steady | head | 50.0/s | 50.0/s | 4500 | 0 | 10.2 ms | 14.5 ms | 16.2 ms | n/a | 54.6 ms | 0.50 cores | kafka 27% · postgres 15% | 0.05 of 18 | server 0.50 | 18.37 | 597.1 KB | - | datasets 8 of 8 · default 2 of 5, lowered 0, pressed 0 s | sampled | PostgreSQL autovacuums 8, PostgreSQL autoanalyzes 10 | 1.26 ms/sync | - |
| e3-handover | head | 50.0/s | 50.0/s | 4500 | 0 | 10.2 ms | 14.5 ms | 17.5 ms | n/a | 671.2 ms | - | kafka 27% · postgres 14% | 0.05 of 18 | - | - | - | - | datasets 8 of 8 · default 2 of 5, lowered 0, pressed 0 s | sampled | PostgreSQL autovacuums 8, PostgreSQL autoanalyzes 10 | 1.22 ms/sync | - |

Anomalies:

| Suite | Run | Context | Anomaly | Detail |
| --- | --- | --- | --- | --- |
| e5-pg@100k | e1-handover | hand-over | **tail read the store** | gap=1 |
| e5-pg@100k | e3-handover | hand-over | **tail read the store** | gap=1 |


