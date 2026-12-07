## cliff-e3-mongo@100k

E3 on MongoDB in fixed open-loop steps, as cliff-e3-pg.

E3, uniform keys over 100000 accounts; warm-up 30 s, measured 40 s. Runner: AMD EPYC 7763 64-Core Processor, 4 cores.

Primed: every run touched each of the 100000 accounts once before its warm-up, untimed (51–54 s), then waited until the nodes were quiet again (4–4 s).

- `head`: build 385f3accbf

| Step | Rate | Throughput | Kept up | Failed | p50 | p99 | Worst-second p99 | Errors | Node signals (measured phase) |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| s1-50 | 50.0/s | 50.0/s | yes | 0 | 6.0 ms | 21.5 ms | 105.5 ms | - | none |
| s2-100 | 100.0/s | 100.0/s | yes | 0 | 5.6 ms | 37.4 ms | 131.1 ms | - | none |
| s3-200 | 200.0/s | 200.0/s | yes | 0 | 8.8 ms | 57.1 ms | 136.2 ms | - | none |
| s4-300 | 300.0/s | 300.0/s | yes | 0 | 15.2 ms | 107.0 ms | 166.9 ms | - | none |
| s5-400 | 400.0/s | 400.0/s | yes | 0 | 27.1 ms | 294.9 ms | 553.0 ms | - | stateRebuilt ungated-ran=1 |
| s6-500 | 500.0/s | 500.0/s | yes | 0 | 57.6 ms | 1744.9 ms | 2277.4 ms | - | stateRebuilt ungated-ran=164 |

| Run | Arm | Rate | Throughput | OK | Failed | p50 | p95 | p99 | p999 | Worst-second p99 | Server CPU | Container CPU | Load generator | Busiest | CPU ms/op | Alloc/op | wow.query.busy (bulkhead) | Query bound | Errors |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| s1-50 | head | 50.0/s | 50.0/s | 3000 | 0 | 6.0 ms | 14.5 ms | 21.5 ms | n/a | 105.5 ms | 0.29 cores | kafka 53% · mongo 71% | 0.10 of 1 | mongo 0.71 | 30.70 | 480.7 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 0 s | - |
| s2-100 | head | 100.0/s | 100.0/s | 6000 | 0 | 5.6 ms | 20.1 ms | 37.4 ms | n/a | 131.1 ms | 0.48 cores | kafka 56% · mongo 92% | 0.15 of 1 | mongo 0.92 | 19.58 | 425.7 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 0 s | - |
| s3-200 | head | 200.0/s | 200.0/s | 12000 | 0 | 8.8 ms | 35.3 ms | 57.1 ms | n/a | 136.2 ms | 0.71 cores | kafka 57% · mongo 122% | 0.23 of 1 | mongo 1.22 | 12.47 | 360.5 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 0 s | - |
| s4-300 | head | 300.0/s | 300.0/s | 18000 | 0 | 15.2 ms | 64.8 ms | 107.0 ms | n/a | 166.9 ms | 0.78 cores | kafka 56% · mongo 136% | 0.26 of 1 | mongo 1.36 | 8.98 | 306.9 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 0 s | - |
| s5-400 | head | 400.0/s | 400.0/s | 24000 | 0 | 27.1 ms | 163.8 ms | 294.9 ms | n/a | 553.0 ms | 0.91 cores | kafka 51% · mongo 138% | 0.29 of 1 | mongo 1.38 | 6.99 | 265.6 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 1 s | - |
| s6-500 | head | 500.0/s | 500.0/s | 30000 | 0 | 57.6 ms | 1351.7 ms | 1744.9 ms | n/a | 2277.4 ms | 0.97 cores | kafka 53% · mongo 143% | 0.34 of 1 | mongo 1.43 | 5.87 | 242.8 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 13 s | - |

Anomalies:

| Suite | Run | Context | Anomaly | Detail |
| --- | --- | --- | --- | --- |
| cliff-e3-mongo@100k | s3-200 | steady | **unstable** | second half against first, beyond the default limits: p50 -45.3% (±25.0%) |
| cliff-e3-mongo@100k | s5-400 | steady | **unstable** | second half against first, beyond the default limits: p50 -54.2% (±25.0%) |
| cliff-e3-mongo@100k | s5-400 | steady | **p99 > 10× p50** | p50 27.1 ms, p99 294.9 ms |
| cliff-e3-mongo@100k | s6-500 | steady | **unstable** | second half against first, beyond the default limits: p50 -78.2% (±25.0%) |
| cliff-e3-mongo@100k | s6-500 | steady | **p99 > 10× p50** | p50 57.6 ms, p99 1744.9 ms |

