# GCP Multi-VM Saturation Snapshot

Measured on 2026-12-14 through 2026-12-16 on dedicated GCP C3 virtual machines (`Intel(R) Xeon(R) Platinum 8481C`, single-zone VPC), in the **clean** measurement mode: commit `fdbd9dd709` (`main`) for the 1-node and 3-node standard `c3-standard-8-lssd` sweeps and Phase 1 A/A calibration, commit `f086f37694` (PR #9586) for the `T2-Scale` 2-node scaling sweeps, and commit `69fa8a295d` (PR #9635 Wave 3 + PR #9637 Wave 4) for the refreshed `T2-Scale` 1-node and 3-node PG+Kafka horizontal scaling sweeps and sustained open-loop runs. Every process runs on its own VM: the load generator, each Wow node, the store (PostgreSQL 17 or MongoDB 8.0.38 with `GLIBC_TUNABLES=glibc.pthread.rseq=1`), and Kafka (KRaft). The structured data and headline figures are in [`gcp-snapshot/`](gcp-snapshot/).

## Environment

| Component | Machine type | Storage / Network | Settings |
| --- | --- | --- | --- |
| Load generator | `c3-highcpu-22` (22 vCPU, 43 GiB) | VPC, ~0.22 ms RTT | JDK `25.0.5.1+2`, `--http-clients=4` (standard) / `8`–`24` (`T2-Scale`, work-stealing + pinned client pool), `--in-flight-per-target=8192` |
| Wow node(s) | `c3-standard-8` (8 vCPU, 31 GiB) × 1, 2, or 3 | VPC, ~0.22 ms RTT | JDK `25.0.5.1+2`, `-Xms4g -Xmx4g -XX:+UseG1GC`, Kafka publishing on |
| Store (standard) | `c3-standard-8-lssd` (8 vCPU, 31 GiB) | 2×375 GiB Local NVMe RAID-0 | PG 17 (`synchronous_commit=on`, `full_page_writes=on`, `fsync=on`, `pool=10` default and `pool=32`); MongoDB 8.0.38 (`w:majority, j:true`, `rseq=1`) |
| Store (T2-Scale) | `c3-standard-22-lssd` (22 vCPU, 86 GiB) | 4×375 GiB Local NVMe RAID-0 (`/dev/md0`) | PG 17 (`synchronous_commit=on`, `full_page_writes=on`, `fsync=on`, `pool=32`) |
| Bus | `c3-standard-8-lssd` (8 vCPU, 31 GiB) | 2×375 GiB Local NVMe RAID-0 | 1-broker KRaft Kafka (`acks=all`) |

All sweeps ran against 100,000 seeded and primed accounts with zero anomalies (`anomalies=[]`), zero generator saturation (standard sweeps ≤ 4.32 of 22 cores; `T2-Scale` 115k/s peak at 77–82% of 22 cores), and settled queues before each sweep.

## Single-node sweeps (`c3-standard-8` app + `c3-standard-8-lssd` store)

Peak is the best closed-loop step with at most 1% failed commands (in the `T2-Scale` scaling section below, the primary column and `summary.json` record the stricter `0-err peak`, with any higher `<=1%` 429 peak noted explicitly); sustainable is the highest step with `p99 ≤ 200 ms` and zero errors. Two independent repeats (`r1` / `r2`) were run per case; [`headline.json`](gcp-snapshot/headline.json) quotes `r1`'s full curve.

| Store | Pool / Allocator | Scenario | Keys | Peak (`≤1%` err, `r1`) | Sustainable (`p99≤200ms`, 0 err, `r1`) | Peak (`r2`) | Past-peak answered (`429` admission) |
| --- | --- | --- | --- | ---: | ---: | ---: | ---: |
| PostgreSQL 17 | `pool=10` | E1 | uniform | **17,374.8/s** (c=2,048) | **16,242.2/s** (c=1,024, p99 139.3 ms) | 16,641.9/s | — |
| PostgreSQL 17 | `pool=10` | E1 | Zipf | **18,264.7/s** (c=512) | **18,264.7/s** (c=512, p99 129.0 ms) | 18,106.5/s | 20,820.9 / 20,785.8/s (c=2,048) |
| PostgreSQL 17 | `pool=10` | E1 | one hot account | **13,095.9/s** (c=256) | **13,095.9/s** (c=256, p99 56.3 ms) | 12,970.2/s | 17,459.6 / 18,550.9/s (c=2,048) |
| PostgreSQL 17 | `pool=10` | E3 | uniform | **6,460.5/s** (c=512) | **6,460.5/s** (c=512, p99 142.3 ms) | 6,601.1/s | — |
| PostgreSQL 17 | `pool=32` | E1 | uniform | **20,134.7/s** (c=1,024) | **20,134.7/s** (c=1,024, p99 123.4 ms) | 19,972.6/s | — |
| PostgreSQL 17 | `pool=32` | E3 | uniform | **6,788.9/s** (c=512) | **6,788.9/s** (c=512, p99 153.6 ms) | 6,670.3/s | — |
| MongoDB 8.0.38 | `rseq=1` | E1 | uniform | **18,203.6/s** (c=4,096) | **15,083.1/s** (c=512, p99 99.3 ms) | 17,742.8/s | — |
| MongoDB 8.0.38 | `rseq=1` | E1 | Zipf | **20,843.5/s** (c=1,024) | **20,464.4/s** (c=512, p99 115.2 ms) | 20,802.5/s | 24,603.9 / 24,986.2/s (c=2,048) |
| MongoDB 8.0.38 | `rseq=1` | E1 | one hot account | **13,251.7/s** (c=128) | **13,251.7/s** (c=128, p99 25.1 ms) | 13,261.3/s | 18,930.4 / 18,953.9/s (c=2,048) |
| MongoDB 8.0.38 | `rseq=1` | E3 | uniform | **6,738.0/s** (c=1,024) | **6,678.1/s** (c=512, p99 152.6 ms) | 6,802.1/s | — |

Raising PostgreSQL's Hikari pool from Spring Boot's default `10` to `32` increases single-node E1 peak by **+18%** (`17,008/s` → `20,054/s` mean) and E3 peak by **+3%**.

### Native Linux x86_64 MongoDB 8.0 `rseq=0` vs `rseq=1`

On native Linux x86_64 (`Intel Xeon Platinum 8481C`, `c3-standard-8-lssd`), the shipped `mongo:8.0.38` setting (`GLIBC_TUNABLES=glibc.pthread.rseq=0`) drops the single-node E1 burst peak by **-45.6%** (`9,772.0/s` at `c=128` vs `17,973.2/s` mean with `rseq=1`) and collapses `c=4,096` by **2.9×** (`6,104.8/s` vs `18,203.6/s`). Even in open loop at `2,500/s`, `rseq=1` cuts p50 by **-25%** (`2.14 ms` vs `2.86 ms`) and MongoDB CPU by **-13.5%** (`135.9%` vs `157.1%`).

## Three-node multi-VM sweeps (`3 × c3-standard-8` app + `c3-standard-8-lssd` store)

Unlike single-host workstation tests where 3 nodes dropped throughput by 35–41% due to core contention, running 3 Wow nodes on dedicated VMs increases cluster throughput over a single node:

| Store | Pool / Allocator | Scenario | Peak (`r1`) | Sustainable (`p99≤200ms`, 0 err, `r1`) | Peak (`r2`) | Fixed `c=1,024` 60 s |
| --- | --- | --- | ---: | ---: | ---: | ---: |
| PostgreSQL 17 | `pool=10` | E1 | **21,975.3/s** (c=256) | **21,975.3/s** (c=256, p99 45.6 ms) | 22,440.7/s | 19,513.0/s |
| PostgreSQL 17 | `pool=10` | E3 | **7,855.4/s** (c=512) | **7,855.4/s** (c=512, p99 193.5 ms) | 7,244.3/s | 7,616.1/s |
| PostgreSQL 17 | `pool=32` | E1 | **24,339.5/s** (c=2,048) | **23,349.9/s** (c=256, p99 35.3 ms) | — | — |
| PostgreSQL 17 | `pool=32` | E3 | **7,841.5/s** (c=512) | **7,841.5/s** (c=512, p99 174.1 ms) | — | — |
| MongoDB 8.0.38 | `rseq=1` | E1 | **21,280.1/s** (c=256) | **21,280.1/s** (c=256, p99 29.4 ms) | 21,812.3/s | 17,905.2/s |
| MongoDB 8.0.38 | `rseq=1` | E3 | **6,551.2/s** (c=512) | **6,551.2/s** (c=512, p99 191.5 ms) | 6,154.2/s | 5,174.2/s |

At 3 nodes with `pool=10`, PostgreSQL E1 rises **+31%** (`22.2k` vs `17.0k/s` 2-repeat mean) and E3 rises **+15.6%** (`7.55k` vs `6.53k/s` 2-repeat mean; `+21.6%` on `r1`); MongoDB E1 rises **+20%** (`21.5k` vs `18.0k/s` mean), while MongoDB E3 dips **-6.2%** (`6.35k` vs `6.77k/s` mean; `-2.8%` on `r1`).

## Horizontal scaling (`T2-Scale`: 1 → 2 → 3 nodes against `c3-standard-22-lssd` PG 17, commits `f086f37694` and `69fa8a295d`)

To remove the 8-vCPU store ceiling, we paired 1, 2, and 3 `c3-standard-8` Wow nodes (`pool=32`, `-Xms4g -Xmx4g -XX:+UseG1GC`) against a 22-vCPU `c3-standard-22-lssd` PostgreSQL 17 store with 4×375 GiB Local NVMe SSDs in RAID-0 (`/dev/md0`, `shared_buffers=24GB`, `effective_cache_size=64GB`, `max_connections=500`).

The 1-node and 3-node PG+Kafka scaling cells below were refreshed on commit `69fa8a295d`, which combines:
- **PR #9586 (`f086f37694`)**: pooled Reactor Netty HTTP/1.1 cluster transport, zero-tree streaming forward codec, and `--routing=partition-aware` in `:benchmark-load`;
- **PR #9603 (`b451a4e76b`) & PR #9615 (`e865fb7aff`)**: `pinReadCommitted` (eliminating per-borrow `SHOW TRANSACTION ISOLATION LEVEL`), two-tier `SharedStates` eviction (65,536 capacity), Jackson recycling pool, bounded-load HRW `22/21/21` lease balance, and the uncapped `TopicSink` / distinct-key `KafkaTopicProducer` fast path;
- **PR #9635 (`b055e2eee6`, Wave 3)**: direct Reactor Netty `FastCommandHandler` public command ingress (verified active across 100% of node boots), UTF-8 state JSON reuse across `SharedStates`/snapshots/`TopicSink`, subscription coroutine/wait-signal batching, parallel empty-DB PostgreSQL DDL cold-start serialization (`0` race errors across all simultaneous 3-node starts), and sharded `OpenLoop` pacing;
- **PR #9637 (`69fa8a295d`, Wave 4)**: adaptive burst mergers (`2 → 8` on `pool=32`) in `PartitionAppendQueue` (matching `SnapshotWrites`'s hysteresis), removing the fixed 2-merger append ceiling; 3N PA E1 (`115,009.0/s`), 3N PA E3 (`26,920.9/s`), 3N RR E1 (`73,471.0/s`), and 50k/70k open-loop runs used `:benchmark-load` with work-stealing + pinned `HttpClient` pooling (`--http-clients=24`) and zero production server changes atop `69fa8a295d`.

The 2-node rows were not re-run after `#9586` and remain on commit `f086f37694` (with their speedups computed against `f086f37694`'s 1-node baseline of `23,038.2/s` E1 and `7,645.5/s` E3).

| Nodes | Scenario | Routing | Build | `#9586` (`f086f37694`) 0-err peak | Current 0-err peak | vs `#9586` | Sustainable (`p99≤200ms`, 0 err) | Speedup vs 1N |
| ---: | --- | --- | --- | ---: | ---: | ---: | ---: | ---: |
| 1 | E1 | 1-node (0-hop) | `69fa8a295d` | 23,038.2/s (`c=1,024`) | **39,935.7/s** (`c=2,048`; `38,168.8/s` @ `c=512`, p99 `32.3 ms`; 0 err thru `c=4,096`) | **+73.3%** | **39,935.7/s** (`c=2,048`, p50 49.2 ms, p99 104.4 ms) | 1.00× |
| 2 | E1 | Blind round-robin | `f086f37694` | 25,397.9/s (`c=2,048`) | 25,397.9/s (`c=2,048`) | — | 24,769.0/s (`c=1,024`, p99 103.9 ms) | 1.10× |
| 2 | E1 | Partition-aware | `f086f37694` | 37,528.3/s (`c=2,048`) | 37,528.3/s (`c=2,048`, 0 err thru `c=4,096`) | — | 37,528.3/s (`c=2,048`, p99 135.2 ms) | 1.63× |
| 3 | E1 | Blind round-robin | `69fa8a295d` | 34,490.9/s (`c=2,048`) | **73,471.0/s** (`c=2,048`, 0 err thru `c=2,048`) | **+113.0%** | **73,471.0/s** (`c=2,048`, p50 25.7 ms, p99 62.0 ms) | **1.84×** |
| 3 | E1 | Partition-aware | `69fa8a295d` | ≥ 45,931.1/s (`c=4,096`) | **115,009.0/s** (`c=4,096`, 0 err; `108,682.0/s` @ `c=2,048`, p99 `49.7 ms`; `115,714.5/s` `<=1%` peak @ `c=8,192`, `0.59%` 429) | **+150.4%** | **115,009.0/s** (`c=4,096`, p50 31.9 ms, p99 91.6 ms) | **2.88×** |
| 1 | E3 | 1-node (0-hop) | `69fa8a295d` | 7,645.5/s (`c=512`) | **14,201.3/s** (`c=2,048`, 0 err thru `c=2,048`) | **+85.7%** | **13,667.9/s** (`c=1,024`, p50 72.2 ms, p99 135.2 ms) | 1.00× |
| 2 | E3 | Blind round-robin | `f086f37694` | 9,820.1/s (`c=1,024`) | 9,820.1/s (`c=1,024`) | — | 8,914.7/s (`c=512`, p99 118.8 ms) | 1.28× |
| 2 | E3 | Partition-aware | `f086f37694` | 11,517.3/s (`c=1,024`) | 11,517.3/s (`c=1,024`, 0 err thru `c=4,096`) | — | 10,074.9/s (`c=512`, p99 109.6 ms) | 1.51× |
| 3 | E3 | Blind round-robin | `69fa8a295d` | 13,310.5/s (`c=1,024`) | **18,621.8/s** (`c=1,024`, 0 err; `20,102.4/s` `<=1%` peak @ `c=2,048` w/ `0.11%` 429) | **+39.9%** | **18,621.8/s** (`c=1,024`, p50 50.2 ms, p99 100.9 ms) | **1.31×** |
| 3 | E3 | Partition-aware | `69fa8a295d` | 14,290.4/s (`c=2,048`) | **26,920.9/s** (`c=2,048`, 0 err across all 13 steps `c=1..4,096`) | **+88.4%** | **26,920.9/s** (`c=2,048`, p50 67.1 ms, p99 190.5 ms) | **1.90×** |

*(For reference without Kafka transport on Wave 3 `#9635`, 1N PG `none` E1 (`pool=32`) reached **30,139.9/s** at `c=1,024`, `p50 32.4 ms`, `p99 74.2 ms`, 0 errors through `c=4,096`, `0 stateRebuilt`.)*

### Sustained open-loop scaling (`clean` mode, 15 s warm-up + 45 s measured, `anomalies=[]`, commits `b055e2eee6` & `69fa8a295d`)

| Run | Target / Achieved | OK / Failed | p50 / p95 / p99 / p999 | App CPU (per node) | `nodeCpuPerOp` | `allocPerOp` | PG (`xact/s`) / Kafka CPU | Kafka lag (catch-up) & `stateRebuilt` |
| --- | ---: | ---: | --- | --- | ---: | ---: | --- | --- |
| `#9586` `rr-3n-e1-10k` (3N RR, `f086f37694`) | 10,000.0/s | 450,000 / 0 | 2.30 / 8.26 / 73.22 / 132.1 ms | 11.37 cores (`3.81 / 3.60 / 3.96`) | 1.137 ms/op | 121.9 KiB/op | 371.3% (`25,007/s`) / 14.6% | 1,978 (`1.68 s`), 0 rebuilt |
| `#9586` `pa-3n-e1-25000` (3N PA, `f086f37694`) | 25,000.0/s | 1,125,000 / 0 | 5.31 / 24.83 / 72.19 / 192.5 ms | 13.97 cores (`4.22 / 3.93 / 5.82`) | 0.559 ms/op | 97.6 KiB/op | 646.9% (`35,892/s`) / 15.3% | 255,872 (`36.7 s`), 469,717 rebuilt |
| `#9635` `s1-1n-none-e1-6650` (1N PG `none`) | **6,650.0/s** | **299,250 / 0** | **1.42** / 2.69 / **11.65** / 42.75 ms | **3.38 cores** (`3.38`) | **0.508 ms/op** | **41.8 KiB/op** | **187.1%** (`8,138/s`) / off | n/a, **0** rebuilt |
| `#9635` `s3-3n-rr-e1-10000` (3N RR) | **10,000.0/s** | **450,000 / 0** | **1.46** / 3.06 / **19.84** / 59.13 ms | **9.08 cores** (`3.06 / 3.01 / 3.01`) | **0.908 ms/op** | **79.7 KiB/op** | **347.5%** (`15,784/s`) / 13.7% | 2,091 (**0.64 s**), **0** rebuilt |
| `#9637` `sa-1n-kafka-e1-15000` (1N PG+Kafka) | **15,000.0/s** | **675,000 / 0** | **3.09** / 12.61 / **51.20** / 95.23 ms | **4.95 cores** (`4.95`) | **0.330 ms/op** | **46.9 KiB/op** | **227.1%** (`7,779/s`) / 13.8% | 9,379 (**0.64 s**), **0** rebuilt |
| `#9637` `sc-3n-pa-e1-25000` (3N PA) | **25,000.0/s** | **1,125,000 / 0** | **2.69** / 14.91 / **59.14** / 166.91 ms | **9.35 cores** (`3.16 / 3.10 / 3.10`) | **0.374 ms/op** | **44.8 KiB/op** | **524.7%** (`12,591/s`, 23.9% of 22 vCPU) / 18.7% | 12,121 (**0.68 s**), **0** rebuilt |
| `#9637` `r4-3n-pa-e1-50000` (3N PA)* | **49,892.6/s** (`99.79%`) | **2,245,166** / 4,834 `429` | **5.47** / 30.59 / **190.46** / 327.68 ms | **12.20 cores** (`4.13 / 4.05 / 4.03`, 50.8% of 24 vCPU) | **0.245 ms/op** | **42.0 KiB/op** | **647.8%** (`7,989/s`, 29.4% of 22 vCPU) / 20.7% | 17,777 (**1.76 s**), **0** rebuilt |
| `#9637` `r5-3n-pa-e1-70000` (3N PA)* | **69,496.0/s** (`99.28%`) | **3,127,321** / 22,679 `429` | **9.09** / 43.26 / **150.53** / 339.97 ms | **14.46 cores** (`4.89 / 4.81 / 4.75`, 60.3% of 24 vCPU) | **0.208 ms/op** | **41.5 KiB/op** | **766.8%** (`5,589/s`, 34.9% of 22 vCPU) / 24.5% | 4,209 (**1.84 s**), **0** rebuilt |

*\*At `50,000/s` and `70,000/s` sustained open-loop (`0` generator-overload, `waitingForConnection=0`), 41–42 of 45 measured seconds ran at `p50 5.2–9.0 ms`, `p99 36.9–51.5 ms`, with brief simultaneous `429 wow.command.busy` bursts (`0.21%` / `0.72%`) on 2–3 isolated seconds.*

**Scaling findings (`#9635` + `#9637`, `69fa8a295d`):**
- **115,009/s 0-err peak E1 (`2.88×` 1N) & 26,921/s 0-err peak E3 (`p99 190.5 ms`) with partition-aware zero-hop routing:** 3-node partition-aware E1 reached **115,009.0/s** `0-err peak` at `c=4,096` (`p50 31.9 ms`, `p99 91.6 ms`, **+150.4%** vs `#9586`'s `45,931.1/s` and **+67.5%** vs `#9615`'s `68,675.2/s`), `108,682.0/s` zero-error at `c=2,048` (`p50 15.7 ms`, `p99 49.7 ms`), and **115,714.5/s** `<=1%` peak at `c=8,192` (`--http-clients=32`, `0.59%` 429) — hitting the true 24-vCPU physical ceiling of the 3 app nodes (`90–94%` app CPU, `0.180 ms/op`) with PostgreSQL right behind at `80–81.5%` of 22 vCPU (`waitingForConnection=0`, **0 `stateRebuilt`**, **0 `tailRead.overflow`**). 3-node partition-aware E3 (2-aggregate Saga) reached **26,920.9/s** at `c=2,048` (`p50 67.1 ms`, `p99 190.5 ms` — now sustainable under 200 ms, **+88.4%** vs `#9586`, **+31.7%** sustainable vs `#9615`'s `20,439.6/s`) with **zero errors across all 13 steps (`c=1..4,096`)**, `0 stateRebuilt`, and `0 tailRead.overflow`.
- **Single-node PG+Kafka jumps to 39,935.7/s E1 & 14,201.3/s E3:** adaptive burst mergers (`2 → 8` on `pool=32`) + Wave 3 engine optimizations lifted 1N PG+Kafka E1 by **+73.3%** vs `#9586` (`23,038.2/s` → **39,935.7/s**, `p99 104.4 ms`, `38,168.8/s` @ `c=512` with `p99 32.3 ms`, 0 errors through `c=4,096`, `0 stateRebuilt`, `0 overflow`) and 1N PG+Kafka E3 by **+85.7%** (`7,645.5/s` → **14,201.3/s** peak; **13,667.9/s** sustainable at `p99 135.2 ms`). At `15,000/s` open-loop, 1N app CPU dropped to `4.95 cores` (`0.330 ms/op`), allocation dropped to `46.9 KiB/op`, and Kafka caught up in `0.64 s` with `0 stateRebuilt`.
- **Blind round-robin scales to 73,471.0/s E1 (`+113.0%` vs `#9586`) & 18,621.8/s E3:** 3-node blind round-robin E1 doubled from `34,490.9/s` (`#9586`) to **73,471.0/s** zero-error (`c=2,048`, `p50 25.7 ms`, `p99 62.0 ms`, `1.84×` 1N, `0 stateRebuilt`, `0 overflow`) and E3 climbed to **18,621.8/s** zero-error (`c=1,024`, `p99 100.9 ms`; `20,102.4/s` @ `c=2,048` w/ `0.11%` 429). Open-loop `10,000/s` dropped to `p50 1.46 ms`, `p99 19.84 ms`, `9.08 cores` (`3.06 / 3.01 / 3.01 c`, spread `0.05 c`), and `79.7 KiB/op`.
- **Sustained 50k/s & 70k/s open-loop and exact `22/21/21` lease balance:** across all three-node runs, `wow_lease` split 64 partitions into exact `22 / 21 / 21` and simultaneous empty-DB cold starts completed with `0` DDL race errors. At `25,000/s` open-loop (3N PA), per-node CPU converged to `3.16 / 3.10 / 3.10` cores (spread `0.06 c`, `0.374 ms/op`, `-33.1%` vs `#9586`), allocation fell `-54.1%` (`97.6` → `44.8 KiB/op`), `stateRebuilt` stayed **`0`**, and Kafka caught up in `0.68 s`. At **`50,000/s`** (`49,892.6/s` achieved, `p50 5.47 ms`, `p99 190.46 ms`, `0.245 ms/op`, `42.0 KiB/op`) and **`70,000/s`** (`69,496.0/s` achieved, `p50 9.09 ms`, `p99 150.53 ms`, `0.208 ms/op`, `41.5 KiB/op`), all 3 nodes held `0.10–0.14 c` balance with **`0 stateRebuilt`** and **`0 tailRead.overflow`**.

## Phase 1 Multi-VM A/A Noise Calibration

Four alternating A/A pairs (8 clean runs per suite, 40 runs total, 0 failed requests) establish the measurement noise floor of this dedicated-VM GCP harness:

| Suite | Rate | Throughput | p50 (max pair dev) | p95 (max pair dev) | p99 (max pair dev) | Node CPU/op | Store CPU/op | Alloc/op |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| `t1-pg-e1` (1N PG) | 4,000/s | 4,000.0/s (0.00%) | 1.74 ms (**3.24%**) | 2.96 ms (11.18%) | 10.05 ms (21.81%) | 0.856 ms (1.19%) | 0.380 ms (3.85%) | 111.6 KB (0.42%) |
| `t1-pg-e3` (1N PG) | 1,500/s | 1,500.0/s (0.00%) | 3.85 ms (**1.67%**) | 8.10 ms (3.69%) | 20.80 ms (14.12%) | 1.967 ms (1.71%) | 1.032 ms (1.77%) | 288.6 KB (0.42%) |
| `t1-mongo-e1` (1N Mongo) | 2,500/s | 2,500.0/s (0.00%) | 2.33 ms (**5.00%**) | 4.14 ms (2.77%) | 6.38 ms (15.19%) | 0.695 ms (2.91%) | 0.562 ms (9.05%) | 120.7 KB (0.80%) |
| `t1-mongo-e3` (1N Mongo) | 900/s | 900.0/s (0.00%) | 5.05 ms (18.55%) | 8.61 ms (8.27%) | 15.39 ms (110.43%) | 1.736 ms (3.30%) | 1.772 ms (20.64%) | 324.7 KB (2.12%) |
| `t2-pg-e1` (3N PG) | 10,000/s | 10,000.0/s (0.00%) | 3.16 ms (**3.59%**) | 9.44 ms (17.22%) | 48.13 ms (118.47%) | 1.164 ms (1.98%) | 0.430 ms (0.84%) | 163.9 KB (0.26%) |
