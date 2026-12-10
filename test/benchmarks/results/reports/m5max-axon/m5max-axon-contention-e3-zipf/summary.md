## m5max-axon-contention@100k

Contention on the M5 Max: E1 and E3 with Zipf keys and E1 on hot keys to their peaks, Wow with no bus against Axon Framework 4, W A A W.

Mode: clean.

E1 and E3, uniform keys over 100000 accounts; warm-up 20 s, measured 40 s in open loop, sweeps of 30 s steps after 10 s, the concurrency ×2 a step to 4096 and on while it rises, to 12288 at most, located first with 8 s steps after 3 s and measured at full length around the peak and the sustainable rate, a failing step ending after 10 s; 2 round(s) of one session per arm, ABBA. Runner: unknown, ? cores.

Primed: each session touched each of the 100000 accounts once after seeding, untimed; every run on it first waited until the nodes were quiet.

- `wow`: build 1e79800e1f

Sessions, in order: 1-wow, 1-axon, 2-axon, 2-wow.

**Peak**: how much each handles at most. Each sweep's closed-loop peak and the clients it was at, in session order; wow/axon from the lowest wow peak over the highest axon peak to the highest over the lowest. `≥` marks a lower bound: a peak at the sweep's top step or at the load generator's limit, and a ratio from such a peak. The A/A spread is the larger of the two arms' spreads between their own sessions on this runner; a ratio within it is level.

| Sweep | wow | axon | wow/axon | A/A spread | Verdict |
| --- | --- | --- | --- | --- | --- |
| E3 zipf | 2554/s at 4096; 2170/s at 4096 | 1696/s at 64; 1678/s at 64 | 1.28–1.52 | 17.7% | wow higher |

The load generator used at most 0.37 of its 18 CPUs at a peak; no Kafka ran, as neither server uses one.

Sustainable rates, apart from the peaks: the most a sweep's step did with p99 within 200 ms and no failure (`≥` at the sweep's top step).

| Sweep | wow | axon | wow/axon | A/A spread | Verdict |
| --- | --- | --- | --- | --- | --- |
| E3 zipf | 2424/s at 16 (p99 20.6 ms); 1664/s at 16 (p99 41.7 ms) | 1696/s at 64 (p99 193.5 ms); 1678/s at 64 (p99 198.7 ms) | 0.98–1.44 | 45.7% | level (within the A/A spread) |

**Correctness**: what each session's store held once its runs were done and the nodes quiet, against what the runs asked of it (stored, then expected: a range between the operations that reached their completion point and those sent, as one that timed out may still commit).

| Session | accounts opened | deposits stored | transfers stored | transfer amounts locked | transfers entered or refused | entries confirmed | refusals unlocked |
| --- | --- | --- | --- | --- | --- | --- | --- |
| 1-wow | 100000 (100000) | 100001 (100001–100001) | 611212 (597310–628115) | 611212 (611212) | 611212 (611212) | 611212 (611212) | 0 (0) |
| 1-axon | 100000 (100000) | 100001 (100001–100001) | 342456 (339854–343063) | 342456 (342456) | 342456 (342456) | 342456 (342456) | 0 (0) |
| 2-axon | 100000 (100000) | 100001 (100001–100001) | 385852 (383632–385900) | 385852 (385852) | 385852 (385852) | 385852 (385852) | 0 (0) |
| 2-wow | 100000 (100000) | 100001 (100001–100001) | 490092 (475475–500438) | 490092 (490092) | 490092 (490092) | 490092 (490092) | 0 (0) |

**Storage**: the store's tables after each session, their indexes and TOAST included.

| Session | Event rows | Events | Event table | Bytes per event | Snapshots | Snapshot table | Bytes per snapshot | Other tables |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 1-wow | 2033637 | 2644849 | 1478.5 MB | 586 | 100000 | 32.7 MB | 342 | 1.2 MB |
| 1-axon | 1569825 | 1569825 | 767.4 MB | 513 | 991 | 0.9 MB | 934 | 0.5 MB |
| 2-axon | 1743409 | 1743409 | 853.5 MB | 513 | 1098 | 1.0 MB | 977 | 0.3 MB |
| 2-wow | 1670277 | 2160369 | 1211.4 MB | 588 | 100000 | 32.9 MB | 345 | 1.2 MB |

**Startup**: each node from its launch to its first answer (the harness probes five times a second), its RSS then, and after the session's runs.

