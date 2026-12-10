## m5max-capacity-cost-mongo@100k

E1, E3, E1-large and E2 at stated rates on the M5 Max, mongo: CPU per command by container, the store's commits and bytes per command.

Mode: clean.

scenarios below, uniform keys over 100000 accounts; warm-up 30 s, measured 40 s. Runner: unknown, ? cores.

Primed: every run touched each of the 100000 accounts once before its warm-up, untimed (5–6 s), then waited until the nodes were quiet again (4–5 s).

- `head`: build ae85af0c93

| Run | Arm | Rate | Throughput | OK | Failed | p50 | p95 | p99 | p999 | Worst-second p99 | Server CPU | Container CPU | Load generator | Busiest | CPU ms/op | Alloc/op | wow.query.busy (bulkhead) | Query bound | Published stream | Store maintenance | Store latency | Errors |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| d1-head-e1-2770 | head | 2770.0/s | 2770.0/s | 110800 | 0 | 3.2 ms | 7.9 ms | 54.0 ms | n/a | 122.4 ms | 1.16 cores | kafka 30% · mongo 72% | 0.37 of 18 | server 1.16 | 0.79 | 110.0 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 0 s | sampled | - | 0.68 ms/sync, 1.75 ms/write | - |
| d2-head-e1-8320 | head | 8320.0/s | 8316.1/s | 332645 | 155 | 6.0 ms | 37.4 ms | 218.1 ms | n/a | 270.3 ms | 2.08 cores | kafka 34% · mongo 127% | 1.68 of 18 | server 2.08 | 0.44 | 91.7 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 0 s | sampled | - | 0.91 ms/sync, 2.33 ms/write | generator-overload 155 |
| d3-head-e3-650 | head | 650.0/s | 650.0/s | 26000 | 0 | 8.0 ms | 74.2 ms | 174.1 ms | n/a | 205.8 ms | 0.96 cores | kafka 26% · mongo 54% | 0.14 of 18 | server 0.96 | 2.70 | 317.9 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 0 s | sampled | - | 0.91 ms/sync, 2.04 ms/write | - |
| d4-head-e3-1950 | head | 1950.0/s | 1950.0/s | 78000 | 0 | 9.9 ms | 40.4 ms | 175.1 ms | n/a | 214.0 ms | 1.48 cores | kafka 28% · mongo 92% | 0.31 of 18 | server 1.48 | 1.38 | 257.9 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 0 s | sampled | - | 0.93 ms/sync, 2.18 ms/write | - |
| d5-head-e1-large-1390 | head | 1390.0/s | 1390.0/s | 55600 | 0 | 3.6 ms | 9.1 ms | 87.0 ms | n/a | 148.5 ms | 1.00 cores | kafka 28% · mongo 58% | 0.24 of 18 | server 1.00 | 1.34 | 226.2 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 0 s | sampled | - | 0.74 ms/sync, 1.90 ms/write | - |
| d6-head-e1-large-4160 | head | 4160.0/s | 4160.0/s | 166400 | 0 | 4.5 ms | 10.9 ms | 44.0 ms | n/a | 154.6 ms | 1.68 cores | kafka 37% · mongo 108% | 0.67 of 18 | server 1.68 | 0.75 | 198.3 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 0 s | sampled | - | 0.77 ms/sync, 1.98 ms/write | - |
| d7-head-e2-1390 | head | 1390.0/s | 1390.0/s | 55600 | 0 | 5.7 ms | 12.0 ms | 71.2 ms | n/a | 247.8 ms | 1.02 cores | kafka 28% · mongo 70% | 0.36 of 18 | server 1.02 | 1.45 | 216.4 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 1 s | sampled | - | 0.67 ms/sync, 1.72 ms/write | - |
| d8-head-e2-4160 | head | 4160.0/s | 4160.0/s | 166400 | 0 | 8.9 ms | 15.7 ms | 29.3 ms | n/a | 113.7 ms | 2.32 cores | kafka 34% · mongo 148% | 1.15 of 18 | server 2.32 | 1.00 | 184.6 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 0 s | sampled | - | 0.75 ms/sync, 1.91 ms/write | - |

Anomalies:

| Suite | Run | Context | Anomaly | Detail |
| --- | --- | --- | --- | --- |
| m5max-capacity-cost-mongo@100k | d1-head-e1-2770 | steady | **p99 > 10× p50** | p50 3.2 ms, p99 54.0 ms |
| m5max-capacity-cost-mongo@100k | d2-head-e1-8320 | steady | **p99 > 10× p50** | p50 6.0 ms, p99 218.1 ms |
| m5max-capacity-cost-mongo@100k | d3-head-e3-650 | steady | **unstable** | second half against first, beyond the default limits: p50 +69.6% (±25.0%) |
| m5max-capacity-cost-mongo@100k | d3-head-e3-650 | steady | **p99 > 10× p50** | p50 8.0 ms, p99 174.1 ms |
| m5max-capacity-cost-mongo@100k | d4-head-e3-1950 | steady | **unstable** | second half against first, beyond the default limits: p50 -27.0% (±25.0%) |
| m5max-capacity-cost-mongo@100k | d4-head-e3-1950 | steady | **p99 > 10× p50** | p50 9.9 ms, p99 175.1 ms |
| m5max-capacity-cost-mongo@100k | d5-head-e1-large-1390 | steady | **p99 > 10× p50** | p50 3.6 ms, p99 87.0 ms |
| m5max-capacity-cost-mongo@100k | d7-head-e2-1390 | steady | **p99 > 10× p50** | p50 5.7 ms, p99 71.2 ms |

