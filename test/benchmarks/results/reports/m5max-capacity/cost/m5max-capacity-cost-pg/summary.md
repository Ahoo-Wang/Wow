## m5max-capacity-cost-pg@100k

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

