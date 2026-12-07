## sustainable-pg@100k

Capacity guidance on PostgreSQL: per scenario, the highest open-loop rate with at most 1% errors and p99 within the limit, by bisection.

scenarios below, uniform keys over 100000 accounts; warm-up 30 s, measured 40 s. Runner: AMD EPYC 9V74 80-Core Processor, 4 cores.

Primed: every run touched each of the 100000 accounts once before its warm-up, untimed (28–33 s), then waited until the nodes were quiet again (3–4 s).

- `head`: build 385f3accbf

| Arm | Saturation (closed loop) | Concurrency | Open-loop rate | Share of saturation |
| --- | --- | --- | --- | --- |
| head | **missing** | - | -/s | - |

Open-loop calibration probes (not part of the results):

| Run | Arm | Rate | Throughput | OK | Failed | p50 | p95 | p99 | p999 | Worst-second p99 | Server CPU | Container CPU | Load generator | Busiest | CPU ms/op | Alloc/op | wow.query.busy (bulkhead) | Query bound | Errors |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| e1-probe1 | head | 1700.5/s | 1700.5/s | 51014 | 0 | 3.4 ms | 84.0 ms | 193.5 ms | n/a | 401.4 ms | 1.06 cores | kafka 50% · postgres 67% | 0.48 of 1 | server 1.06 | 1.32 | 87.5 KB | - | datasets 8 of 8 · default 2 of 5, lowered 0, pressed 0 s | - |
| e1-probe2 | head | 2550.8/s | 2550.8/s | 76524 | 0 | 39.2 ms | 315.4 ms | 462.8 ms | n/a | 643.1 ms | 0.98 cores | kafka 45% · postgres 61% | 0.62 of 1 | server 0.98 | 0.80 | 78.5 KB | - | datasets 8 of 8 · default 2 of 5, lowered 0, pressed 4 s | - |
| e1-probe3 | head | 2125.6/s | 2125.6/s | 63768 | 0 | 6.3 ms | 166.9 ms | 274.4 ms | n/a | 471.0 ms | 1.03 cores | kafka 49% · postgres 70% | 0.57 of 1 | server 1.03 | 1.05 | 84.9 KB | - | datasets 8 of 8 · default 2 of 5, lowered 0, pressed 2 s | - |
| e1-probe4 | head | 1913.1/s | 1913.1/s | 57393 | 0 | 6.6 ms | 148.5 ms | 218.1 ms | n/a | 335.9 ms | 0.99 cores | kafka 47% · postgres 64% | 0.52 of 1 | server 0.99 | 1.10 | 83.1 KB | - | datasets 8 of 8 · default 2 of 5, lowered 0, pressed 0 s | - |
| e1-probe5 | head | 1806.8/s | 1806.8/s | 54204 | 0 | 6.4 ms | 187.4 ms | 442.4 ms | n/a | 581.6 ms | 0.97 cores | kafka 50% · postgres 62% | 0.50 of 1 | server 0.97 | 1.16 | 84.7 KB | - | datasets 8 of 8 · default 2 of 5, lowered 0, pressed 0 s | - |
| e3-probe1 | head | 909.1/s | 909.1/s | 27273 | 0 | 17.0 ms | 246.8 ms | 598.0 ms | n/a | 864.3 ms | 0.98 cores | kafka 50% · postgres 77% | 0.31 of 1 | server 0.98 | 2.48 | 220.3 KB | - | datasets 8 of 8 · default 2 of 5, lowered 0, pressed 1 s | - |
| e3-probe2 | head | 454.5/s | 454.5/s | 13635 | 0 | 3.9 ms | 109.6 ms | 215.0 ms | n/a | 333.8 ms | 0.85 cores | kafka 49% · postgres 57% | 0.18 of 1 | server 0.85 | 4.21 | 239.9 KB | - | datasets 8 of 8 · default 2 of 5, lowered 0, pressed 0 s | - |
| e3-probe3 | head | 227.3/s | 227.3/s | 6819 | 0 | 3.0 ms | 146.4 ms | 274.4 ms | n/a | 356.4 ms | 0.51 cores | kafka 49% · postgres 31% | 0.14 of 1 | server 0.51 | 5.77 | 245.9 KB | - | datasets 8 of 8 · default 2 of 5, lowered 0, pressed 0 s | - |
| e3-probe4 | head | 113.6/s | 113.6/s | 3408 | 0 | 2.5 ms | 87.0 ms | 165.9 ms | n/a | 199.8 ms | 0.33 cores | kafka 49% · postgres 19% | 0.11 of 1 | kafka 0.49 | 8.89 | 267.0 KB | - | datasets 8 of 8 · default 2 of 5, lowered 0, pressed 0 s | - |
| e3-probe5 | head | 170.4/s | 170.4/s | 5111 | 0 | 11.0 ms | 203.8 ms | 325.6 ms | n/a | 602.1 ms | 0.35 cores | kafka 49% · postgres 22% | 0.12 of 1 | kafka 0.49 | 6.25 | 243.2 KB | - | datasets 8 of 8 · default 2 of 5, lowered 0, pressed 0 s | - |

| Scenario | Sustainable rate (≤1% errors, p99 ≤ 200 ms) | p50 | p99 | CPU ms/op | Saturation (closed loop) | Bracket |
| --- | --- | --- | --- | --- | --- | --- |
| E1 | **1700.5/s** | 3.4 ms | 193.5 ms | 1.32 | 3401.0/s | 1700.5–1806.8/s |
| E3 | **113.6/s** | 2.5 ms | 165.9 ms | 8.89 | 1818.1/s | 113.6–170.4/s |

| Run | Arm | Rate | Throughput | OK | Failed | p50 | p95 | p99 | p999 | Worst-second p99 | Server CPU | Container CPU | Load generator | Busiest | CPU ms/op | Alloc/op | wow.query.busy (bulkhead) | Query bound | Errors |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |

