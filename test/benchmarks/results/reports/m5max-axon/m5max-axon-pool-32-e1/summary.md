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
| E1 | 46260/s at 2048; 45593/s at 2048 | 14424/s at 512; 13130/s at 512 | 3.16–3.52 | 9.9% | wow-pool-32 higher |

The load generator used at most 3.66 of its 18 CPUs at a peak, **more than 1.6**; no Kafka ran, as neither server uses one.

Sustainable rates, apart from the peaks: the most a sweep's step did with p99 within 200 ms and no failure (`≥` at the sweep's top step).

| Sweep | wow-pool-32 | axon-pool-32 | wow-pool-32/axon-pool-32 | A/A spread | Verdict |
| --- | --- | --- | --- | --- | --- |
| E1 | 46260/s at 2048 (p99 76.8 ms); 45593/s at 2048 (p99 88.1 ms) | 14424/s at 512 (p99 127.0 ms); 13130/s at 512 (p99 178.2 ms) | 3.16–3.52 | 9.9% | wow-pool-32 higher |

**Correctness**: what each session's store held once its runs were done and the nodes quiet, against what the runs asked of it (stored, then expected: a range between the operations that reached their completion point and those sent, as one that timed out may still commit).

| Session | accounts opened | deposits stored | transfers stored | transfer amounts locked | transfers entered or refused | entries confirmed | refusals unlocked |
| --- | --- | --- | --- | --- | --- | --- | --- |
| 1-wow-pool-32 | 100000 (100000) | 8018779 (8018757–8018932) | 1 (1–1) | 1 (1) | 1 (1) | 1 (1) | 0 (0) |
| 1-axon-pool-32 | 100000 (100000) | 2725044 (2725044–2726063) | 1 (1–1) | 1 (1) | 1 (1) | 1 (1) | 0 (0) |
| 2-axon-pool-32 | 100000 (100000) | 2322354 (2322088–2324443) | 1 (1–1) | 1 (1) | 1 (1) | 1 (1) | 0 (0) |
| 2-wow-pool-32 | 100000 (100000) | 8224668 (8224613–8224977) | 1 (1–1) | 1 (1) | 1 (1) | 1 (1) | 0 (0) |

**Storage**: the store's tables after each session, their indexes and TOAST included.

| Session | Event rows | Events | Event table | Bytes per event | Snapshots | Snapshot table | Bytes per snapshot | Other tables |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 1-wow-pool-32 | 8118782 | 8118783 | 4444.0 MB | 574 | 100000 | 42.7 MB | 448 | 1.2 MB |
| 1-axon-pool-32 | 2825048 | 2825048 | 1223.6 MB | 454 | 0 | 0.0 MB | - | 0.2 MB |
| 2-axon-pool-32 | 2422358 | 2422358 | 1057.5 MB | 458 | 0 | 0.0 MB | - | 0.2 MB |
| 2-wow-pool-32 | 8324671 | 8324672 | 4550.6 MB | 573 | 100000 | 43.4 MB | 455 | 1.0 MB |

**Startup**: each node from its launch to its first answer (the harness probes five times a second), its RSS then, and after the session's runs.

| Session | Ready after | RSS at ready | RSS after the runs |
| --- | --- | --- | --- |
| 1-wow-pool-32 | 2.0 s | 517.5 MB | 1503.2 MB |
| 1-axon-pool-32 | 1.1 s | 381.5 MB | 1618.7 MB |
| 2-axon-pool-32 | 1.1 s | 388.2 MB | 1636.3 MB |
| 2-wow-pool-32 | 2.2 s | 481.3 MB | 1538.0 MB |

The sweeps' steps (throughput, and p99 or the errors):

| Sweep | Arm | Peak | Stopped | 512 clients | 1024 clients | 2048 clients | 4096 clients |
| --- | --- | --- | --- | --- | --- | --- | --- |
| 1-wow-pool-32-e1-sweep | wow-pool-32 | 46260/s at 2048 | peaked below its top step | - | 44208/s, p99 41.5 ms | 46260/s, p99 76.8 ms | 38884/s, p99 186.4 ms |
| 1-axon-pool-32-e1-sweep | axon-pool-32 | 14424/s at 512 | peaked below its top step | 14424/s, p99 127.0 ms | 12469/s, p99 288.8 ms | 8735/s, p99 536.6 ms | - |
| 2-axon-pool-32-e1-sweep | axon-pool-32 | 13130/s at 512 | peaked below its top step | 13130/s, p99 178.2 ms | 8828/s, p99 387.1 ms | - | - |
| 2-wow-pool-32-e1-sweep | wow-pool-32 | 45593/s at 2048 | peaked below its top step | - | 44364/s, p99 40.7 ms | 45593/s, p99 88.1 ms | 40100/s, p99 204.8 ms |

The short steps that located them (3 s warm-up, 8 s measured), not part of the results:

| Sweep | Arm | 1 clients | 2 clients | 4 clients | 8 clients | 16 clients | 32 clients | 64 clients | 128 clients | 256 clients | 512 clients | 1024 clients | 2048 clients | 4096 clients |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 1-wow-pool-32-e1-sweep | wow-pool-32 | 1312/s, p99 1.1 ms | 2035/s, p99 1.4 ms | 1946/s, p99 8.6 ms | 2075/s, p99 10.3 ms | 7090/s, p99 4.6 ms | 8422/s, p99 12.0 ms | 9084/s, p99 19.5 ms | 14966/s, p99 23.3 ms | 25319/s, p99 20.6 ms | 36632/s, p99 24.8 ms | 45598/s, p99 41.5 ms | 48673/s, p99 72.7 ms | 44420/s, p99 174.1 ms |
| 1-axon-pool-32-e1-sweep | axon-pool-32 | 1240/s, p99 2.5 ms | 2140/s, p99 1.3 ms | 2794/s, p99 5.4 ms | 5740/s, p99 2.0 ms | 6933/s, p99 5.3 ms | 7399/s, p99 14.2 ms | 13580/s, p99 19.2 ms | 14202/s, p99 34.0 ms | 10735/s, p99 242.7 ms | 8010/s, p99 325.6 ms | 14861/s, p99 156.7 ms | 13951/s, p99 290.8 ms | 13954/s, p99 409.6 ms |
| 2-axon-pool-32-e1-sweep | axon-pool-32 | 1354/s, p99 1.2 ms | 2150/s, p99 1.2 ms | 2832/s, p99 5.2 ms | 5699/s, p99 2.0 ms | 8697/s, p99 2.6 ms | 10491/s, p99 7.4 ms | 9676/s, p99 26.0 ms | 13963/s, p99 35.3 ms | 13302/s, p99 132.1 ms | 14929/s, p99 118.3 ms | 14779/s, p99 157.7 ms | 9938/s, p99 491.5 ms | 11707/s, p99 708.6 ms |
| 2-wow-pool-32-e1-sweep | wow-pool-32 | 1307/s, p99 1.2 ms | 2002/s, p99 1.4 ms | 2053/s, p99 7.6 ms | 3315/s, p99 7.2 ms | 7124/s, p99 4.5 ms | 9222/s, p99 11.8 ms | 15682/s, p99 8.0 ms | 19921/s, p99 11.5 ms | 25122/s, p99 19.1 ms | 36480/s, p99 26.8 ms | 46222/s, p99 35.8 ms | 48191/s, p99 76.8 ms | 44839/s, p99 161.8 ms |

| Run | Arm | Rate | Throughput | OK | Failed | p50 | p95 | p99 | p999 | Worst-second p99 | Server CPU | Container CPU | Load generator | Busiest | CPU ms/op | Alloc/op | wow.query.busy (bulkhead) | Query bound | Published stream | Store maintenance | Store latency | Errors |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |

