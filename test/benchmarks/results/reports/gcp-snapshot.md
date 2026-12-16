# GCP Multi-VM Saturation Snapshot

Measured on 2026-12-14 and 2026-12-15 on dedicated GCP C3 virtual machines (`Intel(R) Xeon(R) Platinum 8481C`, single-zone VPC), in the **clean** measurement mode: commit `fdbd9dd709` (`main`) for the 1-node and 3-node standard `c3-standard-8-lssd` sweeps and Phase 1 A/A calibration, commit `f086f37694` (PR #9586) for the `T2-Scale` 2-node scaling sweeps, and commit `e865fb7aff` (PR #9603 + PR #9615) for the refreshed `T2-Scale` 1-node and 3-node PG+Kafka horizontal scaling sweeps and sustained open-loop runs. Every process runs on its own VM: the load generator, each Wow node, the store (PostgreSQL 17 or MongoDB 8.0.38 with `GLIBC_TUNABLES=glibc.pthread.rseq=1`), and Kafka (KRaft). The structured data and headline figures are in [`gcp-snapshot/`](gcp-snapshot/).

## Environment

| Component | Machine type | Storage / Network | Settings |
| --- | --- | --- | --- |
| Load generator | `c3-highcpu-22` (22 vCPU, 43 GiB) | VPC, ~0.22 ms RTT | JDK `25.0.5.1+2`, `--http-clients=4`, `--in-flight-per-target=8192` |
| Wow node(s) | `c3-standard-8` (8 vCPU, 31 GiB) × 1, 2, or 3 | VPC, ~0.22 ms RTT | JDK `25.0.5.1+2`, `-Xms4g -Xmx4g -XX:+UseG1GC`, Kafka publishing on |
| Store (standard) | `c3-standard-8-lssd` (8 vCPU, 31 GiB) | 2×375 GiB Local NVMe RAID-0 | PG 17 (`synchronous_commit=on`, `pool=10` default and `pool=32`); MongoDB 8.0.38 (`w:majority, j:true`, `rseq=1`) |
| Store (T2-Scale) | `c3-standard-22-lssd` (22 vCPU, 86 GiB) | 4×375 GiB Local NVMe RAID-0 (`/dev/md0`) | PG 17 (`synchronous_commit=on`, `pool=32`) |
| Bus | `c3-standard-8-lssd` (8 vCPU, 31 GiB) | 2×375 GiB Local NVMe RAID-0 | 1-broker KRaft Kafka (`acks=all`) |

All sweeps ran against 100,000 seeded and primed accounts with zero anomalies (`anomalies=[]`), zero generator saturation (peak generator load ≤ 4.32 of 22 cores), and settled queues before each sweep.

## Single-node sweeps (`c3-standard-8` app + `c3-standard-8-lssd` store)

Peak is the best closed-loop step with at most 1% failed commands; sustainable is the highest step with `p99 ≤ 200 ms` and zero errors. Two independent repeats (`r1` / `r2`) were run per case; [`headline.json`](gcp-snapshot/headline.json) quotes `r1`'s full curve.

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

At 3 nodes with `pool=10`, PostgreSQL E1 rises **+31%** (`22.2k` vs `17.0k/s` mean) and E3 rises **+19%**; MongoDB E1 rises **+20%** (`21.5k` vs `18.0k/s` mean).

## Horizontal scaling (`T2-Scale`: 1 → 2 → 3 nodes against `c3-standard-22-lssd` PG 17, commits `f086f37694` and `e865fb7aff`)

To remove the 8-vCPU store ceiling, we paired 1, 2, and 3 `c3-standard-8` Wow nodes (`pool=32`, `-Xms4g -Xmx4g -XX:+UseG1GC`) against a 22-vCPU `c3-standard-22-lssd` PostgreSQL 17 store with 4×375 GiB Local NVMe SSDs in RAID-0 (`/dev/md0`, `shared_buffers=24GB`, `effective_cache_size=64GB`, `max_connections=500`).

The 1-node and 3-node PG+Kafka scaling cells below were refreshed on commit `e865fb7aff`, which combines:
- **PR #9586 (`f086f37694`)**: pooled Reactor Netty HTTP/1.1 cluster transport, zero-tree streaming forward codec, and `--routing=partition-aware` in `:benchmark-load`;
- **PR #9603 (`b451a4e76b`)**: eliminated per-borrow `SHOW TRANSACTION ISOLATION LEVEL` SQL (`pinReadCommitted`), two-tier `SharedStates` eviction (65,536 capacity), Jackson recycling pool, and WebFlux cancel-storm elimination;
- **PR #9615 (`e865fb7aff`)**: bounded-load HRW partition placement (`22/21/21` exact split across 64 partitions on 3 nodes, verified across all 8 three-node runs vs the prior `21/18/25` skew) and the uncapped `TopicSink` / distinct-key `KafkaTopicProducer` fast path.

The 2-node rows were not re-run in `#9603`/`#9615` and remain on commit `f086f37694` (with their speedups computed against `f086f37694`'s 1-node baseline of `23,038.2/s` E1 and `7,645.5/s` E3).

| Nodes | Scenario | Routing | Build | `#9586` (`f086f37694`) 0-err peak | Current 0-err peak | vs `#9586` | Sustainable (`p99≤200ms`, 0 err) | Speedup vs 1N |
| ---: | --- | --- | --- | ---: | ---: | ---: | ---: | ---: |
| 1 | E1 | 1-node (0-hop) | `e865fb7aff` | 23,038.2/s (`c=1,024`) | **27,801.0/s** (`c=1,024`, 0 err thru `c=4,096`) | **+20.7%** | **27,801.0/s** (`c=1,024`, p50 35.3 ms, p99 80.4 ms) | 1.00× |
| 2 | E1 | Blind round-robin | `f086f37694` | 25,397.9/s (`c=2,048`) | 25,397.9/s (`c=2,048`) | — | 24,769.0/s (`c=1,024`, p99 103.9 ms) | 1.10× |
| 2 | E1 | Partition-aware | `f086f37694` | 37,528.3/s (`c=2,048`) | 37,528.3/s (`c=2,048`, 0 err thru `c=4,096`) | — | 37,528.3/s (`c=2,048`, p99 135.2 ms) | 1.63× |
| 3 | E1 | Blind round-robin | `e865fb7aff` | 34,490.9/s (`c=2,048`) | **57,576.4/s** (`c=2,048`, 0 err thru `c=2,048`) | **+66.9%** | **57,576.4/s** (`c=2,048`, p50 33.3 ms, p99 82.9 ms) | **2.07×** |
| 3 | E1 | Partition-aware | `e865fb7aff` | ≥ 45,931.1/s (`c=4,096`) | **68,675.2/s** (`c=1,024`; `68,411.0/s` @ `c=2,048`; 0 err across all 14 steps `c=1..8,192`) | **+49.5%** | **68,675.2/s** (`c=1,024`, p50 13.2 ms, p99 47.1 ms) | **2.47×** |
| 1 | E3 | 1-node (0-hop) | `e865fb7aff` | 7,645.5/s (`c=512`) | **8,546.8/s** (`c=512`, 0 err thru `c=2,048`) | **+11.8%** | **8,546.8/s** (`c=512`, p50 58.1 ms, p99 104.4 ms) | 1.00× |
| 2 | E3 | Blind round-robin | `f086f37694` | 9,820.1/s (`c=1,024`) | 9,820.1/s (`c=1,024`) | — | 8,914.7/s (`c=512`, p99 118.8 ms) | 1.28× |
| 2 | E3 | Partition-aware | `f086f37694` | 11,517.3/s (`c=1,024`) | 11,517.3/s (`c=1,024`, 0 err thru `c=4,096`) | — | 10,074.9/s (`c=512`, p99 109.6 ms) | 1.51× |
| 3 | E3 | Blind round-robin | `e865fb7aff` | 13,310.5/s (`c=1,024`) | **16,560.2/s** (`c=1,024`; `17,331.6/s` @ `c=2,048` w/ 0.45% 429) | **+24.4%** | **16,560.2/s** (`c=1,024`, p50 57.6 ms, p99 121.3 ms) | **1.94×** |
| 3 | E3 | Partition-aware | `e865fb7aff` | 14,290.4/s (`c=2,048`) | **21,221.0/s** (`c=2,048`, 0 err across all 13 steps `c=1..4,096`) | **+48.5%** | **20,439.6/s** (`c=1,024`, p50 47.6 ms, p99 118.3 ms) | **2.48×** |

### Sustained open-loop scaling (`clean` mode, 15 s warm-up + 45 s measured, `anomalies=[]`, commit `e865fb7aff`)

| Run | Target / Achieved | OK / Failed | p50 / p95 / p99 / p999 | App CPU (per node) | `nodeCpuPerOp` | `allocPerOp` | PG (`xact/s`) / Kafka CPU | Kafka lag (catch-up) & `stateRebuilt` |
| --- | ---: | ---: | --- | --- | ---: | ---: | --- | --- |
| `#9586` `rr-3n-e1-10k` (3N RR, `f086f37694`) | 10,000.0/s | 450,000 / 0 | 2.30 / 8.26 / 73.22 / 132.1 ms | 11.37 cores (`3.81 / 3.60 / 3.96`) | 1.137 ms/op | 121.9 KiB/op | 371.3% (`25,007/s`) / 14.6% | 1,978 (`1.68 s`), 0 rebuilt |
| `#9586` `pa-3n-e1-25000` (3N PA, `f086f37694`) | 25,000.0/s | 1,125,000 / 0 | 5.31 / 24.83 / 72.19 / 192.5 ms | 13.97 cores (`4.22 / 3.93 / 5.82`) | 0.559 ms/op | 97.6 KiB/op | 646.9% (`35,892/s`) / 15.3% | 255,872 (`36.7 s`), 469,717 rebuilt |
| `#9615` `s2-1n-kafka-e1-15000` (1N PG+Kafka) | **15,000.0/s** | **675,000 / 0** | **3.77** / 26.88 / **71.17** / 105.47 ms | **5.96 cores** (`5.96`) | **0.397 ms/op** | **66.9 KiB/op** | **217.0%** (`7,315/s`) / 13.2% | **0** (**0.30 s**), **0** rebuilt |
| `#9615` `s3-3n-rr-e1-10000` (3N RR) | **10,000.0/s** | **450,000 / 0** | **1.66** / 3.44 / **27.14** / 62.72 ms | **10.30 cores** (`3.48 / 3.41 / 3.41`) | **1.030 ms/op** | **100.9 KiB/op** | **353.8%** (`15,332/s`) / 14.6% | **347** (`1.65 s`), **0** rebuilt |
| `#9615` `s4-3n-pa-e1-25000` (3N PA) | **25,000.0/s** | **1,125,000 / 0** | **3.42** / 19.58 / **64.25** / 167.94 ms | **11.47 cores** (`3.92 / 3.75 / 3.81`) | **0.459 ms/op** | **64.8 KiB/op** | **479.9%** (`11,025/s`, 21.8% of 22 vCPU) / 17.1% | **4,549** (`1.69 s`), **0** rebuilt |
| `#9615` `s4-3n-pa-e1-35000` (3N PA)* | **35,000.0/s** | **1,575,000 / 0** | 131.07 / 246.78 / 266.24 / 325.63 ms | **12.46 cores** (`4.25 / 4.08 / 4.13`, 52% of 24 vCPU) | **0.356 ms/op** | **62.1 KiB/op** | **477.2%** (`8,562/s`, 21.7% of 22 vCPU) / 16.8% | **15,191** (`1.75 s`), **0** rebuilt |

*\*At `35,000/s`, the single-threaded open-loop pacer in `:benchmark-load` approaches its ~35k/s dispatch ceiling (contributing pacing latency while all 3 app VMs sit at 52% CPU and PostgreSQL at 21.7% of 22 vCPU); closed-loop multi-worker saturation proves true cluster capacity is `68,675.2/s` at `p50 13.2 ms, p99 47.1 ms`.*

**Scaling findings (`#9603` + `#9615`, `e865fb7aff`):**
- **68.7k/s E1 & 21.2k/s E3 with partition-aware zero-hop routing (`2.47×` / `2.48×` 1N):** 3-node partition-aware E1 reached **68,675.2/s** at `c=1,024` (`p50 13.2 ms`, `p99 47.1 ms`, **+49.5%** vs `#9586`'s `45,931.1/s`) and held `68,411.0/s` at `c=2,048` (`p99 74.2 ms`) with **zero errors across all 14 steps (`c=1..8,192`)**, **0 `stateRebuilt`**, and **0 `tailRead.overflow`**. 3-node partition-aware E3 (2-aggregate Saga) reached **21,221.0/s** (`c=2,048`, **2.48×** 1N, **+48.5%** vs `#9586`; sustainable **20,439.6/s** at `c=1,024`, `p99 118.3 ms`) with **zero errors across all 13 steps (`c=1..4,096`)**.
- **Blind round-robin jumps +66.9% to 57,576.4/s (`2.07×` 1N):** 3-node blind round-robin E1 climbed from `34,490.9/s` (`#9586`) to **57,576.4/s** (`c=2,048`, `p50 33.3 ms`, `p99 82.9 ms`) and E3 climbed to **16,560.2/s** zero-error (`1.94×` 1N, `+24.4%`), with `0` `stateRebuilt` on E1 and `0` `tailRead.overflow` on both E1 and E3.
- **Zero Kafka sink tax on 1N writes (`27,801.0/s` E1, 0 lag at 15,000/s):** the uncapped `TopicSink` + distinct-key `KafkaTopicProducer` fast path lifted 1N PG+Kafka E1 by **+20.7%** (`23,038.2/s` → **27,801.0/s**, `p99 80.4 ms`, `0` errors through `c=4,096`) and eliminated sink lag at `15,000/s` open-loop (`0` entries behind at drain, caught up in `0.30 s`, `0 stateRebuilt`, PG transactions cut `-67.3%` from `22,398/s` to `7,315/s`, `p99 71.17 ms`).
- **Exact `22/21/21` lease balance (bounded-load HRW):** across all 8 three-node runs, `wow_lease` split 64 partitions into exact `22 / 21 / 21` (eliminating the prior `21 / 18 / 25` hotspot). At `25,000/s` open-loop (3N PA), per-node CPU converged to `3.92 / 3.75 / 3.81` cores (spread `0.17 c`, down from `4.22 / 3.93 / 5.82`, spread `1.89 c`), allocation fell `-33.6%` (`97.6` → `64.8 KiB/op`), PostgreSQL `xact/s` fell `-69.3%` (`35,892/s` → `11,025/s`, CPU `646.9%` → `479.9%`), `stateRebuilt` dropped from `469,717` to **`0`**, and Kafka catch-up dropped from `36.7 s` to **`1.69 s`**.

## Phase 1 Multi-VM A/A Noise Calibration

Four alternating A/A pairs (8 clean runs per suite, 40 runs total, 0 failed requests) establish the measurement noise floor of this dedicated-VM GCP harness:

| Suite | Rate | Throughput | p50 (max pair dev) | p95 (max pair dev) | p99 (max pair dev) | Node CPU/op | Store CPU/op | Alloc/op |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| `t1-pg-e1` (1N PG) | 4,000/s | 4,000.0/s (0.00%) | 1.74 ms (**3.24%**) | 2.96 ms (11.18%) | 10.05 ms (21.81%) | 0.856 ms (1.19%) | 0.380 ms (3.85%) | 111.6 KB (0.42%) |
| `t1-pg-e3` (1N PG) | 1,500/s | 1,500.0/s (0.00%) | 3.85 ms (**1.67%**) | 8.10 ms (3.69%) | 20.80 ms (14.12%) | 1.967 ms (1.71%) | 1.032 ms (1.77%) | 288.6 KB (0.42%) |
| `t1-mongo-e1` (1N Mongo) | 2,500/s | 2,500.0/s (0.00%) | 2.33 ms (**5.00%**) | 4.14 ms (2.77%) | 6.38 ms (15.19%) | 0.695 ms (2.91%) | 0.562 ms (9.05%) | 120.7 KB (0.80%) |
| `t1-mongo-e3` (1N Mongo) | 900/s | 900.0/s (0.00%) | 5.05 ms (18.55%) | 8.61 ms (8.27%) | 15.39 ms (110.43%) | 1.736 ms (3.30%) | 1.772 ms (20.64%) | 324.7 KB (2.12%) |
| `t2-pg-e1` (3N PG) | 10,000/s | 10,000.0/s (0.00%) | 3.16 ms (**3.59%**) | 9.44 ms (17.22%) | 48.13 ms (118.47%) | 1.164 ms (1.98%) | 0.430 ms (0.84%) | 163.9 KB (0.26%) |
