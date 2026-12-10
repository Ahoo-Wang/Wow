# V10 end-to-end benchmark (D224) on GitHub Actions

Head: `main` dff7918e2e50eeed16e6a945773893e4fd673c4d; V10 baseline: none; harness and load generator from local Apple M5 Max.

Tier: ?; coverage: m5max-axon-peak@100k, m5max-axon-same-rate@100k, m5max-axon-pool-32@100k, m5max-axon-contention@100k.

Measurement modes: clean: m5max-axon-peak@100k, m5max-axon-same-rate@100k, m5max-axon-pool-32@100k, m5max-axon-contention@100k. A clean run reads nothing beside its measurement in the warm-up and the measured phase but its edges; a diagnostic one runs the samplers each second. In both, every arm's servers count their overload and fallback signals and their query bounds once a second (bench.signals); measured on and off on one build, they cost nothing beyond noise (node CPU and allocation per operation within 1%). A ratio beyond its threshold in a clean run is repeated with `"mode": "diagnostic"` in bench-run.json on the same refs before its causes are read.

Each suite ran on one runner of its own (a sessions suite of several sweeps, each sweep in fresh sessions on one of its own), so only its ratios compare across suites; absolute numbers are that runner's. Ratios are b/a per pair (head/base): median (min–max, n pairs). Lower is better except throughput.

## Anomalies

Checks: a partition paused (D243), a tail read the store after a gap or an overflow (D249), a published stream asked for and never read, more than 1% errors, a measured second below half the rate, p99 above 10× p50 (when p99 ≥ 50 ms), a head allocating more than 5.0% more bytes per operation than its baseline. Errors, dips and tails are not checked where a run went past what the node keeps up with by design (probes, cliff steps that did not keep up).

| Suite | Run | Context | Anomaly | Detail |
| --- | --- | --- | --- | --- |
| m5max-axon-peak@100k | 1-wow-e1-own/1-axon-e1-own | pairs | **store checkpoint in one arm's window** | 1-wow-e1-own 1 checkpoint(s), 1-axon-e1-own 0 |
| m5max-axon-peak@100k | 1-wow-e3-own/1-axon-e1-own | pairs | **store checkpoint in one arm's window** | 1-wow-e3-own 1 checkpoint(s), 1-axon-e1-own 0 |
| m5max-axon-peak@100k | 1-wow-e1-own/1-axon-e1-own | pairs | **store latency differs between the arms** | per sync: 1-wow-e1-own 1.05 ms, 1-axon-e1-own 0.58 ms |
| m5max-axon-peak@100k | 2-wow-e1-own/2-axon-e1-own | pairs | **store latency differs between the arms** | per sync: 2-wow-e1-own 0.97 ms, 2-axon-e1-own 0.68 ms |
| m5max-axon-peak@100k | 1-wow-e3-own/1-axon-e1-own | pairs | **store latency differs between the arms** | per sync: 1-wow-e3-own 1.88 ms, 1-axon-e1-own 0.58 ms |
| m5max-axon-peak@100k | 2-wow-e3-own/2-axon-e1-own | pairs | **store latency differs between the arms** | per sync: 2-wow-e3-own 1.50 ms, 2-axon-e1-own 0.68 ms |
| m5max-axon-peak@100k | 1-wow-e1-own | steady | **unstable** | second half against first, beyond the default limits: p99 -86.1% (±50.0%) |
| m5max-axon-peak@100k | 1-wow-e1-own | steady | **generator-bound** | 30358 of 917316 not sent: the load generator's in-flight cap (2048, per-target ceiling) was full, not the node's error; the round is left out of the intervals |
| m5max-axon-peak@100k | 1-wow-e1-own | steady | **p99 > 10× p50** | p50 11.3 ms, p99 164.9 ms |
| m5max-axon-peak@100k | 1-axon-e1-own | steady | **generator-bound** | 4553 of 144428 not sent: the load generator's in-flight cap (2048, per-target ceiling) was full, not the node's error; the round is left out of the intervals |
| m5max-axon-peak@100k | 1-axon-e1-own | steady | **p99 > 10× p50** | p50 1.3 ms, p99 897.0 ms |
| m5max-axon-peak@100k | 2-axon-e1-own | steady | **generator-bound** | 8949 of 142540 not sent: the load generator's in-flight cap (2048, per-target ceiling) was full, not the node's error; the round is left out of the intervals |
| m5max-axon-peak@100k | 2-axon-e1-own | steady | **p99 > 10× p50** | p50 1.4 ms, p99 917.5 ms |
| m5max-axon-peak@100k | 2-wow-e1-own | steady | **generator-bound** | 17855 of 930568 not sent: the load generator's in-flight cap (2048, per-target ceiling) was full, not the node's error; the round is left out of the intervals |
| m5max-axon-peak@100k | 2-wow-e1-own | steady | **p99 > 10× p50** | p50 11.5 ms, p99 146.4 ms |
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

## The industry comparison

What each server does for a command:

| | Wow | Axon |
| --- | --- | --- |
| Event store | Its PostgreSQL log: a row per command, its events in one jsonb array, 64 partitions | The JDBC event storage engine: a row per event (domainevententry), the payload JSON in bytea |
| Unit of work | A command's events committed with one append; an aggregate's commands queued behind it committed with it (up to 32), and appends of several partitions merged into one statement | A unit of work and a Spring transaction per command, an INSERT per event; the transfer handler's command joins the processor's unit of work |
| Idempotency | Each command stored with its request id under a unique key (tenant, request id), a new id per request here | None: a command sent again is handled again |
| Aggregate cache | The state cache: strong references, a tenth of the heap in estimated bytes (about 105,000 accounts at 1 GB) | BoundedCache: strong references, 131,072 aggregates, the first put out first |
| Snapshots | The built-in snapshot subscription keeps every account's latest state, on its partition's owner, after the commit | Every 100 events of an account, on two snapshotter threads, after the commit |
| Concurrency of commands | Coroutines: one lane per aggregate in arrival order, a bound on the commands waiting in a lane and on the node's commands in flight (429 past them) | The command bus handles a command on its sender's thread, one of 200 platform threads (Tomcat's default), an aggregate locked while it is handled; past them commands queue, no bound |
| Transfer (E3) | TransferSaga, the built-in subscription of the account's state events, on the partition owners, from the log's tail | An event handler in a tracking processor of 16 segments and threads, sized by its reactions' PostgreSQL round trips, not by the CPUs (axon-pg-segments compares 2), its tokens in PostgreSQL; a reaction that fails is retried (PropagatingErrorHandler) |
| Answer | The wait of the request (`Wow-Wait`): E1 `committed`, E3 the target's entry committed; 504 after 10 s | The command's result: E1 once its unit of work committed, E3 once the target's entry committed with the processor's unit of work; 504 after 10 s |
| Serialization | Jackson, events and snapshots as JSON (jsonb) | Jackson for every message and snapshot (JSON in bytea) |
| Connections | HikariCP at Spring Boot's default, 10 | HikariCP at Spring Boot's default, 10 |
| Metrics and tracing | None: wow-observability is not on the server's classpath (D174) | None: neither axon-micrometer nor Axon's tracing modules are on its classpath, so its monitors and spans are no-ops |
| Bus | None (wow.transport=none) | None (no Axon Server) |
| HTTP | Spring Boot 4.2.0, WebFlux on Reactor Netty | Spring Boot 3.5.16, WebFlux on Reactor Netty (Axon Framework 4 runs on Spring Boot 3): other Spring, Reactor and Netty versions |

### m5max-axon-peak@100k

The industry comparison on the M5 Max: Wow with no bus (wow.transport=none) against Axon Framework 4 on one PostgreSQL, one node each, W A A W: closed-loop sweeps of E1 and E3 to their peaks, then each at half of its own sustainable rate.

**Peak**: how much each handles at most. Each sweep's closed-loop peak and the clients it was at, in session order; wow/axon from the lowest wow peak over the highest axon peak to the highest over the lowest. `≥` marks a lower bound: a peak at the sweep's top step or at the load generator's limit, and a ratio from such a peak. The A/A spread is the larger of the two arms' spreads between their own sessions on this runner; a ratio within it is level.

| Sweep | wow | axon | wow/axon | A/A spread | Verdict |
| --- | --- | --- | --- | --- | --- |
| E1 | 45866/s at 2048; 46528/s at 2048 | 7221/s at 256; 7127/s at 128 | 6.35–6.53 | 1.4% | wow higher |
| E3 | 11975/s at 512; 13395/s at 1024 | 2205/s at 32; 2202/s at 32 | 5.43–6.08 | 11.9% | wow higher |

The load generator used at most 3.75 of its 18 CPUs at a peak, **more than 1.6**; no Kafka ran, as neither server uses one.

Sustainable rates, apart from the peaks: the most a sweep's step did with p99 within 200 ms and no failure (`≥` at the sweep's top step).

| Sweep | wow | axon | wow/axon | A/A spread | Verdict |
| --- | --- | --- | --- | --- | --- |
| E1 | 45866/s at 2048 (p99 82.9 ms); 46528/s at 2048 (p99 79.9 ms) | 7221/s at 256 (p99 151.6 ms); 7127/s at 128 (p99 56.1 ms) | 6.35–6.53 | 1.4% | wow higher |
| E3 | 11975/s at 512 (p99 68.1 ms); 13395/s at 1024 (p99 116.2 ms) | 2205/s at 32 (p99 46.3 ms); 2202/s at 32 (p99 47.4 ms) | 5.43–6.08 | 11.9% | wow higher |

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
| 1-wow (E1) | 100000 (100000) | 9451930 (9451359–9454411) | 1 (1–1) | 1 (1) | 1 (1) | 1 (1) | 0 (0) |
| 1-axon (E1) | 100000 (100000) | 1925299 (1924982–1927797) | 1 (1–1) | 1 (1) | 1 (1) | 1 (1) | 0 (0) |
| 2-axon (E1) | 100000 (100000) | 2105892 (2105892–2106263) | 1 (1–1) | 1 (1) | 1 (1) | 1 (1) | 0 (0) |
| 2-wow (E1) | 100000 (100000) | 7832102 (7832102–7833352) | 1 (1–1) | 1 (1) | 1 (1) | 1 (1) | 0 (0) |
| 1-wow (E3) | 100000 (100000) | 100001 (100001–100001) | 2514935 (2514243–2689527) | 2514935 (2514935) | 2514935 (2514935) | 2514935 (2514935) | 0 (0) |
| 1-axon (E3) | 100000 (100000) | 100001 (100001–100001) | 569156 (569132–569190) | 569156 (569156) | 569156 (569156) | 569156 (569156) | 0 (0) |
| 2-axon (E3) | 100000 (100000) | 100001 (100001–100001) | 664515 (663767–664741) | 664515 (664515) | 664515 (664515) | 664515 (664515) | 0 (0) |
| 2-wow (E3) | 100000 (100000) | 100001 (100001–100001) | 2307422 (2307279–2476561) | 2307422 (2307422) | 2307422 (2307422) | 2307422 (2307422) | 0 (0) |

