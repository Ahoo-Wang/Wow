## m5max-capacity-cost-pg@100k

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

