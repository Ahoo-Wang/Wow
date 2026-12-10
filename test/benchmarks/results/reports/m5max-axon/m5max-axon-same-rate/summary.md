## m5max-axon-same-rate@100k

The same work for both on the M5 Max: E1 and E3 at half of the lower arm’s peak, W A A W, for their latency and cost per command.

Mode: clean.

E1 and E3, uniform keys over 100000 accounts; warm-up 20 s, measured 40 s in open loop, sweeps of 30 s steps after 10 s, the concurrency ×2 a step to 4096 and on while it rises, to 12288 at most, located first with 8 s steps after 3 s and measured at full length around the peak and the sustainable rate, a failing step ending after 10 s; 2 round(s) of one session per arm, ABBA. Runner: unknown, ? cores.

Primed: each session touched each of the 100000 accounts once after seeding, untimed (5–16 s); every run on it first waited until the nodes were quiet (4–5 s).

- `wow`: build 1e79800e1f

Sessions, in order: 1-wow, 1-axon, 2-axon, 2-wow.

**Peak**: how much each handles at most. Each sweep's closed-loop peak and the clients it was at, in session order; wow/axon from the lowest wow peak over the highest axon peak to the highest over the lowest. `≥` marks a lower bound: a peak at the sweep's top step or at the load generator's limit, and a ratio from such a peak. The A/A spread is the larger of the two arms' spreads between their own sessions on this runner; a ratio within it is level.

| Sweep | wow | axon | wow/axon | A/A spread | Verdict |
| --- | --- | --- | --- | --- | --- |

Sustainable rates, apart from the peaks: the most a sweep's step did with p99 within 200 ms and no failure (`≥` at the sweep's top step).

| Sweep | wow | axon | wow/axon | A/A spread | Verdict |
| --- | --- | --- | --- | --- | --- |

**Same rate**: for the same work, whose latency and cost are lower. Both arms at one rate, before the sweeps (20 s warm-up, 40 s measured), in session order; kept up: at most 1% failed and at least 97% of the rate completed.

- E1 at 3600/s: no sweep here found a sustainable rate to set it against.
- E3 at 1100/s: no sweep here found a sustainable rate to set it against.

| Scenario | Metric | wow | axon |
| --- | --- | --- | --- |
| E1 | Rate | 3600/s, 3600/s | 3600/s, 3600/s |
| E1 | Throughput | 3600.0/s, 3600.0/s | 3349.3/s, 3448.1/s |
| E1 | Kept up | yes, yes | **no**, **no** |
| E1 | Failed | 0, 0 | 10030, 6076 |
| E1 | p50 | 2.16 ms, 4.06 ms | 1.30 ms, 1.29 ms |
| E1 | p99 | 98.3 ms, 100.9 ms | 966.7 ms, 827.4 ms |
| E1 | Node CPU ms/op | 0.313, 0.284 | 0.286, 0.283 |
| E1 | PostgreSQL CPU ms/op | 0.158, 0.144 | 0.150, 0.146 |
| E1 | PostgreSQL transactions/op | 1.01, 0.85 | 1.61, 1.57 |
| E1 | PostgreSQL WAL bytes/op | 1.2 KB, 1.2 KB | 675 B, 681 B |
| E1 | Node alloc/op | 85.7 KB, 82.6 KB | 78.5 KB, 83.3 KB |
| E1 | Node GC time | 0.2%, 0.2% | 1.2%, 1.3% |
| E1 | Node RSS max | -, - | -, - |
| E3 | Rate | 1100/s, 1100/s | 1100/s, 1100/s |
| E3 | Throughput | 1100.0/s, 1100.0/s | 1100.0/s, 1100.0/s |
| E3 | Kept up | yes, yes | yes, yes |
| E3 | Failed | 0, 0 | 0, 0 |
| E3 | p50 | 3.68 ms, 3.38 ms | 2.91 ms, 2.94 ms |
| E3 | p99 | 96.3 ms, 30.6 ms | 798.7 ms, 1269.8 ms |
| E3 | Node CPU ms/op | 1.068, 1.124 | 0.853, 0.838 |
| E3 | PostgreSQL CPU ms/op | 0.562, 0.593 | 0.555, 0.546 |
| E3 | PostgreSQL transactions/op | 3.99, 4.55 | 5.71, 5.55 |
| E3 | PostgreSQL WAL bytes/op | 4.2 KB, 4.4 KB | 3.3 KB, 3.3 KB |
| E3 | Node alloc/op | 232.7 KB, 241.1 KB | 287.8 KB, 287.7 KB |
| E3 | Node GC time | 0.1%, 0.2% | 1.3%, 1.3% |
| E3 | Node RSS max | -, - | -, - |

**Correctness**: what each session's store held once its runs were done and the nodes quiet, against what the runs asked of it (stored, then expected: a range between the operations that reached their completion point and those sent, as one that timed out may still commit).

| Session | accounts opened | deposits stored | transfers stored | transfer amounts locked | transfers entered or refused | entries confirmed | refusals unlocked |
| --- | --- | --- | --- | --- | --- | --- | --- |
| 1-wow | 100000 (100000) | 316001 (316001–316001) | 66001 (66001–66001) | 66001 (66001) | 66001 (66001) | 66001 (66001) | 0 (0) |
| 1-axon | 100000 (100000) | 305221 (305221–305221) | 66001 (66001–66001) | 66001 (66001) | 66001 (66001) | 66001 (66001) | 0 (0) |
| 2-axon | 100000 (100000) | 307675 (307675–307675) | 66001 (66001–66001) | 66001 (66001) | 66001 (66001) | 66001 (66001) | 0 (0) |
| 2-wow | 100000 (100000) | 316001 (316001–316001) | 66001 (66001–66001) | 66001 (66001) | 66001 (66001) | 66001 (66001) | 0 (0) |

**Storage**: the store's tables after each session, their indexes and TOAST included.

| Session | Event rows | Events | Event table | Bytes per event | Snapshots | Snapshot table | Bytes per snapshot | Other tables |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 1-wow | 614004 | 680005 | 385.2 MB | 594 | 100000 | 33.2 MB | 348 | 1.0 MB |
| 1-axon | 669225 | 669225 | 305.8 MB | 479 | 0 | 0.0 MB | - | 0.3 MB |
| 2-axon | 671679 | 671679 | 306.1 MB | 478 | 0 | 0.0 MB | - | 0.3 MB |
| 2-wow | 614004 | 680005 | 385.8 MB | 595 | 100000 | 33.3 MB | 349 | 1.1 MB |

**Startup**: each node from its launch to its first answer (the harness probes five times a second), its RSS then, and after the session's runs.

| Session | Ready after | RSS at ready | RSS after the runs |
| --- | --- | --- | --- |
| 1-wow | 2.0 s | 506.0 MB | 1350.8 MB |
| 1-axon | 1.1 s | 402.0 MB | 1600.4 MB |
| 2-axon | 1.1 s | 379.1 MB | 1570.9 MB |
| 2-wow | 2.0 s | 517.8 MB | 1327.4 MB |

The sweeps' steps (throughput, and p99 or the errors):


| Run | Arm | Rate | Throughput | OK | Failed | p50 | p95 | p99 | p999 | Worst-second p99 | Server CPU | Container CPU | Load generator | Busiest | CPU ms/op | Alloc/op | wow.query.busy (bulkhead) | Query bound | Published stream | Store maintenance | Store latency | Errors |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 1-wow-e1 | wow | 3600.0/s | 3600.0/s | 144000 | 0 | 2.2 ms | 18.0 ms | 98.3 ms | n/a | 127.0 ms | 1.13 cores | postgres 57% | 0.48 of 18 | server 1.13 | 0.47 | 85.7 KB | - | - | - | PostgreSQL autovacuums 5, PostgreSQL autoanalyzes 6 | 0.84 ms/sync | - |
| 1-wow-e3 | wow | 1100.0/s | 1100.0/s | 44000 | 0 | 3.7 ms | 17.3 ms | 96.3 ms | n/a | 136.2 ms | 1.18 cores | postgres 62% | 0.18 of 18 | server 1.18 | 1.63 | 232.7 KB | - | - | - | PostgreSQL autovacuums 4, PostgreSQL autoanalyzes 5 | 0.65 ms/sync | - |
| 1-axon-e1 | axon | 3600.0/s | 3349.3/s | 133970 | 10030 | 1.3 ms | 835.6 ms | 966.7 ms | n/a | 1163.3 ms | 0.96 cores | postgres 50% | 0.64 of 18 | server 0.96 | 0.44 | 78.5 KB | - | - | - | PostgreSQL autovacuums 1, PostgreSQL autoanalyzes 2 | 0.61 ms/sync | generator-overload 10030 |
| 1-axon-e3 | axon | 1100.0/s | 1100.0/s | 44000 | 0 | 2.9 ms | 319.5 ms | 798.7 ms | n/a | 1105.9 ms | 0.94 cores | postgres 61% | 0.19 of 18 | server 0.94 | 1.41 | 287.8 KB | - | - | - | PostgreSQL autovacuums 2, PostgreSQL autoanalyzes 2 | 0.52 ms/sync | - |
| 2-axon-e1 | axon | 3600.0/s | 3448.1/s | 137924 | 6076 | 1.3 ms | 720.9 ms | 827.4 ms | n/a | 954.4 ms | 0.98 cores | postgres 50% | 0.67 of 18 | server 0.98 | 0.43 | 83.3 KB | - | - | - | PostgreSQL autovacuums 1, PostgreSQL autoanalyzes 2 | 0.61 ms/sync | generator-overload 6076 |
| 2-axon-e3 | axon | 1100.0/s | 1100.0/s | 44000 | 0 | 2.9 ms | 958.5 ms | 1269.8 ms | n/a | 1499.1 ms | 0.92 cores | postgres 60% | 0.19 of 18 | server 0.92 | 1.38 | 287.7 KB | - | - | - | PostgreSQL autovacuums 2, PostgreSQL autoanalyzes 2 | 0.54 ms/sync | - |
| 2-wow-e1 | wow | 3600.0/s | 3600.0/s | 144000 | 0 | 4.1 ms | 44.8 ms | 100.9 ms | n/a | 120.8 ms | 1.02 cores | postgres 52% | 0.60 of 18 | server 1.02 | 0.43 | 82.6 KB | - | - | - | PostgreSQL autovacuums 5, PostgreSQL autoanalyzes 6 | 1.08 ms/sync | - |
| 2-wow-e3 | wow | 1100.0/s | 1100.0/s | 44000 | 0 | 3.4 ms | 11.3 ms | 30.6 ms | n/a | 155.6 ms | 1.24 cores | postgres 65% | 0.18 of 18 | server 1.24 | 1.72 | 241.1 KB | - | - | - | PostgreSQL autovacuums 4, PostgreSQL autoanalyzes 5 | 0.56 ms/sync | - |

Anomalies:

| Suite | Run | Context | Anomaly | Detail |
| --- | --- | --- | --- | --- |
| m5max-axon-same-rate@100k | 1-wow-e1/1-axon-e1 | pairs | **store latency differs between the arms** | per sync: 1-wow-e1 0.84 ms, 1-axon-e1 0.61 ms |
| m5max-axon-same-rate@100k | 2-wow-e1/2-axon-e1 | pairs | **store latency differs between the arms** | per sync: 2-wow-e1 1.08 ms, 2-axon-e1 0.61 ms |
| m5max-axon-same-rate@100k | 1-wow-e1 | steady | **unstable** | second half against first, beyond the default limits: p50 -66.8% (±25.0%) |
| m5max-axon-same-rate@100k | 1-wow-e1 | steady | **p99 > 10× p50** | p50 2.2 ms, p99 98.3 ms |
| m5max-axon-same-rate@100k | 1-wow-e3 | steady | **unstable** | second half against first, beyond the default limits: p50 +193.5% (±25.0%) |
| m5max-axon-same-rate@100k | 1-wow-e3 | steady | **p99 > 10× p50** | p50 3.7 ms, p99 96.3 ms |
| m5max-axon-same-rate@100k | 1-axon-e1 | steady | **unstable** | second half against first, beyond the default limits: throughput -13.9% (±5.0%), p50 +56873.1% (±25.0%) |
| m5max-axon-same-rate@100k | 1-axon-e1 | steady | **generator-bound** | 10030 of 144000 not sent: the load generator's in-flight cap (2048, per-target ceiling) was full, not the node's error; the round is left out of the intervals |
| m5max-axon-same-rate@100k | 1-axon-e1 | steady | **p99 > 10× p50** | p50 1.3 ms, p99 966.7 ms |
| m5max-axon-same-rate@100k | 1-axon-e3 | steady | **p99 > 10× p50** | p50 2.9 ms, p99 798.7 ms |
| m5max-axon-same-rate@100k | 2-axon-e1 | steady | **unstable** | second half against first, beyond the default limits: throughput +9.2% (±5.0%) |
| m5max-axon-same-rate@100k | 2-axon-e1 | steady | **generator-bound** | 6076 of 144000 not sent: the load generator's in-flight cap (2048, per-target ceiling) was full, not the node's error; the round is left out of the intervals |
| m5max-axon-same-rate@100k | 2-axon-e1 | steady | **p99 > 10× p50** | p50 1.3 ms, p99 827.4 ms |
| m5max-axon-same-rate@100k | 2-axon-e3 | steady | **p99 > 10× p50** | p50 2.9 ms, p99 1269.8 ms |
| m5max-axon-same-rate@100k | 2-wow-e1 | steady | **unstable** | second half against first, beyond the default limits: p50 -65.9% (±25.0%) |
| m5max-axon-same-rate@100k | 2-wow-e1 | steady | **p99 > 10× p50** | p50 4.1 ms, p99 100.9 ms |

