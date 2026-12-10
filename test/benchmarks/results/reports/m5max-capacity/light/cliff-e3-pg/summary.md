## cliff-e3-pg@100k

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

