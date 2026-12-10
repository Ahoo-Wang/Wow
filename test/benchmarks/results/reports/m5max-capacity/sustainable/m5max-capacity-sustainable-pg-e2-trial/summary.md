## m5max-capacity-sustainable-pg-e2-trial@100k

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

