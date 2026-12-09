## e5-mongo@100k

E5 cluster of three nodes on MongoDB, requests round-robin: E1 and E3 steady, then with one node stopped and restarted mid-measurement (its partitions handed over and back).

scenarios below, uniform keys over 100000 accounts; warm-up 30 s, measured 40 s. Runner: AMD EPYC 9V74 80-Core Processor, 4 cores.

Primed: every run touched each of the 100000 accounts once before its warm-up, untimed (102–115 s), then waited until the nodes were quiet again (3–4 s).

- `head`: build d64fb61ad0

Three nodes, requests round-robin, 90 s measured; in the hand-over runs node 2 is stopped 25 s into the measured phase and restarted 20 s later.

| Run | Rate | Throughput | Failed | p50 | p99 | Worst-second p99 | Seconds below half the rate | Lowest second | Errors | Node signals (all nodes, measured phase) |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| e1-steady | 150.0/s | 150.0/s | 0 | 3.8 ms | 74.2 ms | 166.9 ms | 0 | 150/s | - | none |
| e1-handover | 150.0/s | 150.0/s | 0 | 6.8 ms | 516.1 ms | 3194.9 ms | 0 | 150/s | - | forwardFailed local=12 · routeLookedUp none=12,none-read=13,owner-read=8,owner=1 · stateRebuilt ungated-ran=35 · tailRead gap=18,start=16,idle=2 |
| e3-steady | 50.0/s | 50.0/s | 0 | 10.2 ms | 228.4 ms | 428.2 ms | 0 | 50/s | - | none |
| e3-handover | 50.0/s | 50.0/s | 0 | 16.0 ms | 1433.6 ms | 4040.3 ms | 0 | 50/s | - | forwardFailed local=13 · routeLookedUp none=17,none-read=20,owner-read=4,owner=1,failed=6,failed-read=1 · stateRebuilt ungated-ran=71 · tailRead gap=8,start=28 |

| Run | Arm | Rate | Throughput | OK | Failed | p50 | p95 | p99 | p999 | Worst-second p99 | Server CPU | Container CPU | Load generator | Busiest | CPU ms/op | Alloc/op | wow.query.busy (bulkhead) | Query bound | Errors |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| e1-steady | head | 150.0/s | 150.0/s | 13500 | 0 | 3.8 ms | 20.6 ms | 74.2 ms | n/a | 166.9 ms | 0.51 cores | kafka 48% · mongo 62% | 0.12 of 1 | mongo 0.62 | 10.70 | 236.1 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 4 s | - |
| e1-handover | head | 150.0/s | 150.0/s | 13500 | 0 | 6.8 ms | 62.2 ms | 516.1 ms | n/a | 3194.9 ms | - | kafka 45% · mongo 68% | 0.15 of 1 | - | - | - | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 6 s | - |
| e3-steady | head | 50.0/s | 50.0/s | 4500 | 0 | 10.2 ms | 101.9 ms | 228.4 ms | n/a | 428.2 ms | 0.70 cores | kafka 46% · mongo 60% | 0.09 of 1 | server 0.70 | 35.14 | 738.2 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 11 s | - |
| e3-handover | head | 50.0/s | 50.0/s | 4500 | 0 | 16.0 ms | 156.7 ms | 1433.6 ms | n/a | 4040.3 ms | - | kafka 45% · mongo 64% | 0.09 of 1 | - | - | - | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 3 s | - |

Anomalies:

| Suite | Run | Context | Anomaly | Detail |
| --- | --- | --- | --- | --- |
| e5-mongo@100k | e1-steady | steady | **p99 > 10× p50** | p50 3.8 ms, p99 74.2 ms |
| e5-mongo@100k | e1-handover | hand-over | **tail read the store** | gap=18 |
| e5-mongo@100k | e1-handover | hand-over | **unstable** | second half against first, beyond the default limits: p50 +93.0% (±25.0%) |
| e5-mongo@100k | e1-handover | hand-over | **p99 > 10× p50** | p50 6.8 ms, p99 516.1 ms |
| e5-mongo@100k | e3-steady | steady | **unstable** | second half against first, beyond the default limits: p50 -46.9% (±25.0%) |
| e5-mongo@100k | e3-steady | steady | **p99 > 10× p50** | p50 10.2 ms, p99 228.4 ms |
| e5-mongo@100k | e3-handover | hand-over | **tail read the store** | gap=8 |
| e5-mongo@100k | e3-handover | hand-over | **p99 > 10× p50** | p50 16.0 ms, p99 1433.6 ms |

