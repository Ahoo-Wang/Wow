## e5-mongo@100k

E5 cluster of three nodes on MongoDB, requests round-robin: E1 and E3 steady, then with one node stopped and restarted mid-measurement (its partitions handed over and back).

Mode: clean.

scenarios below, uniform keys over 100000 accounts; warm-up 30 s, measured 40 s. Runner: unknown, ? cores.

Primed: every run touched each of the 100000 accounts once before its warm-up, untimed (7–7 s), then waited until the nodes were quiet again (5–5 s).

- `head`: build 87533e27d1

Three nodes, requests round-robin, 90 s measured; in the hand-over runs node 2 is stopped 25 s into the measured phase and restarted 20 s later.

| Run | Rate | Throughput | Failed | p50 | p99 | Worst-second p99 | Seconds below half the rate | Lowest second | Errors | Node signals (all nodes, measured phase) |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| e1-steady | 150.0/s | 150.0/s | 0 | 5.6 ms | 11.3 ms | 30.0 ms | 0 | 150/s | - | none |
| e1-handover | 150.0/s | 150.0/s | 0 | 4.9 ms | 12.4 ms | 93.7 ms | 0 | 150/s | - | forwardFailed local=5 · routeLookedUp none=32,none-read=20,owner-read=4 · stateRebuilt ungated-ran=43 · tailRead gap=3,start=33 |
| e3-steady | 50.0/s | 50.0/s | 0 | 11.8 ms | 20.5 ms | 44.5 ms | 0 | 50/s | - | none |
| e3-handover | 50.0/s | 50.0/s | 0 | 12.0 ms | 24.7 ms | 782.0 ms | 0 | 50/s | - | forwardFailed local=5 · routeLookedUp none=13,none-read=15,owner-read=3 · stateRebuilt ungated-ran=36 · tailRead gap=19,start=19 |

| Run | Arm | Rate | Throughput | OK | Failed | p50 | p95 | p99 | p999 | Worst-second p99 | Server CPU | Container CPU | Load generator | Busiest | CPU ms/op | Alloc/op | wow.query.busy (bulkhead) | Query bound | Published stream | Store maintenance | Store latency | Errors |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| e1-steady | head | 150.0/s | 150.0/s | 13500 | 0 | 5.6 ms | 9.3 ms | 11.3 ms | n/a | 30.0 ms | 0.44 cores | kafka 26% · mongo 34% | 0.08 of 18 | server 0.44 | 6.93 | 250.2 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 0 s | sampled | - | 1.13 ms/sync, 2.70 ms/write | - |
| e1-handover | head | 150.0/s | 150.0/s | 13500 | 0 | 4.9 ms | 8.9 ms | 12.4 ms | n/a | 93.7 ms | - | kafka 26% · mongo 34% | 0.08 of 18 | - | - | - | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 0 s | sampled | - | 1.08 ms/sync, 2.45 ms/write | - |
| e3-steady | head | 50.0/s | 50.0/s | 4500 | 0 | 11.8 ms | 18.2 ms | 20.5 ms | n/a | 44.5 ms | 0.49 cores | kafka 25% · mongo 33% | 0.05 of 18 | server 0.49 | 21.59 | 814.0 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 0 s | sampled | - | 1.17 ms/sync, 2.74 ms/write | - |
| e3-handover | head | 50.0/s | 50.0/s | 4500 | 0 | 12.0 ms | 19.2 ms | 24.7 ms | n/a | 782.0 ms | - | kafka 26% · mongo 34% | 0.05 of 18 | - | - | - | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 0 s | sampled | - | 1.12 ms/sync, 2.67 ms/write | - |

Anomalies:

| Suite | Run | Context | Anomaly | Detail |
| --- | --- | --- | --- | --- |
| e5-mongo@100k | e1-handover | hand-over | **tail read the store** | gap=3 |
| e5-mongo@100k | e3-handover | hand-over | **tail read the store** | gap=19 |

