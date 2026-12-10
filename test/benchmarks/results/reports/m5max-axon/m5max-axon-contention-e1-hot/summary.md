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
| E1 hot | ≥ 33733/s at 2048 (top step); ≥ 33770/s at 2048 (top step) | 2296/s at 256; 2359/s at 128 | ≥ 14.30–14.71 | 2.7% | wow higher |

The load generator used at most 5.32 of its 18 CPUs at a peak, **more than 1.6**; no Kafka ran, as neither server uses one.

Sustainable rates, apart from the peaks: the most a sweep's step did with p99 within 200 ms and no failure (`≥` at the sweep's top step).

| Sweep | wow | axon | wow/axon | A/A spread | Verdict |
| --- | --- | --- | --- | --- | --- |
| E1 hot | 14319/s at 512 (p99 128.0 ms); 16117/s at 1024 (p99 182.3 ms) | 2073/s at 64 (p99 139.3 ms); 2359/s at 128 (p99 171.0 ms) | 6.07–7.77 | 13.8% | wow higher |

**Correctness**: what each session's store held once its runs were done and the nodes quiet, against what the runs asked of it (stored, then expected: a range between the operations that reached their completion point and those sent, as one that timed out may still commit).

| Session | accounts opened | deposits stored | transfers stored | transfer amounts locked | transfers entered or refused | entries confirmed | refusals unlocked |
| --- | --- | --- | --- | --- | --- | --- | --- |
| 1-wow | 100000 (100000) | 3987947 (3987877–5590118) | 1 (1–1) | 1 (1) | 1 (1) | 1 (1) | 0 (0) |
| 1-axon | 100000 (100000) | 637305 (637305–637305) | 1 (1–1) | 1 (1) | 1 (1) | 1 (1) | 0 (0) |
| 2-axon | 100000 (100000) | 680885 (680885–680885) | 1 (1–1) | 1 (1) | 1 (1) | 1 (1) | 0 (0) |
| 2-wow | 100000 (100000) | 4461975 (4461975–6067319) | 1 (1–1) | 1 (1) | 1 (1) | 1 (1) | 0 (0) |

**Storage**: the store's tables after each session, their indexes and TOAST included.

| Session | Event rows | Events | Event table | Bytes per event | Snapshots | Snapshot table | Bytes per snapshot | Other tables |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 1-wow | 4087950 | 4087951 | 2237.7 MB | 574 | 100000 | 35.3 MB | 370 | 1.2 MB |
| 1-axon | 737309 | 737309 | 333.1 MB | 474 | 1 | 0.3 MB | 278528 | 0.0 MB |
| 2-axon | 780889 | 780889 | 353.1 MB | 474 | 1 | 0.3 MB | 278528 | 0.0 MB |
| 2-wow | 4561978 | 4561979 | 2506.9 MB | 576 | 100000 | 35.5 MB | 373 | 1.4 MB |

**Startup**: each node from its launch to its first answer (the harness probes five times a second), its RSS then, and after the session's runs.

| Session | Ready after | RSS at ready | RSS after the runs |
| --- | --- | --- | --- |
| 1-wow | 2.0 s | 517.5 MB | 1495.4 MB |
| 1-axon | 1.1 s | 370.8 MB | 1595.0 MB |
| 2-axon | 1.1 s | 368.3 MB | 1606.4 MB |
| 2-wow | 2.0 s | 502.2 MB | 1503.0 MB |

The sweeps' steps (throughput, and p99 or the errors):

| Sweep | Arm | Peak | Stopped | 64 clients | 128 clients | 256 clients | 512 clients | 1024 clients | 2048 clients |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 1-wow-e1-hot-sweep | wow | ≥ 33733/s at 2048 (top step) | more than 1% failed | - | - | - | 14319/s, p99 128.0 ms | 15729/s, p99 201.7 ms | 33733/s, 936240 errors |
| 1-axon-e1-hot-sweep | axon | 2296/s at 256 | peaked below its top step | 2073/s, p99 139.3 ms | 2043/s, p99 282.6 ms | 2296/s, p99 481.3 ms | - | - | - |
| 2-axon-e1-hot-sweep | axon | 2359/s at 128 | peaked below its top step | 2200/s, p99 119.8 ms | 2359/s, p99 171.0 ms | 2348/s, p99 417.8 ms | - | - | - |
| 2-wow-e1-hot-sweep | wow | ≥ 33770/s at 2048 (top step) | more than 1% failed | - | 11266/s, p99 34.3 ms | 14946/s, p99 56.1 ms | - | 16117/s, p99 182.3 ms | 33770/s, 940098 errors |

The short steps that located them (3 s warm-up, 8 s measured), not part of the results:

| Sweep | Arm | 1 clients | 2 clients | 4 clients | 8 clients | 16 clients | 32 clients | 64 clients | 128 clients | 256 clients | 512 clients | 1024 clients | 2048 clients | 4096 clients |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 1-wow-e1-hot-sweep | wow | 1335/s, p99 1.1 ms | 1854/s, p99 1.9 ms | 1932/s, p99 8.3 ms | 3662/s, p99 4.3 ms | 5942/s, p99 5.5 ms | 7110/s, p99 16.3 ms | 6432/s, p99 31.1 ms | 16570/s, p99 17.5 ms | 15723/s, p99 46.3 ms | 16650/s, p99 69.6 ms | 16362/s, p99 164.9 ms | 34773/s, 258942 errors | - |
| 1-axon-e1-hot-sweep | axon | 1335/s, p99 1.2 ms | 1941/s, p99 1.6 ms | 1871/s, p99 10.2 ms | 2347/s, p99 8.4 ms | 2454/s, p99 20.0 ms | 1506/s, p99 212.0 ms | 2452/s, p99 50.7 ms | 2525/s, p99 76.3 ms | 1336/s, p99 704.5 ms | 663/s, p99 1122.3 ms | 650/s, p99 1933.3 ms | 2441/s, p99 3014.7 ms | 2380/s, p99 1818.6 ms |
| 2-axon-e1-hot-sweep | axon | 1343/s, p99 1.2 ms | 1942/s, p99 1.6 ms | 1832/s, p99 10.5 ms | 686/s, p99 187.4 ms | 2428/s, p99 20.0 ms | 1930/s, p99 91.6 ms | 2475/s, p99 45.3 ms | 2480/s, p99 77.3 ms | 1822/s, p99 647.2 ms | 2475/s, p99 294.9 ms | 2477/s, p99 505.9 ms | 2042/s, p99 2342.9 ms | 2423/s, p99 1794.0 ms |
| 2-wow-e1-hot-sweep | wow | 1342/s, p99 1.1 ms | 1859/s, p99 1.9 ms | 1939/s, p99 8.1 ms | 3699/s, p99 4.2 ms | 6000/s, p99 5.3 ms | 6684/s, p99 16.8 ms | 13564/s, p99 10.0 ms | 16775/s, p99 16.8 ms | 12459/s, p99 68.6 ms | 8974/s, p99 292.9 ms | 9262/s, p99 380.9 ms | 34886/s, 259601 errors | - |

| Run | Arm | Rate | Throughput | OK | Failed | p50 | p95 | p99 | p999 | Worst-second p99 | Server CPU | Container CPU | Load generator | Busiest | CPU ms/op | Alloc/op | wow.query.busy (bulkhead) | Query bound | Published stream | Store maintenance | Store latency | Errors |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |

