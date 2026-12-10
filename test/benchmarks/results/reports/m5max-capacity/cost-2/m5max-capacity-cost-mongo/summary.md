## m5max-capacity-cost-mongo@100k

E1, E3, E1-large and E2 at stated rates on the M5 Max, mongo: CPU per command by container, the store's commits and bytes per command.

Mode: clean.

scenarios below, uniform keys over 100000 accounts; warm-up 30 s, measured 40 s. Runner: unknown, ? cores.

Primed: every run touched each of the 100000 accounts once before its warm-up, untimed (5–6 s), then waited until the nodes were quiet again (4–8 s).

- `head`: build ae85af0c93 with changes

| Run | Arm | Rate | Throughput | OK | Failed | p50 | p95 | p99 | p999 | Worst-second p99 | Server CPU | Container CPU | Load generator | Busiest | CPU ms/op | Alloc/op | wow.query.busy (bulkhead) | Query bound | Published stream | Store maintenance | Store latency | Errors |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| d1-head-e1-2770 | head | 2770.0/s | 2770.0/s | 110800 | 0 | 3.0 ms | 7.0 ms | 11.6 ms | n/a | 113.2 ms | 1.15 cores | kafka 29% · mongo 72% | 0.37 of 18 | server 1.15 | 0.78 | 111.0 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 0 s | sampled | - | 0.62 ms/sync, 1.68 ms/write | - |
| d2-head-e1-8320 | head | 8320.0/s | 8320.0/s | 332800 | 0 | 5.5 ms | 11.8 ms | 17.0 ms | n/a | 105.0 ms | 2.15 cores | kafka 34% · mongo 134% | 1.67 of 18 | server 2.15 | 0.46 | 92.4 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 0 s | sampled | - | 0.76 ms/sync, 2.05 ms/write | - |
| d3-head-e3-650 | head | 650.0/s | 650.0/s | 26000 | 0 | 6.9 ms | 14.8 ms | 60.9 ms | n/a | 117.2 ms | 1.01 cores | kafka 26% · mongo 57% | 0.13 of 18 | server 1.01 | 2.82 | 336.0 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 0 s | sampled | - | 0.65 ms/sync, 1.64 ms/write | - |
| d4-head-e3-1950 | head | 1950.0/s | 1950.0/s | 78000 | 0 | 12.2 ms | 85.0 ms | 132.1 ms | n/a | 235.5 ms | 1.42 cores | kafka 28% · mongo 88% | 0.30 of 18 | server 1.42 | 1.32 | 252.6 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 0 s | sampled | - | 1.22 ms/sync, 2.61 ms/write | - |
| d5-head-e1-large-1390 | head | 1390.0/s | 1390.0/s | 55600 | 0 | 3.4 ms | 7.6 ms | 64.0 ms | n/a | 228.4 ms | 1.00 cores | kafka 27% · mongo 60% | 0.24 of 18 | server 1.00 | 1.34 | 229.0 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 0 s | sampled | - | 0.62 ms/sync, 1.75 ms/write | - |
| d6-head-e1-large-4160 | head | 4160.0/s | 4160.0/s | 166400 | 0 | 5.4 ms | 58.1 ms | 165.9 ms | n/a | 469.0 ms | 1.60 cores | kafka 38% · mongo 104% | 0.67 of 18 | server 1.60 | 0.73 | 196.5 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 0 s | sampled | - | 1.07 ms/sync, 2.45 ms/write | - |
| d7-head-e2-1390 | head | 1390.0/s | 1390.0/s | 55600 | 0 | 7.9 ms | 42.0 ms | 108.0 ms | n/a | 127.5 ms | 1.04 cores | kafka 29% · mongo 68% | 0.37 of 18 | server 1.04 | 1.45 | 209.5 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 1 s | sampled | - | 0.99 ms/sync, 2.20 ms/write | - |
| d8-head-e2-4160 | head | 4160.0/s | 4160.0/s | 166400 | 0 | 11.5 ms | 165.9 ms | 224.3 ms | n/a | 421.9 ms | 2.12 cores | kafka 32% · mongo 134% | 1.08 of 18 | server 2.12 | 0.91 | 180.6 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 2 s | sampled | - | 1.29 ms/sync, 2.86 ms/write | - |

Anomalies:

| Suite | Run | Context | Anomaly | Detail |
| --- | --- | --- | --- | --- |
| m5max-capacity-cost-mongo@100k | d4-head-e3-1950 | steady | **p99 > 10× p50** | p50 12.2 ms, p99 132.1 ms |
| m5max-capacity-cost-mongo@100k | d5-head-e1-large-1390 | steady | **p99 > 10× p50** | p50 3.4 ms, p99 64.0 ms |
| m5max-capacity-cost-mongo@100k | d6-head-e1-large-4160 | steady | **p99 > 10× p50** | p50 5.4 ms, p99 165.9 ms |
| m5max-capacity-cost-mongo@100k | d7-head-e2-1390 | steady | **unstable** | second half against first, beyond the default limits: p50 -43.3% (±25.0%) |
| m5max-capacity-cost-mongo@100k | d7-head-e2-1390 | steady | **p99 > 10× p50** | p50 7.9 ms, p99 108.0 ms |
| m5max-capacity-cost-mongo@100k | d8-head-e2-4160 | steady | **p99 > 10× p50** | p50 11.5 ms, p99 224.3 ms |

