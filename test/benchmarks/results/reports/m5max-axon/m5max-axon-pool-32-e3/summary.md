## m5max-axon-pool-32@100k

Both pools at 32 connections instead of Spring Boot’s 10, on the M5 Max: E1 and E3 to their peaks, W A A W (Axon’s 16 processor threads share 10 connections by default).

Mode: clean.

E1 and E3, uniform keys over 100000 accounts; warm-up 20 s, measured 40 s in open loop, sweeps of 30 s steps after 10 s, the concurrency ×2 a step to 4096 and on while it rises, to 12288 at most, located first with 8 s steps after 3 s and measured at full length around the peak and the sustainable rate, a failing step ending after 10 s; 2 round(s) of one session per arm, ABBA. Runner: unknown, ? cores.

Primed: each session touched each of the 100000 accounts once after seeding, untimed; every run on it first waited until the nodes were quiet.

- `wow-pool-32`: build 1e79800e1f; spring.datasource.hikari.maximum-pool-size=32
- `axon-pool-32`: spring.datasource.hikari.maximum-pool-size=32

Sessions, in order: 1-wow-pool-32, 1-axon-pool-32, 2-axon-pool-32, 2-wow-pool-32.

**Peak**: how much each handles at most. Each sweep's closed-loop peak and the clients it was at, in session order; wow-pool-32/axon-pool-32 from the lowest wow-pool-32 peak over the highest axon-pool-32 peak to the highest over the lowest. `≥` marks a lower bound: a peak at the sweep's top step or at the load generator's limit, and a ratio from such a peak. The A/A spread is the larger of the two arms' spreads between their own sessions on this runner; a ratio within it is level.

| Sweep | wow-pool-32 | axon-pool-32 | wow-pool-32/axon-pool-32 | A/A spread | Verdict |
| --- | --- | --- | --- | --- | --- |
| E3 | 12985/s at 1024; 11414/s at 512 | 3515/s at 128; 3324/s at 1024 | 3.25–3.91 | 13.8% | wow-pool-32 higher |

The load generator used at most 1.12 of its 18 CPUs at a peak; no Kafka ran, as neither server uses one.

Sustainable rates, apart from the peaks: the most a sweep's step did with p99 within 200 ms and no failure (`≥` at the sweep's top step).

| Sweep | wow-pool-32 | axon-pool-32 | wow-pool-32/axon-pool-32 | A/A spread | Verdict |
| --- | --- | --- | --- | --- | --- |
| E3 | 12985/s at 1024 (p99 122.4 ms); 11414/s at 512 (p99 76.3 ms) | 3005/s at 64 (p99 114.7 ms); 3172/s at 32 (p99 32.0 ms) | 3.60–4.32 | 13.8% | wow-pool-32 higher |

**Correctness**: what each session's store held once its runs were done and the nodes quiet, against what the runs asked of it (stored, then expected: a range between the operations that reached their completion point and those sent, as one that timed out may still commit).

| Session | accounts opened | deposits stored | transfers stored | transfer amounts locked | transfers entered or refused | entries confirmed | refusals unlocked |
| --- | --- | --- | --- | --- | --- | --- | --- |
| 1-wow-pool-32 | 100000 (100000) | 100001 (100001–100001) | 1931375 (1930701–2106396) | 1931375 (1931375) | 1931375 (1931375) | 1931375 (1931375) | 0 (0) |
| 1-axon-pool-32 | 100000 (100000) | 100001 (100001–100001) | 696888 (696856–696913) | 696888 (696888) | 696888 (696888) | 696888 (696888) | 0 (0) |
| 2-axon-pool-32 | 100000 (100000) | 100001 (100001–100001) | 885708 (885588–886727) | 885708 (885708) | 885708 (885708) | 885708 (885708) | 0 (0) |
| 2-wow-pool-32 | 100000 (100000) | 100001 (100001–100001) | 2233343 (2233066–2423967) | 2233343 (2233343) | 2233343 (2233343) | 2233343 (2233343) | 0 (0) |

**Storage**: the store's tables after each session, their indexes and TOAST included.

| Session | Event rows | Events | Event table | Bytes per event | Snapshots | Snapshot table | Bytes per snapshot | Other tables |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 1-wow-pool-32 | 5994126 | 7925501 | 4327.5 MB | 573 | 100000 | 44.7 MB | 469 | 1.1 MB |
| 1-axon-pool-32 | 2987553 | 2987553 | 1428.4 MB | 501 | 98 | 0.1 MB | 1254 | 1.4 MB |
| 2-axon-pool-32 | 3742833 | 3742833 | 1802.5 MB | 505 | 445 | 0.3 MB | 700 | 1.5 MB |
| 2-wow-pool-32 | 6900030 | 9133373 | 5001.8 MB | 574 | 100000 | 41.6 MB | 436 | 1.1 MB |

**Startup**: each node from its launch to its first answer (the harness probes five times a second), its RSS then, and after the session's runs.

| Session | Ready after | RSS at ready | RSS after the runs |
| --- | --- | --- | --- |
| 1-wow-pool-32 | 2.0 s | 487.9 MB | 1503.2 MB |
| 1-axon-pool-32 | 1.1 s | 372.1 MB | 1631.6 MB |
| 2-axon-pool-32 | 1.1 s | 363.8 MB | 1596.5 MB |
| 2-wow-pool-32 | 2.2 s | 486.2 MB | 1531.3 MB |

The sweeps' steps (throughput, and p99 or the errors):

| Sweep | Arm | Peak | Stopped | 16 clients | 32 clients | 64 clients | 128 clients | 256 clients | 512 clients | 1024 clients | 2048 clients |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 1-wow-pool-32-e3-sweep | wow-pool-32 | 12985/s at 1024 | more than 1% failed | - | - | - | - | - | - | 12985/s, p99 122.4 ms | 10106/s, p99 790.5 ms |
| 1-axon-pool-32-e3-sweep | axon-pool-32 | 3515/s at 128 | peaked below its top step | - | - | 3005/s, p99 114.7 ms | 3515/s, p99 219.1 ms | 2826/s, p99 737.3 ms | - | - | - |
| 2-axon-pool-32-e3-sweep | axon-pool-32 | 3324/s at 1024 | peaked below its top step | 2680/s, p99 16.1 ms | 3172/s, p99 32.0 ms | 2023/s, p99 230.4 ms | - | - | 2834/s, p99 1892.4 ms | 3324/s, p99 3031.0 ms | - |
| 2-wow-pool-32-e3-sweep | wow-pool-32 | 11414/s at 512 | more than 1% failed | - | - | - | - | - | 11414/s, p99 76.3 ms | 10398/s, p99 663.6 ms | 8463/s, p99 884.7 ms |

The short steps that located them (3 s warm-up, 8 s measured), not part of the results:

| Sweep | Arm | 1 clients | 2 clients | 4 clients | 8 clients | 16 clients | 32 clients | 64 clients | 128 clients | 256 clients | 512 clients | 1024 clients | 2048 clients | 4096 clients |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 1-wow-pool-32-e3-sweep | wow-pool-32 | 547/s, p99 2.3 ms | 765/s, p99 3.9 ms | 868/s, p99 16.6 ms | 1970/s, p99 6.8 ms | 3127/s, p99 9.1 ms | 4151/s, p99 20.4 ms | 6778/s, p99 15.5 ms | 8330/s, p99 24.3 ms | 10981/s, p99 45.3 ms | 13104/s, p99 84.5 ms | 14382/s, p99 155.6 ms | 13331/s, p99 226.3 ms | 11275/s, 92513 errors |
| 1-axon-pool-32-e3-sweep | axon-pool-32 | 516/s, p99 2.7 ms | 799/s, p99 3.8 ms | 1053/s, p99 11.1 ms | 958/s, p99 23.7 ms | 1932/s, p99 34.0 ms | 3064/s, p99 38.7 ms | 3495/s, p99 64.5 ms | 3517/s, p99 175.1 ms | 2337/s, p99 573.4 ms | 2053/s, p99 700.4 ms | 2048/s, p99 1237.0 ms | 3465/s, p99 1695.7 ms | 3044/s, p99 2179.1 ms |
| 2-axon-pool-32-e3-sweep | axon-pool-32 | 261/s, p99 8.3 ms | 779/s, p99 3.9 ms | 1142/s, p99 11.5 ms | 2079/s, p99 7.1 ms | 2847/s, p99 14.1 ms | 2654/s, p99 46.8 ms | 1805/s, p99 248.8 ms | 1877/s, p99 376.8 ms | 3369/s, p99 397.3 ms | 3547/s, p99 614.4 ms | 3529/s, p99 1122.3 ms | 1961/s, p99 2523.1 ms | 1692/s, p99 3375.1 ms |
| 2-wow-pool-32-e3-sweep | wow-pool-32 | 556/s, p99 2.2 ms | 777/s, p99 3.7 ms | 892/s, p99 16.1 ms | 1984/s, p99 6.8 ms | 3169/s, p99 9.0 ms | 3971/s, p99 22.3 ms | 6719/s, p99 15.6 ms | 8285/s, p99 27.8 ms | 10978/s, p99 41.7 ms | 13315/s, p99 63.7 ms | 14591/s, p99 115.7 ms | 12934/s, p99 401.4 ms | 11603/s, 104266 errors |

| Run | Arm | Rate | Throughput | OK | Failed | p50 | p95 | p99 | p999 | Worst-second p99 | Server CPU | Container CPU | Load generator | Busiest | CPU ms/op | Alloc/op | wow.query.busy (bulkhead) | Query bound | Published stream | Store maintenance | Store latency | Errors |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |

