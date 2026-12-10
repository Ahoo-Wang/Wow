## m5max-capacity-cost-mongo@100k

E1, E3, E1-large and E2 at stated rates on the M5 Max, mongo: CPU per command by container, the store's commits and bytes per command.

Mode: clean.

scenarios below, uniform keys over 100000 accounts; warm-up 30 s, measured 40 s. Runner: unknown, ? cores.

Primed: every run touched each of the 100000 accounts once before its warm-up, untimed (6–6 s), then waited until the nodes were quiet again (4–5 s).

- `head`: build ae85af0c93

| Run | Arm | Rate | Throughput | OK | Failed | p50 | p95 | p99 | p999 | Worst-second p99 | Server CPU | Container CPU | Load generator | Busiest | CPU ms/op | Alloc/op | wow.query.busy (bulkhead) | Query bound | Published stream | Store maintenance | Store latency | Errors |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| d1-head-e1-2770 | head | 2770.0/s | 2770.0/s | 110800 | 0 | 3.1 ms | 6.8 ms | 11.9 ms | n/a | 85.5 ms | 1.19 cores | kafka 29% · mongo 69% | 0.46 of 18 | server 1.19 | 0.78 | 111.8 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 0 s | sampled | - | 0.59 ms/sync, 1.59 ms/write | - |
| d2-head-e1-8320 | head | 8320.0/s | 8320.0/s | 332800 | 0 | 5.2 ms | 11.9 ms | 25.9 ms | n/a | 116.2 ms | 2.13 cores | kafka 34% · mongo 135% | 1.65 of 18 | server 2.13 | 0.46 | 92.6 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 0 s | sampled | - | 0.81 ms/sync, 2.08 ms/write | - |
| d3-head-e3-650 | head | 650.0/s | 650.0/s | 26000 | 0 | 6.1 ms | 12.0 ms | 25.0 ms | n/a | 152.6 ms | 1.09 cores | kafka 26% · mongo 55% | 0.14 of 18 | server 1.09 | 2.91 | 341.8 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 0 s | sampled | - | 0.62 ms/sync, 1.54 ms/write | - |
| d4-head-e3-1950 | head | 1950.0/s | 1950.0/s | 78000 | 0 | 9.6 ms | 26.1 ms | 109.1 ms | n/a | 143.4 ms | 1.56 cores | kafka 28% · mongo 85% | 0.32 of 18 | server 1.56 | 1.38 | 258.8 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 0 s | sampled | - | 0.87 ms/sync, 2.00 ms/write | - |
| d5-head-e1-large-1390 | head | 1390.0/s | 1390.0/s | 55600 | 0 | 3.6 ms | 8.8 ms | 164.9 ms | n/a | 274.4 ms | 1.16 cores | kafka 28% · mongo 57% | 0.28 of 18 | server 1.16 | 1.44 | 226.6 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 0 s | sampled | - | 0.69 ms/sync, 1.83 ms/write | - |
| d6-head-e1-large-4160 | head | 4160.0/s | 4160.0/s | 166400 | 0 | 5.2 ms | 38.9 ms | 108.0 ms | n/a | 200.7 ms | 1.61 cores | kafka 37% · mongo 105% | 0.77 of 18 | server 1.61 | 0.73 | 196.9 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 1 s | sampled | - | 1.07 ms/sync, 2.37 ms/write | - |
| d7-head-e2-1390 | head | 1390.0/s | 1390.0/s | 55600 | 0 | 4.9 ms | 10.7 ms | 23.8 ms | n/a | 135.2 ms | 1.21 cores | kafka 27% · mongo 61% | 0.39 of 18 | server 1.21 | 1.50 | 221.8 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 0 s | sampled | - | 0.52 ms/sync, 1.42 ms/write | - |
| d8-head-e2-4160 | head | 4160.0/s | 4160.0/s | 166400 | 0 | 8.5 ms | 14.7 ms | 41.7 ms | n/a | 130.6 ms | 2.37 cores | kafka 34% · mongo 147% | 1.26 of 18 | server 2.37 | 1.01 | 185.1 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 0 s | sampled | - | 0.78 ms/sync, 1.89 ms/write | - |

Anomalies:

| Suite | Run | Context | Anomaly | Detail |
| --- | --- | --- | --- | --- |
| m5max-capacity-cost-mongo@100k | d4-head-e3-1950 | steady | **unstable** | second half against first, beyond the default limits: p50 -27.8% (±25.0%) |
| m5max-capacity-cost-mongo@100k | d4-head-e3-1950 | steady | **p99 > 10× p50** | p50 9.6 ms, p99 109.1 ms |
| m5max-capacity-cost-mongo@100k | d5-head-e1-large-1390 | steady | **p99 > 10× p50** | p50 3.6 ms, p99 164.9 ms |
| m5max-capacity-cost-mongo@100k | d6-head-e1-large-4160 | steady | **unstable** | second half against first, beyond the default limits: p50 -26.0% (±25.0%) |
| m5max-capacity-cost-mongo@100k | d6-head-e1-large-4160 | steady | **p99 > 10× p50** | p50 5.2 ms, p99 108.0 ms |

