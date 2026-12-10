## m5max-axon-peak@100k

The industry comparison on the M5 Max: Wow with no bus (wow.transport=none) against Axon Framework 4 on one PostgreSQL, one node each, W A A W: closed-loop sweeps of E1 and E3 to their peaks, then each at half of its own sustainable rate.

Mode: clean.

E1 and E3, uniform keys over 100000 accounts; warm-up 20 s, measured 40 s in open loop, sweeps of 30 s steps after 10 s, the concurrency ×2 a step to 4096 and on while it rises, to 12288 at most, located first with 8 s steps after 3 s and measured at full length around the peak and the sustainable rate, a failing step ending after 10 s; 2 round(s) of one session per arm, ABBA. Runner: unknown, ? cores.

Primed: each session touched each of the 100000 accounts once after seeding, untimed (5–19 s); every run on it first waited until the nodes were quiet (4–7 s).

- `wow`: build 1e79800e1f

Sessions, in order: 1-wow, 1-axon, 2-axon, 2-wow.

**Peak**: how much each handles at most. Each sweep's closed-loop peak and the clients it was at, in session order; wow/axon from the lowest wow peak over the highest axon peak to the highest over the lowest. `≥` marks a lower bound: a peak at the sweep's top step or at the load generator's limit, and a ratio from such a peak. The A/A spread is the larger of the two arms' spreads between their own sessions on this runner; a ratio within it is level.

| Sweep | wow | axon | wow/axon | A/A spread | Verdict |
| --- | --- | --- | --- | --- | --- |
| E3 | 11975/s at 512; 13395/s at 1024 | 2205/s at 32; 2202/s at 32 | 5.43–6.08 | 11.9% | wow higher |

The load generator used at most 1.15 of its 18 CPUs at a peak; no Kafka ran, as neither server uses one.

Sustainable rates, apart from the peaks: the most a sweep's step did with p99 within 200 ms and no failure (`≥` at the sweep's top step).

| Sweep | wow | axon | wow/axon | A/A spread | Verdict |
| --- | --- | --- | --- | --- | --- |
| E3 | 11975/s at 512 (p99 68.1 ms); 13395/s at 1024 (p99 116.2 ms) | 2205/s at 32 (p99 46.3 ms); 2202/s at 32 (p99 47.4 ms) | 5.43–6.08 | 11.9% | wow higher |

**Own share**: with the same headroom, each one's latency and cost per command. Each arm at 50% of the sustainable rate its own sweep found in the session, after the sweeps, in session order.

| Scenario | Metric | wow | axon |
| --- | --- | --- | --- |
| E3 | Rate | 5988/s, 6697/s | 1102/s, 1101/s |
| E3 | Throughput | 5263.9/s, 6146.6/s | 1102.3/s, 900.4/s |
| E3 | Kept up | **no**, **no** | yes, **no** |
| E3 | Failed | 28950, 22030 | 0, 8024 |
| E3 | p50 | 23.30 ms, 22.02 ms | 2.96 ms, 1613.82 ms |
| E3 | p99 | 835.6 ms, 622.6 ms | 610.3 ms, 9175.0 ms |
| E3 | Node CPU ms/op | 0.322, 0.321 | 0.911, 0.909 |
| E3 | PostgreSQL CPU ms/op | 0.180, 0.174 | 0.586, 0.493 |
| E3 | PostgreSQL transactions/op | 0.24, 0.23 | 5.87, 3.16 |
| E3 | PostgreSQL WAL bytes/op | 4.9 KB, 3.6 KB | 3.4 KB, 2.8 KB |
| E3 | Node alloc/op | 151.4 KB, 157.9 KB | 288.9 KB, 265.1 KB |
| E3 | Node GC time | 0.5%, 0.7% | 1.5%, 0.4% |
| E3 | Node RSS max | -, - | -, - |

**Correctness**: what each session's store held once its runs were done and the nodes quiet, against what the runs asked of it (stored, then expected: a range between the operations that reached their completion point and those sent, as one that timed out may still commit).

| Session | accounts opened | deposits stored | transfers stored | transfer amounts locked | transfers entered or refused | entries confirmed | refusals unlocked |
| --- | --- | --- | --- | --- | --- | --- | --- |
| 1-wow | 100000 (100000) | 100001 (100001–100001) | 2514935 (2514243–2689527) | 2514935 (2514935) | 2514935 (2514935) | 2514935 (2514935) | 0 (0) |
| 1-axon | 100000 (100000) | 100001 (100001–100001) | 569156 (569132–569190) | 569156 (569156) | 569156 (569156) | 569156 (569156) | 0 (0) |
| 2-axon | 100000 (100000) | 100001 (100001–100001) | 664515 (663767–664741) | 664515 (664515) | 664515 (664515) | 664515 (664515) | 0 (0) |
| 2-wow | 100000 (100000) | 100001 (100001–100001) | 2307422 (2307279–2476561) | 2307422 (2307422) | 2307422 (2307422) | 2307422 (2307422) | 0 (0) |

**Storage**: the store's tables after each session, their indexes and TOAST included.

| Session | Event rows | Events | Event table | Bytes per event | Snapshots | Snapshot table | Bytes per snapshot | Other tables |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 1-wow | 7744806 | 10259741 | 5616.6 MB | 574 | 100000 | 39.8 MB | 417 | 1.0 MB |
| 1-axon | 2476625 | 2476625 | 1184.8 MB | 502 | 32 | 0.1 MB | 2560 | 0.5 MB |
| 2-axon | 2858061 | 2858061 | 1363.6 MB | 500 | 84 | 0.1 MB | 1853 | 0.4 MB |
| 2-wow | 7122267 | 9429689 | 5152.4 MB | 573 | 100000 | 41.6 MB | 437 | 1.1 MB |

**Startup**: each node from its launch to its first answer (the harness probes five times a second), its RSS then, and after the session's runs.

| Session | Ready after | RSS at ready | RSS after the runs |
| --- | --- | --- | --- |
| 1-wow | 2.0 s | 538.8 MB | 1500.4 MB |
| 1-axon | 1.1 s | 374.7 MB | 1619.6 MB |
| 2-axon | 1.1 s | 361.6 MB | 1587.9 MB |
| 2-wow | 2.0 s | 502.7 MB | 1523.6 MB |

The sweeps' steps (throughput, and p99 or the errors):

| Sweep | Arm | Peak | Stopped | 16 clients | 32 clients | 64 clients | 128 clients | 512 clients | 1024 clients | 2048 clients |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 1-wow-e3-sweep | wow | 11975/s at 512 | more than 1% failed | - | - | - | - | 11975/s, p99 68.1 ms | 10215/s, p99 749.6 ms | 8370/s, p99 991.2 ms |
| 1-axon-e3-sweep | axon | 2205/s at 32 | peaked below its top step | - | 2205/s, p99 46.3 ms | 1881/s, p99 216.1 ms | 1550/s, p99 491.5 ms | - | - | - |
| 2-axon-e3-sweep | axon | 2202/s at 32 | peaked below its top step | 1616/s, p99 29.8 ms | 2202/s, p99 47.4 ms | 1880/s, p99 206.8 ms | - | 1098/s, p99 6881.3 ms | 2089/s, p99 6651.9 ms | - |
| 2-wow-e3-sweep | wow | 13395/s at 1024 | more than 1% failed | - | - | - | - | - | 13395/s, p99 116.2 ms | 10195/s, p99 786.4 ms |

The short steps that located them (3 s warm-up, 8 s measured), not part of the results:

| Sweep | Arm | 1 clients | 2 clients | 4 clients | 8 clients | 16 clients | 32 clients | 64 clients | 128 clients | 256 clients | 512 clients | 1024 clients | 2048 clients | 4096 clients |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 1-wow-e3-sweep | wow | 545/s, p99 2.4 ms | 773/s, p99 3.8 ms | 970/s, p99 16.2 ms | 1705/s, p99 14.1 ms | 3095/s, p99 9.3 ms | 4141/s, p99 20.9 ms | 4229/s, p99 115.7 ms | 6122/s, p99 127.5 ms | 11186/s, p99 37.1 ms | 13655/s, p99 59.4 ms | 14685/s, p99 113.2 ms | 13170/s, p99 337.9 ms | 10933/s, 105676 errors |
| 1-axon-e3-sweep | axon | 383/s, p99 6.7 ms | 791/s, p99 4.0 ms | 1163/s, p99 11.3 ms | 2010/s, p99 7.8 ms | 2315/s, p99 14.7 ms | 1870/s, p99 76.8 ms | 2417/s, p99 94.2 ms | 2404/s, p99 169.0 ms | 1922/s, p99 868.4 ms | 2394/s, p99 663.6 ms | 2381/s, p99 1663.0 ms | 1381/s, p99 5636.1 ms | 2029/s, p99 2818.0 ms |
| 2-axon-e3-sweep | axon | 344/s, p99 7.4 ms | 796/s, p99 4.0 ms | 1164/s, p99 10.6 ms | 2048/s, p99 7.4 ms | 2332/s, p99 15.0 ms | 1900/s, p99 72.2 ms | 876/s, p99 292.9 ms | 884/s, p99 692.2 ms | 1272/s, p99 761.9 ms | 2384/s, p99 741.4 ms | 2401/s, p99 974.8 ms | 1865/s, p99 4620.3 ms | 2028/s, p99 2998.3 ms |
| 2-wow-e3-sweep | wow | 544/s, p99 2.3 ms | 770/s, p99 3.8 ms | 939/s, p99 14.8 ms | 1969/s, p99 7.0 ms | 3152/s, p99 8.9 ms | 4278/s, p99 20.9 ms | 3876/s, p99 185.3 ms | 8687/s, p99 22.7 ms | 11132/s, p99 37.4 ms | 13286/s, p99 85.0 ms | 14536/s, p99 145.4 ms | 13502/s, p99 224.3 ms | 11347/s, 93688 errors |

