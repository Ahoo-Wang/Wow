## m5max-capacity-sustainable-mongo@100k

E2's and E4's sustainable rates on MongoDB on the M5 Max, by bisection.

Mode: clean.

scenarios below, uniform keys over 100000 accounts; warm-up 30 s, measured 40 s. Runner: unknown, ? cores.

Primed: every run touched each of the 100000 accounts once before its warm-up, untimed (5–6 s), then waited until the nodes were quiet again (4–5 s).

- `head`: build ae85af0c93

| Arm | Saturation (closed loop) | Concurrency | Open-loop rate | Share of saturation |
| --- | --- | --- | --- | --- |
| head | **missing** | - | -/s | - |

Open-loop calibration probes (not part of the results):

| Run | Arm | Rate | Throughput | OK | Failed | p50 | p95 | p99 | p999 | Worst-second p99 | Server CPU | Container CPU | Load generator | Busiest | CPU ms/op | Alloc/op | wow.query.busy (bulkhead) | Query bound | Published stream | Store maintenance | Store latency | Errors |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| e2-probe1 | head | 7877.6/s | 7877.6/s | 236328 | 0 | 15.7 ms | 31.7 ms | 122.4 ms | n/a | 305.2 ms | 3.67 cores | kafka 38% · mongo 229% | 2.32 of 18 | server 3.67 | 0.80 | 183.2 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 0 s | sampled | - | 1.04 ms/sync, 2.55 ms/write | - |
| e2-probe2 | head | 11816.4/s | 11592.9/s | 347787 | 6705 | 37.4 ms | 143.4 ms | 309.2 ms | n/a | 626.7 ms | 4.29 cores | kafka 36% · mongo 290% | 2.76 of 18 | server 4.29 | 0.65 | 175.4 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 1 s | sampled | - | 1.48 ms/sync, 3.90 ms/write | generator-overload 6705 |
| e2-probe3 | head | 9847.0/s | 9819.4/s | 294582 | 828 | 22.9 ms | 67.1 ms | 252.9 ms | n/a | 684.0 ms | 4.06 cores | kafka 38% · mongo 260% | 2.68 of 18 | server 4.06 | 0.72 | 179.1 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 0 s | sampled | - | 1.16 ms/sync, 2.94 ms/write | generator-overload 828 |
| e2-probe4 | head | 8862.3/s | 8862.3/s | 265869 | 0 | 16.8 ms | 29.6 ms | 41.2 ms | n/a | 148.5 ms | 3.92 cores | kafka 39% · mongo 258% | 2.53 of 18 | server 3.92 | 0.78 | 182.0 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 0 s | sampled | - | 1.11 ms/sync, 2.78 ms/write | - |
| e2-probe5 | head | 9354.7/s | 9354.7/s | 280640 | 0 | 19.5 ms | 40.7 ms | 89.6 ms | n/a | 153.6 ms | 4.03 cores | kafka 38% · mongo 260% | 2.57 of 18 | server 4.03 | 0.75 | 180.2 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 2 s | sampled | - | 1.22 ms/sync, 3.04 ms/write | - |
| e4-state-probe1 | head | 21641.7/s | 21641.7/s | 649251 | 0 | 3.2 ms | 5.7 ms | 8.3 ms | n/a | 19.6 ms | 3.19 cores | kafka 28% · mongo 192% | 2.77 of 18 | server 3.19 | 0.25 | 80.2 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 0 s | sampled | - | 1.89 ms/sync, 2.75 ms/write | - |
| e4-state-probe2 | head | 32462.5/s | 32427.1/s | 972813 | 1062 | 30.6 ms | 45.6 ms | 102.9 ms | n/a | 220.2 ms | 4.59 cores | kafka 30% · mongo 274% | 3.07 of 18 | server 4.59 | 0.24 | 81.2 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 11 s | sampled | - | 3.57 ms/sync, 4.10 ms/write | generator-overload 1062 |
| e4-state-probe3 | head | 37873.0/s | 37313.4/s | 1119401 | 16789 | 39.7 ms | 65.0 ms | 134.1 ms | 249.9 ms | 206.8 ms | 5.34 cores | kafka 30% · mongo 302% | 3.31 of 18 | server 5.34 | 0.23 | 79.6 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 19 s | sampled | - | 3.86 ms/sync, 4.78 ms/write | generator-overload 16789 |
| e4-state-probe4 | head | 35167.7/s | 35058.1/s | 1051742 | 3289 | 34.6 ms | 54.3 ms | 117.2 ms | 240.6 ms | 187.4 ms | 5.11 cores | kafka 31% · mongo 286% | 3.20 of 18 | server 5.11 | 0.24 | 81.0 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 16 s | sampled | - | 3.39 ms/sync, 3.37 ms/write | generator-overload 3289 |
| e4-state-probe5 | head | 36520.3/s | 36140.0/s | 1084200 | 11409 | 38.4 ms | 61.4 ms | 131.1 ms | 245.8 ms | 197.6 ms | 5.11 cores | kafka 33% · mongo 294% | 3.31 of 18 | server 5.11 | 0.23 | 80.3 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 16 s | sampled | - | 3.78 ms/sync, 4.06 ms/write | generator-overload 11409 |

| Scenario | Sustainable rate (≤1% errors, p99 ≤ 200 ms) | p50 | p99 | CPU ms/op | Saturation (closed loop) | Bracket |
| --- | --- | --- | --- | --- | --- | --- |
| E2 | **9354.7/s** | 19.5 ms | 89.6 ms | 0.75 | ≥ 15755.3/s | 9354.7–9847.0/s |
| E4-state | **35167.7/s** | 34.6 ms | 117.2 ms | 0.24 | 43283.4/s | 35167.7–36520.3/s |

| Run | Arm | Rate | Throughput | OK | Failed | p50 | p95 | p99 | p999 | Worst-second p99 | Server CPU | Container CPU | Load generator | Busiest | CPU ms/op | Alloc/op | wow.query.busy (bulkhead) | Query bound | Published stream | Store maintenance | Store latency | Errors |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |

