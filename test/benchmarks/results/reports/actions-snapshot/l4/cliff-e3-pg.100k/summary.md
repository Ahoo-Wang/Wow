## cliff-e3-pg@100k

E3 on PostgreSQL in fixed open-loop steps: where completions stop following the rate, and whether the tails fell back to the store (a cliff) or the node refused work (overload).

E3, uniform keys over 100000 accounts; warm-up 30 s, measured 40 s. Runner: AMD EPYC 9V45 96-Core Processor, 4 cores.

Primed: every run touched each of the 100000 accounts once before its warm-up, untimed (21–23 s), then waited until the nodes were quiet again (3–5 s).

- `head`: build 385f3accbf

| Step | Rate | Throughput | Kept up | Failed | p50 | p99 | Worst-second p99 | Errors | Node signals (measured phase) |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| s1-50 | 50.0/s | 50.0/s | yes | 0 | 3.3 ms | 26.2 ms | 73.3 ms | - | none |
| s2-100 | 100.0/s | 100.0/s | yes | 0 | 2.6 ms | 18.8 ms | 81.9 ms | - | none |
| s3-200 | 200.0/s | 200.0/s | yes | 0 | 1.9 ms | 34.8 ms | 87.6 ms | - | none |
| s4-300 | 300.0/s | 300.0/s | yes | 0 | 1.9 ms | 67.1 ms | 223.2 ms | - | none |
| s5-400 | 400.0/s | 400.0/s | yes | 0 | 1.8 ms | 98.3 ms | 354.3 ms | - | none |
| s6-500 | 500.0/s | 500.0/s | yes | 0 | 2.1 ms | 150.5 ms | 423.9 ms | - | none |

| Run | Arm | Rate | Throughput | OK | Failed | p50 | p95 | p99 | p999 | Worst-second p99 | Server CPU | Container CPU | Load generator | Busiest | CPU ms/op | Alloc/op | wow.query.busy (bulkhead) | Query bound | Errors |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| s1-50 | head | 50.0/s | 50.0/s | 3000 | 0 | 3.3 ms | 15.6 ms | 26.2 ms | n/a | 73.3 ms | 0.20 cores | kafka 40% · postgres 10% | 0.07 of 1 | kafka 0.40 | 13.98 | 300.0 KB | - | datasets 8 of 8 · default 2 of 5, lowered 0, pressed 0 s | - |
| s2-100 | head | 100.0/s | 100.0/s | 6000 | 0 | 2.6 ms | 6.4 ms | 18.8 ms | n/a | 81.9 ms | 0.34 cores | kafka 42% · postgres 18% | 0.11 of 1 | kafka 0.42 | 9.45 | 280.1 KB | - | datasets 8 of 8 · default 2 of 5, lowered 0, pressed 0 s | - |
| s3-200 | head | 200.0/s | 200.0/s | 12000 | 0 | 1.9 ms | 5.6 ms | 34.8 ms | n/a | 87.6 ms | 0.52 cores | kafka 45% · postgres 29% | 0.14 of 1 | server 0.52 | 6.33 | 262.3 KB | - | datasets 8 of 8 · default 2 of 5, lowered 0, pressed 0 s | - |
| s4-300 | head | 300.0/s | 300.0/s | 18000 | 0 | 1.9 ms | 34.0 ms | 67.1 ms | n/a | 223.2 ms | 0.64 cores | kafka 46% · postgres 41% | 0.16 of 1 | server 0.64 | 5.02 | 249.4 KB | - | datasets 8 of 8 · default 2 of 5, lowered 0, pressed 0 s | - |
| s5-400 | head | 400.0/s | 400.0/s | 24000 | 0 | 1.8 ms | 11.9 ms | 98.3 ms | n/a | 354.3 ms | 0.82 cores | kafka 47% · postgres 53% | 0.18 of 1 | server 0.82 | 4.54 | 247.5 KB | - | datasets 8 of 8 · default 2 of 5, lowered 0, pressed 0 s | - |
| s6-500 | head | 500.0/s | 500.0/s | 30000 | 0 | 2.1 ms | 44.3 ms | 150.5 ms | n/a | 423.9 ms | 0.89 cores | kafka 44% · postgres 63% | 0.20 of 1 | server 0.89 | 3.93 | 242.6 KB | - | datasets 8 of 8 · default 2 of 5, lowered 0, pressed 0 s | - |

Anomalies:

| Suite | Run | Context | Anomaly | Detail |
| --- | --- | --- | --- | --- |
| cliff-e3-pg@100k | s2-100 | steady | **unstable** | second half against first, beyond the default limits: p50 +27.1% (±25.0%) |
| cliff-e3-pg@100k | s4-300 | steady | **p99 > 10× p50** | p50 1.9 ms, p99 67.1 ms |
| cliff-e3-pg@100k | s5-400 | steady | **p99 > 10× p50** | p50 1.8 ms, p99 98.3 ms |
| cliff-e3-pg@100k | s6-500 | steady | **p99 > 10× p50** | p50 2.1 ms, p99 150.5 ms |

