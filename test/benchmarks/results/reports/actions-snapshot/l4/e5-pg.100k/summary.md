## e5-pg@100k

E5 cluster of three nodes on PostgreSQL, as e5-mongo.

scenarios below, uniform keys over 100000 accounts; warm-up 30 s, measured 40 s. Runner: AMD EPYC 7763 64-Core Processor, 4 cores.

Primed: every run touched each of the 100000 accounts once before its warm-up, untimed (117–124 s), then waited until the nodes were quiet again (4–4 s).

- `head`: build d64fb61ad0

Three nodes, requests round-robin, 90 s measured; in the hand-over runs node 2 is stopped 25 s into the measured phase and restarted 20 s later.

| Run | Rate | Throughput | Failed | p50 | p99 | Worst-second p99 | Seconds below half the rate | Lowest second | Errors | Node signals (all nodes, measured phase) |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| e1-steady | 150.0/s | 150.0/s | 0 | 2.9 ms | 13.9 ms | 59.4 ms | 0 | 150/s | - | none |
| e1-handover | 150.0/s | 150.0/s | 0 | 4.9 ms | 901.1 ms | 2965.5 ms | 0 | 150/s | - | forwardFailed local=8 · routeLookedUp none=40,none-read=32,owner-read=4,failed=31,failed-read=1 · stateRebuilt ungated-ran=89 · tailRead start=36 |
| e3-steady | 50.0/s | 50.0/s | 0 | 7.3 ms | 28.7 ms | 62.5 ms | 0 | 50/s | - | none |
| e3-handover | 50.0/s | 50.0/s | 0 | 10.8 ms | 1003.5 ms | 2918.9 ms | 0 | 50/s | - | forwardFailed local=5 · routeLookedUp none=14,none-read=15,owner-read=5,owner=1,failed-read=1 · stateRebuilt ungated-ran=48 · tailRead start=22 |

| Run | Arm | Rate | Throughput | OK | Failed | p50 | p95 | p99 | p999 | Worst-second p99 | Server CPU | Container CPU | Load generator | Busiest | CPU ms/op | Alloc/op | wow.query.busy (bulkhead) | Query bound | Errors |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| e1-steady | head | 150.0/s | 150.0/s | 13500 | 0 | 2.9 ms | 8.9 ms | 13.9 ms | n/a | 59.4 ms | 0.68 cores | kafka 57% · postgres 15% | 0.15 of 1 | server 0.68 | 9.33 | 162.1 KB | - | datasets 8 of 8 · default 2 of 5, lowered 0, pressed 0 s | - |
| e1-handover | head | 150.0/s | 150.0/s | 13500 | 0 | 4.9 ms | 26.4 ms | 901.1 ms | n/a | 2965.5 ms | - | kafka 55% · postgres 18% | 0.19 of 1 | - | - | - | - | datasets 8 of 8 · default 2 of 5, lowered 0, pressed 1 s | - |
| e3-steady | head | 50.0/s | 50.0/s | 4500 | 0 | 7.3 ms | 19.5 ms | 28.7 ms | n/a | 62.5 ms | 0.85 cores | kafka 53% · postgres 16% | 0.09 of 1 | server 0.85 | 30.89 | 521.7 KB | - | datasets 8 of 8 · default 2 of 5, lowered 0, pressed 0 s | - |
| e3-handover | head | 50.0/s | 50.0/s | 4500 | 0 | 10.8 ms | 42.5 ms | 1003.5 ms | n/a | 2918.9 ms | - | kafka 55% · postgres 19% | 0.10 of 1 | - | - | - | - | datasets 8 of 8 · default 2 of 5, lowered 0, pressed 0 s | - |

Anomalies:

| Suite | Run | Context | Anomaly | Detail |
| --- | --- | --- | --- | --- |
| e5-pg@100k | e1-handover | hand-over | **unstable** | second half against first, beyond the default limits: p50 +57.0% (±25.0%) |
| e5-pg@100k | e1-handover | hand-over | **p99 > 10× p50** | p50 4.9 ms, p99 901.1 ms |
| e5-pg@100k | e3-steady | steady | **unstable** | second half against first, beyond the default limits: p50 -26.7% (±25.0%) |
| e5-pg@100k | e3-handover | hand-over | **unstable** | second half against first, beyond the default limits: p50 +25.3% (±25.0%) |
| e5-pg@100k | e3-handover | hand-over | **p99 > 10× p50** | p50 10.8 ms, p99 1003.5 ms |