**Storage**: the store's tables after each session, their indexes and TOAST included.

| Session | Event rows | Events | Event table | Bytes per event | Snapshots | Snapshot table | Bytes per snapshot | Other tables |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 1-wow (E1) | 9551933 | 9551934 | 5203.8 MB | 571 | 100000 | 40.2 MB | 421 | 1.2 MB |
| 1-axon (E1) | 2025303 | 2025303 | 894.4 MB | 463 | 0 | 0.0 MB | - | 0.1 MB |
| 2-axon (E1) | 2205896 | 2205896 | 970.1 MB | 461 | 0 | 0.0 MB | - | 0.1 MB |
| 2-wow (E1) | 7932105 | 7932106 | 4340.9 MB | 574 | 100000 | 40.7 MB | 427 | 1.5 MB |
| 1-wow (E3) | 7744806 | 10259741 | 5616.6 MB | 574 | 100000 | 39.8 MB | 417 | 1.0 MB |
| 1-axon (E3) | 2476625 | 2476625 | 1184.8 MB | 502 | 32 | 0.1 MB | 2560 | 0.5 MB |
| 2-axon (E3) | 2858061 | 2858061 | 1363.6 MB | 500 | 84 | 0.1 MB | 1853 | 0.4 MB |
| 2-wow (E3) | 7122267 | 9429689 | 5152.4 MB | 573 | 100000 | 41.6 MB | 437 | 1.1 MB |

**Startup**: each node from its launch to its first answer (the harness probes five times a second), its RSS then, and after the session's runs.

| Session | Ready after | RSS at ready | RSS after the runs |
| --- | --- | --- | --- |
| 1-wow (E1) | 2.0 s | 504.1 MB | 1522.0 MB |
| 1-axon (E1) | 2.2 s | 383.6 MB | 1574.1 MB |
| 2-axon (E1) | 1.1 s | 376.5 MB | 1612.3 MB |
| 2-wow (E1) | 2.2 s | 528.8 MB | 1513.0 MB |
| 1-wow (E3) | 2.0 s | 538.8 MB | 1500.4 MB |
| 1-axon (E3) | 1.1 s | 374.7 MB | 1619.6 MB |
| 2-axon (E3) | 1.1 s | 361.6 MB | 1587.9 MB |
| 2-wow (E3) | 2.0 s | 502.7 MB | 1523.6 MB |

### m5max-axon-same-rate@100k

The same work for both on the M5 Max: E1 and E3 at half of the lower arm’s peak, W A A W, for their latency and cost per command.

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

### m5max-axon-pool-32@100k

Both pools at 32 connections instead of Spring Boot’s 10, on the M5 Max: E1 and E3 to their peaks, W A A W (Axon’s 16 processor threads share 10 connections by default).

**Peak**: how much each handles at most. Each sweep's closed-loop peak and the clients it was at, in session order; wow-pool-32/axon-pool-32 from the lowest wow-pool-32 peak over the highest axon-pool-32 peak to the highest over the lowest. `≥` marks a lower bound: a peak at the sweep's top step or at the load generator's limit, and a ratio from such a peak. The A/A spread is the larger of the two arms' spreads between their own sessions on this runner; a ratio within it is level.

| Sweep | wow-pool-32 | axon-pool-32 | wow-pool-32/axon-pool-32 | A/A spread | Verdict |
| --- | --- | --- | --- | --- | --- |
| E1 | 46260/s at 2048; 45593/s at 2048 | 14424/s at 512; 13130/s at 512 | 3.16–3.52 | 9.9% | wow-pool-32 higher |
| E3 | 12985/s at 1024; 11414/s at 512 | 3515/s at 128; 3324/s at 1024 | 3.25–3.91 | 13.8% | wow-pool-32 higher |

The load generator used at most 3.66 of its 18 CPUs at a peak, **more than 1.6**; no Kafka ran, as neither server uses one.

Sustainable rates, apart from the peaks: the most a sweep's step did with p99 within 200 ms and no failure (`≥` at the sweep's top step).

| Sweep | wow-pool-32 | axon-pool-32 | wow-pool-32/axon-pool-32 | A/A spread | Verdict |
| --- | --- | --- | --- | --- | --- |
| E1 | 46260/s at 2048 (p99 76.8 ms); 45593/s at 2048 (p99 88.1 ms) | 14424/s at 512 (p99 127.0 ms); 13130/s at 512 (p99 178.2 ms) | 3.16–3.52 | 9.9% | wow-pool-32 higher |
| E3 | 12985/s at 1024 (p99 122.4 ms); 11414/s at 512 (p99 76.3 ms) | 3005/s at 64 (p99 114.7 ms); 3172/s at 32 (p99 32.0 ms) | 3.60–4.32 | 13.8% | wow-pool-32 higher |

**Correctness**: what each session's store held once its runs were done and the nodes quiet, against what the runs asked of it (stored, then expected: a range between the operations that reached their completion point and those sent, as one that timed out may still commit).

| Session | accounts opened | deposits stored | transfers stored | transfer amounts locked | transfers entered or refused | entries confirmed | refusals unlocked |
| --- | --- | --- | --- | --- | --- | --- | --- |
| 1-wow-pool-32 (E1) | 100000 (100000) | 8018779 (8018757–8018932) | 1 (1–1) | 1 (1) | 1 (1) | 1 (1) | 0 (0) |
| 1-axon-pool-32 (E1) | 100000 (100000) | 2725044 (2725044–2726063) | 1 (1–1) | 1 (1) | 1 (1) | 1 (1) | 0 (0) |
| 2-axon-pool-32 (E1) | 100000 (100000) | 2322354 (2322088–2324443) | 1 (1–1) | 1 (1) | 1 (1) | 1 (1) | 0 (0) |
| 2-wow-pool-32 (E1) | 100000 (100000) | 8224668 (8224613–8224977) | 1 (1–1) | 1 (1) | 1 (1) | 1 (1) | 0 (0) |
| 1-wow-pool-32 (E3) | 100000 (100000) | 100001 (100001–100001) | 1931375 (1930701–2106396) | 1931375 (1931375) | 1931375 (1931375) | 1931375 (1931375) | 0 (0) |
| 1-axon-pool-32 (E3) | 100000 (100000) | 100001 (100001–100001) | 696888 (696856–696913) | 696888 (696888) | 696888 (696888) | 696888 (696888) | 0 (0) |
| 2-axon-pool-32 (E3) | 100000 (100000) | 100001 (100001–100001) | 885708 (885588–886727) | 885708 (885708) | 885708 (885708) | 885708 (885708) | 0 (0) |
| 2-wow-pool-32 (E3) | 100000 (100000) | 100001 (100001–100001) | 2233343 (2233066–2423967) | 2233343 (2233343) | 2233343 (2233343) | 2233343 (2233343) | 0 (0) |

**Storage**: the store's tables after each session, their indexes and TOAST included.

| Session | Event rows | Events | Event table | Bytes per event | Snapshots | Snapshot table | Bytes per snapshot | Other tables |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 1-wow-pool-32 (E1) | 8118782 | 8118783 | 4444.0 MB | 574 | 100000 | 42.7 MB | 448 | 1.2 MB |
| 1-axon-pool-32 (E1) | 2825048 | 2825048 | 1223.6 MB | 454 | 0 | 0.0 MB | - | 0.2 MB |
| 2-axon-pool-32 (E1) | 2422358 | 2422358 | 1057.5 MB | 458 | 0 | 0.0 MB | - | 0.2 MB |
| 2-wow-pool-32 (E1) | 8324671 | 8324672 | 4550.6 MB | 573 | 100000 | 43.4 MB | 455 | 1.0 MB |
| 1-wow-pool-32 (E3) | 5994126 | 7925501 | 4327.5 MB | 573 | 100000 | 44.7 MB | 469 | 1.1 MB |
| 1-axon-pool-32 (E3) | 2987553 | 2987553 | 1428.4 MB | 501 | 98 | 0.1 MB | 1254 | 1.4 MB |
| 2-axon-pool-32 (E3) | 3742833 | 3742833 | 1802.5 MB | 505 | 445 | 0.3 MB | 700 | 1.5 MB |
| 2-wow-pool-32 (E3) | 6900030 | 9133373 | 5001.8 MB | 574 | 100000 | 41.6 MB | 436 | 1.1 MB |

**Startup**: each node from its launch to its first answer (the harness probes five times a second), its RSS then, and after the session's runs.

| Session | Ready after | RSS at ready | RSS after the runs |
| --- | --- | --- | --- |
| 1-wow-pool-32 (E1) | 2.0 s | 517.5 MB | 1503.2 MB |
| 1-axon-pool-32 (E1) | 1.1 s | 381.5 MB | 1618.7 MB |
| 2-axon-pool-32 (E1) | 1.1 s | 388.2 MB | 1636.3 MB |
| 2-wow-pool-32 (E1) | 2.2 s | 481.3 MB | 1538.0 MB |
| 1-wow-pool-32 (E3) | 2.0 s | 487.9 MB | 1503.2 MB |
| 1-axon-pool-32 (E3) | 1.1 s | 372.1 MB | 1631.6 MB |
| 2-axon-pool-32 (E3) | 1.1 s | 363.8 MB | 1596.5 MB |
| 2-wow-pool-32 (E3) | 2.2 s | 486.2 MB | 1531.3 MB |

### m5max-axon-contention@100k

Contention on the M5 Max: E1 and E3 with Zipf keys and E1 on hot keys to their peaks, Wow with no bus against Axon Framework 4, W A A W.

**Peak**: how much each handles at most. Each sweep's closed-loop peak and the clients it was at, in session order; wow/axon from the lowest wow peak over the highest axon peak to the highest over the lowest. `≥` marks a lower bound: a peak at the sweep's top step or at the load generator's limit, and a ratio from such a peak. The A/A spread is the larger of the two arms' spreads between their own sessions on this runner; a ratio within it is level.

| Sweep | wow | axon | wow/axon | A/A spread | Verdict |
| --- | --- | --- | --- | --- | --- |
| E1 zipf | ≥ 31528/s at 2048 (top step); ≥ 31160/s at 2048 (top step) | 5834/s at 512; 5692/s at 256 | ≥ 5.34–5.54 | 2.5% | wow higher |
| E3 zipf | 2554/s at 4096; 2170/s at 4096 | 1696/s at 64; 1678/s at 64 | 1.28–1.52 | 17.7% | wow higher |
| E1 hot | ≥ 33733/s at 2048 (top step); ≥ 33770/s at 2048 (top step) | 2296/s at 256; 2359/s at 128 | ≥ 14.30–14.71 | 2.7% | wow higher |

The load generator used at most 5.32 of its 18 CPUs at a peak, **more than 1.6**; no Kafka ran, as neither server uses one.

Sustainable rates, apart from the peaks: the most a sweep's step did with p99 within 200 ms and no failure (`≥` at the sweep's top step).

| Sweep | wow | axon | wow/axon | A/A spread | Verdict |
| --- | --- | --- | --- | --- | --- |
| E1 zipf | 23187/s at 512 (p99 124.9 ms); 23137/s at 256 (p99 23.9 ms) | 5715/s at 256 (p99 160.8 ms); 5692/s at 256 (p99 174.1 ms) | 4.05–4.07 | 0.4% | wow higher |
| E3 zipf | 2424/s at 16 (p99 20.6 ms); 1664/s at 16 (p99 41.7 ms) | 1696/s at 64 (p99 193.5 ms); 1678/s at 64 (p99 198.7 ms) | 0.98–1.44 | 45.7% | level (within the A/A spread) |
| E1 hot | 14319/s at 512 (p99 128.0 ms); 16117/s at 1024 (p99 182.3 ms) | 2073/s at 64 (p99 139.3 ms); 2359/s at 128 (p99 171.0 ms) | 6.07–7.77 | 13.8% | wow higher |

**Correctness**: what each session's store held once its runs were done and the nodes quiet, against what the runs asked of it (stored, then expected: a range between the operations that reached their completion point and those sent, as one that timed out may still commit).

| Session | accounts opened | deposits stored | transfers stored | transfer amounts locked | transfers entered or refused | entries confirmed | refusals unlocked |
| --- | --- | --- | --- | --- | --- | --- | --- |
| 1-wow (E1 zipf) | 100000 (100000) | 4964436 (4964436–5078698) | 1 (1–1) | 1 (1) | 1 (1) | 1 (1) | 0 (0) |
| 1-axon (E1 zipf) | 100000 (100000) | 1391968 (1391968–1392679) | 1 (1–1) | 1 (1) | 1 (1) | 1 (1) | 0 (0) |
| 2-axon (E1 zipf) | 100000 (100000) | 1365926 (1365455–1366475) | 1 (1–1) | 1 (1) | 1 (1) | 1 (1) | 0 (0) |
| 2-wow (E1 zipf) | 100000 (100000) | 5682834 (5682781–5797725) | 1 (1–1) | 1 (1) | 1 (1) | 1 (1) | 0 (0) |
| 1-wow (E3 zipf) | 100000 (100000) | 100001 (100001–100001) | 611212 (597310–628115) | 611212 (611212) | 611212 (611212) | 611212 (611212) | 0 (0) |
| 1-axon (E3 zipf) | 100000 (100000) | 100001 (100001–100001) | 342456 (339854–343063) | 342456 (342456) | 342456 (342456) | 342456 (342456) | 0 (0) |
| 2-axon (E3 zipf) | 100000 (100000) | 100001 (100001–100001) | 385852 (383632–385900) | 385852 (385852) | 385852 (385852) | 385852 (385852) | 0 (0) |
| 2-wow (E3 zipf) | 100000 (100000) | 100001 (100001–100001) | 490092 (475475–500438) | 490092 (490092) | 490092 (490092) | 490092 (490092) | 0 (0) |
| 1-wow (E1 hot) | 100000 (100000) | 3987947 (3987877–5590118) | 1 (1–1) | 1 (1) | 1 (1) | 1 (1) | 0 (0) |
| 1-axon (E1 hot) | 100000 (100000) | 637305 (637305–637305) | 1 (1–1) | 1 (1) | 1 (1) | 1 (1) | 0 (0) |
| 2-axon (E1 hot) | 100000 (100000) | 680885 (680885–680885) | 1 (1–1) | 1 (1) | 1 (1) | 1 (1) | 0 (0) |
| 2-wow (E1 hot) | 100000 (100000) | 4461975 (4461975–6067319) | 1 (1–1) | 1 (1) | 1 (1) | 1 (1) | 0 (0) |

**Storage**: the store's tables after each session, their indexes and TOAST included.

| Session | Event rows | Events | Event table | Bytes per event | Snapshots | Snapshot table | Bytes per snapshot | Other tables |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 1-wow (E1 zipf) | 5064439 | 5064440 | 2812.2 MB | 582 | 100000 | 32.9 MB | 345 | 1.4 MB |
| 1-axon (E1 zipf) | 1491972 | 1491972 | 669.9 MB | 471 | 909 | 0.8 MB | 937 | 0.1 MB |
| 2-axon (E1 zipf) | 1465930 | 1465930 | 659.1 MB | 471 | 889 | 0.9 MB | 1041 | 0.1 MB |
| 2-wow (E1 zipf) | 5782837 | 5782838 | 3218.4 MB | 584 | 100000 | 32.9 MB | 345 | 1.4 MB |
| 1-wow (E3 zipf) | 2033637 | 2644849 | 1478.5 MB | 586 | 100000 | 32.7 MB | 342 | 1.2 MB |
| 1-axon (E3 zipf) | 1569825 | 1569825 | 767.4 MB | 513 | 991 | 0.9 MB | 934 | 0.5 MB |
| 2-axon (E3 zipf) | 1743409 | 1743409 | 853.5 MB | 513 | 1098 | 1.0 MB | 977 | 0.3 MB |
| 2-wow (E3 zipf) | 1670277 | 2160369 | 1211.4 MB | 588 | 100000 | 32.9 MB | 345 | 1.2 MB |
| 1-wow (E1 hot) | 4087950 | 4087951 | 2237.7 MB | 574 | 100000 | 35.3 MB | 370 | 1.2 MB |
| 1-axon (E1 hot) | 737309 | 737309 | 333.1 MB | 474 | 1 | 0.3 MB | 278528 | 0.0 MB |
| 2-axon (E1 hot) | 780889 | 780889 | 353.1 MB | 474 | 1 | 0.3 MB | 278528 | 0.0 MB |
| 2-wow (E1 hot) | 4561978 | 4561979 | 2506.9 MB | 576 | 100000 | 35.5 MB | 373 | 1.4 MB |

**Startup**: each node from its launch to its first answer (the harness probes five times a second), its RSS then, and after the session's runs.

| Session | Ready after | RSS at ready | RSS after the runs |
| --- | --- | --- | --- |
| 1-wow (E1 zipf) | 2.2 s | 513.3 MB | 1504.5 MB |
| 1-axon (E1 zipf) | 1.1 s | 379.9 MB | 1601.8 MB |
| 2-axon (E1 zipf) | 1.1 s | 378.4 MB | 1576.0 MB |
| 2-wow (E1 zipf) | 2.2 s | 506.5 MB | 1482.4 MB |
| 1-wow (E3 zipf) | 2.0 s | 499.4 MB | 1525.6 MB |
| 1-axon (E3 zipf) | 1.1 s | 364.6 MB | 1602.1 MB |
| 2-axon (E3 zipf) | 1.1 s | 369.9 MB | 1643.8 MB |
| 2-wow (E3 zipf) | 2.0 s | 500.3 MB | 1540.4 MB |
| 1-wow (E1 hot) | 2.0 s | 517.5 MB | 1495.4 MB |
| 1-axon (E1 hot) | 1.1 s | 370.8 MB | 1595.0 MB |
| 2-axon (E1 hot) | 1.1 s | 368.3 MB | 1606.4 MB |
| 2-wow (E1 hot) | 2.0 s | 502.2 MB | 1503.0 MB |

## Runners

| Suite | CPU | Cores | Memory | JDK | CPU layout | JDBC pool |
| --- | --- | --- | --- | --- | --- | --- |
| m5max-axon-peak@100k E1 | unknown | ? | ? GB | Eclipse Adoptium 25.0.5+8-LTS | unpinned | wow 10, axon 10 |
| m5max-axon-peak@100k E3 | unknown | ? | ? GB | Eclipse Adoptium 25.0.5+8-LTS | unpinned | wow 10, axon 10 |
| m5max-axon-same-rate@100k | unknown | ? | ? GB | Eclipse Adoptium 25.0.5+8-LTS | unpinned | wow 10, axon 10 |
| m5max-axon-pool-32@100k E1 | unknown | ? | ? GB | Eclipse Adoptium 25.0.5+8-LTS | unpinned | wow-pool-32 32, axon-pool-32 32 |
| m5max-axon-pool-32@100k E3 | unknown | ? | ? GB | Eclipse Adoptium 25.0.5+8-LTS | unpinned | wow-pool-32 32, axon-pool-32 32 |
| m5max-axon-contention@100k E1 zipf | unknown | ? | ? GB | Eclipse Adoptium 25.0.5+8-LTS | unpinned | wow 10, axon 10 |
| m5max-axon-contention@100k E3 zipf | unknown | ? | ? GB | Eclipse Adoptium 25.0.5+8-LTS | unpinned | wow 10, axon 10 |
| m5max-axon-contention@100k E1 hot | unknown | ? | ? GB | Eclipse Adoptium 25.0.5+8-LTS | unpinned | wow 10, axon 10 |

## Saturation points (closed loop)

| Suite | Arm | Saturation | Concurrency | Open-loop rate | Share of saturation |
| --- | --- | --- | --- | --- | --- |

---

### m5max-axon-peak@100k

The industry comparison on the M5 Max: Wow with no bus (wow.transport=none) against Axon Framework 4 on one PostgreSQL, one node each, W A A W: closed-loop sweeps of E1 and E3 to their peaks, then each at half of its own sustainable rate.

Mode: clean.

E1 and E3, uniform keys over 100000 accounts; warm-up 20 s, measured 40 s in open loop, sweeps of 30 s steps after 10 s, the concurrency ×2 a step to 4096 and on while it rises, to 12288 at most, located first with 8 s steps after 3 s and measured at full length around the peak and the sustainable rate, a failing step ending after 10 s; 2 round(s) of one session per arm, ABBA. Each sweep in fresh sessions on a runner of its own, the full ABBA: E1 on unknown, ? cores; E3 on unknown, ? cores.

Primed: each session touched each of the 100000 accounts once after seeding, untimed (5–19 s); every run on it first waited until the nodes were quiet (4–9 s).

- `wow`: build 1e79800e1f

Sessions, in order: 1-wow (E1), 1-axon (E1), 2-axon (E1), 2-wow (E1), 1-wow (E3), 1-axon (E3), 2-axon (E3), 2-wow (E3).

**Peak**: how much each handles at most. Each sweep's closed-loop peak and the clients it was at, in session order; wow/axon from the lowest wow peak over the highest axon peak to the highest over the lowest. `≥` marks a lower bound: a peak at the sweep's top step or at the load generator's limit, and a ratio from such a peak. The A/A spread is the larger of the two arms' spreads between their own sessions on this runner; a ratio within it is level.

| Sweep | wow | axon | wow/axon | A/A spread | Verdict |
| --- | --- | --- | --- | --- | --- |
| E1 | 45866/s at 2048; 46528/s at 2048 | 7221/s at 256; 7127/s at 128 | 6.35–6.53 | 1.4% | wow higher |
| E3 | 11975/s at 512; 13395/s at 1024 | 2205/s at 32; 2202/s at 32 | 5.43–6.08 | 11.9% | wow higher |

The load generator used at most 3.75 of its 18 CPUs at a peak, **more than 1.6**; no Kafka ran, as neither server uses one.

