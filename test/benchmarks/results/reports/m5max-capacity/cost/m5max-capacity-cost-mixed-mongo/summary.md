## m5max-capacity-cost-mixed-mongo@100k

The mix (E1:50,E4-state:40,E4-list:10) at 10% and 30% of E1's sustainable rate on the M5 Max, mongo.

Mode: clean.

mixed (E1:50,E4-state:40,E4-list:10), uniform keys over 100000 accounts; warm-up 30 s, measured 40 s. Runner: unknown, ? cores.

Primed: every run touched each of the 100000 accounts once before its warm-up, untimed (6–6 s), then waited until the nodes were quiet again (5–5 s).

- `head`: build ae85af0c93

| Run | Arm | Rate | Throughput | OK | Failed | p50 | p95 | p99 | p999 | Worst-second p99 | Server CPU | Container CPU | Load generator | Busiest | CPU ms/op | Alloc/op | wow.query.busy (bulkhead) | Query bound | Published stream | Store maintenance | Store latency | Errors |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| d1-head-mixed-2770 | head | 2770.0/s | 2770.0/s | 110800 | 0 | 0.9 ms | 6.1 ms | 45.6 ms | n/a | 96.3 ms | 0.93 cores | kafka 28% · mongo 66% | 0.38 of 18 | server 0.93 | 0.67 | 111.9 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 0 s | sampled | - | 0.74 ms/sync, 1.74 ms/write | - |
| d2-head-mixed-8320 | head | 8320.0/s | 8320.0/s | 332800 | 0 | 1.9 ms | 12.8 ms | 95.2 ms | n/a | 239.6 ms | 2.08 cores | kafka 35% · mongo 133% | 1.68 of 18 | server 2.08 | 0.45 | 95.4 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 0 s | sampled | - | 1.15 ms/sync, 2.44 ms/write | - |

Each scenario of the mix (the writes under the reads):

| Run | Arm | E1 p50 | E1 p99 | E1 failed | E4-list p50 | E4-list p99 | E4-list failed | E4-state p50 | E4-state p99 | E4-state failed |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| d1-head-mixed-2770 | head | 2.8 ms | 77.3 ms | 0 | 0.4 ms | 1.1 ms | 0 | 0.3 ms | 1.0 ms | 0 |
| d2-head-mixed-8320 | head | 4.8 ms | 107.0 ms | 0 | 0.6 ms | 2.2 ms | 0 | 0.4 ms | 2.1 ms | 0 |

Anomalies:

| Suite | Run | Context | Anomaly | Detail |
| --- | --- | --- | --- | --- |
| m5max-capacity-cost-mixed-mongo@100k | d1-head-mixed-2770 | steady | **unstable** | second half against first, beyond the default limits: p50 +27.3% (±25.0%) |
| m5max-capacity-cost-mixed-mongo@100k | d2-head-mixed-8320 | steady | **unstable** | second half against first, beyond the default limits: p99 -87.8% (±50.0%) |
| m5max-capacity-cost-mixed-mongo@100k | d2-head-mixed-8320 | steady | **p99 > 10× p50** | p50 1.9 ms, p99 95.2 ms |

