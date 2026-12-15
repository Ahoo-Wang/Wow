# GCP Multi-VM Saturation Snapshot

Measured on 2026-12-14 and 2026-12-15 on dedicated GCP C3 virtual machines (`Intel(R) Xeon(R) Platinum 8481C`, single-zone VPC), in the **clean** measurement mode, on commit `fdbd9dd709` (`main`). Every process runs on its own VM: the load generator, each Wow node, the store (PostgreSQL 17 or MongoDB 8.0.38 with `GLIBC_TUNABLES=glibc.pthread.rseq=1`), and Kafka (KRaft). The structured data and headline figures are in [`gcp-snapshot/`](gcp-snapshot/).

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

## Horizontal scaling (`T2-Scale`: 1 → 2 → 3 nodes against `c3-standard-22-lssd` PG 17)

To remove the 8-vCPU store ceiling, we paired 1, 2, and 3 `c3-standard-8` Wow nodes (`pool=32`) against a 22-vCPU `c3-standard-22-lssd` PostgreSQL 17 store with 4×375 GiB Local NVMe SSDs in RAID-0 (`/dev/md0`):

| Nodes | Scenario | Peak | Sustainable (`p99≤200ms`, 0 err) | Speedup vs 1N | Peak App CPU (of `N×8` vCPU) | Peak PG CPU (of 22 vCPU) |
| ---: | --- | ---: | ---: | ---: | ---: | ---: |
| 1 | E1 | **23,725.3/s** (c=1,024) | 23,725.3/s (p99 103.4 ms) | 1.00× | ~7.8 / 8 vCPU | ~5.8 / 22 vCPU |
| 2 | E1 | **29,155.8/s** (c=4,096) | 18,768.7/s (c=256, p99 55.6 ms) | **1.23×** | ~15.6 / 16 vCPU | ~6.5 / 22 vCPU |
| 3 | E1 | **26,729.1/s** (c=4,096) | 26,544.7/s (c=512, p99 74.2 ms) | **1.13×** | **23.6 / 24 vCPU** (98%) | **7.1 / 22 vCPU** (32%) |
| 1 | E3 | **7,736.3/s** (c=512) | 7,736.3/s (p99 130.6 ms) | 1.00× | ~7.7 / 8 vCPU | ~6.2 / 22 vCPU |
| 2 | E3 | **7,203.2/s** (c=256) | 7,203.2/s (p99 90.6 ms) | 0.93× | ~15.4 / 16 vCPU | ~6.4 / 22 vCPU |
| 3 | E3 | **9,522.7/s** (c=512) | 9,522.7/s (p99 146.4 ms) | **1.23×** | **23.4 / 24 vCPU** (98%) | **8.1 / 22 vCPU** (37%) |

**Bottleneck finding:** PostgreSQL used only **32–37%** of its 22 vCPUs at 3 nodes while all three 8-vCPU app VMs saturated (**23.4–23.6 / 24 vCPU**). Under blind round-robin load balancing, `(N-1)/N` of commands (`50%` at 2N, `66.7%` at 3N) land on a non-owner node and incur an extra cluster-router HTTP hop (double HTTP serialization/deserialization + VPC round trip). Partition-aware routing (consistent-hash ingress by aggregate ID) eliminates forwarding CPU overhead when scaling horizontally.

## Phase 1 Multi-VM A/A Noise Calibration

Four alternating A/A pairs (8 clean runs per suite, 40 runs total, 0 failed requests) establish the measurement noise floor of this dedicated-VM GCP harness:

| Suite | Rate | Throughput | p50 (max pair dev) | p95 (max pair dev) | p99 (max pair dev) | Node CPU/op | Store CPU/op | Alloc/op |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| `t1-pg-e1` (1N PG) | 4,000/s | 4,000.0/s (0.00%) | 1.74 ms (**3.24%**) | 2.96 ms (11.18%) | 10.05 ms (21.81%) | 0.856 ms (1.19%) | 0.380 ms (3.85%) | 111.6 KB (0.42%) |
| `t1-pg-e3` (1N PG) | 1,500/s | 1,500.0/s (0.00%) | 3.85 ms (**1.67%**) | 8.10 ms (3.69%) | 20.80 ms (14.12%) | 1.967 ms (1.71%) | 1.032 ms (1.77%) | 288.6 KB (0.42%) |
| `t1-mongo-e1` (1N Mongo) | 2,500/s | 2,500.0/s (0.00%) | 2.33 ms (**5.00%**) | 4.14 ms (2.77%) | 6.38 ms (15.19%) | 0.695 ms (2.91%) | 0.562 ms (9.05%) | 120.7 KB (0.80%) |
| `t1-mongo-e3` (1N Mongo) | 900/s | 900.0/s (0.00%) | 5.05 ms (18.55%) | 8.61 ms (8.27%) | 15.39 ms (110.43%) | 1.736 ms (3.30%) | 1.772 ms (20.64%) | 324.7 KB (2.12%) |
| `t2-pg-e1` (3N PG) | 10,000/s | 10,000.0/s (0.00%) | 3.16 ms (**3.59%**) | 9.44 ms (17.22%) | 48.13 ms (118.47%) | 1.164 ms (1.98%) | 0.430 ms (0.84%) | 163.9 KB (0.26%) |