| Run | Arm | Rate | Throughput | OK | Failed | p50 | p95 | p99 | p999 | Worst-second p99 | Server CPU | Container CPU | Load generator | Busiest | CPU ms/op | Alloc/op | wow.query.busy (bulkhead) | Query bound | Published stream | Store maintenance | Store latency | Errors |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 1-wow-e3-own | wow | 5987.6/s | 5263.9/s | 210554 | 28950 | 23.3 ms | 602.1 ms | 835.6 ms | n/a | 1081.3 ms | 1.70 cores | postgres 95% | 1.10 of 18 | server 1.70 | 0.50 | 151.4 KB | - | - | - | PostgreSQL checkpoints (requested) 1 | 1.88 ms/sync | generator-overload 28950 |
| 1-axon-e3-own | axon | 1102.3/s | 1102.3/s | 44092 | 0 | 3.0 ms | 171.0 ms | 610.3 ms | n/a | 794.6 ms | 1.00 cores | postgres 65% | 0.20 of 18 | server 1.00 | 1.50 | 288.9 KB | - | - | - | PostgreSQL autovacuums 1, PostgreSQL autoanalyzes 2 | 0.52 ms/sync | - |
| 2-axon-e3-own | axon | 1101.0/s | 900.4/s | 36016 | 8024 | 1613.8 ms | 6258.7 ms | 9175.0 ms | n/a | 9961.5 ms | 0.82 cores | postgres 44% | 0.19 of 18 | server 0.82 | 1.40 | 265.1 KB | - | - | - | PostgreSQL autovacuums 1, PostgreSQL autoanalyzes 3 | 1.47 ms/sync | generator-overload 7327 · http-504-timeout 697 |
| 2-wow-e3-own | wow | 6697.3/s | 6146.6/s | 245862 | 22030 | 22.0 ms | 438.3 ms | 622.6 ms | n/a | 815.1 ms | 1.98 cores | postgres 107% | 1.29 of 18 | server 1.98 | 0.50 | 157.9 KB | - | - | - | PostgreSQL autovacuums 4, PostgreSQL autoanalyzes 5 | 1.50 ms/sync | generator-overload 22030 |

Anomalies:

| Suite | Run | Context | Anomaly | Detail |
| --- | --- | --- | --- | --- |
| m5max-axon-peak@100k | 1-wow-e3-own/1-axon-e3-own | pairs | **store checkpoint in one arm's window** | 1-wow-e3-own 1 checkpoint(s), 1-axon-e3-own 0 |
| m5max-axon-peak@100k | 1-wow-e3-own/1-axon-e3-own | pairs | **store latency differs between the arms** | per sync: 1-wow-e3-own 1.88 ms, 1-axon-e3-own 0.52 ms |
| m5max-axon-peak@100k | 1-wow-e3-own | steady | **unstable** | second half against first, beyond the default limits: throughput -6.1% (±5.0%), p99 +103.6% (±50.0%) |
| m5max-axon-peak@100k | 1-wow-e3-own | steady | **generator-bound** | 28950 of 239504 not sent: the load generator's in-flight cap (2048, per-target ceiling) was full, not the node's error; the round is left out of the intervals |
| m5max-axon-peak@100k | 1-wow-e3-own | steady | **throughput dip** | 2 s below half the rate (lowest 1663/s) |
| m5max-axon-peak@100k | 1-wow-e3-own | steady | **p99 > 10× p50** | p50 23.3 ms, p99 835.6 ms |
| m5max-axon-peak@100k | 1-axon-e3-own | steady | **p99 > 10× p50** | p50 3.0 ms, p99 610.3 ms |
| m5max-axon-peak@100k | 2-axon-e3-own | steady | **unstable** | second half against first, beyond the default limits: p50 -57.8% (±25.0%) |
| m5max-axon-peak@100k | 2-axon-e3-own | steady | **generator-bound** | 7327 of 44040 not sent: the load generator's in-flight cap (2048, per-target ceiling) was full, not the node's error; the round is left out of the intervals |
| m5max-axon-peak@100k | 2-axon-e3-own | steady | **error spike** | 8024 of 44040 failed: generator-overload 7327 · http-504-timeout 697; generator-overload: 2048 in flight at most (per-target ceiling) |
| m5max-axon-peak@100k | 2-wow-e3-own | steady | **generator-bound** | 22030 of 267892 not sent: the load generator's in-flight cap (2048, per-target ceiling) was full, not the node's error; the round is left out of the intervals |
| m5max-axon-peak@100k | 2-wow-e3-own | steady | **p99 > 10× p50** | p50 22.0 ms, p99 622.6 ms |

