## m5max-capacity-cost-mixed-pg@100k

The mix (E1:50,E4-state:40,E4-list:10) at 10% and 30% of E1's sustainable rate on the M5 Max, postgres.

Mode: clean.

mixed (E1:50,E4-state:40,E4-list:10), uniform keys over 100000 accounts; warm-up 30 s, measured 40 s. Runner: unknown, ? cores.

Primed: every run touched each of the 100000 accounts once before its warm-up, untimed (5–5 s), then waited until the nodes were quiet again (4–5 s).

- `head`: build ae85af0c93

| Run | Arm | Rate | Throughput | OK | Failed | p50 | p95 | p99 | p999 | Worst-second p99 | Server CPU | Container CPU | Load generator | Busiest | CPU ms/op | Alloc/op | wow.query.busy (bulkhead) | Query bound | Published stream | Store maintenance | Store latency | Errors |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| d1-head-mixed-4020 | head | 4020.0/s | 4019.8/s | 160794 | 6 | 1.1 ms | 8.8 ms | 85.0 ms | n/a | 120.8 ms | 1.31 cores | kafka 31% · postgres 52% | 0.57 of 18 | server 1.31 | 0.53 | 80.7 KB | 6 | datasets 8 of 8 · default 5 of 5, lowered 0, pressed 0 s | sampled | PostgreSQL autovacuums 5, PostgreSQL autoanalyzes 6 | 1.02 ms/sync | - |
| d2-head-mixed-12070 | head | 12070.0/s | 12068.3/s | 482732 | 68 | 2.3 ms | 8.4 ms | 62.7 ms | n/a | 113.2 ms | 3.64 cores | kafka 40% · postgres 130% | 2.74 of 18 | server 3.64 | 0.44 | 74.0 KB | 68 | datasets 8 of 8 · default 2–5 of 5, lowered 1, pressed 2 s | sampled | PostgreSQL autovacuums 5, PostgreSQL autoanalyzes 6 | 0.98 ms/sync | - |

Each scenario of the mix (the writes under the reads):

| Run | Arm | E1 p50 | E1 p99 | E1 failed | E4-list p50 | E4-list p99 | E4-list failed | E4-state p50 | E4-state p99 | E4-state failed |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| d1-head-mixed-4020 | head | 3.7 ms | 98.3 ms | 0 | 0.6 ms | 1.6 ms | 6 | 0.3 ms | 1.0 ms | 0 |
| d2-head-mixed-12070 | head | 3.8 ms | 91.6 ms | 0 | 1.2 ms | 3.9 ms | 68 | 0.7 ms | 3.3 ms | 0 |

Anomalies:

| Suite | Run | Context | Anomaly | Detail |
| --- | --- | --- | --- | --- |
| m5max-capacity-cost-mixed-pg@100k | d1-head-mixed-4020 | steady | **unstable** | second half against first, beyond the default limits: p50 -28.7% (±25.0%) |
| m5max-capacity-cost-mixed-pg@100k | d1-head-mixed-4020 | steady | **p99 > 10× p50** | p50 1.1 ms, p99 85.0 ms |
| m5max-capacity-cost-mixed-pg@100k | d2-head-mixed-12070 | steady | **unstable** | second half against first, beyond the default limits: p50 +28.2% (±25.0%), p99 +1276.8% (±50.0%) |
| m5max-capacity-cost-mixed-pg@100k | d2-head-mixed-12070 | steady | **p99 > 10× p50** | p50 2.3 ms, p99 62.7 ms |

