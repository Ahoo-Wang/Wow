## cliff-e3-mongo@100k

E3 on MongoDB in fixed open-loop steps, as cliff-e3-pg.

E3, uniform keys over 100000 accounts; warm-up 30 s, measured 40 s. Runner: AMD EPYC 7763 64-Core Processor, 4 cores.

Primed: every run touched each of the 100000 accounts once before its warm-up, untimed (51–55 s), then waited until the nodes were quiet again (4–4 s).

- `head`: build d64fb61ad0

| Step | Rate | Throughput | Kept up | Failed | p50 | p99 | Worst-second p99 | Errors | Node signals (measured phase) |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| s1-50 | 50.0/s | 50.0/s | yes | 0 | 6.5 ms | 26.5 ms | 83.3 ms | - | none |
| s2-100 | 100.0/s | 100.0/s | yes | 0 | 6.5 ms | 37.6 ms | 100.4 ms | - | none |
| s3-200 | 200.0/s | 200.0/s | yes | 0 | 11.0 ms | 61.2 ms | 144.4 ms | - | none |
| s4-300 | 300.0/s | 300.0/s | yes | 0 | 15.7 ms | 87.6 ms | 155.6 ms | - | none |
| s5-400 | 400.0/s | 400.0/s | yes | 0 | 26.8 ms | 440.3 ms | 815.1 ms | - | none |
| s6-500 | 500.0/s | 500.0/s | yes | 0 | 54.8 ms | 2228.2 ms | 2719.7 ms | - | stateRebuilt ungated-ran=84 |

| Run | Arm | Rate | Throughput | OK | Failed | p50 | p95 | p99 | p999 | Worst-second p99 | Server CPU | Container CPU | Load generator | Busiest | CPU ms/op | Alloc/op | wow.query.busy (bulkhead) | Query bound | Errors |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| s1-50 | head | 50.0/s | 50.0/s | 3000 | 0 | 6.5 ms | 16.0 ms | 26.5 ms | n/a | 83.3 ms | 0.31 cores | kafka 56% · mongo 74% | 0.11 of 1 | mongo 0.74 | 32.14 | 505.8 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 0 s | - |
| s2-100 | head | 100.0/s | 100.0/s | 6000 | 0 | 6.5 ms | 22.3 ms | 37.6 ms | n/a | 100.4 ms | 0.50 cores | kafka 57% · mongo 95% | 0.17 of 1 | mongo 0.95 | 20.25 | 436.1 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 0 s | - |
| s3-200 | head | 200.0/s | 200.0/s | 12000 | 0 | 11.0 ms | 39.2 ms | 61.2 ms | n/a | 144.4 ms | 0.73 cores | kafka 56% · mongo 121% | 0.22 of 1 | mongo 1.21 | 12.46 | 360.3 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 0 s | - |
| s4-300 | head | 300.0/s | 300.0/s | 18000 | 0 | 15.7 ms | 56.6 ms | 87.6 ms | n/a | 155.6 ms | 0.80 cores | kafka 54% · mongo 134% | 0.27 of 1 | mongo 1.34 | 8.94 | 312.7 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 0 s | - |
| s5-400 | head | 400.0/s | 400.0/s | 24000 | 0 | 26.8 ms | 134.1 ms | 440.3 ms | n/a | 815.1 ms | 0.89 cores | kafka 52% · mongo 137% | 0.31 of 1 | mongo 1.37 | 6.95 | 273.3 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 2 s | - |
| s6-500 | head | 500.0/s | 500.0/s | 30000 | 0 | 54.8 ms | 1687.6 ms | 2228.2 ms | n/a | 2719.7 ms | 0.93 cores | kafka 51% · mongo 145% | 0.33 of 1 | mongo 1.45 | 5.79 | 251.2 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 13 s | - |

Anomalies:

| Suite | Run | Context | Anomaly | Detail |
| --- | --- | --- | --- | --- |
| cliff-e3-mongo@100k | s3-200 | steady | **unstable** | second half against first, beyond the default limits: p50 -43.3% (±25.0%) |
| cliff-e3-mongo@100k | s4-300 | steady | **unstable** | second half against first, beyond the default limits: p50 -35.8% (±25.0%) |
| cliff-e3-mongo@100k | s5-400 | steady | **unstable** | second half against first, beyond the default limits: p50 -29.9% (±25.0%) |
| cliff-e3-mongo@100k | s5-400 | steady | **p99 > 10× p50** | p50 26.8 ms, p99 440.3 ms |
| cliff-e3-mongo@100k | s6-500 | steady | **unstable** | second half against first, beyond the default limits: p50 -68.1% (±25.0%) |
| cliff-e3-mongo@100k | s6-500 | steady | **p99 > 10× p50** | p50 54.8 ms, p99 2228.2 ms |

