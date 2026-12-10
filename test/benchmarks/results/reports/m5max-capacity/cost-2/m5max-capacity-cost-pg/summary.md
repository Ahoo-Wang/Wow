## m5max-capacity-cost-pg@100k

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

