## sustainable-pg@100k

Capacity guidance on PostgreSQL: per scenario, the highest open-loop rate with at most 1% errors and p99 within the limit, by bisection.

scenarios below, uniform keys over 100000 accounts; warm-up 30 s, measured 40 s. Runner: AMD EPYC 7763 64-Core Processor, 4 cores.

Primed: every run touched each of the 100000 accounts once before its warm-up, untimed (43–46 s), then waited until the nodes were quiet again (4–4 s).

- `head`: build d64fb61ad0

| Arm | Saturation (closed loop) | Concurrency | Open-loop rate | Share of saturation |
| --- | --- | --- | --- | --- |
| head | **missing** | - | -/s | - |

Open-loop calibration probes (not part of the results):

| Run | Arm | Rate | Throughput | OK | Failed | p50 | p95 | p99 | p999 | Worst-second p99 | Server CPU | Container CPU | Load generator | Busiest | CPU ms/op | Alloc/op | wow.query.busy (bulkhead) | Query bound | Errors |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| e1-probe1 | head | 1838.5/s | 1838.5/s | 55155 | 0 | 11.3 ms | 53.0 ms | 89.1 ms | n/a | 153.6 ms | 1.22 cores | kafka 57% · postgres 88% | 0.68 of 1 | server 1.22 | 1.45 | 86.0 KB | - | datasets 8 of 8 · default 2 of 5, lowered 0, pressed 0 s | - |
| e1-probe2 | head | 2757.8/s | 2746.6/s | 82397 | 336 | 186.4 ms | 598.0 ms | 733.2 ms | n/a | 983.0 ms | 1.53 cores | kafka 57% · postgres 75% | 0.86 of 1 | server 1.53 | 1.04 | 76.1 KB | - | datasets 8 of 8 · default 2 of 5, lowered 0, pressed 10 s | generator-overload 336 |
| e1-probe3 | head | 2298.1/s | 2298.1/s | 68943 | 0 | 37.1 ms | 528.4 ms | 770.0 ms | n/a | 827.4 ms | 1.30 cores | kafka 56% · postgres 83% | 0.81 of 1 | server 1.30 | 1.17 | 80.9 KB | - | datasets 8 of 8 · default 2 of 5, lowered 0, pressed 6 s | - |
| e1-probe4 | head | 2068.3/s | 2068.3/s | 62048 | 0 | 18.9 ms | 158.7 ms | 294.9 ms | n/a | 423.9 ms | 1.27 cores | kafka 57% · postgres 85% | 0.74 of 1 | server 1.27 | 1.30 | 81.9 KB | - | datasets 8 of 8 · default 2 of 5, lowered 0, pressed 1 s | - |
| e1-probe5 | head | 1953.4/s | 1953.4/s | 58602 | 0 | 16.6 ms | 190.5 ms | 284.7 ms | n/a | 401.4 ms | 1.23 cores | kafka 60% · postgres 87% | 0.74 of 1 | server 1.23 | 1.38 | 83.0 KB | - | datasets 8 of 8 · default 2 of 5, lowered 0, pressed 1 s | - |
| e3-probe1 | head | 792.4/s | 792.4/s | 23772 | 0 | 23.2 ms | 107.5 ms | 153.6 ms | n/a | 222.2 ms | 1.32 cores | kafka 56% · postgres 96% | 0.37 of 1 | server 1.32 | 3.58 | 222.7 KB | - | datasets 8 of 8 · default 2 of 5, lowered 0, pressed 0 s | - |
| e3-probe2 | head | 1188.7/s | 986.6/s | 29597 | 6063 | 1884.2 ms | 2687.0 ms | 2998.3 ms | n/a | 3276.8 ms | 1.68 cores | kafka 57% · postgres 72% | 0.40 of 1 | server 1.68 | 3.00 | 173.2 KB | - | datasets 8 of 8 · default 2 of 5, lowered 0, pressed 20 s | generator-overload 6063 |
| e3-probe3 | head | 990.5/s | 949.8/s | 28494 | 1221 | 1695.7 ms | 2539.5 ms | 2785.3 ms | n/a | 3031.0 ms | 1.66 cores | kafka 57% · postgres 70% | 0.40 of 1 | server 1.66 | 3.08 | 197.5 KB | - | datasets 8 of 8 · default 2 of 5, lowered 0, pressed 19 s | generator-overload 1221 |
| e3-probe4 | head | 891.5/s | 891.5/s | 26745 | 0 | 184.3 ms | 1138.7 ms | 1294.3 ms | n/a | 1507.3 ms | 1.56 cores | kafka 57% · postgres 78% | 0.38 of 1 | server 1.56 | 3.26 | 212.3 KB | - | datasets 8 of 8 · default 2 of 5, lowered 0, pressed 11 s | - |
| e3-probe5 | head | 842.0/s | 842.0/s | 25260 | 0 | 77.8 ms | 391.2 ms | 630.8 ms | n/a | 798.7 ms | 1.54 cores | kafka 53% · postgres 80% | 0.37 of 1 | server 1.54 | 3.41 | 214.7 KB | - | datasets 8 of 8 · default 2 of 5, lowered 0, pressed 2 s | - |

| Scenario | Sustainable rate (≤1% errors, p99 ≤ 200 ms) | p50 | p99 | CPU ms/op | Saturation (closed loop) | Bracket |
| --- | --- | --- | --- | --- | --- | --- |
| E1 | **1838.5/s** | 11.3 ms | 89.1 ms | 1.45 | 3677.0/s | 1838.5–1953.4/s |
| E3 | **792.4/s** | 23.2 ms | 153.6 ms | 3.58 | ≥ 1584.9/s | 792.4–842.0/s |

| Run | Arm | Rate | Throughput | OK | Failed | p50 | p95 | p99 | p999 | Worst-second p99 | Server CPU | Container CPU | Load generator | Busiest | CPU ms/op | Alloc/op | wow.query.busy (bulkhead) | Query bound | Errors |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |

