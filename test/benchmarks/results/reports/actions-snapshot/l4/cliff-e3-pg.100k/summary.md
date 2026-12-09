## cliff-e3-pg@100k

E3 on PostgreSQL in fixed open-loop steps: where completions stop following the rate, and whether the tails fell back to the store (a cliff) or the node refused work (overload).

E3, uniform keys over 100000 accounts; warm-up 30 s, measured 40 s. Runner: AMD EPYC 7763 64-Core Processor, 4 cores.

Primed: every run touched each of the 100000 accounts once before its warm-up, untimed (41–42 s), then waited until the nodes were quiet again (4–5 s).

- `head`: build d64fb61ad0

| Step | Rate | Throughput | Kept up | Failed | p50 | p99 | Worst-second p99 | Errors | Node signals (measured phase) |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| s1-50 | 50.0/s | 50.0/s | yes | 0 | 3.2 ms | 10.9 ms | 35.4 ms | - | none |
| s2-100 | 100.0/s | 100.0/s | yes | 0 | 2.8 ms | 9.8 ms | 56.1 ms | - | none |
| s3-200 | 200.0/s | 200.0/s | yes | 0 | 2.7 ms | 14.0 ms | 88.1 ms | - | none |
| s4-300 | 300.0/s | 300.0/s | yes | 0 | 3.7 ms | 35.6 ms | 112.6 ms | - | none |
| s5-400 | 400.0/s | 400.0/s | yes | 0 | 5.7 ms | 52.2 ms | 120.3 ms | - | none |
| s6-500 | 500.0/s | 500.0/s | yes | 0 | 10.4 ms | 105.5 ms | 192.5 ms | - | none |

| Run | Arm | Rate | Throughput | OK | Failed | p50 | p95 | p99 | p999 | Worst-second p99 | Server CPU | Container CPU | Load generator | Busiest | CPU ms/op | Alloc/op | wow.query.busy (bulkhead) | Query bound | Errors |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| s1-50 | head | 50.0/s | 50.0/s | 3000 | 0 | 3.2 ms | 7.2 ms | 10.9 ms | n/a | 35.4 ms | 0.26 cores | kafka 57% · postgres 15% | 0.08 of 1 | kafka 0.57 | 19.45 | 302.5 KB | - | datasets 8 of 8 · default 2 of 5, lowered 0, pressed 0 s | - |
| s2-100 | head | 100.0/s | 100.0/s | 6000 | 0 | 2.8 ms | 6.8 ms | 9.8 ms | n/a | 56.1 ms | 0.46 cores | kafka 57% · postgres 25% | 0.13 of 1 | kafka 0.57 | 12.80 | 283.7 KB | - | datasets 8 of 8 · default 2 of 5, lowered 0, pressed 0 s | - |
| s3-200 | head | 200.0/s | 200.0/s | 12000 | 0 | 2.7 ms | 7.5 ms | 14.0 ms | n/a | 88.1 ms | 0.74 cores | kafka 64% · postgres 46% | 0.18 of 1 | server 0.74 | 9.18 | 263.3 KB | - | datasets 8 of 8 · default 2 of 5, lowered 0, pressed 0 s | - |
| s4-300 | head | 300.0/s | 300.0/s | 18000 | 0 | 3.7 ms | 18.9 ms | 35.6 ms | n/a | 112.6 ms | 1.09 cores | kafka 56% · postgres 66% | 0.22 of 1 | server 1.09 | 7.70 | 254.4 KB | - | datasets 8 of 8 · default 2 of 5, lowered 0, pressed 0 s | - |
| s5-400 | head | 400.0/s | 400.0/s | 24000 | 0 | 5.7 ms | 20.1 ms | 52.2 ms | n/a | 120.3 ms | 1.16 cores | kafka 59% · postgres 80% | 0.26 of 1 | server 1.16 | 6.38 | 249.8 KB | - | datasets 8 of 8 · default 2 of 5, lowered 0, pressed 0 s | - |
| s6-500 | head | 500.0/s | 500.0/s | 30000 | 0 | 10.4 ms | 50.4 ms | 105.5 ms | n/a | 192.5 ms | 1.30 cores | kafka 52% · postgres 83% | 0.29 of 1 | server 1.30 | 5.29 | 247.5 KB | - | datasets 8 of 8 · default 2 of 5, lowered 0, pressed 0 s | - |

Anomalies:

| Suite | Run | Context | Anomaly | Detail |
| --- | --- | --- | --- | --- |
| cliff-e3-pg@100k | s4-300 | steady | **unstable** | second half against first, beyond the default limits: p50 -49.8% (±25.0%) |
| cliff-e3-pg@100k | s5-400 | steady | **unstable** | second half against first, beyond the default limits: p50 -38.1% (±25.0%) |
| cliff-e3-pg@100k | s6-500 | steady | **unstable** | second half against first, beyond the default limits: p50 -59.9% (±25.0%) |
| cliff-e3-pg@100k | s6-500 | steady | **p99 > 10× p50** | p50 10.4 ms, p99 105.5 ms |

