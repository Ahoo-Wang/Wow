## cliff-e3-mongo@100k

E3 on MongoDB in fixed open-loop steps, as cliff-e3-pg.

Mode: clean.

E3, uniform keys over 100000 accounts; warm-up 30 s, measured 40 s. Runner: unknown, ? cores.

Primed: every run touched each of the 100000 accounts once before its warm-up, untimed (5–6 s), then waited until the nodes were quiet again (5–5 s).

- `head`: build ae85af0c93

| Step | Rate | Throughput | Kept up | Failed | p50 | p99 | Worst-second p99 | Errors | Node signals (measured phase) |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| s1-50 | 50.0/s | 50.0/s | yes | 0 | 10.2 ms | 18.0 ms | 46.2 ms | - | none |
| s2-100 | 100.0/s | 100.0/s | yes | 0 | 6.2 ms | 11.8 ms | 35.6 ms | - | none |
| s3-200 | 200.0/s | 200.0/s | yes | 0 | 5.0 ms | 95.2 ms | 124.4 ms | - | none |
| s4-300 | 300.0/s | 300.0/s | yes | 0 | 4.3 ms | 19.8 ms | 124.9 ms | - | none |
| s5-400 | 400.0/s | 400.0/s | yes | 0 | 4.8 ms | 18.7 ms | 148.5 ms | - | none |
| s6-500 | 500.0/s | 500.0/s | yes | 0 | 5.3 ms | 20.2 ms | 134.1 ms | - | none |

| Run | Arm | Rate | Throughput | OK | Failed | p50 | p95 | p99 | p999 | Worst-second p99 | Server CPU | Container CPU | Load generator | Busiest | CPU ms/op | Alloc/op | wow.query.busy (bulkhead) | Query bound | Published stream | Store maintenance | Store latency | Errors |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| s1-50 | head | 50.0/s | 50.0/s | 3000 | 0 | 10.2 ms | 15.5 ms | 18.0 ms | n/a | 46.2 ms | 0.29 cores | kafka 26% · mongo 31% | 0.07 of 18 | mongo 0.31 | 17.15 | 546.7 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 0 s | sampled | - | 1.23 ms/sync, 2.60 ms/write | - |
| s2-100 | head | 100.0/s | 100.0/s | 6000 | 0 | 6.2 ms | 9.2 ms | 11.8 ms | n/a | 35.6 ms | 0.35 cores | kafka 23% · mongo 24% | 0.08 of 18 | server 0.35 | 8.24 | 486.2 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 0 s | sampled | - | 0.89 ms/sync, 1.70 ms/write | - |
| s3-200 | head | 200.0/s | 200.0/s | 12000 | 0 | 5.0 ms | 16.4 ms | 95.2 ms | n/a | 124.4 ms | 0.56 cores | kafka 24% · mongo 34% | 0.09 of 18 | server 0.56 | 5.67 | 431.3 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 0 s | sampled | - | 0.85 ms/sync, 1.95 ms/write | - |
| s4-300 | head | 300.0/s | 300.0/s | 18000 | 0 | 4.3 ms | 9.9 ms | 19.8 ms | n/a | 124.9 ms | 0.83 cores | kafka 25% · mongo 41% | 0.12 of 18 | server 0.83 | 4.97 | 415.8 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 0 s | sampled | - | 0.52 ms/sync, 1.37 ms/write | - |
| s5-400 | head | 400.0/s | 400.0/s | 24000 | 0 | 4.8 ms | 10.4 ms | 18.7 ms | n/a | 148.5 ms | 1.00 cores | kafka 25% · mongo 47% | 0.13 of 18 | server 1.00 | 4.30 | 387.8 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 0 s | sampled | - | 0.55 ms/sync, 1.42 ms/write | - |
| s6-500 | head | 500.0/s | 500.0/s | 30000 | 0 | 5.3 ms | 11.0 ms | 20.2 ms | n/a | 134.1 ms | 1.08 cores | kafka 26% · mongo 51% | 0.15 of 18 | server 1.08 | 3.69 | 366.5 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 0 s | sampled | - | 0.54 ms/sync, 1.40 ms/write | - |

Anomalies:

| Suite | Run | Context | Anomaly | Detail |
| --- | --- | --- | --- | --- |
| cliff-e3-mongo@100k | s3-200 | steady | **unstable** | second half against first, beyond the default limits: p50 +54.2% (±25.0%) |
| cliff-e3-mongo@100k | s3-200 | steady | **p99 > 10× p50** | p50 5.0 ms, p99 95.2 ms |