Sustainable rates, apart from the peaks: the most a sweep's step did with p99 within 200 ms and no failure (`≥` at the sweep's top step).

| Sweep | wow | axon | wow/axon | A/A spread | Verdict |
| --- | --- | --- | --- | --- | --- |
| E1 | 45866/s at 2048 (p99 82.9 ms); 46528/s at 2048 (p99 79.9 ms) | 7221/s at 256 (p99 151.6 ms); 7127/s at 128 (p99 56.1 ms) | 6.35–6.53 | 1.4% | wow higher |
| E3 | 11975/s at 512 (p99 68.1 ms); 13395/s at 1024 (p99 116.2 ms) | 2205/s at 32 (p99 46.3 ms); 2202/s at 32 (p99 47.4 ms) | 5.43–6.08 | 11.9% | wow higher |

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
| 1-wow (E1) | 100000 (100000) | 9451930 (9451359–9454411) | 1 (1–1) | 1 (1) | 1 (1) | 1 (1) | 0 (0) |
| 1-axon (E1) | 100000 (100000) | 1925299 (1924982–1927797) | 1 (1–1) | 1 (1) | 1 (1) | 1 (1) | 0 (0) |
| 2-axon (E1) | 100000 (100000) | 2105892 (2105892–2106263) | 1 (1–1) | 1 (1) | 1 (1) | 1 (1) | 0 (0) |
| 2-wow (E1) | 100000 (100000) | 7832102 (7832102–7833352) | 1 (1–1) | 1 (1) | 1 (1) | 1 (1) | 0 (0) |
| 1-wow (E3) | 100000 (100000) | 100001 (100001–100001) | 2514935 (2514243–2689527) | 2514935 (2514935) | 2514935 (2514935) | 2514935 (2514935) | 0 (0) |
| 1-axon (E3) | 100000 (100000) | 100001 (100001–100001) | 569156 (569132–569190) | 569156 (569156) | 569156 (569156) | 569156 (569156) | 0 (0) |
| 2-axon (E3) | 100000 (100000) | 100001 (100001–100001) | 664515 (663767–664741) | 664515 (664515) | 664515 (664515) | 664515 (664515) | 0 (0) |
| 2-wow (E3) | 100000 (100000) | 100001 (100001–100001) | 2307422 (2307279–2476561) | 2307422 (2307422) | 2307422 (2307422) | 2307422 (2307422) | 0 (0) |

**Storage**: the store's tables after each session, their indexes and TOAST included.

| Session | Event rows | Events | Event table | Bytes per event | Snapshots | Snapshot table | Bytes per snapshot | Other tables |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 1-wow (E1) | 9551933 | 9551934 | 5203.8 MB | 571 | 100000 | 40.2 MB | 421 | 1.2 MB |
| 1-axon (E1) | 2025303 | 2025303 | 894.4 MB | 463 | 0 | 0.0 MB | - | 0.1 MB |
| 2-axon (E1) | 2205896 | 2205896 | 970.1 MB | 461 | 0 | 0.0 MB | - | 0.1 MB |
| 2-wow (E1) | 7932105 | 7932106 | 4340.9 MB | 574 | 100000 | 40.7 MB | 427 | 1.5 MB |
| 1-wow (E3) | 7744806 | 10259741 | 5616.6 MB | 574 | 100000 | 39.8 MB | 417 | 1.0 MB |
| 1-axon (E3) | 2476625 | 2476625 | 1184.8 MB | 502 | 32 | 0.1 MB | 2560 | 0.5 MB |
| 2-axon (E3) | 2858061 | 2858061 | 1363.6 MB | 500 | 84 | 0.1 MB | 1853 | 0.4 MB |
| 2-wow (E3) | 7122267 | 9429689 | 5152.4 MB | 573 | 100000 | 41.6 MB | 437 | 1.1 MB |

**Startup**: each node from its launch to its first answer (the harness probes five times a second), its RSS then, and after the session's runs.

| Session | Ready after | RSS at ready | RSS after the runs |
| --- | --- | --- | --- |
| 1-wow (E1) | 2.0 s | 504.1 MB | 1522.0 MB |
| 1-axon (E1) | 2.2 s | 383.6 MB | 1574.1 MB |
| 2-axon (E1) | 1.1 s | 376.5 MB | 1612.3 MB |
| 2-wow (E1) | 2.2 s | 528.8 MB | 1513.0 MB |
| 1-wow (E3) | 2.0 s | 538.8 MB | 1500.4 MB |
| 1-axon (E3) | 1.1 s | 374.7 MB | 1619.6 MB |
| 2-axon (E3) | 1.1 s | 361.6 MB | 1587.9 MB |
| 2-wow (E3) | 2.0 s | 502.7 MB | 1523.6 MB |

The sweeps' steps (throughput, and p99 or the errors):

| Sweep | Arm | Peak | Stopped | 16 clients | 32 clients | 64 clients | 128 clients | 256 clients | 512 clients | 1024 clients | 2048 clients | 4096 clients |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 1-wow-e1-sweep | wow | 45866/s at 2048 | peaked below its top step | - | - | - | - | - | - | 44539/s, p99 40.7 ms | 45866/s, p99 82.9 ms | 39080/s, p99 186.4 ms |
| 1-axon-e1-sweep | axon | 7221/s at 256 | peaked below its top step | - | - | - | - | 7221/s, p99 151.6 ms | 6770/s, p99 364.5 ms | 7158/s, p99 524.3 ms | - | - |
| 2-axon-e1-sweep | axon | 7127/s at 128 | peaked below its top step | - | - | - | 7127/s, p99 56.1 ms | 6610/s, p99 257.0 ms | 5586/s, p99 401.4 ms | 6092/s, p99 602.1 ms | - | - |
| 2-wow-e1-sweep | wow | 46528/s at 2048 | peaked below its top step | - | - | - | - | - | - | - | 46528/s, p99 79.9 ms | 40685/s, p99 188.4 ms |
| 1-wow-e3-sweep | wow | 11975/s at 512 | more than 1% failed | - | - | - | - | - | 11975/s, p99 68.1 ms | 10215/s, p99 749.6 ms | 8370/s, p99 991.2 ms | - |
| 1-axon-e3-sweep | axon | 2205/s at 32 | peaked below its top step | - | 2205/s, p99 46.3 ms | 1881/s, p99 216.1 ms | 1550/s, p99 491.5 ms | - | - | - | - | - |
| 2-axon-e3-sweep | axon | 2202/s at 32 | peaked below its top step | 1616/s, p99 29.8 ms | 2202/s, p99 47.4 ms | 1880/s, p99 206.8 ms | - | - | 1098/s, p99 6881.3 ms | 2089/s, p99 6651.9 ms | - | - |
| 2-wow-e3-sweep | wow | 13395/s at 1024 | more than 1% failed | - | - | - | - | - | - | 13395/s, p99 116.2 ms | 10195/s, p99 786.4 ms | - |

The short steps that located them (3 s warm-up, 8 s measured), not part of the results:

| Sweep | Arm | 1 clients | 2 clients | 4 clients | 8 clients | 16 clients | 32 clients | 64 clients | 128 clients | 256 clients | 512 clients | 1024 clients | 2048 clients | 4096 clients |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 1-wow-e1-sweep | wow | 1281/s, p99 1.3 ms | 2065/s, p99 1.3 ms | 1908/s, p99 8.8 ms | 4319/s, p99 3.6 ms | 7176/s, p99 4.5 ms | 8811/s, p99 12.7 ms | 8981/s, p99 20.4 ms | 16778/s, p99 16.8 ms | 26371/s, p99 17.4 ms | 37150/s, p99 24.8 ms | 46120/s, p99 43.3 ms | 49253/s, p99 67.1 ms | 45323/s, p99 145.4 ms |
| 1-axon-e1-sweep | axon | 1378/s, p99 1.2 ms | 2150/s, p99 1.3 ms | 2866/s, p99 5.1 ms | 4996/s, p99 4.4 ms | 7215/s, p99 4.1 ms | 5915/s, p99 20.0 ms | 7631/s, p99 20.6 ms | 7640/s, p99 40.7 ms | 5559/s, p99 342.0 ms | 7893/s, p99 142.3 ms | 7925/s, p99 212.0 ms | 5296/s, p99 1196.0 ms | 4522/s, p99 1892.4 ms |
| 2-axon-e1-sweep | axon | 507/s, p99 4.1 ms | 979/s, p99 5.5 ms | 3005/s, p99 5.1 ms | 5657/s, p99 2.8 ms | 7314/s, p99 3.9 ms | 5349/s, p99 21.1 ms | 7716/s, p99 20.5 ms | 7811/s, p99 39.4 ms | 4970/s, p99 405.5 ms | 7931/s, p99 139.3 ms | 7875/s, p99 217.1 ms | 5029/s, p99 1212.4 ms | 7456/s, p99 651.3 ms |
| 2-wow-e1-sweep | wow | 1270/s, p99 1.4 ms | 1982/s, p99 1.5 ms | 2027/s, p99 8.1 ms | 4197/s, p99 3.6 ms | 7037/s, p99 4.6 ms | 8803/s, p99 11.8 ms | 15601/s, p99 8.0 ms | 19823/s, p99 11.6 ms | 23742/s, p99 20.4 ms | 36186/s, p99 22.9 ms | 44817/s, p99 38.1 ms | 48006/s, p99 76.3 ms | 45169/s, p99 150.5 ms |
| 1-wow-e3-sweep | wow | 545/s, p99 2.4 ms | 773/s, p99 3.8 ms | 970/s, p99 16.2 ms | 1705/s, p99 14.1 ms | 3095/s, p99 9.3 ms | 4141/s, p99 20.9 ms | 4229/s, p99 115.7 ms | 6122/s, p99 127.5 ms | 11186/s, p99 37.1 ms | 13655/s, p99 59.4 ms | 14685/s, p99 113.2 ms | 13170/s, p99 337.9 ms | 10933/s, 105676 errors |
| 1-axon-e3-sweep | axon | 383/s, p99 6.7 ms | 791/s, p99 4.0 ms | 1163/s, p99 11.3 ms | 2010/s, p99 7.8 ms | 2315/s, p99 14.7 ms | 1870/s, p99 76.8 ms | 2417/s, p99 94.2 ms | 2404/s, p99 169.0 ms | 1922/s, p99 868.4 ms | 2394/s, p99 663.6 ms | 2381/s, p99 1663.0 ms | 1381/s, p99 5636.1 ms | 2029/s, p99 2818.0 ms |
| 2-axon-e3-sweep | axon | 344/s, p99 7.4 ms | 796/s, p99 4.0 ms | 1164/s, p99 10.6 ms | 2048/s, p99 7.4 ms | 2332/s, p99 15.0 ms | 1900/s, p99 72.2 ms | 876/s, p99 292.9 ms | 884/s, p99 692.2 ms | 1272/s, p99 761.9 ms | 2384/s, p99 741.4 ms | 2401/s, p99 974.8 ms | 1865/s, p99 4620.3 ms | 2028/s, p99 2998.3 ms |
| 2-wow-e3-sweep | wow | 544/s, p99 2.3 ms | 770/s, p99 3.8 ms | 939/s, p99 14.8 ms | 1969/s, p99 7.0 ms | 3152/s, p99 8.9 ms | 4278/s, p99 20.9 ms | 3876/s, p99 185.3 ms | 8687/s, p99 22.7 ms | 11132/s, p99 37.4 ms | 13286/s, p99 85.0 ms | 14536/s, p99 145.4 ms | 13502/s, p99 224.3 ms | 11347/s, 93688 errors |

| Run | Arm | Rate | Throughput | OK | Failed | p50 | p95 | p99 | p999 | Worst-second p99 | Server CPU | Container CPU | Load generator | Busiest | CPU ms/op | Alloc/op | wow.query.busy (bulkhead) | Query bound | Published stream | Store maintenance | Store latency | Errors |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 1-wow-e1-own | wow | 22932.9/s | 22174.0/s | 886958 | 30358 | 11.3 ms | 69.6 ms | 164.9 ms | n/a | 202.8 ms | 3.65 cores | postgres 128% | 2.88 of 18 | server 3.65 | 0.22 | 65.2 KB | - | - | - | PostgreSQL checkpoints (requested) 1 | 1.05 ms/sync | generator-overload 30358 |
| 1-axon-e1-own | axon | 3610.7/s | 3496.9/s | 139875 | 4553 | 1.3 ms | 712.7 ms | 897.0 ms | n/a | 1122.3 ms | 0.95 cores | postgres 55% | 0.69 of 18 | server 0.95 | 0.43 | 83.8 KB | - | - | - | PostgreSQL autovacuums 1, PostgreSQL autoanalyzes 2 | 0.58 ms/sync | generator-overload 4553 |
| 2-axon-e1-own | axon | 3563.5/s | 3339.8/s | 133591 | 8949 | 1.4 ms | 806.9 ms | 917.5 ms | n/a | 1105.9 ms | 0.91 cores | postgres 51% | 0.70 of 18 | server 0.91 | 0.42 | 84.7 KB | - | - | - | PostgreSQL autoanalyzes 2 | 0.68 ms/sync | generator-overload 8949 |
| 2-wow-e1-own | wow | 23264.2/s | 22817.8/s | 912713 | 17855 | 11.5 ms | 29.7 ms | 146.4 ms | n/a | 292.9 ms | 3.76 cores | postgres 136% | 2.91 of 18 | server 3.76 | 0.22 | 66.1 KB | - | - | - | PostgreSQL autovacuums 5, PostgreSQL autoanalyzes 6 | 0.97 ms/sync | generator-overload 17855 |
| 1-wow-e3-own | wow | 5987.6/s | 5263.9/s | 210554 | 28950 | 23.3 ms | 602.1 ms | 835.6 ms | n/a | 1081.3 ms | 1.70 cores | postgres 95% | 1.10 of 18 | server 1.70 | 0.50 | 151.4 KB | - | - | - | PostgreSQL checkpoints (requested) 1 | 1.88 ms/sync | generator-overload 28950 |
| 1-axon-e3-own | axon | 1102.3/s | 1102.3/s | 44092 | 0 | 3.0 ms | 171.0 ms | 610.3 ms | n/a | 794.6 ms | 1.00 cores | postgres 65% | 0.20 of 18 | server 1.00 | 1.50 | 288.9 KB | - | - | - | PostgreSQL autovacuums 1, PostgreSQL autoanalyzes 2 | 0.52 ms/sync | - |
| 2-axon-e3-own | axon | 1101.0/s | 900.4/s | 36016 | 8024 | 1613.8 ms | 6258.7 ms | 9175.0 ms | n/a | 9961.5 ms | 0.82 cores | postgres 44% | 0.19 of 18 | server 0.82 | 1.40 | 265.1 KB | - | - | - | PostgreSQL autovacuums 1, PostgreSQL autoanalyzes 3 | 1.47 ms/sync | generator-overload 7327 · http-504-timeout 697 |
| 2-wow-e3-own | wow | 6697.3/s | 6146.6/s | 245862 | 22030 | 22.0 ms | 438.3 ms | 622.6 ms | n/a | 815.1 ms | 1.98 cores | postgres 107% | 1.29 of 18 | server 1.98 | 0.50 | 157.9 KB | - | - | - | PostgreSQL autovacuums 4, PostgreSQL autoanalyzes 5 | 1.50 ms/sync | generator-overload 22030 |

Anomalies:

| Suite | Run | Context | Anomaly | Detail |
| --- | --- | --- | --- | --- |
| m5max-axon-peak@100k | 1-wow-e1-own/1-axon-e1-own | pairs | **store checkpoint in one arm's window** | 1-wow-e1-own 1 checkpoint(s), 1-axon-e1-own 0 |
| m5max-axon-peak@100k | 1-wow-e3-own/1-axon-e1-own | pairs | **store checkpoint in one arm's window** | 1-wow-e3-own 1 checkpoint(s), 1-axon-e1-own 0 |
| m5max-axon-peak@100k | 1-wow-e1-own/1-axon-e1-own | pairs | **store latency differs between the arms** | per sync: 1-wow-e1-own 1.05 ms, 1-axon-e1-own 0.58 ms |
| m5max-axon-peak@100k | 2-wow-e1-own/2-axon-e1-own | pairs | **store latency differs between the arms** | per sync: 2-wow-e1-own 0.97 ms, 2-axon-e1-own 0.68 ms |
| m5max-axon-peak@100k | 1-wow-e3-own/1-axon-e1-own | pairs | **store latency differs between the arms** | per sync: 1-wow-e3-own 1.88 ms, 1-axon-e1-own 0.58 ms |
| m5max-axon-peak@100k | 2-wow-e3-own/2-axon-e1-own | pairs | **store latency differs between the arms** | per sync: 2-wow-e3-own 1.50 ms, 2-axon-e1-own 0.68 ms |
| m5max-axon-peak@100k | 1-wow-e1-own | steady | **unstable** | second half against first, beyond the default limits: p99 -86.1% (±50.0%) |
| m5max-axon-peak@100k | 1-wow-e1-own | steady | **generator-bound** | 30358 of 917316 not sent: the load generator's in-flight cap (2048, per-target ceiling) was full, not the node's error; the round is left out of the intervals |
| m5max-axon-peak@100k | 1-wow-e1-own | steady | **p99 > 10× p50** | p50 11.3 ms, p99 164.9 ms |
| m5max-axon-peak@100k | 1-axon-e1-own | steady | **generator-bound** | 4553 of 144428 not sent: the load generator's in-flight cap (2048, per-target ceiling) was full, not the node's error; the round is left out of the intervals |
| m5max-axon-peak@100k | 1-axon-e1-own | steady | **p99 > 10× p50** | p50 1.3 ms, p99 897.0 ms |
| m5max-axon-peak@100k | 2-axon-e1-own | steady | **generator-bound** | 8949 of 142540 not sent: the load generator's in-flight cap (2048, per-target ceiling) was full, not the node's error; the round is left out of the intervals |
| m5max-axon-peak@100k | 2-axon-e1-own | steady | **p99 > 10× p50** | p50 1.4 ms, p99 917.5 ms |
| m5max-axon-peak@100k | 2-wow-e1-own | steady | **generator-bound** | 17855 of 930568 not sent: the load generator's in-flight cap (2048, per-target ceiling) was full, not the node's error; the round is left out of the intervals |
| m5max-axon-peak@100k | 2-wow-e1-own | steady | **p99 > 10× p50** | p50 11.5 ms, p99 146.4 ms |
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


### m5max-axon-same-rate@100k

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


### m5max-axon-pool-32@100k

Both pools at 32 connections instead of Spring Boot’s 10, on the M5 Max: E1 and E3 to their peaks, W A A W (Axon’s 16 processor threads share 10 connections by default).

Mode: clean.

E1 and E3, uniform keys over 100000 accounts; warm-up 20 s, measured 40 s in open loop, sweeps of 30 s steps after 10 s, the concurrency ×2 a step to 4096 and on while it rises, to 12288 at most, located first with 8 s steps after 3 s and measured at full length around the peak and the sustainable rate, a failing step ending after 10 s; 2 round(s) of one session per arm, ABBA. Each sweep in fresh sessions on a runner of its own, the full ABBA: E1 on unknown, ? cores; E3 on unknown, ? cores.

Primed: each session touched each of the 100000 accounts once after seeding, untimed; every run on it first waited until the nodes were quiet.

- `wow-pool-32`: build 1e79800e1f; spring.datasource.hikari.maximum-pool-size=32
- `axon-pool-32`: spring.datasource.hikari.maximum-pool-size=32

Sessions, in order: 1-wow-pool-32 (E1), 1-axon-pool-32 (E1), 2-axon-pool-32 (E1), 2-wow-pool-32 (E1), 1-wow-pool-32 (E3), 1-axon-pool-32 (E3), 2-axon-pool-32 (E3), 2-wow-pool-32 (E3).

**Peak**: how much each handles at most. Each sweep's closed-loop peak and the clients it was at, in session order; wow-pool-32/axon-pool-32 from the lowest wow-pool-32 peak over the highest axon-pool-32 peak to the highest over the lowest. `≥` marks a lower bound: a peak at the sweep's top step or at the load generator's limit, and a ratio from such a peak. The A/A spread is the larger of the two arms' spreads between their own sessions on this runner; a ratio within it is level.

| Sweep | wow-pool-32 | axon-pool-32 | wow-pool-32/axon-pool-32 | A/A spread | Verdict |
| --- | --- | --- | --- | --- | --- |
| E1 | 46260/s at 2048; 45593/s at 2048 | 14424/s at 512; 13130/s at 512 | 3.16–3.52 | 9.9% | wow-pool-32 higher |
| E3 | 12985/s at 1024; 11414/s at 512 | 3515/s at 128; 3324/s at 1024 | 3.25–3.91 | 13.8% | wow-pool-32 higher |

The load generator used at most 3.66 of its 18 CPUs at a peak, **more than 1.6**; no Kafka ran, as neither server uses one.

Sustainable rates, apart from the peaks: the most a sweep's step did with p99 within 200 ms and no failure (`≥` at the sweep's top step).

| Sweep | wow-pool-32 | axon-pool-32 | wow-pool-32/axon-pool-32 | A/A spread | Verdict |
| --- | --- | --- | --- | --- | --- |
| E1 | 46260/s at 2048 (p99 76.8 ms); 45593/s at 2048 (p99 88.1 ms) | 14424/s at 512 (p99 127.0 ms); 13130/s at 512 (p99 178.2 ms) | 3.16–3.52 | 9.9% | wow-pool-32 higher |
| E3 | 12985/s at 1024 (p99 122.4 ms); 11414/s at 512 (p99 76.3 ms) | 3005/s at 64 (p99 114.7 ms); 3172/s at 32 (p99 32.0 ms) | 3.60–4.32 | 13.8% | wow-pool-32 higher |

**Correctness**: what each session's store held once its runs were done and the nodes quiet, against what the runs asked of it (stored, then expected: a range between the operations that reached their completion point and those sent, as one that timed out may still commit).

| Session | accounts opened | deposits stored | transfers stored | transfer amounts locked | transfers entered or refused | entries confirmed | refusals unlocked |
| --- | --- | --- | --- | --- | --- | --- | --- |
| 1-wow-pool-32 (E1) | 100000 (100000) | 8018779 (8018757–8018932) | 1 (1–1) | 1 (1) | 1 (1) | 1 (1) | 0 (0) |
| 1-axon-pool-32 (E1) | 100000 (100000) | 2725044 (2725044–2726063) | 1 (1–1) | 1 (1) | 1 (1) | 1 (1) | 0 (0) |
| 2-axon-pool-32 (E1) | 100000 (100000) | 2322354 (2322088–2324443) | 1 (1–1) | 1 (1) | 1 (1) | 1 (1) | 0 (0) |
| 2-wow-pool-32 (E1) | 100000 (100000) | 8224668 (8224613–8224977) | 1 (1–1) | 1 (1) | 1 (1) | 1 (1) | 0 (0) |
| 1-wow-pool-32 (E3) | 100000 (100000) | 100001 (100001–100001) | 1931375 (1930701–2106396) | 1931375 (1931375) | 1931375 (1931375) | 1931375 (1931375) | 0 (0) |
| 1-axon-pool-32 (E3) | 100000 (100000) | 100001 (100001–100001) | 696888 (696856–696913) | 696888 (696888) | 696888 (696888) | 696888 (696888) | 0 (0) |
| 2-axon-pool-32 (E3) | 100000 (100000) | 100001 (100001–100001) | 885708 (885588–886727) | 885708 (885708) | 885708 (885708) | 885708 (885708) | 0 (0) |
| 2-wow-pool-32 (E3) | 100000 (100000) | 100001 (100001–100001) | 2233343 (2233066–2423967) | 2233343 (2233343) | 2233343 (2233343) | 2233343 (2233343) | 0 (0) |

**Storage**: the store's tables after each session, their indexes and TOAST included.

| Session | Event rows | Events | Event table | Bytes per event | Snapshots | Snapshot table | Bytes per snapshot | Other tables |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 1-wow-pool-32 (E1) | 8118782 | 8118783 | 4444.0 MB | 574 | 100000 | 42.7 MB | 448 | 1.2 MB |
| 1-axon-pool-32 (E1) | 2825048 | 2825048 | 1223.6 MB | 454 | 0 | 0.0 MB | - | 0.2 MB |
| 2-axon-pool-32 (E1) | 2422358 | 2422358 | 1057.5 MB | 458 | 0 | 0.0 MB | - | 0.2 MB |
| 2-wow-pool-32 (E1) | 8324671 | 8324672 | 4550.6 MB | 573 | 100000 | 43.4 MB | 455 | 1.0 MB |
| 1-wow-pool-32 (E3) | 5994126 | 7925501 | 4327.5 MB | 573 | 100000 | 44.7 MB | 469 | 1.1 MB |
| 1-axon-pool-32 (E3) | 2987553 | 2987553 | 1428.4 MB | 501 | 98 | 0.1 MB | 1254 | 1.4 MB |
| 2-axon-pool-32 (E3) | 3742833 | 3742833 | 1802.5 MB | 505 | 445 | 0.3 MB | 700 | 1.5 MB |
| 2-wow-pool-32 (E3) | 6900030 | 9133373 | 5001.8 MB | 574 | 100000 | 41.6 MB | 436 | 1.1 MB |

**Startup**: each node from its launch to its first answer (the harness probes five times a second), its RSS then, and after the session's runs.

| Session | Ready after | RSS at ready | RSS after the runs |
| --- | --- | --- | --- |
| 1-wow-pool-32 (E1) | 2.0 s | 517.5 MB | 1503.2 MB |
| 1-axon-pool-32 (E1) | 1.1 s | 381.5 MB | 1618.7 MB |
| 2-axon-pool-32 (E1) | 1.1 s | 388.2 MB | 1636.3 MB |
| 2-wow-pool-32 (E1) | 2.2 s | 481.3 MB | 1538.0 MB |
| 1-wow-pool-32 (E3) | 2.0 s | 487.9 MB | 1503.2 MB |
| 1-axon-pool-32 (E3) | 1.1 s | 372.1 MB | 1631.6 MB |
| 2-axon-pool-32 (E3) | 1.1 s | 363.8 MB | 1596.5 MB |
| 2-wow-pool-32 (E3) | 2.2 s | 486.2 MB | 1531.3 MB |

The sweeps' steps (throughput, and p99 or the errors):

| Sweep | Arm | Peak | Stopped | 16 clients | 32 clients | 64 clients | 128 clients | 256 clients | 512 clients | 1024 clients | 2048 clients | 4096 clients |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 1-wow-pool-32-e1-sweep | wow-pool-32 | 46260/s at 2048 | peaked below its top step | - | - | - | - | - | - | 44208/s, p99 41.5 ms | 46260/s, p99 76.8 ms | 38884/s, p99 186.4 ms |
| 1-axon-pool-32-e1-sweep | axon-pool-32 | 14424/s at 512 | peaked below its top step | - | - | - | - | - | 14424/s, p99 127.0 ms | 12469/s, p99 288.8 ms | 8735/s, p99 536.6 ms | - |
| 2-axon-pool-32-e1-sweep | axon-pool-32 | 13130/s at 512 | peaked below its top step | - | - | - | - | - | 13130/s, p99 178.2 ms | 8828/s, p99 387.1 ms | - | - |
| 2-wow-pool-32-e1-sweep | wow-pool-32 | 45593/s at 2048 | peaked below its top step | - | - | - | - | - | - | 44364/s, p99 40.7 ms | 45593/s, p99 88.1 ms | 40100/s, p99 204.8 ms |
| 1-wow-pool-32-e3-sweep | wow-pool-32 | 12985/s at 1024 | more than 1% failed | - | - | - | - | - | - | 12985/s, p99 122.4 ms | 10106/s, p99 790.5 ms | - |
| 1-axon-pool-32-e3-sweep | axon-pool-32 | 3515/s at 128 | peaked below its top step | - | - | 3005/s, p99 114.7 ms | 3515/s, p99 219.1 ms | 2826/s, p99 737.3 ms | - | - | - | - |
| 2-axon-pool-32-e3-sweep | axon-pool-32 | 3324/s at 1024 | peaked below its top step | 2680/s, p99 16.1 ms | 3172/s, p99 32.0 ms | 2023/s, p99 230.4 ms | - | - | 2834/s, p99 1892.4 ms | 3324/s, p99 3031.0 ms | - | - |
| 2-wow-pool-32-e3-sweep | wow-pool-32 | 11414/s at 512 | more than 1% failed | - | - | - | - | - | 11414/s, p99 76.3 ms | 10398/s, p99 663.6 ms | 8463/s, p99 884.7 ms | - |

The short steps that located them (3 s warm-up, 8 s measured), not part of the results:

| Sweep | Arm | 1 clients | 2 clients | 4 clients | 8 clients | 16 clients | 32 clients | 64 clients | 128 clients | 256 clients | 512 clients | 1024 clients | 2048 clients | 4096 clients |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 1-wow-pool-32-e1-sweep | wow-pool-32 | 1312/s, p99 1.1 ms | 2035/s, p99 1.4 ms | 1946/s, p99 8.6 ms | 2075/s, p99 10.3 ms | 7090/s, p99 4.6 ms | 8422/s, p99 12.0 ms | 9084/s, p99 19.5 ms | 14966/s, p99 23.3 ms | 25319/s, p99 20.6 ms | 36632/s, p99 24.8 ms | 45598/s, p99 41.5 ms | 48673/s, p99 72.7 ms | 44420/s, p99 174.1 ms |
| 1-axon-pool-32-e1-sweep | axon-pool-32 | 1240/s, p99 2.5 ms | 2140/s, p99 1.3 ms | 2794/s, p99 5.4 ms | 5740/s, p99 2.0 ms | 6933/s, p99 5.3 ms | 7399/s, p99 14.2 ms | 13580/s, p99 19.2 ms | 14202/s, p99 34.0 ms | 10735/s, p99 242.7 ms | 8010/s, p99 325.6 ms | 14861/s, p99 156.7 ms | 13951/s, p99 290.8 ms | 13954/s, p99 409.6 ms |
| 2-axon-pool-32-e1-sweep | axon-pool-32 | 1354/s, p99 1.2 ms | 2150/s, p99 1.2 ms | 2832/s, p99 5.2 ms | 5699/s, p99 2.0 ms | 8697/s, p99 2.6 ms | 10491/s, p99 7.4 ms | 9676/s, p99 26.0 ms | 13963/s, p99 35.3 ms | 13302/s, p99 132.1 ms | 14929/s, p99 118.3 ms | 14779/s, p99 157.7 ms | 9938/s, p99 491.5 ms | 11707/s, p99 708.6 ms |
| 2-wow-pool-32-e1-sweep | wow-pool-32 | 1307/s, p99 1.2 ms | 2002/s, p99 1.4 ms | 2053/s, p99 7.6 ms | 3315/s, p99 7.2 ms | 7124/s, p99 4.5 ms | 9222/s, p99 11.8 ms | 15682/s, p99 8.0 ms | 19921/s, p99 11.5 ms | 25122/s, p99 19.1 ms | 36480/s, p99 26.8 ms | 46222/s, p99 35.8 ms | 48191/s, p99 76.8 ms | 44839/s, p99 161.8 ms |
| 1-wow-pool-32-e3-sweep | wow-pool-32 | 547/s, p99 2.3 ms | 765/s, p99 3.9 ms | 868/s, p99 16.6 ms | 1970/s, p99 6.8 ms | 3127/s, p99 9.1 ms | 4151/s, p99 20.4 ms | 6778/s, p99 15.5 ms | 8330/s, p99 24.3 ms | 10981/s, p99 45.3 ms | 13104/s, p99 84.5 ms | 14382/s, p99 155.6 ms | 13331/s, p99 226.3 ms | 11275/s, 92513 errors |
| 1-axon-pool-32-e3-sweep | axon-pool-32 | 516/s, p99 2.7 ms | 799/s, p99 3.8 ms | 1053/s, p99 11.1 ms | 958/s, p99 23.7 ms | 1932/s, p99 34.0 ms | 3064/s, p99 38.7 ms | 3495/s, p99 64.5 ms | 3517/s, p99 175.1 ms | 2337/s, p99 573.4 ms | 2053/s, p99 700.4 ms | 2048/s, p99 1237.0 ms | 3465/s, p99 1695.7 ms | 3044/s, p99 2179.1 ms |
| 2-axon-pool-32-e3-sweep | axon-pool-32 | 261/s, p99 8.3 ms | 779/s, p99 3.9 ms | 1142/s, p99 11.5 ms | 2079/s, p99 7.1 ms | 2847/s, p99 14.1 ms | 2654/s, p99 46.8 ms | 1805/s, p99 248.8 ms | 1877/s, p99 376.8 ms | 3369/s, p99 397.3 ms | 3547/s, p99 614.4 ms | 3529/s, p99 1122.3 ms | 1961/s, p99 2523.1 ms | 1692/s, p99 3375.1 ms |
| 2-wow-pool-32-e3-sweep | wow-pool-32 | 556/s, p99 2.2 ms | 777/s, p99 3.7 ms | 892/s, p99 16.1 ms | 1984/s, p99 6.8 ms | 3169/s, p99 9.0 ms | 3971/s, p99 22.3 ms | 6719/s, p99 15.6 ms | 8285/s, p99 27.8 ms | 10978/s, p99 41.7 ms | 13315/s, p99 63.7 ms | 14591/s, p99 115.7 ms | 12934/s, p99 401.4 ms | 11603/s, 104266 errors |

| Run | Arm | Rate | Throughput | OK | Failed | p50 | p95 | p99 | p999 | Worst-second p99 | Server CPU | Container CPU | Load generator | Busiest | CPU ms/op | Alloc/op | wow.query.busy (bulkhead) | Query bound | Published stream | Store maintenance | Store latency | Errors |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |


### m5max-axon-contention@100k

Contention on the M5 Max: E1 and E3 with Zipf keys and E1 on hot keys to their peaks, Wow with no bus against Axon Framework 4, W A A W.

Mode: clean.

E1 and E3, uniform keys over 100000 accounts; warm-up 20 s, measured 40 s in open loop, sweeps of 30 s steps after 10 s, the concurrency ×2 a step to 4096 and on while it rises, to 12288 at most, located first with 8 s steps after 3 s and measured at full length around the peak and the sustainable rate, a failing step ending after 10 s; 2 round(s) of one session per arm, ABBA. Each sweep in fresh sessions on a runner of its own, the full ABBA: E1 zipf on unknown, ? cores; E3 zipf on unknown, ? cores; E1 hot on unknown, ? cores.

Primed: each session touched each of the 100000 accounts once after seeding, untimed; every run on it first waited until the nodes were quiet.

- `wow`: build 1e79800e1f

Sessions, in order: 1-wow (E1 zipf), 1-axon (E1 zipf), 2-axon (E1 zipf), 2-wow (E1 zipf), 1-wow (E3 zipf), 1-axon (E3 zipf), 2-axon (E3 zipf), 2-wow (E3 zipf), 1-wow (E1 hot), 1-axon (E1 hot), 2-axon (E1 hot), 2-wow (E1 hot).

**Peak**: how much each handles at most. Each sweep's closed-loop peak and the clients it was at, in session order; wow/axon from the lowest wow peak over the highest axon peak to the highest over the lowest. `≥` marks a lower bound: a peak at the sweep's top step or at the load generator's limit, and a ratio from such a peak. The A/A spread is the larger of the two arms' spreads between their own sessions on this runner; a ratio within it is level.

| Sweep | wow | axon | wow/axon | A/A spread | Verdict |
| --- | --- | --- | --- | --- | --- |
| E1 zipf | ≥ 31528/s at 2048 (top step); ≥ 31160/s at 2048 (top step) | 5834/s at 512; 5692/s at 256 | ≥ 5.34–5.54 | 2.5% | wow higher |
| E3 zipf | 2554/s at 4096; 2170/s at 4096 | 1696/s at 64; 1678/s at 64 | 1.28–1.52 | 17.7% | wow higher |
| E1 hot | ≥ 33733/s at 2048 (top step); ≥ 33770/s at 2048 (top step) | 2296/s at 256; 2359/s at 128 | ≥ 14.30–14.71 | 2.7% | wow higher |

The load generator used at most 5.32 of its 18 CPUs at a peak, **more than 1.6**; no Kafka ran, as neither server uses one.

Sustainable rates, apart from the peaks: the most a sweep's step did with p99 within 200 ms and no failure (`≥` at the sweep's top step).

| Sweep | wow | axon | wow/axon | A/A spread | Verdict |
| --- | --- | --- | --- | --- | --- |
| E1 zipf | 23187/s at 512 (p99 124.9 ms); 23137/s at 256 (p99 23.9 ms) | 5715/s at 256 (p99 160.8 ms); 5692/s at 256 (p99 174.1 ms) | 4.05–4.07 | 0.4% | wow higher |
| E3 zipf | 2424/s at 16 (p99 20.6 ms); 1664/s at 16 (p99 41.7 ms) | 1696/s at 64 (p99 193.5 ms); 1678/s at 64 (p99 198.7 ms) | 0.98–1.44 | 45.7% | level (within the A/A spread) |
| E1 hot | 14319/s at 512 (p99 128.0 ms); 16117/s at 1024 (p99 182.3 ms) | 2073/s at 64 (p99 139.3 ms); 2359/s at 128 (p99 171.0 ms) | 6.07–7.77 | 13.8% | wow higher |

**Correctness**: what each session's store held once its runs were done and the nodes quiet, against what the runs asked of it (stored, then expected: a range between the operations that reached their completion point and those sent, as one that timed out may still commit).

| Session | accounts opened | deposits stored | transfers stored | transfer amounts locked | transfers entered or refused | entries confirmed | refusals unlocked |
| --- | --- | --- | --- | --- | --- | --- | --- |
| 1-wow (E1 zipf) | 100000 (100000) | 4964436 (4964436–5078698) | 1 (1–1) | 1 (1) | 1 (1) | 1 (1) | 0 (0) |
| 1-axon (E1 zipf) | 100000 (100000) | 1391968 (1391968–1392679) | 1 (1–1) | 1 (1) | 1 (1) | 1 (1) | 0 (0) |
| 2-axon (E1 zipf) | 100000 (100000) | 1365926 (1365455–1366475) | 1 (1–1) | 1 (1) | 1 (1) | 1 (1) | 0 (0) |
| 2-wow (E1 zipf) | 100000 (100000) | 5682834 (5682781–5797725) | 1 (1–1) | 1 (1) | 1 (1) | 1 (1) | 0 (0) |
| 1-wow (E3 zipf) | 100000 (100000) | 100001 (100001–100001) | 611212 (597310–628115) | 611212 (611212) | 611212 (611212) | 611212 (611212) | 0 (0) |
| 1-axon (E3 zipf) | 100000 (100000) | 100001 (100001–100001) | 342456 (339854–343063) | 342456 (342456) | 342456 (342456) | 342456 (342456) | 0 (0) |
| 2-axon (E3 zipf) | 100000 (100000) | 100001 (100001–100001) | 385852 (383632–385900) | 385852 (385852) | 385852 (385852) | 385852 (385852) | 0 (0) |
| 2-wow (E3 zipf) | 100000 (100000) | 100001 (100001–100001) | 490092 (475475–500438) | 490092 (490092) | 490092 (490092) | 490092 (490092) | 0 (0) |
| 1-wow (E1 hot) | 100000 (100000) | 3987947 (3987877–5590118) | 1 (1–1) | 1 (1) | 1 (1) | 1 (1) | 0 (0) |
| 1-axon (E1 hot) | 100000 (100000) | 637305 (637305–637305) | 1 (1–1) | 1 (1) | 1 (1) | 1 (1) | 0 (0) |
| 2-axon (E1 hot) | 100000 (100000) | 680885 (680885–680885) | 1 (1–1) | 1 (1) | 1 (1) | 1 (1) | 0 (0) |
| 2-wow (E1 hot) | 100000 (100000) | 4461975 (4461975–6067319) | 1 (1–1) | 1 (1) | 1 (1) | 1 (1) | 0 (0) |

**Storage**: the store's tables after each session, their indexes and TOAST included.

| Session | Event rows | Events | Event table | Bytes per event | Snapshots | Snapshot table | Bytes per snapshot | Other tables |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 1-wow (E1 zipf) | 5064439 | 5064440 | 2812.2 MB | 582 | 100000 | 32.9 MB | 345 | 1.4 MB |
| 1-axon (E1 zipf) | 1491972 | 1491972 | 669.9 MB | 471 | 909 | 0.8 MB | 937 | 0.1 MB |
| 2-axon (E1 zipf) | 1465930 | 1465930 | 659.1 MB | 471 | 889 | 0.9 MB | 1041 | 0.1 MB |
| 2-wow (E1 zipf) | 5782837 | 5782838 | 3218.4 MB | 584 | 100000 | 32.9 MB | 345 | 1.4 MB |
| 1-wow (E3 zipf) | 2033637 | 2644849 | 1478.5 MB | 586 | 100000 | 32.7 MB | 342 | 1.2 MB |
| 1-axon (E3 zipf) | 1569825 | 1569825 | 767.4 MB | 513 | 991 | 0.9 MB | 934 | 0.5 MB |
| 2-axon (E3 zipf) | 1743409 | 1743409 | 853.5 MB | 513 | 1098 | 1.0 MB | 977 | 0.3 MB |
| 2-wow (E3 zipf) | 1670277 | 2160369 | 1211.4 MB | 588 | 100000 | 32.9 MB | 345 | 1.2 MB |
| 1-wow (E1 hot) | 4087950 | 4087951 | 2237.7 MB | 574 | 100000 | 35.3 MB | 370 | 1.2 MB |
| 1-axon (E1 hot) | 737309 | 737309 | 333.1 MB | 474 | 1 | 0.3 MB | 278528 | 0.0 MB |
| 2-axon (E1 hot) | 780889 | 780889 | 353.1 MB | 474 | 1 | 0.3 MB | 278528 | 0.0 MB |
| 2-wow (E1 hot) | 4561978 | 4561979 | 2506.9 MB | 576 | 100000 | 35.5 MB | 373 | 1.4 MB |

**Startup**: each node from its launch to its first answer (the harness probes five times a second), its RSS then, and after the session's runs.

| Session | Ready after | RSS at ready | RSS after the runs |
| --- | --- | --- | --- |
| 1-wow (E1 zipf) | 2.2 s | 513.3 MB | 1504.5 MB |
| 1-axon (E1 zipf) | 1.1 s | 379.9 MB | 1601.8 MB |
| 2-axon (E1 zipf) | 1.1 s | 378.4 MB | 1576.0 MB |
| 2-wow (E1 zipf) | 2.2 s | 506.5 MB | 1482.4 MB |
| 1-wow (E3 zipf) | 2.0 s | 499.4 MB | 1525.6 MB |
| 1-axon (E3 zipf) | 1.1 s | 364.6 MB | 1602.1 MB |
| 2-axon (E3 zipf) | 1.1 s | 369.9 MB | 1643.8 MB |
| 2-wow (E3 zipf) | 2.0 s | 500.3 MB | 1540.4 MB |
| 1-wow (E1 hot) | 2.0 s | 517.5 MB | 1495.4 MB |
| 1-axon (E1 hot) | 1.1 s | 370.8 MB | 1595.0 MB |
| 2-axon (E1 hot) | 1.1 s | 368.3 MB | 1606.4 MB |
| 2-wow (E1 hot) | 2.0 s | 502.2 MB | 1503.0 MB |

The sweeps' steps (throughput, and p99 or the errors):

| Sweep | Arm | Peak | Stopped | 16 clients | 32 clients | 64 clients | 128 clients | 256 clients | 512 clients | 1024 clients | 2048 clients | 4096 clients |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 1-wow-e1-zipf-sweep | wow | ≥ 31528/s at 2048 (top step) | more than 1% failed | - | - | - | - | - | 23187/s, p99 124.9 ms | 23307/s, p99 344.1 ms | 31528/s, 66830 errors | - |
| 1-axon-e1-zipf-sweep | axon | 5834/s at 512 | peaked below its top step | - | - | - | - | 5715/s, p99 160.8 ms | 5834/s, p99 264.2 ms | 4648/s, p99 819.2 ms | - | - |
| 2-axon-e1-zipf-sweep | axon | 5692/s at 256 | peaked below its top step | - | - | 5621/s, p99 38.4 ms | 4510/s, p99 109.6 ms | 5692/s, p99 174.1 ms | - | - | - | - |
| 2-wow-e1-zipf-sweep | wow | ≥ 31160/s at 2048 (top step) | more than 1% failed | - | - | - | - | 23137/s, p99 23.9 ms | 21266/s, p99 207.9 ms | 22884/s, p99 417.8 ms | 31160/s, 66582 errors | - |
| 1-wow-e3-zipf-sweep | wow | 2554/s at 4096 | the concurrency limit | 2424/s, p99 20.6 ms | 1433/s, p99 745.5 ms | - | - | - | - | - | - | 2554/s, 9809 errors |
| 1-axon-e3-zipf-sweep | axon | 1696/s at 64 | peaked below its top step | - | - | 1696/s, p99 193.5 ms | 1678/s, p99 405.5 ms | - | - | - | - | - |
| 2-axon-e3-zipf-sweep | axon | 1678/s at 64 | levelled off | - | - | 1678/s, p99 198.7 ms | 1673/s, p99 403.5 ms | - | - | - | 1146/s, 391 errors in 13 s | - |
| 2-wow-e3-zipf-sweep | wow | 2170/s at 4096 | the concurrency limit | 1664/s, p99 41.7 ms | 813/s, p99 647.2 ms | - | - | - | - | - | - | 2170/s, 9085 errors |
| 1-wow-e1-hot-sweep | wow | ≥ 33733/s at 2048 (top step) | more than 1% failed | - | - | - | - | - | 14319/s, p99 128.0 ms | 15729/s, p99 201.7 ms | 33733/s, 936240 errors | - |
| 1-axon-e1-hot-sweep | axon | 2296/s at 256 | peaked below its top step | - | - | 2073/s, p99 139.3 ms | 2043/s, p99 282.6 ms | 2296/s, p99 481.3 ms | - | - | - | - |
| 2-axon-e1-hot-sweep | axon | 2359/s at 128 | peaked below its top step | - | - | 2200/s, p99 119.8 ms | 2359/s, p99 171.0 ms | 2348/s, p99 417.8 ms | - | - | - | - |
| 2-wow-e1-hot-sweep | wow | ≥ 33770/s at 2048 (top step) | more than 1% failed | - | - | - | 11266/s, p99 34.3 ms | 14946/s, p99 56.1 ms | - | 16117/s, p99 182.3 ms | 33770/s, 940098 errors | - |

The short steps that located them (3 s warm-up, 8 s measured), not part of the results:

| Sweep | Arm | 1 clients | 2 clients | 4 clients | 8 clients | 16 clients | 32 clients | 64 clients | 128 clients | 256 clients | 512 clients | 1024 clients | 2048 clients | 4096 clients | 8192 clients |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 1-wow-e1-zipf-sweep | wow | 1316/s, p99 1.2 ms | 2022/s, p99 1.5 ms | 2070/s, p99 7.9 ms | 3979/s, p99 4.2 ms | 6315/s, p99 5.9 ms | 8786/s, p99 12.5 ms | 14414/s, p99 10.2 ms | 19793/s, p99 14.5 ms | 22223/s, p99 26.2 ms | 22848/s, p99 139.3 ms | 22243/s, p99 354.3 ms | 31728/s, 18343 errors | - | - |
| 1-axon-e1-zipf-sweep | axon | 1383/s, p99 1.1 ms | 2106/s, p99 1.3 ms | 2694/s, p99 5.4 ms | 4741/s, p99 4.8 ms | 5915/s, p99 8.9 ms | 4984/s, p99 27.5 ms | 5985/s, p99 26.2 ms | 6124/s, p99 45.3 ms | 4664/s, p99 426.0 ms | 6160/s, p99 166.9 ms | 6026/s, p99 261.1 ms | 3593/s, p99 1605.6 ms | 1891/s, p99 2637.8 ms | - |
| 2-axon-e1-zipf-sweep | axon | 515/s, p99 4.1 ms | 1843/s, p99 4.0 ms | 3058/s, p99 4.8 ms | 1767/s, p99 18.8 ms | 4158/s, p99 17.4 ms | 5178/s, p99 25.6 ms | 6044/s, p99 28.4 ms | 6168/s, p99 43.5 ms | 3712/s, p99 421.9 ms | 6152/s, p99 165.9 ms | 6125/s, p99 245.8 ms | 4551/s, p99 1523.7 ms | 5885/s, p99 856.1 ms | - |
| 2-wow-e1-zipf-sweep | wow | 1333/s, p99 1.1 ms | 2013/s, p99 1.5 ms | 1864/s, p99 8.6 ms | 3864/s, p99 5.0 ms | 6348/s, p99 5.8 ms | 8093/s, p99 14.3 ms | 7402/s, p99 23.9 ms | 15139/s, p99 22.3 ms | 22120/s, p99 25.1 ms | 23083/s, p99 167.9 ms | 26236/s, p99 233.5 ms | 31922/s, 17980 errors | - | - |
| 1-wow-e3-zipf-sweep | wow | 547/s, p99 2.3 ms | 741/s, p99 4.3 ms | 848/s, p99 19.2 ms | 1750/s, p99 9.2 ms | 2592/s, p99 18.4 ms | 1891/s, p99 174.1 ms | 1741/s, p99 436.2 ms | 2610/s, p99 348.2 ms | 1847/s, p99 1851.4 ms | 2606/s, p99 1876.0 ms | 2592/s, p99 2850.8 ms | 1326/s, p99 8323.1 ms | 3325/s, p99 7471.1 ms | 4109/s, p99 8257.5 ms |
| 1-axon-e3-zipf-sweep | axon | 503/s, p99 2.8 ms | 778/s, p99 4.2 ms | 1065/s, p99 13.3 ms | 1744/s, p99 13.4 ms | 1804/s, p99 35.8 ms | 1349/s, p99 255.0 ms | 1825/s, p99 189.4 ms | 1798/s, p99 399.4 ms | 1376/s, p99 2056.2 ms | 1720/s, p99 1630.2 ms | 1785/s, p99 3260.4 ms | 848/s, p99 8060.9 ms | 1070/s, p99 7798.8 ms | - |
| 2-axon-e3-zipf-sweep | axon | 166/s, p99 16.9 ms | 736/s, p99 4.9 ms | 1077/s, p99 13.3 ms | 1749/s, p99 12.2 ms | 1784/s, p99 36.4 ms | 1357/s, p99 254.0 ms | 1826/s, p99 189.4 ms | 1816/s, p99 397.3 ms | 980/s, p99 2605.1 ms | 1719/s, p99 1663.0 ms | 1789/s, p99 3244.0 ms | 1835/s, p99 4784.1 ms | 1901/s, p99 6979.6 ms | - |
| 2-wow-e3-zipf-sweep | wow | 502/s, p99 5.3 ms | 737/s, p99 4.2 ms | 849/s, p99 17.8 ms | 1767/s, p99 9.3 ms | 2572/s, p99 17.9 ms | 1809/s, p99 174.1 ms | 1037/s, p99 487.4 ms | 1030/s, p99 917.5 ms | 1719/s, p99 1802.2 ms | 1122/s, p99 3522.6 ms | 1208/s, p99 6029.3 ms | 1423/s, p99 8454.1 ms | 3296/s, p99 7536.6 ms | 4107/s, p99 8093.7 ms |
| 1-wow-e1-hot-sweep | wow | 1335/s, p99 1.1 ms | 1854/s, p99 1.9 ms | 1932/s, p99 8.3 ms | 3662/s, p99 4.3 ms | 5942/s, p99 5.5 ms | 7110/s, p99 16.3 ms | 6432/s, p99 31.1 ms | 16570/s, p99 17.5 ms | 15723/s, p99 46.3 ms | 16650/s, p99 69.6 ms | 16362/s, p99 164.9 ms | 34773/s, 258942 errors | - | - |
| 1-axon-e1-hot-sweep | axon | 1335/s, p99 1.2 ms | 1941/s, p99 1.6 ms | 1871/s, p99 10.2 ms | 2347/s, p99 8.4 ms | 2454/s, p99 20.0 ms | 1506/s, p99 212.0 ms | 2452/s, p99 50.7 ms | 2525/s, p99 76.3 ms | 1336/s, p99 704.5 ms | 663/s, p99 1122.3 ms | 650/s, p99 1933.3 ms | 2441/s, p99 3014.7 ms | 2380/s, p99 1818.6 ms | - |
| 2-axon-e1-hot-sweep | axon | 1343/s, p99 1.2 ms | 1942/s, p99 1.6 ms | 1832/s, p99 10.5 ms | 686/s, p99 187.4 ms | 2428/s, p99 20.0 ms | 1930/s, p99 91.6 ms | 2475/s, p99 45.3 ms | 2480/s, p99 77.3 ms | 1822/s, p99 647.2 ms | 2475/s, p99 294.9 ms | 2477/s, p99 505.9 ms | 2042/s, p99 2342.9 ms | 2423/s, p99 1794.0 ms | - |
| 2-wow-e1-hot-sweep | wow | 1342/s, p99 1.1 ms | 1859/s, p99 1.9 ms | 1939/s, p99 8.1 ms | 3699/s, p99 4.2 ms | 6000/s, p99 5.3 ms | 6684/s, p99 16.8 ms | 13564/s, p99 10.0 ms | 16775/s, p99 16.8 ms | 12459/s, p99 68.6 ms | 8974/s, p99 292.9 ms | 9262/s, p99 380.9 ms | 34886/s, 259601 errors | - | - |

| Run | Arm | Rate | Throughput | OK | Failed | p50 | p95 | p99 | p999 | Worst-second p99 | Server CPU | Container CPU | Load generator | Busiest | CPU ms/op | Alloc/op | wow.query.busy (bulkhead) | Query bound | Published stream | Store maintenance | Store latency | Errors |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |


