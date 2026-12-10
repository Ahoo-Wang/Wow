## m5max-capacity-cost-pg-e2-trial@100k

A trial: E2 at stated rates on PostgreSQL, which no suite of bench.mjs runs.

Mode: clean.

scenarios below, uniform keys over 100000 accounts; warm-up 30 s, measured 40 s. Runner: unknown, ? cores.

Primed: every run touched each of the 100000 accounts once before its warm-up, untimed (4–5 s), then waited until the nodes were quiet again (5–5 s).

- `head`: build ae85af0c93

| Run | Arm | Rate | Throughput | OK | Failed | p50 | p95 | p99 | p999 | Worst-second p99 | Server CPU | Container CPU | Load generator | Busiest | CPU ms/op | Alloc/op | wow.query.busy (bulkhead) | Query bound | Published stream | Store maintenance | Store latency | Errors |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| d1-head-e2-2010 | head | 2010.0/s | 2010.0/s | 80400 | 0 | 2.6 ms | 12.8 ms | 93.2 ms | n/a | 119.3 ms | 1.38 cores | kafka 34% · postgres 54% | 0.45 of 18 | server 1.38 | 1.12 | 155.7 KB | - | datasets 8 of 8 · default 2 of 5, lowered 0, pressed 1 s | sampled | PostgreSQL autovacuums 5, PostgreSQL autoanalyzes 6 | 0.73 ms/sync | - |
| d2-head-e2-6040 | head | 6040.0/s | 6040.0/s | 241600 | 0 | 6.8 ms | 66.6 ms | 117.2 ms | n/a | 143.4 ms | 3.47 cores | kafka 39% · postgres 104% | 2.06 of 18 | server 3.47 | 0.81 | 139.7 KB | - | datasets 8 of 8 · default 2 of 5, lowered 0, pressed 4 s | sampled | PostgreSQL autovacuums 5, PostgreSQL autoanalyzes 6 | 1.23 ms/sync | - |

Anomalies:

| Suite | Run | Context | Anomaly | Detail |
| --- | --- | --- | --- | --- |
| m5max-capacity-cost-pg-e2-trial@100k | d1-head-e2-2010 | steady | **unstable** | second half against first, beyond the default limits: p50 +147.4% (±25.0%) |
| m5max-capacity-cost-pg-e2-trial@100k | d1-head-e2-2010 | steady | **p99 > 10× p50** | p50 2.6 ms, p99 93.2 ms |
| m5max-capacity-cost-pg-e2-trial@100k | d2-head-e2-6040 | steady | **unstable** | second half against first, beyond the default limits: p50 -32.1% (±25.0%), p99 -89.5% (±50.0%) |
| m5max-capacity-cost-pg-e2-trial@100k | d2-head-e2-6040 | steady | **p99 > 10× p50** | p50 6.8 ms, p99 117.2 ms |

