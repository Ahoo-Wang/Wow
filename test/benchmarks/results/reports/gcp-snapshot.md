# GCP Multi-VM Saturation Snapshot

Measured on 2026-12-14 through 2026-12-16 on dedicated GCP C3 virtual machines (`Intel(R) Xeon(R) Platinum 8481C`, single-zone VPC), in the **clean** measurement mode: commit `fdbd9dd709` (`main`) for the 1-node and 3-node standard `c3-standard-8-lssd` sweeps and Phase 1 A/A calibration, and single commit `826f205a09` (PR #9644 Wave 5, atop PR #9586, #9603, #9615, #9635 Wave 3, and #9637 Wave 4) for all `T2-Scale` 1-node, 2-node, and 3-node PG+Kafka horizontal scaling sweeps (`c3-standard-22-lssd`), the `4N / 6N / 8N` single-PostgreSQL horizontal scale-out ceiling campaign (`c3-standard-44-lssd`), and sustained open-loop runs. Every process runs on its own VM: the load generator, each Wow node, the store (PostgreSQL 17 or MongoDB 8.0.38 with `GLIBC_TUNABLES=glibc.pthread.rseq=1`), and Kafka (KRaft). The structured data and headline figures are in [`gcp-snapshot/`](gcp-snapshot/).

## Environment

| Component | Machine type | Storage / Network | Settings |
| --- | --- | --- | --- |
| Load generator | `c3-highcpu-22` (22 vCPU, 43 GiB); `n2-highcpu-64` (64 vCPU, 64 GiB) for `4N–8N` scale-out | VPC, ~0.22 ms RTT (~0.33 ms load→app on `n2-highcpu-64`) | JDK `25.0.5.1+2`, `--http-clients=4` (standard) / `24`–`32` (`T2-Scale`) / `48`–`64` (`4N–8N`, `-Xms16g -Xmx16g`), `--in-flight-per-target=8192` |
| Wow node(s) | `c3-standard-8` (8 vCPU, 31 GiB) × 1, 2, 3 (`T2-Scale`), or 4, 6, 8 (`4N–8N`) | VPC, ~0.20–0.22 ms RTT | JDK `25.0.5.1+2`, `-Xms4g -Xmx4g -XX:+UseG1GC`, Kafka publishing on |
| Store (standard) | `c3-standard-8-lssd` (8 vCPU, 31 GiB) | 2×375 GiB Local NVMe RAID-0 | PG 17 (`synchronous_commit=on`, `full_page_writes=on`, `fsync=on`, `pool=10` default and `pool=32`); MongoDB 8.0.38 (`w:majority, j:true`, `rseq=1`) |
| Store (T2-Scale 1N–3N) | `c3-standard-22-lssd` (22 vCPU, 86 GiB) | 4×375 GiB Local NVMe RAID-0 (`/dev/md0`) | PG 17 (`synchronous_commit=on`, `full_page_writes=on`, `fsync=on`, `pool=32`) |
| Store (4N–8N scale-out) | `c3-standard-44-lssd` (44 vCPU, 176 GiB) | 8×375 GiB Local NVMe RAID-0 (`/dev/md0`) | PG 17.12 (`shared_buffers=48GB`, `effective_cache_size=128GB`, `max_connections=800`, `max_wal_size=32GB`, `wal_buffers=64MB`, `checkpoint_timeout=15min`, `synchronous_commit=on`, `full_page_writes=on`, `fsync=on`, `wal_compression=lz4`, `pool=32`) |
| Bus | `c3-standard-8-lssd` (8 vCPU, 31 GiB) | 2×375 GiB Local NVMe RAID-0 | 1-broker KRaft Kafka (`acks=all`, 24 partitions) |

All sweeps ran against 100,000 seeded and primed accounts with zero anomalies (`anomalies=[]`), zero generator saturation (standard sweeps ≤ 4.32 of 22 cores; `T2-Scale` 132.1k/s peak at 81–83% of 22 cores; `4N–8N` 225.2k/s peak at 71.5–71.6% of 64 cores), and settled queues before each sweep.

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

## Horizontal scaling (`T2-Scale`: 1 → 2 → 3 nodes against `c3-standard-22-lssd` PG 17, single commit `826f205a09`)

To remove the 8-vCPU store ceiling, we paired 1, 2, and 3 `c3-standard-8` Wow nodes (`pool=32`, `-Xms4g -Xmx4g -XX:+UseG1GC`) against a 22-vCPU `c3-standard-22-lssd` PostgreSQL 17 store with 4×375 GiB Local NVMe SSDs in RAID-0 (`/dev/md0`, `shared_buffers=24GB`, `effective_cache_size=64GB`, `max_connections=500`, `synchronous_commit=on`, `full_page_writes=on`, `fsync=on`).

All 10 scaling cells below (`1N`, `2N RR/PA`, and `3N RR/PA` for E1 and E3) plus the 4 sustained open-loop runs were measured on **one single commit** `826f205a09` (strictly monotonic `1N < 2N < 3N` across every scenario and routing mode), combining:
- **PR #9586 (`f086f37694`)**: pooled Reactor Netty HTTP/1.1 cluster transport, zero-tree streaming forward codec, and `--routing=partition-aware` in `:benchmark-load`;
- **PR #9603 (`b451a4e76b`) & PR #9615 (`e865fb7aff`)**: `pinReadCommitted` (eliminating per-borrow `SHOW TRANSACTION ISOLATION LEVEL`), two-tier `SharedStates` eviction (65,536 capacity), Jackson recycling pool, bounded-load HRW exact lease balance (`64`, `32/32`, `22/21/21`), and the uncapped `TopicSink` / distinct-key `KafkaTopicProducer` fast path;
- **PR #9635 (`b055e2eee6`, Wave 3)**: direct Reactor Netty `FastCommandHandler` public command ingress (verified active across 35/35 node boots), UTF-8 state JSON reuse across `SharedStates`/snapshots/`TopicSink`, subscription coroutine/wait-signal batching, parallel empty-DB PostgreSQL DDL cold-start serialization (`0` race errors across all 11 simultaneous 2N/3N starts), and sharded `OpenLoop` pacing;
- **PR #9637 (`69fa8a295d`, Wave 4)**: adaptive burst mergers (`2 → 8` on `pool=32`) in `PartitionAppendQueue` (matching `SnapshotWrites`'s hysteresis), removing the fixed 2-merger append ceiling;
- **PR #9644 (`826f205a09`, Wave 5)**: PostgreSQL `ARRAYS_ABOVE` `64 → 8` + single-partition `UNNEST` batch appends (cutting PG CPU/op by `-19.5%` at peak and 1N open-loop PG `xact/s` by `-53.8%`), `AggregateLanes` cancellation-storm fix + `Stripes`/`AggregateRef` hash fix + lock-free `LeaderBatches`, streaming `ClusterCodec`/`TransportCodec` + zero-regex `WaitHeader`, and `#7827`-safe `PayloadMasks` fast path.

| Nodes | Scenario | Routing | Build | `#9586` (`f086f37694`) 0-err peak | Current 0-err peak | vs `#9586` | Sustainable (`p99≤200ms`, 0 err) | Speedup vs 1N |
| ---: | --- | --- | --- | ---: | ---: | ---: | ---: | ---: |
| 1 | E1 | 1-node (0-hop) | `826f205a09` | 23,038.2/s (`c=1,024`) | **50,259.2/s** (`c=512`, 0 err thru `c=4,096`; `50,240.6/s` @ `c=2,048`) | **+118.2%** | **50,259.2/s** (`c=512`, p50 9.47 ms, p99 24.7 ms) | 1.00× |
| 2 | E1 | Blind round-robin | `826f205a09` | 25,397.9/s (`c=2,048`) | **61,658.3/s** (`c=1,024`, 0 err thru `c=2,048`; `64,959.8/s` @ `c=4,096` w/ 38% 429) | **+142.8%** | **61,658.3/s** (`c=1,024`, p50 15.0 ms, p99 53.2 ms) | **1.23×** |
| 2 | E1 | Partition-aware | `826f205a09` | 37,528.3/s (`c=2,048`) | **93,913.5/s** (`c=4,096`, 0 err across all 13 steps `c=1..4,096`; `90,641.9/s` @ `c=1,024`, p99 `45.6 ms`) | **+150.2%** | **93,913.5/s** (`c=4,096`, p50 39.9 ms, p99 120.8 ms) | **1.87×** |
| 3 | E1 | Blind round-robin | `826f205a09` | 34,490.9/s (`c=2,048`) | **81,136.2/s** (`c=2,048`, 0 err thru `c=2,048`; `82,783.1/s` @ `c=4,096` w/ `2.34%` 429) | **+135.2%** | **81,136.2/s** (`c=2,048`, p50 22.1 ms, p99 63.2 ms) | **1.61×** |
| 3 | E1 | Partition-aware | `826f205a09` | ≥ 45,931.1/s (`c=4,096`) | **132,088.6/s** (`c=4,096`, 32c, 0 err; `131,169.8/s` @ 24c, p99 `86.5 ms`; `118,421.2/s` @ `c=2,048`, p99 `52.7 ms`) | **+187.6%** | **132,088.6/s** (`c=4,096`, p50 28.4 ms, p99 77.8 ms) | **2.63×** |
| 1 | E3 | 1-node (0-hop) | `826f205a09` | 7,645.5/s (`c=512`) | **17,484.6/s** (`c=2,048`, 0 err thru `c=2,048`; `17,403.7/s` @ `c=512`, p99 `78.3 ms`) | **+128.7%** | **17,484.6/s** (`c=2,048`, p50 111.6 ms, p99 199.7 ms) | 1.00× |
| 2 | E3 | Blind round-robin | `826f205a09` | 9,820.1/s (`c=1,024`) | **17,693.5/s** (`c=512`, 0 err thru `c=2,048`) | **+80.2%** | **17,693.5/s** (`c=512`, p50 27.4 ms, p99 66.6 ms) | **1.01×** |
| 2 | E3 | Partition-aware | `826f205a09` | 11,517.3/s (`c=1,024`) | **21,446.9/s** (`c=512`, 0 err across all 13 steps `c=1..4,096`) | **+86.2%** | **21,446.9/s** (`c=512`, p50 22.1 ms, p99 56.6 ms) | **1.23×** |
| 3 | E3 | Blind round-robin | `826f205a09` | 13,310.5/s (`c=1,024`) | **21,443.7/s** (`c=1,024`, 0 err; `23,920.4/s` `<=1%` peak @ `c=2,048` w/ `0.06%` 429, p99 `193.5 ms`, `1.37×`) | **+61.1%** | **21,443.7/s** (`c=1,024`, p50 42.8 ms, p99 151.6 ms) | **1.23×** |
| 3 | E3 | Partition-aware | `826f205a09` | 14,290.4/s (`c=2,048`) | **31,585.3/s** (`c=2,048`, 0 err across all 13 steps `c=1..4,096`; `29,984.6/s` @ `c=1,024`, p99 `77.3 ms`) | **+121.0%** | **31,585.3/s** (`c=2,048`, p50 57.9 ms, p99 163.8 ms) | **1.81×** |

*(For reference without Kafka transport on Wave 3 `#9635`, 1N PG `none` E1 (`pool=32`) reached **30,139.9/s** at `c=1,024`, `p50 32.4 ms`, `p99 74.2 ms`, 0 errors through `c=4,096`, `0 stateRebuilt`.)*

### Sustained open-loop scaling (`clean` mode, 15 s warm-up + 45 s measured, `anomalies=[]`, historical `#9586`/`#9635` vs Wave 5 `826f205a09`)

| Run | Target / Achieved | OK / Failed | p50 / p95 / p99 / p999 | App CPU (per node) | `nodeCpuPerOp` | `allocPerOp` | PG (`xact/s`) / Kafka CPU | Kafka lag (catch-up) & `stateRebuilt` |
| --- | ---: | ---: | --- | --- | ---: | ---: | --- | --- |
| `#9586` `rr-3n-e1-10k` (3N RR, `f086f37694`) | 10,000.0/s | 450,000 / 0 | 2.30 / 8.26 / 73.22 / 132.1 ms | 11.37 cores (`3.81 / 3.60 / 3.96`) | 1.137 ms/op | 121.9 KiB/op | 371.3% (`25,007/s`) / 14.6% | 1,978 (`1.68 s`), 0 rebuilt |
| `#9586` `pa-3n-e1-25000` (3N PA, `f086f37694`) | 25,000.0/s | 1,125,000 / 0 | 5.31 / 24.83 / 72.19 / 192.5 ms | 13.97 cores (`4.22 / 3.93 / 5.82`) | 0.559 ms/op | 97.6 KiB/op | 646.9% (`35,892/s`) / 15.3% | 255,872 (`36.7 s`), 469,717 rebuilt |
| `#9635` `s1-1n-none-e1-6650` (1N PG `none`) | 6,650.0/s | 299,250 / 0 | 1.42 / 2.69 / 11.65 / 42.75 ms | 3.38 cores (`3.38`) | 0.508 ms/op | 41.8 KiB/op | 187.1% (`8,138/s`) / off | n/a, 0 rebuilt |
| `#9635` `s3-3n-rr-e1-10000` (3N RR) | 10,000.0/s | 450,000 / 0 | 1.46 / 3.06 / 19.84 / 59.13 ms | 9.08 cores (`3.06 / 3.01 / 3.01`) | 0.908 ms/op | 79.7 KiB/op | 347.5% (`15,784/s`) / 13.7% | 2,091 (`0.64 s`), 0 rebuilt |
| `#9644` `sa-1n-kafka-e1-15000` (1N PG+Kafka) | **15,000.0/s** | **675,000 / 0** | **3.29** / **6.91** / **35.07** / **65.02 ms** | **4.11 cores** (`4.11`) | **0.274 ms/op** | **41.1 KiB/op** | **205.7%** (`3,595/s`) / 13.8% | 10,758 (**0.66 s**), **0** rebuilt |
| `#9644` `sc-3n-pa-e1-25000` (3N PA) | **25,000.0/s** | **1,125,000 / 0** | **2.70** / **7.42** / **49.15** / **162.81 ms** | **8.95 cores** (`3.03 / 2.92 / 2.99`) | **0.358 ms/op** | **41.0 KiB/op** | **529.4%** (`12,619/s`, 24.1% of 22 vCPU) / 17.9% | 5,537 (**1.68 s**), **0** rebuilt |
| `#9644` `sc-3n-pa-e1-50000` (3N PA)* | **49,889.6/s** (`99.78%`) | **2,245,031** / 4,969 `429` | **5.28** / **29.57** / **172.03** / **305.15 ms** | **11.48 cores** (`3.91 / 3.75 / 3.82`, 47.8% of 24 vCPU) | **0.230 ms/op** | **38.0 KiB/op** | **618.8%** (`8,056/s`, 28.1% of 22 vCPU) / 20.2% | 3,926 (**1.75 s**), **0** rebuilt |
| `#9644` `sc-3n-pa-e1-70000` (3N PA)* | **69,619.0/s** (`99.46%`) | **3,132,854** / 17,146 `429` | **9.60** / **42.75** / **168.96** / **360.45 ms** | **13.24 cores** (`4.52 / 4.35 / 4.38`, 55.2% of 24 vCPU) | **0.190 ms/op** | **37.0 KiB/op** | **727.3%** (`5,492/s`, 33.1% of 22 vCPU) / 21.4% | **0** (**0.49 s**), **0** rebuilt |

*\*At `50,000/s` and `70,000/s` sustained open-loop (`0` 5xx, `0` generator-overload, `waitingForConnection=0`), 42 of 45 measured seconds held `p99 <= 100 ms` (median-second `p50/p99` `5.25/42.49 ms` at 50k/s and `9.41/48.90 ms` at 70k/s), with brief `HTTP 429 wow.command.busy` bursts (`0.22%` / `4,969` at 50k/s; `0.54%` / `17,146` at 70k/s — down `-24.4%` vs Wave 4's `22,679`) across 2–3 isolated seconds.*

**Scaling findings (Wave 5 `#9644`, single commit `826f205a09`):**
- **132,089/s 0-err peak E1 (`2.63×` 1N) & 31,585/s 0-err peak E3 (`1.81×` 1N, `p99 163.8 ms`) with partition-aware zero-hop routing:** 3-node partition-aware E1 reached **132,088.6/s** `0-err peak` at `c=4,096` (`--http-clients=32`, `p50 28.4 ms`, `p99 77.8 ms`, **+14.8%** vs Wave 4's `115,009.0/s` and **+187.6%** vs `#9586`'s `45,931.1/s`; `--http-clients=24` reached **131,169.8/s**, `p50 27.0 ms`, `p99 86.5 ms`, `2.61×`) with `0 stateRebuilt` and `0 tailRead.overflow` — cleanly saturating the 24-vCPU app nodes (`85–90%` app CPU, `0.159 ms/op` vs Wave 4's `0.180 ms/op`) while PostgreSQL 17 **dropped** to `74.2–75.5%` of 22 vCPU (`0.124 ms/op`, **-19.5%** PG CPU/op vs Wave 4's `0.154 ms/op`, `waitingForConnection=0`). 3-node partition-aware E3 (2-aggregate Saga) reached **31,585.3/s** at `c=2,048` (`p50 57.9 ms`, `p99 163.8 ms`, **+17.3%** and **-14.0% p99** vs Wave 4's `26,920.9/s`) with **zero errors across all 13 steps (`c=1..4,096`)**, hitting the 95% app 24-vCPU ceiling (`91–97%` app CPU) with PG at only `50–56%`, `2 stateRebuilt` (down `-99.8%` from Wave 4's `1,121`), and `0 tailRead.overflow`.
- **Single-node PG+Kafka breaks 50k/s E1 & 17.5k/s E3, and 2N PA scales to 93.9k/s (`1.87×`):** single-partition `UNNEST` + Wave 5 app optimizations lifted 1N PG+Kafka E1 by **+25.8%** vs Wave 4 (`39,935.7/s` → **50,259.2/s** at `c=512`, `p50 9.47 ms`, `p99 24.7 ms`, **-76.3% p99**, 0 errors through `c=4,096`, `0 stateRebuilt`, `0 overflow`) and 1N PG+Kafka E3 by **+23.1%** (`14,201.3/s` → **17,484.6/s** `0-err peak` & sustainable at `p99 199.7 ms`; `17,403.7/s` at `c=512` with `p99 78.3 ms`). At 2 nodes (`32/32` leases) on the exact same commit, partition-aware routing scales to **93,913.5/s** `0-err peak` E1 (`1.87×` 1N, `p99 120.8 ms`, 0 errors across all 13 steps) and **21,446.9/s** `0-err peak` E3 (`1.23×` 1N, `p99 56.6 ms`, 0 errors across all 13 steps). At `15,000/s` open-loop, 1N app CPU fell `-17.0%` to `4.11 cores` (`0.274 ms/op`), allocation fell `-12.4%` to `41.1 KiB/op`, `p99` dropped `-31.5%` (`35.07 ms`), and PG `xact/s` fell `-53.8%` (`7,779 → 3,595/s`).
- **Blind round-robin scales monotonically (`50.3k → 61.7k → 81.1k/s` E1; `17.5k → 17.7k → 21.4k/s` E3):** 3-node blind round-robin E1 reached **81,136.2/s** `0-err peak` (`c=2,048`, `p50 22.1 ms`, `p99 63.2 ms`, `1.61×` 1N, **+10.4%** vs Wave 4; `82,783.1/s` at `c=4,096` with `2.34%` 429) and E3 reached **21,443.7/s** `0-err peak` (`c=1,024`, `p99 151.6 ms`, **+15.2%** vs Wave 4) and **23,920.4/s** `<=1%` peak (`c=2,048`, `0.06%` 429, `p99 193.5 ms`, `1.37×` 1N).
- **Open-loop `25k/s` 0-err, `50k/s` & `70k/s` (`<=1%` admission) with exact `64` / `32/32` / `22/21/21` leases:** across all 15 runs, `wow_lease` split 64 partitions into exact `64` (1N), `32/32` (2N), and `22/21/21` (3N), and all 11 parallel empty-DB cold starts completed with `0` DDL race errors. At `25,000/s` open-loop (3N PA, `1,125,000` ok / `0` failed), app CPU fell to `8.95 cores` (`3.03 / 2.92 / 2.99`, `0.358 ms/op`), allocation fell to `41.0 KiB/op`, and `p95/p99` dropped to `7.42 / 49.15 ms`. At **`50,000/s`** (`49,889.6/s` achieved, `0.22%` / `4,969` `429`s, `p50 5.28 ms`, `p99 172.03 ms`, `11.48 cores` / `0.230 ms/op`, `38.0 KiB/op`) and **`70,000/s`** (`69,619.0/s` achieved, `0.54%` / `17,146` `429`s — `-24.4%` fewer vs Wave 4, `p50 9.60 ms`, `p99 168.96 ms`, `13.24 cores` / `0.190 ms/op`, `37.0 KiB/op`, Kafka catch-up `0.49 s`), all 3 nodes maintained **`0 stateRebuilt`** and **`0 tailRead.overflow`**.

## 4N / 6N / 8N Single-PostgreSQL Scale-Out Ceiling (`c3-standard-44-lssd` PG 17, commit `826f205a09`)

To find the true physical ceiling of a **single unsharded PostgreSQL 17 primary**, we kept the exact same `c3-standard-8` app nodes (`heap=4g`, `pool=32`, partition-aware zero-hop routing, commit `826f205a09`) and scaled out to **4, 6, and 8 nodes** (`32 / 48 / 64` app vCPU) against a dedicated 44-vCPU `c3-standard-44-lssd` PostgreSQL 17.12 VM (176 GiB RAM, `8×375 GiB` Local NVMe RAID-0 `/dev/md0`, `synchronous_commit=on`, `full_page_writes=on`, `fsync=on`, `wal_compression=lz4`), paired with `c3-standard-8-lssd` KRaft Kafka and an `n2-highcpu-64` load generator (`--http-clients=48` on 4N/E3 and `64` on 6N/8N E1) in collocated `us-central1-c` (`app → store` avg `0.204 ms` RTT). Because the store VM doubles from 22 vCPU (`c3-standard-22-lssd`) to 44 vCPU (`c3-standard-44-lssd`), this section is kept strictly separate from the `1N / 2N / 3N` `T2-Scale` table above; `Speedup` is labeled against the same-commit `826f205a09` 1-node baseline on the 22-vCPU PG store (`50,259.2/s` E1, `17,484.6/s` E3).

| Nodes (`c3-standard-8` Apps) | Exact `wow_lease` Split (64p) | Scenario | 0-err peak (`c`, `p50 / p99`) | Sustainable (`p99≤200ms`, 0 err) | Speedup vs 1N (22-vCPU PG) | App CPU / PG CPU (`appendP90`) | Primary Bottleneck at Peak |
| ---: | --- | --- | ---: | ---: | ---: | --- | --- |
| 4 (32 vCPU) | `16 / 16 / 16 / 16` | E1 | **165,143.8/s** (`c=4,096`, `20.22 / 69.12 ms`) | **165,143.8/s** (`c=4,096`, `p99 69.1 ms`) | **3.29×** | `82.0%` (steady `85–88%`) / `37.8–43.7%` (`7–13 ms`) | App 32-vCPU ceiling |
| 6 (48 vCPU) | `11/10/11/11/10/11` | E1 | **223,389.3/s** (`c=8,192`, `34.30 / 87.04 ms`) | **223,389.3/s** (`c=8,192`, `p99 87.0 ms`) | **4.44×** | `72.6%` (steady `77–79%`) / `52.8–63.5%` (`15–24 ms`) | Single-PG WAL sync / write-lock wall |
| 8 (64 vCPU) | `8×8` (`8` each) | E1 | **225,249.7/s** (`c=8,192`, `35.07 / 72.70 ms`)<br>`<=1%` peak: **225,420.1/s** (`c=16,384`, `0.52%` 429, `p99 294.9 ms`) | **225,249.7/s** (`c=8,192`, `p99 72.7 ms`) | **4.48×** | `63.4%` (**36% idle**) / `67.2–67.7%` (`20–24 ms`) | Single-PG physical WAL ceiling (`~225k/s`) |
| 4 (32 vCPU) | `16 / 16 / 16 / 16` | E3 | **39,121.2/s** (`c=4,096`, `85.50 / 380.93 ms`) | **38,873.7/s** (`c=2,048`, `p50 50.43 / p99 115.7 ms`) | **2.24×** | `91.9–94.8%` / `27.7–30.6%` (`5–21 ms`) | App 32-vCPU ceiling |
| 6 (48 vCPU) | `11/10/11/11/10/11` | E3 | **55,230.5/s** (`c=4,096`, `71.68 / 147.46 ms`) | **55,230.5/s** (`c=4,096`, `p99 147.5 ms`) | **3.16×** | `89.8%` (`84.9–94.3%`) / `44.6–45.1%` (`8–22 ms`) | App 48-vCPU ceiling |
| 8 (64 vCPU) | `8×8` (`8` each) | E3 | **66,322.2/s** (`c=16,384`, `206.85 / 770.05 ms`, 0 err)<br>(`64,255.1/s` @ `c=8,192`, `p50 103.94 / p99 671.74 ms`, `3.67×`) | **59,517.7/s** (`c=4,096`, `p50 60.42 / p99 143.4 ms`) | **3.79×** | `83.1–86.2%` / `62.2–64.6%` (`20–27 ms`) | Co-saturating App + single-PG (`~199k` events/s) |

### Single-PostgreSQL WAL serialization wall & operational proofs

- **Unmistakable single-PG WAL wall at `~225k/s` E1 (8N App 36% idle):** at `8N PA E1` (`225,249.7/s`, `c=8,192`, 0 errors), no VM is CPU-pegged — Loadgen (`n2-highcpu-64`) is at `71.5–71.6%` (`45.8/64` vCPU), the 8-node App cluster is at `63.4%` (`40.6/64` vCPU, **~36% idle**), PostgreSQL 17 is at `67.2–67.7%` (`29.6/44` vCPU), and Kafka is at `15.3–26.5%`. Adding 2 more App VMs from `6N` to `8N` trims `p99` from `87.0 ms` → `72.7 ms` while throughput plateaus at `223.4k → 225.2k/s` (`+0.8%`). `pg_stat_wal` for `s8n-pa-e1-sat` (~240 s sweep) proves the bottleneck: `wal_records = 116,778,488`, **`wal_bytes = 17.34 GB`**, **`wal_sync = 635,622`**, and **`wal_write_time + wal_sync_time = 7.71 s + 165.57 s = 173.28 s`** (`>72%` of total wall time across the entire ramp from `c=1..16,384` spent serialized in `XLogFlush`/`fdatasync`, approaching full WAL flush/lock saturation at `c=8,192..16,384`), with `99.9999%` buffer-cache hit rate (`blks_hit = 421.3M`, `blks_read = 449`) and `appendP90` climbing `7–13 ms` (4N) → `15–24 ms` (6N) → `20–28 ms` (8N).
- **2-Aggregate Saga (`E3`) scales all the way to 8N (`66,322.2/s` = `~199k` persisted events/s, 0 errors):** because each `E3` transfer executes 3 domain commands and persists 3 events across 2 aggregates plus Saga orchestration, `E3` remains App-CPU-bound through `4N` (`39,121.2/s`) and `6N` (`55,230.5/s`) and keeps climbing at `8N` to **59,517.7/s** sustainable (`c=4,096`, `p99 143.4 ms`), **64,255.1/s** at `c=8,192` (`3.67×`, 0 err), and **66,322.2/s** at `c=16,384` (`3.79×`, 0 err) — equal to `~199,000` persisted events/s into the single PostgreSQL 17 primary, right up against the same `~200–225k` persisted-event WAL ceiling.
- **Operational proofs across all 9 scale-out runs:** `52/52` node boots confirmed Route B `FastCommandHandler` active; `8/8` parallel multi-node empty-DB cold starts (`4N`, `6N`, and `4/4` simultaneous 8-node starts) succeeded with `0` DDL race errors; `9/9` runs split `wow_lease` into exact bounded-load HRW counts (`16×4`, `11×4 + 10×2`, `8×8`); `waitingForConnection=0` across all 256 pool connections; `stateRebuilt=0` and `tailRead.overflow=0` on every `E1` run and on `6N`/`8N` `E3` (only `4N` `E3` logged `stateRebuilt=40`, `overflow=0` at `c=4,096` app-pegged overload).

### 8N sustained open-loop (`clean` mode, 15 s warm-up + 45 s measured, `anomalies=[]`)

| Target Rate | Achieved (OK / 429) | Overall `p50 / p95 / p99 / p999` | Median-Sec `p50 / p99` (`≤100 ms` secs) | App CPU (`8×8` vCPU, spread) | Alloc/op & YGC | PG 17 (`44` vCPU) & WAL | Kafka (`8` vCPU) & Catch-up | Loadgen (`64` vCPU) |
| ---: | --- | ---: | ---: | --- | --- | --- | --- | --- |
| **100,000/s** | **98,841.4/s** (`98.84%`)<br>`4,447,863` OK, `52,137` `429` (`1.16%`), `0` 5xx | `6.62 / 38.40 / 458.75 / 634.88 ms` | **6.56 / 30.21 ms** (`39/45 s`) | `24.08 cores` (`37.6%`, `0.244 ms/op`, spread `0.15 c`) | `38.3 KiB/op`, `74` YGC (`3.88 s`), `0` FGC | `13.94 cores` (`31.7%`), `18,159 xact/s`, `4.83 GB` WAL (`wal_sync=39.5 s/49.1 s`) | `30.1%` (`0.30 c`), `0` behind, **1.0 s** catch-up | `37.89 cores` (`59.2%`), `maxSendLag=73.6 ms` |
| **150,000/s** | **147,981.2/s** (`98.65%`)<br>`6,659,153` OK, `90,847` `429` (`1.35%`), `0` 5xx | **14.72 / 57.60 / 184.32 / 552.96 ms** | **13.82 / 60.93 ms** (`38/45 s`) | `29.53 cores` (`46.1%`, `0.200 ms/op`, spread `0.31 c`) | `37.4 KiB/op`, `115` YGC (`5.65 s`), `0` FGC | `17.03 cores` (`38.7%`), `11,544 xact/s`, `7.04 GB` WAL (`wal_sync=34.3 s/48.6 s`) | `34.6%` (`0.35 c`), `0` behind, **1.1 s** catch-up | `47.80 cores` (`74.7%`), `maxSendLag=101.7 ms` |

*Both 8N open-loop runs had `0` 5xx responses, `0 stateRebuilt`, `0 overflow`, `0 FGC`, and `anomalies=[]`. In both runs, `benchmark-load` recorded G1 GC send-lag spikes (`maxSendLagMs=73.6 ms` at 100k/s, `101.7 ms` at 150k/s) on its 16 GB heap that released 2 brief 1-second arrival bursts across all 8 nodes (`sec 5/41` at 100k/s, `sec 19/34` at 150k/s), triggering symmetric `HTTP 429 wow.command.busy` admission (`1.16%` / `1.35%`) before immediately returning to `30.2 / 60.9 ms` median-second `p99`. At `150,000/s`, PG group-commit batching doubled (`5.5 → 12.8` events/xact), reducing `xact/s` from `18,159/s` → `11,544/s` and trimming `wal_sync` duty cycle from `80.5%` → `70.6%` despite `+50%` higher throughput.*

## Phase 1 Multi-VM A/A Noise Calibration

Four alternating A/A pairs (8 clean runs per suite, 40 runs total, 0 failed requests) establish the measurement noise floor of this dedicated-VM GCP harness:

| Suite | Rate | Throughput | p50 (max pair dev) | p95 (max pair dev) | p99 (max pair dev) | Node CPU/op | Store CPU/op | Alloc/op |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| `t1-pg-e1` (1N PG) | 4,000/s | 4,000.0/s (0.00%) | 1.74 ms (**3.24%**) | 2.96 ms (11.18%) | 10.05 ms (21.81%) | 0.856 ms (1.19%) | 0.380 ms (3.85%) | 111.6 KB (0.42%) |
| `t1-pg-e3` (1N PG) | 1,500/s | 1,500.0/s (0.00%) | 3.85 ms (**1.67%**) | 8.10 ms (3.69%) | 20.80 ms (14.12%) | 1.967 ms (1.71%) | 1.032 ms (1.77%) | 288.6 KB (0.42%) |
| `t1-mongo-e1` (1N Mongo) | 2,500/s | 2,500.0/s (0.00%) | 2.33 ms (**5.00%**) | 4.14 ms (2.77%) | 6.38 ms (15.19%) | 0.695 ms (2.91%) | 0.562 ms (9.05%) | 120.7 KB (0.80%) |
| `t1-mongo-e3` (1N Mongo) | 900/s | 900.0/s (0.00%) | 5.05 ms (18.55%) | 8.61 ms (8.27%) | 15.39 ms (110.43%) | 1.736 ms (3.30%) | 1.772 ms (20.64%) | 324.7 KB (2.12%) |
| `t2-pg-e1` (3N PG) | 10,000/s | 10,000.0/s (0.00%) | 3.16 ms (**3.59%**) | 9.44 ms (17.22%) | 48.13 ms (118.47%) | 1.164 ms (1.98%) | 0.430 ms (0.84%) | 163.9 KB (0.26%) |