| Session | Ready after | RSS at ready | RSS after the runs |
| --- | --- | --- | --- |
| 1-wow | 2.0 s | 499.4 MB | 1525.6 MB |
| 1-axon | 1.1 s | 364.6 MB | 1602.1 MB |
| 2-axon | 1.1 s | 369.9 MB | 1643.8 MB |
| 2-wow | 2.0 s | 500.3 MB | 1540.4 MB |

The sweeps' steps (throughput, and p99 or the errors):

| Sweep | Arm | Peak | Stopped | 16 clients | 32 clients | 64 clients | 128 clients | 2048 clients | 4096 clients |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 1-wow-e3-zipf-sweep | wow | 2554/s at 4096 | the concurrency limit | 2424/s, p99 20.6 ms | 1433/s, p99 745.5 ms | - | - | - | 2554/s, 9809 errors |
| 1-axon-e3-zipf-sweep | axon | 1696/s at 64 | peaked below its top step | - | - | 1696/s, p99 193.5 ms | 1678/s, p99 405.5 ms | - | - |
| 2-axon-e3-zipf-sweep | axon | 1678/s at 64 | levelled off | - | - | 1678/s, p99 198.7 ms | 1673/s, p99 403.5 ms | 1146/s, 391 errors in 13 s | - |
| 2-wow-e3-zipf-sweep | wow | 2170/s at 4096 | the concurrency limit | 1664/s, p99 41.7 ms | 813/s, p99 647.2 ms | - | - | - | 2170/s, 9085 errors |

The short steps that located them (3 s warm-up, 8 s measured), not part of the results:

| Sweep | Arm | 1 clients | 2 clients | 4 clients | 8 clients | 16 clients | 32 clients | 64 clients | 128 clients | 256 clients | 512 clients | 1024 clients | 2048 clients | 4096 clients | 8192 clients |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 1-wow-e3-zipf-sweep | wow | 547/s, p99 2.3 ms | 741/s, p99 4.3 ms | 848/s, p99 19.2 ms | 1750/s, p99 9.2 ms | 2592/s, p99 18.4 ms | 1891/s, p99 174.1 ms | 1741/s, p99 436.2 ms | 2610/s, p99 348.2 ms | 1847/s, p99 1851.4 ms | 2606/s, p99 1876.0 ms | 2592/s, p99 2850.8 ms | 1326/s, p99 8323.1 ms | 3325/s, p99 7471.1 ms | 4109/s, p99 8257.5 ms |
| 1-axon-e3-zipf-sweep | axon | 503/s, p99 2.8 ms | 778/s, p99 4.2 ms | 1065/s, p99 13.3 ms | 1744/s, p99 13.4 ms | 1804/s, p99 35.8 ms | 1349/s, p99 255.0 ms | 1825/s, p99 189.4 ms | 1798/s, p99 399.4 ms | 1376/s, p99 2056.2 ms | 1720/s, p99 1630.2 ms | 1785/s, p99 3260.4 ms | 848/s, p99 8060.9 ms | 1070/s, p99 7798.8 ms | - |
| 2-axon-e3-zipf-sweep | axon | 166/s, p99 16.9 ms | 736/s, p99 4.9 ms | 1077/s, p99 13.3 ms | 1749/s, p99 12.2 ms | 1784/s, p99 36.4 ms | 1357/s, p99 254.0 ms | 1826/s, p99 189.4 ms | 1816/s, p99 397.3 ms | 980/s, p99 2605.1 ms | 1719/s, p99 1663.0 ms | 1789/s, p99 3244.0 ms | 1835/s, p99 4784.1 ms | 1901/s, p99 6979.6 ms | - |
| 2-wow-e3-zipf-sweep | wow | 502/s, p99 5.3 ms | 737/s, p99 4.2 ms | 849/s, p99 17.8 ms | 1767/s, p99 9.3 ms | 2572/s, p99 17.9 ms | 1809/s, p99 174.1 ms | 1037/s, p99 487.4 ms | 1030/s, p99 917.5 ms | 1719/s, p99 1802.2 ms | 1122/s, p99 3522.6 ms | 1208/s, p99 6029.3 ms | 1423/s, p99 8454.1 ms | 3296/s, p99 7536.6 ms | 4107/s, p99 8093.7 ms |

| Run | Arm | Rate | Throughput | OK | Failed | p50 | p95 | p99 | p999 | Worst-second p99 | Server CPU | Container CPU | Load generator | Busiest | CPU ms/op | Alloc/op | wow.query.busy (bulkhead) | Query bound | Published stream | Store maintenance | Store latency | Errors |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |

