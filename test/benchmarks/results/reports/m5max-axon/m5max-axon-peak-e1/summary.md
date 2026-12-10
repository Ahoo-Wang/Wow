## m5max-axon-peak@100k

The industry comparison on the M5 Max: Wow with no bus (wow.transport=none) against Axon Framework 4 on one PostgreSQL, one node each, W A A W: closed-loop sweeps of E1 and E3 to their peaks, then each at half of its own sustainable rate.

Mode: clean.

E1 and E3, uniform keys over 100000 accounts; warm-up 20 s, measured 40 s in open loop, sweeps of 30 s steps after 10 s, the concurrency ×2 a step to 4096 and on while it rises, to 12288 at most, located first with 8 s steps after 3 s and measured at full length around the peak and the sustainable rate, a failing step ending after 10 s; 2 round(s) of one session per arm, ABBA. Runner: unknown, ? cores.

Primed: each session touched each of the 100000 accounts once after seeding, untimed (5–16 s); every run on it first waited until the nodes were quiet (4–9 s).

- `wow`: build 1e79800e1f

Sessions, in order: 1-wow, 1-axon, 2-axon, 2-wow.

**Peak**: how much each handles at most. Each sweep's closed-loop peak and the clients it was at, in session order; wow/axon from the lowest wow peak over the highest axon peak to the highest over the lowest. `≥` marks a lower bound: a peak at the sweep's top step or at the load generator's limit, and a ratio from such a peak. The A/A spread is the larger of the two arms' spreads between their own sessions on this runner; a ratio within it is level.

| Sweep | wow | axon | wow/axon | A/A spread | Verdict |
| --- | --- | --- | --- | --- | --- |
| E1 | 45866/s at 2048; 46528/s at 2048 | 7221/s at 256; 7127/s at 128 | 6.35–6.53 | 1.4% | wow higher |

The load generator used at most 3.75 of its 18 CPUs at a peak, **more than 1.6**; no Kafka ran, as neither server uses one.

Sustainable rates, apart from the peaks: the most a sweep's step did with p99 within 200 ms and no failure (`≥` at the sweep's top step).

| Sweep | wow | axon | wow/axon | A/A spread | Verdict |
| --- | --- | --- | --- | --- | --- |
| E1 | 45866/s at 2048 (p99 82.9 ms); 46528/s at 2048 (p99 79.9 ms) | 7221/s at 256 (p99 151.6 ms); 7127/s at 128 (p99 56.1 ms) | 6.35–6.53 | 1.4% | wow higher |

**Own share**: with the same headroom, each one's latency and cost per command. Each arm at 50% of the sustainable rate its own sweep found in the session, after the sweeps, in session order.

| Scenario | Metric | wow | axon |
| --- | --- | --- | --- |
| E1 | Rate | 22933/s, 23264/s | 3611/s, 3564/s |
| E1 | Throughput | 22174.0/s, 22817.8/s | 3496.9/s, 3339.8/s |
| E1 | Kept up | **no**, **no** | **no**, **no** |
| E1 | Failed | 30358, 17855 | 4553, 8949 |
| E1 | p50 | 11.33 ms, 11.46 ms | 1.28 ms, 1.40 ms |
| E1 | p99 | 164.9 ms, 146.4 ms | 897.0 ms, 917.5 ms |
| E1 | Node CPU ms/op | 0.164, 0.165 | 0.272, 0.273 |
| E1 | PostgreSQL CPU ms/op | 0.058, 0.059 | 0.156, 0.151 |
| E1 | PostgreSQL transactions/op | 0.08, 0.08 | 1.65, 1.51 |
| E1 | PostgreSQL WAL bytes/op | 1.2 KB, 1.1 KB | 697 B, 679 B |
| E1 | Node alloc/op | 65.2 KB, 66.1 KB | 83.8 KB, 84.7 KB |
| E1 | Node GC time | 1.1%, 1.1% | 0.6%, 0.7% |
| E1 | Node RSS max | -, - | -, - |

**Correctness**: what each session's store held once its runs were done and the nodes quiet, against what the runs asked of it (stored, then expected: a range between the operations that reached their completion point and those sent, as one that timed out may still commit).

| Session | accounts opened | deposits stored | transfers stored | transfer amounts locked | transfers entered or refused | entries confirmed | refusals unlocked |
| --- | --- | --- | --- | --- | --- | --- | --- |
| 1-wow | 100000 (100000) | 9451930 (9451359–9454411) | 1 (1–1) | 1 (1) | 1 (1) | 1 (1) | 0 (0) |
| 1-axon | 100000 (100000) | 1925299 (1924982–1927797) | 1 (1–1) | 1 (1) | 1 (1) | 1 (1) | 0 (0) |
| 2-axon | 100000 (100000) | 2105892 (2105892–2106263) | 1 (1–1) | 1 (1) | 1 (1) | 1 (1) | 0 (0) |
| 2-wow | 100000 (100000) | 7832102 (7832102–7833352) | 1 (1–1) | 1 (1) | 1 (1) | 1 (1) | 0 (0) |

