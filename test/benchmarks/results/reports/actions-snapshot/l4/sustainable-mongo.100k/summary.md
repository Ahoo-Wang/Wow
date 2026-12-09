## sustainable-mongo@100k

Capacity guidance on MongoDB: per scenario, the highest open-loop rate with at most 1% errors and p99 within the limit, by bisection.

scenarios below, uniform keys over 100000 accounts; warm-up 30 s, measured 40 s. Runner: AMD EPYC 9V45 96-Core Processor, 4 cores.

Primed: every run touched each of the 100000 accounts once before its warm-up, untimed (23–26 s), then waited until the nodes were quiet again (3–5 s).

- `head`: build d64fb61ad0

| Arm | Saturation (closed loop) | Concurrency | Open-loop rate | Share of saturation |
| --- | --- | --- | --- | --- |
| head | **missing** | - | -/s | - |

Open-loop calibration probes (not part of the results):

| Run | Arm | Rate | Throughput | OK | Failed | p50 | p95 | p99 | p999 | Worst-second p99 | Server CPU | Container CPU | Load generator | Busiest | CPU ms/op | Alloc/op | wow.query.busy (bulkhead) | Query bound | Errors |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| e1-probe1 | head | 2448.8/s | 2448.8/s | 73464 | 0 | 7.9 ms | 62.5 ms | 142.3 ms | n/a | 348.2 ms | 0.88 cores | kafka 43% · mongo 134% | 0.55 of 1 | mongo 1.34 | 1.08 | 92.1 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 0 s | - |
| e1-probe2 | head | 3673.1/s | 3668.0/s | 110041 | 152 | 48.1 ms | 264.2 ms | 440.3 ms | n/a | 675.8 ms | 0.96 cores | kafka 38% · mongo 143% | 0.74 of 1 | mongo 1.43 | 0.76 | 80.8 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 9 s | generator-overload 152 |
| e1-probe3 | head | 3060.9/s | 3060.9/s | 91827 | 0 | 15.7 ms | 101.4 ms | 239.6 ms | n/a | 409.6 ms | 0.93 cores | kafka 43% · mongo 138% | 0.64 of 1 | mongo 1.38 | 0.89 | 85.2 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 2 s | - |
| e1-probe4 | head | 2754.8/s | 2754.8/s | 82643 | 0 | 13.7 ms | 91.1 ms | 232.4 ms | n/a | 426.0 ms | 0.91 cores | kafka 42% · mongo 138% | 0.61 of 1 | mongo 1.38 | 0.98 | 87.7 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 1 s | - |
| e1-probe5 | head | 2601.8/s | 2601.8/s | 78053 | 0 | 10.0 ms | 81.4 ms | 221.2 ms | n/a | 374.8 ms | 0.91 cores | kafka 39% · mongo 137% | 0.57 of 1 | mongo 1.37 | 1.03 | 89.8 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 0 s | - |
| e2-probe1 | head | 1381.3/s | 1381.3/s | 41439 | 0 | 23.9 ms | 116.2 ms | 177.2 ms | n/a | 237.6 ms | 0.94 cores | kafka 41% · mongo 133% | 0.54 of 1 | mongo 1.33 | 1.94 | 174.1 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 0 s | - |
| e2-probe2 | head | 2071.9/s | 2071.9/s | 62157 | 0 | 229.4 ms | 589.8 ms | 720.9 ms | n/a | 897.0 ms | 0.99 cores | kafka 40% · mongo 137% | 0.70 of 1 | mongo 1.37 | 1.33 | 156.4 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 11 s | - |
| e2-probe3 | head | 1726.6/s | 1726.6/s | 51798 | 0 | 50.7 ms | 218.1 ms | 297.0 ms | n/a | 395.3 ms | 0.98 cores | kafka 38% · mongo 136% | 0.60 of 1 | mongo 1.36 | 1.57 | 165.5 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 1 s | - |
| e2-probe4 | head | 1553.9/s | 1553.9/s | 46617 | 0 | 46.3 ms | 178.2 ms | 239.6 ms | n/a | 288.8 ms | 0.96 cores | kafka 41% · mongo 135% | 0.57 of 1 | mongo 1.35 | 1.76 | 166.4 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 1 s | - |
| e2-probe5 | head | 1467.6/s | 1467.6/s | 44028 | 0 | 25.5 ms | 189.4 ms | 272.4 ms | n/a | 419.8 ms | 0.93 cores | kafka 43% · mongo 134% | 0.55 of 1 | mongo 1.34 | 1.84 | 172.6 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 2 s | - |
| e3-probe1 | head | 915.0/s | 915.0/s | 27450 | 0 | 13.3 ms | 137.2 ms | 255.0 ms | n/a | 444.4 ms | 0.81 cores | kafka 42% · mongo 141% | 0.27 of 1 | mongo 1.41 | 2.88 | 248.8 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 1 s | - |
| e3-probe2 | head | 457.5/s | 457.5/s | 13725 | 0 | 5.0 ms | 29.8 ms | 97.3 ms | n/a | 216.1 ms | 0.68 cores | kafka 40% · mongo 131% | 0.15 of 1 | mongo 1.31 | 5.22 | 336.8 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 0 s | - |
| e3-probe3 | head | 686.3/s | 686.3/s | 20589 | 0 | 9.2 ms | 61.2 ms | 205.8 ms | n/a | 350.2 ms | 0.77 cores | kafka 43% · mongo 135% | 0.22 of 1 | mongo 1.35 | 3.71 | 276.7 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 0 s | - |
| e3-probe4 | head | 571.9/s | 571.9/s | 17157 | 0 | 6.8 ms | 39.2 ms | 147.5 ms | n/a | 292.9 ms | 0.74 cores | kafka 45% · mongo 134% | 0.17 of 1 | mongo 1.34 | 4.42 | 305.5 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 0 s | - |
| e3-probe5 | head | 629.1/s | 629.1/s | 18872 | 0 | 8.0 ms | 54.0 ms | 203.8 ms | n/a | 319.5 ms | 0.77 cores | kafka 42% · mongo 134% | 0.18 of 1 | mongo 1.34 | 4.02 | 287.9 KB | - | datasets 8 of 8 · default 25 of 50, lowered 0, pressed 0 s | - |

| Scenario | Sustainable rate (≤1% errors, p99 ≤ 200 ms) | p50 | p99 | CPU ms/op | Saturation (closed loop) | Bracket |
| --- | --- | --- | --- | --- | --- | --- |
| E1 | **2448.8/s** | 7.9 ms | 142.3 ms | 1.08 | 4897.5/s | 2448.8–2601.8/s |
| E2 | **1381.3/s** | 23.9 ms | 177.2 ms | 1.94 | 2762.5/s | 1381.3–1467.6/s |
| E3 | **571.9/s** | 6.8 ms | 147.5 ms | 4.42 | 1830.0/s | 571.9–629.1/s |

| Run | Arm | Rate | Throughput | OK | Failed | p50 | p95 | p99 | p999 | Worst-second p99 | Server CPU | Container CPU | Load generator | Busiest | CPU ms/op | Alloc/op | wow.query.busy (bulkhead) | Query bound | Errors |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |

