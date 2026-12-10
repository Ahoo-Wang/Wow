## m5max-capacity-cost-mixed-pg@100k

The mix (E1:50,E4-state:40,E4-list:10) at 10% and 30% of E1's sustainable rate on the M5 Max, postgres.

Mode: clean.

mixed (E1:50,E4-state:40,E4-list:10), uniform keys over 100000 accounts; warm-up 30 s, measured 40 s. Runner: unknown, ? cores.

Primed: every run touched each of the 100000 accounts once before its warm-up, untimed (4–5 s), then waited until the nodes were quiet again (4–5 s).

- `head`: build ae85af0c93 with changes

| Run | Arm | Rate | Throughput | OK | Failed | p50 | p95 | p99 | p999 | Worst-second p99 | Server CPU | Container CPU | Load generator | Busiest | CPU ms/op | Alloc/op | wow.query.busy (bulkhead) | Query bound | Published stream | Store maintenance | Store latency | Errors |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| d1-head-mixed-4020 | head | 4020.0/s | 4020.0/s | 160800 | 0 | 0.9 ms | 4.9 ms | 17.3 ms | n/a | 111.1 ms | 1.43 cores | kafka 32% · postgres 61% | 0.60 of 18 | server 1.43 | 0.59 | 82.0 KB | - | datasets 8 of 8 · default 5 of 5, lowered 0, pressed 0 s | sampled | PostgreSQL autovacuums 5, PostgreSQL autoanalyzes 6 | 0.61 ms/sync | - |
| d2-head-mixed-12070 | head | 12070.0/s | 12068.8/s | 482751 | 49 | 2.2 ms | 8.1 ms | 55.8 ms | n/a | 113.7 ms | 3.58 cores | kafka 41% · postgres 128% | 2.74 of 18 | server 3.58 | 0.44 | 73.9 KB | 49 | datasets 8 of 8 · default 5 of 5, lowered 0, pressed 2 s | sampled | PostgreSQL autovacuums 5, PostgreSQL autoanalyzes 6 | 0.99 ms/sync | - |

Each scenario of the mix (the writes under the reads):

| Run | Arm | E1 p50 | E1 p99 | E1 failed | E4-list p50 | E4-list p99 | E4-list failed | E4-state p50 | E4-state p99 | E4-state failed |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| d1-head-mixed-4020 | head | 1.6 ms | 61.7 ms | 0 | 0.6 ms | 1.4 ms | 0 | 0.3 ms | 0.8 ms | 0 |
| d2-head-mixed-12070 | head | 3.6 ms | 87.0 ms | 0 | 1.2 ms | 3.5 ms | 49 | 0.7 ms | 2.8 ms | 0 |

Anomalies:

| Suite | Run | Context | Anomaly | Detail |
| --- | --- | --- | --- | --- |
| m5max-capacity-cost-mixed-pg@100k | d2-head-mixed-12070 | steady | **p99 > 10× p50** | p50 2.2 ms, p99 55.8 ms |

