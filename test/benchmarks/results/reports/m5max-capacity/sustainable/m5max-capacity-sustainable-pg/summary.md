## m5max-capacity-sustainable-pg@100k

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

