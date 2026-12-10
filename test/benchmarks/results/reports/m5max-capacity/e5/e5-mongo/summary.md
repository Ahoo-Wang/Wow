## e5-mongo@100k

E5 cluster of three nodes on MongoDB, requests round-robin: E1 and E3 steady, then with one node stopped and restarted mid-measurement (its partitions handed over and back).

Mode: clean.

scenarios below, uniform keys over 100000 accounts; warm-up 30 s, measured 40 s. Runner: unknown, ? cores.

Primed: every run touched each of the 100000 accounts once before its warm-up, untimed (7–8 s), then waited until the nodes were quiet again (4–7 s).

- `head`: build 87533e27d1

Three nodes, requests round-robin, 90 s measured; in the hand-over runs node 2 is stopped 25 s into the measured phase and restarted 20 s later.

| Run | Rate | Throughput | Failed | p50 | p99 | Worst-second p99 | Seconds below half the rate | Lowest second | Errors | Node signals (all nodes, measured phase) |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| e1-steady | 150.0/s | 150.0/s | 0 | 5.7 ms | 12.5 ms | 44.0 ms | 0 | 150/s | - | none |
| e1-handover | 150.0/s | 150.0/s | 0 | 5.7 ms | 12.7 ms | 144.4 ms | 0 | 150/s | - | forwardFailed local=6 · routeLookedUp none=20,none-read=19,owner-read=2 · stateRebuilt ungated-ran=39 · tailRead gap=11,start=24,idle=1 |
| e3-steady | 50.0/s | 50.0/s | 0 | 14.1 ms | 24.8 ms | 45.0 ms | 0 | 50/s | - | none |
| e3-handover | 50.0/s | 50.0/s | 0 | 14.2 ms | 28.0 ms | 719.1 ms | 0 | 50/s | - | forwardFailed local=4 · routeLookedUp none=12,none-read=11,owner=2,owner-read=4 · stateRebuilt ungated-ran=30 · tailRead gap=17,start=20 |

| Run | Arm | Rate | Throughput | OK | Failed | p50 | p95 | p99 | p999 | Worst-second p99 | Server CPU | Container CPU | Load generator | Busiest | CPU ms/op | Alloc/op | wow.query.busy (bulkhead) | Query bound | Published stream | Store maintenance | Store latency | Errors |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| e1-steady | head | 150.0/s | 150.0/s | 13500 | 0 | 5.7 ms | 9.5 ms | 12.5 ms | n/a | 44.0 ms | 0.44 cores | kafka 25% · mongo 34% | 0.08 of 18 | server 0.44 | 6.92 | 250.1 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 0 s | sampled | - | 1.17 ms/sync, 2.75 ms/write | - |
| e1-handover | head | 150.0/s | 150.0/s | 13500 | 0 | 5.7 ms | 10.1 ms | 12.7 ms | n/a | 144.4 ms | - | kafka 26% · mongo 35% | 0.08 of 18 | - | - | - | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 0 s | sampled | - | 1.08 ms/sync, 2.62 ms/write | - |
| e3-steady | head | 50.0/s | 50.0/s | 4500 | 0 | 14.1 ms | 21.9 ms | 24.8 ms | n/a | 45.0 ms | 0.50 cores | kafka 25% · mongo 34% | 0.05 of 18 | server 0.50 | 21.73 | 808.6 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 0 s | sampled | - | 1.18 ms/sync, 3.00 ms/write | - |
| e3-handover | head | 50.0/s | 50.0/s | 4500 | 0 | 14.2 ms | 23.0 ms | 28.0 ms | n/a | 719.1 ms | - | kafka 26% · mongo 34% | 0.05 of 18 | - | - | - | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 0 s | sampled | - | 1.14 ms/sync, 2.87 ms/write | - |

Anomalies:

| Suite | Run | Context | Anomaly | Detail |
| --- | --- | --- | --- | --- |
| e5-mongo@100k | e1-handover | hand-over | **tail read the store** | gap=11 |
| e5-mongo@100k | e3-handover | hand-over | **tail read the store** | gap=17 |