**Storage**: the store's tables after each session, their indexes and TOAST included.

| Session | Event rows | Events | Event table | Bytes per event | Snapshots | Snapshot table | Bytes per snapshot | Other tables |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 1-wow | 9551933 | 9551934 | 5203.8 MB | 571 | 100000 | 40.2 MB | 421 | 1.2 MB |
| 1-axon | 2025303 | 2025303 | 894.4 MB | 463 | 0 | 0.0 MB | - | 0.1 MB |
| 2-axon | 2205896 | 2205896 | 970.1 MB | 461 | 0 | 0.0 MB | - | 0.1 MB |
| 2-wow | 7932105 | 7932106 | 4340.9 MB | 574 | 100000 | 40.7 MB | 427 | 1.5 MB |

**Startup**: each node from its launch to its first answer (the harness probes five times a second), its RSS then, and after the session's runs.

| Session | Ready after | RSS at ready | RSS after the runs |
| --- | --- | --- | --- |
| 1-wow | 2.0 s | 504.1 MB | 1522.0 MB |
| 1-axon | 2.2 s | 383.6 MB | 1574.1 MB |
| 2-axon | 1.1 s | 376.5 MB | 1612.3 MB |
| 2-wow | 2.2 s | 528.8 MB | 1513.0 MB |

The sweeps' steps (throughput, and p99 or the errors):

| Sweep | Arm | Peak | Stopped | 128 clients | 256 clients | 512 clients | 1024 clients | 2048 clients | 4096 clients |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 1-wow-e1-sweep | wow | 45866/s at 2048 | peaked below its top step | - | - | - | 44539/s, p99 40.7 ms | 45866/s, p99 82.9 ms | 39080/s, p99 186.4 ms |
| 1-axon-e1-sweep | axon | 7221/s at 256 | peaked below its top step | - | 7221/s, p99 151.6 ms | 6770/s, p99 364.5 ms | 7158/s, p99 524.3 ms | - | - |
| 2-axon-e1-sweep | axon | 7127/s at 128 | peaked below its top step | 7127/s, p99 56.1 ms | 6610/s, p99 257.0 ms | 5586/s, p99 401.4 ms | 6092/s, p99 602.1 ms | - | - |
| 2-wow-e1-sweep | wow | 46528/s at 2048 | peaked below its top step | - | - | - | - | 46528/s, p99 79.9 ms | 40685/s, p99 188.4 ms |

The short steps that located them (3 s warm-up, 8 s measured), not part of the results:

| Sweep | Arm | 1 clients | 2 clients | 4 clients | 8 clients | 16 clients | 32 clients | 64 clients | 128 clients | 256 clients | 512 clients | 1024 clients | 2048 clients | 4096 clients |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 1-wow-e1-sweep | wow | 1281/s, p99 1.3 ms | 2065/s, p99 1.3 ms | 1908/s, p99 8.8 ms | 4319/s, p99 3.6 ms | 7176/s, p99 4.5 ms | 8811/s, p99 12.7 ms | 8981/s, p99 20.4 ms | 16778/s, p99 16.8 ms | 26371/s, p99 17.4 ms | 37150/s, p99 24.8 ms | 46120/s, p99 43.3 ms | 49253/s, p99 67.1 ms | 45323/s, p99 145.4 ms |
| 1-axon-e1-sweep | axon | 1378/s, p99 1.2 ms | 2150/s, p99 1.3 ms | 2866/s, p99 5.1 ms | 4996/s, p99 4.4 ms | 7215/s, p99 4.1 ms | 5915/s, p99 20.0 ms | 7631/s, p99 20.6 ms | 7640/s, p99 40.7 ms | 5559/s, p99 342.0 ms | 7893/s, p99 142.3 ms | 7925/s, p99 212.0 ms | 5296/s, p99 1196.0 ms | 4522/s, p99 1892.4 ms |
| 2-axon-e1-sweep | axon | 507/s, p99 4.1 ms | 979/s, p99 5.5 ms | 3005/s, p99 5.1 ms | 5657/s, p99 2.8 ms | 7314/s, p99 3.9 ms | 5349/s, p99 21.1 ms | 7716/s, p99 20.5 ms | 7811/s, p99 39.4 ms | 4970/s, p99 405.5 ms | 7931/s, p99 139.3 ms | 7875/s, p99 217.1 ms | 5029/s, p99 1212.4 ms | 7456/s, p99 651.3 ms |
| 2-wow-e1-sweep | wow | 1270/s, p99 1.4 ms | 1982/s, p99 1.5 ms | 2027/s, p99 8.1 ms | 4197/s, p99 3.6 ms | 7037/s, p99 4.6 ms | 8803/s, p99 11.8 ms | 15601/s, p99 8.0 ms | 19823/s, p99 11.6 ms | 23742/s, p99 20.4 ms | 36186/s, p99 22.9 ms | 44817/s, p99 38.1 ms | 48006/s, p99 76.3 ms | 45169/s, p99 150.5 ms |

| Run | Arm | Rate | Throughput | OK | Failed | p50 | p95 | p99 | p999 | Worst-second p99 | Server CPU | Container CPU | Load generator | Busiest | CPU ms/op | Alloc/op | wow.query.busy (bulkhead) | Query bound | Published stream | Store maintenance | Store latency | Errors |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 1-wow-e1-own | wow | 22932.9/s | 22174.0/s | 886958 | 30358 | 11.3 ms | 69.6 ms | 164.9 ms | n/a | 202.8 ms | 3.65 cores | postgres 128% | 2.88 of 18 | server 3.65 | 0.22 | 65.2 KB | - | - | - | PostgreSQL checkpoints (requested) 1 | 1.05 ms/sync | generator-overload 30358 |
| 1-axon-e1-own | axon | 3610.7/s | 3496.9/s | 139875 | 4553 | 1.3 ms | 712.7 ms | 897.0 ms | n/a | 1122.3 ms | 0.95 cores | postgres 55% | 0.69 of 18 | server 0.95 | 0.43 | 83.8 KB | - | - | - | PostgreSQL autovacuums 1, PostgreSQL autoanalyzes 2 | 0.58 ms/sync | generator-overload 4553 |
| 2-axon-e1-own | axon | 3563.5/s | 3339.8/s | 133591 | 8949 | 1.4 ms | 806.9 ms | 917.5 ms | n/a | 1105.9 ms | 0.91 cores | postgres 51% | 0.70 of 18 | server 0.91 | 0.42 | 84.7 KB | - | - | - | PostgreSQL autoanalyzes 2 | 0.68 ms/sync | generator-overload 8949 |
| 2-wow-e1-own | wow | 23264.2/s | 22817.8/s | 912713 | 17855 | 11.5 ms | 29.7 ms | 146.4 ms | n/a | 292.9 ms | 3.76 cores | postgres 136% | 2.91 of 18 | server 3.76 | 0.22 | 66.1 KB | - | - | - | PostgreSQL autovacuums 5, PostgreSQL autoanalyzes 6 | 0.97 ms/sync | generator-overload 17855 |

Anomalies:

| Suite | Run | Context | Anomaly | Detail |
| --- | --- | --- | --- | --- |
| m5max-axon-peak@100k | 1-wow-e1-own/1-axon-e1-own | pairs | **store checkpoint in one arm's window** | 1-wow-e1-own 1 checkpoint(s), 1-axon-e1-own 0 |
| m5max-axon-peak@100k | 1-wow-e1-own/1-axon-e1-own | pairs | **store latency differs between the arms** | per sync: 1-wow-e1-own 1.05 ms, 1-axon-e1-own 0.58 ms |
| m5max-axon-peak@100k | 2-wow-e1-own/2-axon-e1-own | pairs | **store latency differs between the arms** | per sync: 2-wow-e1-own 0.97 ms, 2-axon-e1-own 0.68 ms |
| m5max-axon-peak@100k | 1-wow-e1-own | steady | **unstable** | second half against first, beyond the default limits: p99 -86.1% (±50.0%) |
| m5max-axon-peak@100k | 1-wow-e1-own | steady | **generator-bound** | 30358 of 917316 not sent: the load generator's in-flight cap (2048, per-target ceiling) was full, not the node's error; the round is left out of the intervals |
| m5max-axon-peak@100k | 1-wow-e1-own | steady | **p99 > 10× p50** | p50 11.3 ms, p99 164.9 ms |
| m5max-axon-peak@100k | 1-axon-e1-own | steady | **generator-bound** | 4553 of 144428 not sent: the load generator's in-flight cap (2048, per-target ceiling) was full, not the node's error; the round is left out of the intervals |
| m5max-axon-peak@100k | 1-axon-e1-own | steady | **p99 > 10× p50** | p50 1.3 ms, p99 897.0 ms |
| m5max-axon-peak@100k | 2-axon-e1-own | steady | **generator-bound** | 8949 of 142540 not sent: the load generator's in-flight cap (2048, per-target ceiling) was full, not the node's error; the round is left out of the intervals |
| m5max-axon-peak@100k | 2-axon-e1-own | steady | **p99 > 10× p50** | p50 1.4 ms, p99 917.5 ms |
| m5max-axon-peak@100k | 2-wow-e1-own | steady | **generator-bound** | 17855 of 930568 not sent: the load generator's in-flight cap (2048, per-target ceiling) was full, not the node's error; the round is left out of the intervals |
| m5max-axon-peak@100k | 2-wow-e1-own | steady | **p99 > 10× p50** | p50 11.5 ms, p99 146.4 ms |

