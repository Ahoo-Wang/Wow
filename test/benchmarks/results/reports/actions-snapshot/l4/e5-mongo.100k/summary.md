## e5-mongo@100k

E5 cluster of three nodes on MongoDB, requests round-robin: E1 and E3 steady, then with one node stopped and restarted mid-measurement (its partitions handed over and back).

scenarios below, uniform keys over 100000 accounts; warm-up 30 s, measured 40 s. Runner: INTEL(R) XEON(R) PLATINUM 8573C, 4 cores.

Primed: every run touched each of the 100000 accounts once before its warm-up, untimed (99–103 s), then waited until the nodes were quiet again (4–6 s).

- `head`: build 385f3accbf

Three nodes, requests round-robin, 90 s measured; in the hand-over runs node 2 is stopped 25 s into the measured phase and restarted 20 s later.

| Run | Rate | Throughput | Failed | p50 | p99 | Worst-second p99 | Seconds below half the rate | Lowest second | Errors | Node signals (all nodes, measured phase) |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| e1-steady | 150.0/s | 150.0/s | 0 | 3.5 ms | 21.1 ms | 79.4 ms | 0 | 150/s | - | none |
| e1-handover | 150.0/s | 150.0/s | 0 | 5.5 ms | 1040.4 ms | 3571.7 ms | 0 | 150/s | - | forwardFailed local=16 · routeLookedUp none=27,none-read=21,owner-read=5,owner=1,failed=18,failed-read=1 · stateRebuilt ungated-ran=60 · tailRead gap=12,start=26,idle=1,scheduled=1 |
| e3-steady | 50.0/s | 50.0/s | 0 | 7.6 ms | 35.8 ms | 171.4 ms | 0 | 50/s | - | none |
| e3-handover | 50.0/s | 50.0/s | 0 | 11.8 ms | 720.9 ms | 2831.9 ms | 0 | 50/s | - | forwardFailed local=9 · routeLookedUp none=6,none-read=11,owner-read=6,failed=4,failed-read=1 · stateRebuilt ungated-ran=28 · tailRead gap=15,start=20,idle=1 |

| Run | Arm | Rate | Throughput | OK | Failed | p50 | p95 | p99 | p999 | Worst-second p99 | Server CPU | Container CPU | Load generator | Busiest | CPU ms/op | Alloc/op | wow.query.busy (bulkhead) | Query bound | Errors |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| e1-steady | head | 150.0/s | 150.0/s | 13500 | 0 | 3.5 ms | 12.1 ms | 21.1 ms | n/a | 79.4 ms | 0.62 cores | kafka 47% · mongo 64% | 0.11 of 1 | mongo 0.64 | 11.52 | 229.1 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 0 s | - |
| e1-handover | head | 150.0/s | 150.0/s | 13500 | 0 | 5.5 ms | 31.6 ms | 1040.4 ms | n/a | 3571.7 ms | - | kafka 47% · mongo 70% | 0.14 of 1 | - | - | - | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 3 s | - |
| e3-steady | head | 50.0/s | 50.0/s | 4500 | 0 | 7.6 ms | 22.7 ms | 35.8 ms | n/a | 171.4 ms | 0.69 cores | kafka 45% · mongo 61% | 0.07 of 1 | server 0.69 | 34.94 | 710.9 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 0 s | - |
| e3-handover | head | 50.0/s | 50.0/s | 4500 | 0 | 11.8 ms | 43.8 ms | 720.9 ms | n/a | 2831.9 ms | - | kafka 44% · mongo 67% | 0.08 of 1 | - | - | - | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 1 s | - |

Anomalies:

| Suite | Run | Context | Anomaly | Detail |
| --- | --- | --- | --- | --- |
| e5-mongo@100k | e1-handover | hand-over | **tail read the store** | gap=12 |
| e5-mongo@100k | e1-handover | hand-over | **unstable** | second half against first, beyond the default limits: p50 +40.2% (±25.0%) |
| e5-mongo@100k | e1-handover | hand-over | **p99 > 10× p50** | p50 5.5 ms, p99 1040.4 ms |
| e5-mongo@100k | e3-steady | steady | **unstable** | second half against first, beyond the default limits: p50 -26.9% (±25.0%) |
| e5-mongo@100k | e3-handover | hand-over | **tail read the store** | gap=15 |
| e5-mongo@100k | e3-handover | hand-over | **p99 > 10× p50** | p50 11.8 ms, p99 720.9 ms |

