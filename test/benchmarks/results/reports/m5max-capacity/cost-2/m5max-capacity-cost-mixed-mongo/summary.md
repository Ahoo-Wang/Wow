## m5max-capacity-cost-mixed-mongo@100k

The mix (E1:50,E4-state:40,E4-list:10) at 10% and 30% of E1's sustainable rate on the M5 Max, mongo.

Mode: clean.

mixed (E1:50,E4-state:40,E4-list:10), uniform keys over 100000 accounts; warm-up 30 s, measured 40 s. Runner: unknown, ? cores.

Primed: every run touched each of the 100000 accounts once before its warm-up, untimed (6–6 s), then waited until the nodes were quiet again (4–5 s).

- `head`: build ae85af0c93

| Run | Arm | Rate | Throughput | OK | Failed | p50 | p95 | p99 | p999 | Worst-second p99 | Server CPU | Container CPU | Load generator | Busiest | CPU ms/op | Alloc/op | wow.query.busy (bulkhead) | Query bound | Published stream | Store maintenance | Store latency | Errors |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| d1-head-mixed-2770 | head | 2770.0/s | 2770.0/s | 110800 | 0 | 0.9 ms | 4.7 ms | 6.7 ms | n/a | 96.3 ms | 0.97 cores | kafka 28% · mongo 69% | 0.32 of 18 | server 0.97 | 0.70 | 114.1 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 0 s | sampled | - | 0.57 ms/sync, 1.54 ms/write | - |
| d2-head-mixed-8320 | head | 8320.0/s | 8320.0/s | 332800 | 0 | 1.8 ms | 7.5 ms | 74.2 ms | n/a | 256.0 ms | 2.21 cores | kafka 36% · mongo 144% | 1.78 of 18 | server 2.21 | 0.48 | 96.5 KB | - | datasets 8 of 8 · default 26 of 50, lowered 0, pressed 0 s | sampled | - | 0.85 ms/sync, 1.96 ms/write | - |

Each scenario of the mix (the writes under the reads):

| Run | Arm | E1 p50 | E1 p99 | E1 failed | E4-list p50 | E4-list p99 | E4-list failed | E4-state p50 | E4-state p99 | E4-state failed |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| d1-head-mixed-2770 | head | 2.2 ms | 8.1 ms | 0 | 0.4 ms | 1.0 ms | 0 | 0.3 ms | 0.9 ms | 0 |
| d2-head-mixed-8320 | head | 3.8 ms | 167.9 ms | 0 | 0.6 ms | 2.3 ms | 0 | 0.5 ms | 2.1 ms | 0 |

Anomalies:

| Suite | Run | Context | Anomaly | Detail |
| --- | --- | --- | --- | --- |
| m5max-capacity-cost-mixed-mongo@100k | d2-head-mixed-8320 | steady | **p99 > 10× p50** | p50 1.8 ms, p99 74.2 ms |

