## sustainable-mongo@100k

Capacity guidance on MongoDB: per scenario, the highest open-loop rate with at most 1% errors and p99 within the limit, by bisection.

scenarios below, uniform keys over 100000 accounts; warm-up 30 s, measured 40 s. Runner: AMD EPYC 9V74 80-Core Processor, 4 cores.

Primed: every run touched each of the 100000 accounts once before its warm-up, untimed (32–42 s), then waited until the nodes were quiet again (3–4 s).

- `head`: build 385f3accbf

| Arm | Saturation (closed loop) | Concurrency | Open-loop rate | Share of saturation |
| --- | --- | --- | --- | --- |
| head | **missing** | - | -/s | - |

Open-loop calibration probes (not part of the results):

| Run | Arm | Rate | Throughput | OK | Failed | p50 | p95 | p99 | p999 | Worst-second p99 | Server CPU | Container CPU | Load generator | Busiest | CPU ms/op | Alloc/op | wow.query.busy (bulkhead) | Query bound | Errors |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| e1-probe1 | head | 1620.3/s | 1620.3/s | 48609 | 0 | 51.5 ms | 399.4 ms | 991.2 ms | n/a | 1409.0 ms | 0.69 cores | kafka 44% · mongo 111% | 0.45 of 1 | mongo 1.11 | 1.38 | 85.2 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 8 s | - |
| e1-probe2 | head | 810.2/s | 810.2/s | 24305 | 0 | 12.9 ms | 195.6 ms | 372.7 ms | n/a | 581.6 ms | 0.53 cores | kafka 49% · mongo 98% | 0.26 of 1 | mongo 0.98 | 2.47 | 105.6 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 1 s | - |
| e1-probe3 | head | 405.1/s | 405.1/s | 12152 | 0 | 28.3 ms | 257.0 ms | 362.5 ms | n/a | 454.7 ms | 0.32 cores | kafka 45% · mongo 67% | 0.15 of 1 | mongo 0.67 | 3.56 | 111.8 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 8 s | - |
| e1-probe4 | head | 202.5/s | 202.5/s | 6075 | 0 | 3.1 ms | 111.6 ms | 184.3 ms | n/a | 333.8 ms | 0.27 cores | kafka 48% · mongo 62% | 0.14 of 1 | mongo 0.62 | 6.79 | 146.6 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 3 s | - |
| e1-probe5 | head | 303.8/s | 303.8/s | 9114 | 0 | 2.2 ms | 18.6 ms | 59.4 ms | n/a | 126.0 ms | 0.35 cores | kafka 49% · mongo 75% | 0.15 of 1 | mongo 0.75 | 5.22 | 147.6 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 0 s | - |
| e2-probe1 | head | 917.6/s | 917.6/s | 27528 | 0 | 29.8 ms | 456.7 ms | 749.6 ms | n/a | 946.2 ms | 0.84 cores | kafka 44% · mongo 120% | 0.46 of 1 | mongo 1.20 | 2.71 | 178.3 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 2 s | - |
| e2-probe2 | head | 458.8/s | 458.8/s | 13764 | 0 | 9.8 ms | 98.3 ms | 202.8 ms | n/a | 376.8 ms | 0.68 cores | kafka 50% · mongo 101% | 0.26 of 1 | mongo 1.01 | 4.76 | 205.7 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 0 s | - |
| e2-probe3 | head | 229.4/s | 229.4/s | 6882 | 0 | 6.1 ms | 119.8 ms | 224.3 ms | n/a | 299.0 ms | 0.38 cores | kafka 49% · mongo 71% | 0.16 of 1 | mongo 0.71 | 6.89 | 221.2 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 1 s | - |
| e2-probe4 | head | 114.7/s | 114.7/s | 3441 | 0 | 5.8 ms | 85.0 ms | 162.8 ms | n/a | 210.9 ms | 0.26 cores | kafka 46% · mongo 58% | 0.13 of 1 | mongo 0.58 | 11.32 | 251.3 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 2 s | - |
| e2-probe5 | head | 172.0/s | 172.0/s | 5160 | 0 | 7.1 ms | 112.1 ms | 217.1 ms | n/a | 340.0 ms | 0.31 cores | kafka 45% · mongo 62% | 0.17 of 1 | mongo 0.62 | 7.98 | 232.3 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 3 s | - |
| e3-probe1 | head | 551.6/s | 551.6/s | 16547 | 0 | 27.5 ms | 159.7 ms | 309.2 ms | n/a | 487.4 ms | 0.76 cores | kafka 46% · mongo 130% | 0.25 of 1 | mongo 1.30 | 4.59 | 251.0 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 0 s | - |
| e3-probe2 | head | 275.8/s | 275.8/s | 8273 | 0 | 20.4 ms | 257.0 ms | 436.2 ms | n/a | 643.1 ms | 0.49 cores | kafka 49% · mongo 96% | 0.13 of 1 | mongo 0.96 | 7.06 | 296.8 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 0 s | - |
| e3-probe3 | head | 137.9/s | 137.9/s | 4136 | 0 | 14.6 ms | 232.4 ms | 446.5 ms | n/a | 675.8 ms | 0.35 cores | kafka 51% · mongo 75% | 0.15 of 1 | mongo 0.75 | 11.64 | 345.6 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 2 s | - |
| e3-probe4 | head | 68.9/s | 68.9/s | 2067 | 0 | 5.7 ms | 57.1 ms | 133.1 ms | n/a | 216.9 ms | 0.28 cores | kafka 46% · mongo 61% | 0.09 of 1 | mongo 0.61 | 19.66 | 444.3 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 0 s | - |
| e3-probe5 | head | 103.4/s | 103.4/s | 3102 | 0 | 5.2 ms | 82.4 ms | 186.4 ms | n/a | 358.4 ms | 0.34 cores | kafka 48% · mongo 72% | 0.11 of 1 | mongo 0.72 | 14.90 | 407.0 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 0 s | - |

| Scenario | Sustainable rate (≤1% errors, p99 ≤ 200 ms) | p50 | p99 | CPU ms/op | Saturation (closed loop) | Bracket |
| --- | --- | --- | --- | --- | --- | --- |
| E1 | **303.8/s** | 2.2 ms | 59.4 ms | 5.22 | 3240.6/s | 303.8–405.1/s |
| E2 | **114.7/s** | 5.8 ms | 162.8 ms | 11.32 | ≥ 1835.1/s | 114.7–172.0/s |
| E3 | **103.4/s** | 5.2 ms | 186.4 ms | 14.90 | 1103.1/s | 103.4–137.9/s |

| Run | Arm | Rate | Throughput | OK | Failed | p50 | p95 | p99 | p999 | Worst-second p99 | Server CPU | Container CPU | Load generator | Busiest | CPU ms/op | Alloc/op | wow.query.busy (bulkhead) | Query bound | Errors |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |

