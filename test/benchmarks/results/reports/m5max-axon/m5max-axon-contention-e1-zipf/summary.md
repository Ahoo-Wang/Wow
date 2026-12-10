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
| E1 zipf | ≥ 31528/s at 2048 (top step); ≥ 31160/s at 2048 (top step) | 5834/s at 512; 5692/s at 256 | ≥ 5.34–5.54 | 2.5% | wow higher |

The load generator used at most 3.05 of its 18 CPUs at a peak, **more than 1.6**; no Kafka ran, as neither server uses one.

Sustainable rates, apart from the peaks: the most a sweep's step did with p99 within 200 ms and no failure (`≥` at the sweep's top step).

| Sweep | wow | axon | wow/axon | A/A spread | Verdict |
| --- | --- | --- | --- | --- | --- |
| E1 zipf | 23187/s at 512 (p99 124.9 ms); 23137/s at 256 (p99 23.9 ms) | 5715/s at 256 (p99 160.8 ms); 5692/s at 256 (p99 174.1 ms) | 4.05–4.07 | 0.4% | wow higher |

**Correctness**: what each session's store held once its runs were done and the nodes quiet, against what the runs asked of it (stored, then expected: a range between the operations that reached their completion point and those sent, as one that timed out may still commit).

| Session | accounts opened | deposits stored | transfers stored | transfer amounts locked | transfers entered or refused | entries confirmed | refusals unlocked |
| --- | --- | --- | --- | --- | --- | --- | --- |
| 1-wow | 100000 (100000) | 4964436 (4964436–5078698) | 1 (1–1) | 1 (1) | 1 (1) | 1 (1) | 0 (0) |
| 1-axon | 100000 (100000) | 1391968 (1391968–1392679) | 1 (1–1) | 1 (1) | 1 (1) | 1 (1) | 0 (0) |
| 2-axon | 100000 (100000) | 1365926 (1365455–1366475) | 1 (1–1) | 1 (1) | 1 (1) | 1 (1) | 0 (0) |
| 2-wow | 100000 (100000) | 5682834 (5682781–5797725) | 1 (1–1) | 1 (1) | 1 (1) | 1 (1) | 0 (0) |

**Storage**: the store's tables after each session, their indexes and TOAST included.

| Session | Event rows | Events | Event table | Bytes per event | Snapshots | Snapshot table | Bytes per snapshot | Other tables |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 1-wow | 5064439 | 5064440 | 2812.2 MB | 582 | 100000 | 32.9 MB | 345 | 1.4 MB |
| 1-axon | 1491972 | 1491972 | 669.9 MB | 471 | 909 | 0.8 MB | 937 | 0.1 MB |
| 2-axon | 1465930 | 1465930 | 659.1 MB | 471 | 889 | 0.9 MB | 1041 | 0.1 MB |
| 2-wow | 5782837 | 5782838 | 3218.4 MB | 584 | 100000 | 32.9 MB | 345 | 1.4 MB |

**Startup**: each node from its launch to its first answer (the harness probes five times a second), its RSS then, and after the session's runs.

| Session | Ready after | RSS at ready | RSS after the runs |
| --- | --- | --- | --- |
| 1-wow | 2.2 s | 513.3 MB | 1504.5 MB |
| 1-axon | 1.1 s | 379.9 MB | 1601.8 MB |
| 2-axon | 1.1 s | 378.4 MB | 1576.0 MB |
| 2-wow | 2.2 s | 506.5 MB | 1482.4 MB |

The sweeps' steps (throughput, and p99 or the errors):

| Sweep | Arm | Peak | Stopped | 64 clients | 128 clients | 256 clients | 512 clients | 1024 clients | 2048 clients |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 1-wow-e1-zipf-sweep | wow | ≥ 31528/s at 2048 (top step) | more than 1% failed | - | - | - | 23187/s, p99 124.9 ms | 23307/s, p99 344.1 ms | 31528/s, 66830 errors |
| 1-axon-e1-zipf-sweep | axon | 5834/s at 512 | peaked below its top step | - | - | 5715/s, p99 160.8 ms | 5834/s, p99 264.2 ms | 4648/s, p99 819.2 ms | - |
| 2-axon-e1-zipf-sweep | axon | 5692/s at 256 | peaked below its top step | 5621/s, p99 38.4 ms | 4510/s, p99 109.6 ms | 5692/s, p99 174.1 ms | - | - | - |
| 2-wow-e1-zipf-sweep | wow | ≥ 31160/s at 2048 (top step) | more than 1% failed | - | - | 23137/s, p99 23.9 ms | 21266/s, p99 207.9 ms | 22884/s, p99 417.8 ms | 31160/s, 66582 errors |

The short steps that located them (3 s warm-up, 8 s measured), not part of the results:

| Sweep | Arm | 1 clients | 2 clients | 4 clients | 8 clients | 16 clients | 32 clients | 64 clients | 128 clients | 256 clients | 512 clients | 1024 clients | 2048 clients | 4096 clients |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 1-wow-e1-zipf-sweep | wow | 1316/s, p99 1.2 ms | 2022/s, p99 1.5 ms | 2070/s, p99 7.9 ms | 3979/s, p99 4.2 ms | 6315/s, p99 5.9 ms | 8786/s, p99 12.5 ms | 14414/s, p99 10.2 ms | 19793/s, p99 14.5 ms | 22223/s, p99 26.2 ms | 22848/s, p99 139.3 ms | 22243/s, p99 354.3 ms | 31728/s, 18343 errors | - |
| 1-axon-e1-zipf-sweep | axon | 1383/s, p99 1.1 ms | 2106/s, p99 1.3 ms | 2694/s, p99 5.4 ms | 4741/s, p99 4.8 ms | 5915/s, p99 8.9 ms | 4984/s, p99 27.5 ms | 5985/s, p99 26.2 ms | 6124/s, p99 45.3 ms | 4664/s, p99 426.0 ms | 6160/s, p99 166.9 ms | 6026/s, p99 261.1 ms | 3593/s, p99 1605.6 ms | 1891/s, p99 2637.8 ms |
| 2-axon-e1-zipf-sweep | axon | 515/s, p99 4.1 ms | 1843/s, p99 4.0 ms | 3058/s, p99 4.8 ms | 1767/s, p99 18.8 ms | 4158/s, p99 17.4 ms | 5178/s, p99 25.6 ms | 6044/s, p99 28.4 ms | 6168/s, p99 43.5 ms | 3712/s, p99 421.9 ms | 6152/s, p99 165.9 ms | 6125/s, p99 245.8 ms | 4551/s, p99 1523.7 ms | 5885/s, p99 856.1 ms |
| 2-wow-e1-zipf-sweep | wow | 1333/s, p99 1.1 ms | 2013/s, p99 1.5 ms | 1864/s, p99 8.6 ms | 3864/s, p99 5.0 ms | 6348/s, p99 5.8 ms | 8093/s, p99 14.3 ms | 7402/s, p99 23.9 ms | 15139/s, p99 22.3 ms | 22120/s, p99 25.1 ms | 23083/s, p99 167.9 ms | 26236/s, p99 233.5 ms | 31922/s, 17980 errors | - |

| Run | Arm | Rate | Throughput | OK | Failed | p50 | p95 | p99 | p999 | Worst-second p99 | Server CPU | Container CPU | Load generator | Busiest | CPU ms/op | Alloc/op | wow.query.busy (bulkhead) | Query bound | Published stream | Store maintenance | Store latency | Errors |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |

