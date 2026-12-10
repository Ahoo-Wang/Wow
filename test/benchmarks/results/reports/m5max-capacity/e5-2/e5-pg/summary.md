## e5-pg@100k

E5 cluster of three nodes on PostgreSQL, as e5-mongo.

Mode: clean.

scenarios below, uniform keys over 100000 accounts; warm-up 30 s, measured 40 s. Runner: unknown, ? cores.

Primed: every run touched each of the 100000 accounts once before its warm-up, untimed (6–7 s), then waited until the nodes were quiet again (5–5 s).

- `head`: build 87533e27d1

Three nodes, requests round-robin, 90 s measured; in the hand-over runs node 2 is stopped 25 s into the measured phase and restarted 20 s later.

| Run | Rate | Throughput | Failed | p50 | p99 | Worst-second p99 | Seconds below half the rate | Lowest second | Errors | Node signals (all nodes, measured phase) |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| e1-steady | 150.0/s | 150.0/s | 0 | 4.4 ms | 7.4 ms | 40.7 ms | 0 | 150/s | - | none |
| e1-handover | 150.0/s | 150.0/s | 0 | 5.1 ms | 9.3 ms | 148.5 ms | 0 | 150/s | - | forwardFailed local=5 · routeLookedUp none=4,none-read=5,owner-read=4 · stateRebuilt ungated-ran=10 · tailRead start=9,gap=2 |
| e3-steady | 50.0/s | 50.0/s | 0 | 11.9 ms | 20.6 ms | 56.4 ms | 0 | 50/s | - | none |
| e3-handover | 50.0/s | 50.0/s | 0 | 12.0 ms | 21.2 ms | 909.2 ms | 0 | 50/s | - | forwardFailed local=5 · routeLookedUp none=20,none-read=12,owner=1,owner-read=3 · stateRebuilt ungated-ran=23 · tailRead gap=6,start=21,idle=1 |

| Run | Arm | Rate | Throughput | OK | Failed | p50 | p95 | p99 | p999 | Worst-second p99 | Server CPU | Container CPU | Load generator | Busiest | CPU ms/op | Alloc/op | wow.query.busy (bulkhead) | Query bound | Published stream | Store maintenance | Store latency | Errors |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| e1-steady | head | 150.0/s | 150.0/s | 13500 | 0 | 4.4 ms | 6.3 ms | 7.4 ms | n/a | 40.7 ms | 0.45 cores | kafka 28% · postgres 15% | 0.08 of 18 | server 0.45 | 5.82 | 176.7 KB | - | datasets 8 of 8 · default 2 of 5, lowered 0, pressed 0 s | sampled | PostgreSQL autovacuums 8, PostgreSQL autoanalyzes 10 | 1.27 ms/sync | - |
| e1-handover | head | 150.0/s | 150.0/s | 13500 | 0 | 5.1 ms | 7.6 ms | 9.3 ms | n/a | 148.5 ms | - | kafka 27% · postgres 15% | 0.08 of 18 | - | - | - | - | datasets 8 of 8 · default 2 of 5, lowered 0, pressed 0 s | sampled | PostgreSQL autovacuums 8, PostgreSQL autoanalyzes 10 | 1.24 ms/sync | - |
| e3-steady | head | 50.0/s | 50.0/s | 4500 | 0 | 11.9 ms | 18.2 ms | 20.6 ms | n/a | 56.4 ms | 0.50 cores | kafka 26% · postgres 15% | 0.05 of 18 | server 0.50 | 18.19 | 595.8 KB | - | datasets 8 of 8 · default 2 of 5, lowered 0, pressed 0 s | sampled | PostgreSQL autovacuums 8, PostgreSQL autoanalyzes 10 | 1.29 ms/sync | - |
| e3-handover | head | 50.0/s | 50.0/s | 4500 | 0 | 12.0 ms | 17.9 ms | 21.2 ms | n/a | 909.2 ms | - | kafka 26% · postgres 14% | 0.05 of 18 | - | - | - | - | datasets 8 of 8 · default 2 of 5, lowered 0, pressed 0 s | sampled | PostgreSQL autovacuums 8, PostgreSQL autoanalyzes 10 | 1.16 ms/sync | - |

Anomalies:

| Suite | Run | Context | Anomaly | Detail |
| --- | --- | --- | --- | --- |
| e5-pg@100k | e1-handover | hand-over | **tail read the store** | gap=2 |
| e5-pg@100k | e3-handover | hand-over | **tail read the store** | gap=6 |

