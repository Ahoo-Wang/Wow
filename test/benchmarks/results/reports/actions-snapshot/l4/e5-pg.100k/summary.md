## e5-pg@100k

E5 cluster of three nodes on PostgreSQL, as e5-mongo.

scenarios below, uniform keys over 100000 accounts; warm-up 30 s, measured 40 s. Runner: AMD EPYC 9V74 80-Core Processor, 4 cores.

Primed: every run touched each of the 100000 accounts once before its warm-up, untimed (82–84 s), then waited until the nodes were quiet again (3–4 s).

- `head`: build 385f3accbf

Three nodes, requests round-robin, 90 s measured; in the hand-over runs node 2 is stopped 25 s into the measured phase and restarted 20 s later.

| Run | Rate | Throughput | Failed | p50 | p99 | Worst-second p99 | Seconds below half the rate | Lowest second | Errors | Node signals (all nodes, measured phase) |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| e1-steady | 150.0/s | 150.0/s | 0 | 3.1 ms | 156.7 ms | 305.2 ms | 0 | 150/s | - | none |
| e1-handover | 150.0/s | 150.0/s | 0 | 5.8 ms | 489.5 ms | 2113.5 ms | 0 | 150/s | - | forwardFailed local=20 · routeLookedUp none=11,none-read=5,owner=3,owner-read=5 · stateRebuilt ungated-ran=26 · tailRead start=19 |
| e3-steady | 50.0/s | 50.0/s | 0 | 7.2 ms | 311.3 ms | 649.8 ms | 0 | 50/s | - | none |
| e3-handover | 50.0/s | 50.0/s | 0 | 17.0 ms | 745.5 ms | 1839.9 ms | 0 | 50/s | - | forwardFailed local=16 · routeLookedUp none-read=14,owner-read=6,none=8,failed=1,failed-read=1 · stateRebuilt ungated-ran=44 · tailRead start=23 |

| Run | Arm | Rate | Throughput | OK | Failed | p50 | p95 | p99 | p999 | Worst-second p99 | Server CPU | Container CPU | Load generator | Busiest | CPU ms/op | Alloc/op | wow.query.busy (bulkhead) | Query bound | Errors |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| e1-steady | head | 150.0/s | 150.0/s | 13500 | 0 | 3.1 ms | 73.7 ms | 156.7 ms | n/a | 305.2 ms | 0.44 cores | kafka 48% · postgres 13% | 0.12 of 1 | kafka 0.48 | 6.98 | 159.8 KB | - | datasets 8 of 8 · default 2 of 5, lowered 0, pressed 16 s | - |
| e1-handover | head | 150.0/s | 150.0/s | 13500 | 0 | 5.8 ms | 149.5 ms | 489.5 ms | n/a | 2113.5 ms | - | kafka 47% · postgres 17% | 0.15 of 1 | - | - | - | - | datasets 8 of 8 · default 2 of 5, lowered 0, pressed 19 s | - |
| e3-steady | head | 50.0/s | 50.0/s | 4500 | 0 | 7.2 ms | 146.4 ms | 311.3 ms | n/a | 649.8 ms | 0.53 cores | kafka 47% · postgres 13% | 0.08 of 1 | server 0.53 | 22.50 | 509.2 KB | - | datasets 8 of 8 · default 2 of 5, lowered 0, pressed 14 s | - |
| e3-handover | head | 50.0/s | 50.0/s | 4500 | 0 | 17.0 ms | 346.1 ms | 745.5 ms | n/a | 1839.9 ms | - | kafka 47% · postgres 15% | 0.08 of 1 | - | - | - | - | datasets 8 of 8 · default 2 of 5, lowered 0, pressed 25 s | - |

Anomalies:

| Suite | Run | Context | Anomaly | Detail |
| --- | --- | --- | --- | --- |
| e5-pg@100k | e1-steady | steady | **p99 > 10× p50** | p50 3.1 ms, p99 156.7 ms |
| e5-pg@100k | e1-handover | hand-over | **unstable** | second half against first, beyond the default limits: p50 +63.2% (±25.0%) |
| e5-pg@100k | e1-handover | hand-over | **p99 > 10× p50** | p50 5.8 ms, p99 489.5 ms |
| e5-pg@100k | e3-steady | steady | **unstable** | second half against first, beyond the default limits: p50 -43.6% (±25.0%) |
| e5-pg@100k | e3-steady | steady | **p99 > 10× p50** | p50 7.2 ms, p99 311.3 ms |
| e5-pg@100k | e3-handover | hand-over | **unstable** | second half against first, beyond the default limits: p50 +79.6% (±25.0%) |
| e5-pg@100k | e3-handover | hand-over | **p99 > 10× p50** | p50 17.0 ms, p99 745.5 ms |

