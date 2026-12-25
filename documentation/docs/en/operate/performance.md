---
title: Capacity Planning
description: Turn a load into a deployment, from dedicated-VM sustainable rates, unit costs, storage footprints, disk sync calibration, ecosystem overhead, and multi-VM horizontal scaling; every figure generated from a committed benchmark report.
outline: deep
---

# Capacity Planning

::: tip Executive sizing snapshot (dedicated GCP C3 VMs, full durability)
- **Single node (`c3-standard-8`, open-loop sustainable, `p99 ≤ 200 ms`):** PostgreSQL 17 sustains **9,650/s** writes (E1), **2,700/s** saga chains (E3), and **27,500/s** point reads (E4); MongoDB 8.0 sustains **9,350/s** E1, **2,550/s** E3, and **38,000/s** E4. Closed-loop 1-node peak reaches **28.8k–50.3k/s** on PG and **26.0k/s** on MongoDB.
- **Multi-node & sinks:** 3 nodes behind a plain round-robin load balancer sustain **57.9k–81.1k/s** E1 on PG; Elasticsearch and ClickHouse sinks keep **0 lag through 8,000/s** (burst 13.8k–15.9k/s); each additional projection adds only **+10.6 µs/op** node CPU and **~0 extra DB CPU**.
- **Rule of thumb:** Start with the [open-loop sustainable table](#sustainable-open-loop) and the [node formula](#formulas) (60% utilization + N+1 redundancy), then discount multi-node round-robin forwarding using [What each added node yields](#round-robin-yield).
:::

This page turns your load into a deployment: how many nodes, how much database, what storage and ecosystem sinks cost, and where adding nodes stops helping. Its result tables and inline headline figures are generated from committed benchmark reports, and other metrics are cited from those same reports; the ratios of [What each added node yields](#round-robin-yield) are worked out from them, and a test of the documentation checks each one. Every result names the build, the CPU and the JDK it was measured on. For what Wow does with a command and how it compares, see [Performance](../guide/performance); for what a node does under load, [Scaling and Capacity](./scaling).

- **Four inputs, storage per aggregate and unit costs, sustainable rates, storage and ecosystem calibration, ceilings, then the formulas.**
- **Every figure comes from dedicated GCP C3 VMs** (`Intel(R) Xeon(R) Platinum 8481C`), with each Wow node, the database, Kafka, optional sinks, and the load generator on separate VMs over a single-zone VPC (~0.22 ms RTT). [When the numbers transfer](#transfer) says when they hold for yours, and how to measure your own.

## What was measured {#what-was-measured}

The domain is the benchmark's own: accounts, and a transfer between two of them run by a saga ([`test/benchmarks/server`](https://github.com/Ahoo-Wang/Wow/tree/main/test/benchmarks/server)).

| Scenario | What one operation is | Answered when |
| --- | --- | --- |
| E1 write | A deposit to one account | Its commit is stored |
| E3 saga step | A transfer prepared on one account | The saga's entry on the other account is stored |
| E2 write, then read | A deposit, then a read of the account's state that shows it | The read shows the deposit |
| E1, large payload | Five notes of about 2 KB on one account, five events in one commit | Its commit is stored |
| E4 point read | One account's state, read by id from the snapshots | The state is returned |
| Mixed | E1 writes (50%), E4 point reads (40%) and lists of ten accounts (10%) | Each as its own scenario |

Standard runs use `c3-standard-8` (8 vCPU, 31 GiB, `-Xms4g -Xmx4g`) for each Wow node, `c3-standard-8-lssd` (2×375 GiB Local NVMe RAID-0; PostgreSQL 17 with `synchronous_commit=on`, `full_page_writes=on`, `fsync=on`, and MongoDB 8.0.38 with `w:majority, j:true`) for the store and Kafka (`acks=all`), and `c3-highcpu-22` (22 vCPU) for the load generator, in **clean** measurement mode (fresh primed database, settled queues before each run, `anomalies=[]`, as distinct from long-aged steady state).

## 1. Your four inputs {#inputs}

| Input | What to bring |
| --- | --- |
| Rate | Commands a second at your busiest hour, by kind: writes, saga steps, point reads, lists |
| Aggregates | How many exist, and how many are touched in an hour (the hot set) |
| History | Commits a day, and how long the log is kept (forever by default) |
| Size | The size of a state, and of a command's events |

## 2. Storage per aggregate and unit costs {#storage}

**Per aggregate, small events (indexes included):**

- **PostgreSQL 17** (`gcp-axon-peak-e1` sessions, build <!-- perf:gcp-axon/footprint.gcp-axon-peak-e1.wow:commit -->`826f205a09`<!-- /perf -->, <!-- perf:gcp-axon/footprint.gcp-axon-peak-e1.wow:cpu -->Xeon 8481C<!-- /perf -->): an event in the log takes <!-- perf:gcp-axon/footprint.gcp-axon-peak-e1.wow:bytesPerEvent.0 -->591<!-- /perf --> bytes (`645.8 B` after full `cost-1` mix with 160.7 B indexes in [gcp-capacity](https://github.com/Ahoo-Wang/Wow/blob/main/test/benchmarks/results/reports/gcp-capacity.md)); a snapshot, rewritten in place, takes <!-- perf:gcp-axon/footprint.gcp-axon-peak-e1.wow:bytesPerSnapshot.0 -->385<!-- /perf --> bytes (`385.2 B` average in `gcp-axon`; `370.7 B` after `cost-1` in `gcp-capacity`).
- **MongoDB 8.0.38** (WiredTiger Snappy compression, [gcp-capacity](https://github.com/Ahoo-Wang/Wow/blob/main/test/benchmarks/results/reports/gcp-capacity.md)): **632.4 B** logical / **332.3 B** on disk per event (indexes included); **373.9 B** logical / **220.2 B** on disk per snapshot.

### Unit costs per command {#unit-costs}

What one command costs at a stated rate: the CPU of the node, the database and Kafka, and the database's commits and WAL bytes, each row at its own rate across two clean repeats (0 failed, 0 dropped rows):

<!-- performance:begin capacity-costs -->
<!-- Generated by .github/scripts/docs-capacity.mjs from the sizing report's headline.json; regenerate with `pnpm docs:reference`. Do not edit. -->

Xeon 8481C, JDK 25.0.5.1+2, build `fdbd9dd709`; dedicated GCP VMs: each Wow node, the store, Kafka and the load generator run on separate VMs over VPC (load c3-highcpu-22, app c3-standard-8, store c3-standard-8-lssd, bus c3-standard-8-lssd, Local NVMe SSD (RAID-0, 2x375 GiB), VPC RTT 0.22 ms, pool 10).
CPU in milliseconds per command over the measured window; commits and WAL bytes per command from the store's own counters (PostgreSQL `xact_commit` and `wal_bytes`, MongoDB `transactions_committed`; MongoDB counts no journal bytes). A row with two readings gives their range. No latency is quoted from these runs: p99 at a stated rate moved between two readings of one build.

| Store | Scenario | Rate | Readings | Node | Database | Kafka | All three | Commits | WAL bytes |
| --- | --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| PostgreSQL | E1 write | 4,500/s | 2 | 0.803–0.83 | 0.335–0.343 | 0.014 | 1.16–1.18 | 2.36–2.44 | 1,250–1,257 |
| PostgreSQL | E2 write, then read | 4,200/s | 2 | 1.153–1.195 | 0.475–0.481 | 0.013 | 1.648–1.683 | 4.41–4.46 | 1,477–1,480 |
| PostgreSQL | E3 saga step | 1,350/s | 2 | 2.172–2.385 | 1.079–1.118 | 0.037–0.039 | 3.329–3.501 | 7.55–7.89 | 4,483–4,507 |
| PostgreSQL | E1, large payload | 1,000/s | 2 | 1.28–1.397 | 0.635–0.688 | 0.045–0.046 | 1.961–2.13 | 4.29–4.3 | 13,820–13,873 |
| PostgreSQL | Mixed | 2,000/s | 2 | 0.759–0.794 | 0.242–0.245 | 0.014–0.016 | 1.02–1.051 | 3.16–3.2 | 657–662 |
| MongoDB | E1 write | 4,500/s | 2 | 0.53–0.533 | 0.346–0.348 | 0.012 | 0.889–0.891 | 1.74–1.75 | - |
| MongoDB | E2 write, then read | 4,200/s | 2 | 0.891–0.897 | 0.523–0.526 | 0.013 | 1.426–1.436 | 1.78–1.79 | - |
| MongoDB | E3 saga step | 1,250/s | 2 | 1.432–1.453 | 1.226–1.268 | 0.038–0.04 | 2.698–2.759 | 5.6–5.61 | - |
| MongoDB | E1, large payload | 1,000/s | 2 | 1.129–1.138 | 0.998–1.026 | 0.04–0.043 | 2.167–2.207 | 3.89–3.93 | - |
| MongoDB | Mixed | 2,000/s | 2 | 0.673–0.686 | 0.51–0.524 | 0.014 | 1.197–1.224 | 1.97–1.98 | - |
<!-- performance:end -->

These per-command commits and WAL bytes were divided by the count of commands the harness then used, over a longer span than the counters were read over, so they read up to about 11% high; the next run corrects them, and the raw results hold nothing that would correct them without one.

### Storage calibration: Hyperdisk Balanced vs Local NVMe SSD {#storage-calibration}

Comparing attached GCP **Hyperdisk Balanced** (`200 GiB, 10,000 IOPS, 500 MB/s` on `c3-standard-8`) against **Local NVMe SSD** (`2×375 GiB RAID-0` on `c3-standard-8-lssd`) with PostgreSQL 17 (`synchronous_commit=on`, `full_page_writes=on`, `fsync=on`):

<!-- performance:begin capacity-hyperdisk -->
<!-- Generated by .github/scripts/docs-capacity.mjs from the sizing report's headline.json; regenerate with `pnpm docs:reference`. Do not edit. -->

Xeon 8481C, JDK 25.0.5.1+2, build `fdbd9dd709`; dedicated GCP VMs: each Wow node, the store, Kafka and the load generator run on separate VMs over VPC (load c3-highcpu-22, app c3-standard-8, store c3-standard-8 / c3-standard-8-lssd, bus c3-standard-8-lssd, Hyperdisk Balanced vs Local NVMe SSD, VPC RTT 0.22 ms, pool 10).
Local NVMe SSD vs Hyperdisk Balanced on identical C3 VMs and durability settings, isolating storage latency and fsync cost.

| Store | Storage | Scenario | Rate | Throughput | p50 | p99 | CPU per command | WAL bytes |
| --- | --- | --- | ---: | ---: | ---: | ---: | ---: | ---: |
| PostgreSQL | Hyperdisk Balanced | E1 write | 4,000/s | 4,000/s | 2.7 ms | 8.1 ms | 1.08 ms | 1,251 |
| PostgreSQL | Local NVMe SSD | E1 write | 4,000/s | 4,000/s | 1.69 ms | 8.64 ms | 1.269 ms | 1,255 |
| PostgreSQL | Hyperdisk Balanced | E3 saga step | 1,500/s | 1,500/s | 5.73 ms | 19.07 ms | 2.723 ms | 4,471 |
| PostgreSQL | Local NVMe SSD | E3 saga step | 1,500/s | 1,500/s | 3.84 ms | 21.76 ms | 3.039 ms | 4,353 |
<!-- performance:end -->

These per-command WAL bytes were divided by the count of commands the harness then used, over a longer span than the counters were read over, so they read up to about 11% high; the next run corrects them, and the raw results hold nothing that would correct them without one.

Mean `wal_sync` time moves from **0.156 ms** (Local NVMe) to **0.645 ms** (Hyperdisk Balanced), adding `+1.01 ms` to E1 p50 (`+0.99 ms` across the 2-repeat calibration mean) and `+1.89 ms` to E3 p50 (`+1.86 ms` 2-repeat mean) on the table above while preserving burst ceilings (`17,894/s` E1, `6,307/s` E3) through group commit.

### Subscriptions, sinks, and idle store overhead {#ecosystem}

Measured on dedicated GCP C3 VMs (build <!-- perf:gcp-capacity/light.postgres.50:commit -->`fdbd9dd709`<!-- /perf -->, [gcp-capacity](https://github.com/Ahoo-Wang/Wow/blob/main/test/benchmarks/results/reports/gcp-capacity.md) and [gcp-idle](https://github.com/Ahoo-Wang/Wow/blob/main/test/benchmarks/results/reports/gcp-idle.md)):

| Component | Workload | Measured cost / ceiling | Notes |
| --- | --- | --- | --- |
| Subscriptions (`0 → 8` projections) | E1 @ 4,000/s | **+10.6 µs/op** node CPU, **+3.06 KB/op** alloc per projection; **~0.000 ms/op** PG CPU delta | Shared tail read verified across palindromic `0,1,2,4,8,8,4,2,1,0` repeats |
| Elasticsearch 9.2.6 Sink | E1 1k–8k/s + burst | **0 lag** through 8,000/s; ES CPU flat **30.8–35.9%**; burst **13,802/s**; **212.2 B/commit** on disk | Adaptive `_bulk` batching (`573.8 MB` for `2.70M` commits) |
| ClickHouse 25.3 Sink & Dataset | E1 1k–8k/s + burst + ABBA | **0 lag** through 8,000/s; CH CPU **10.5% → 60.5%**; burst **15,867/s**; **41.2 B/row** (`9.41×` ZSTD+Delta) | `access-dataset-ch` ABBA (2,400 queries, 0 errors): dataset vs claims `2.22×` list, `4.04×` count, `3.72×` aggregate |
| Idle store polling (1N / 3N) | 100 accounts, 60 s idle | PG **+0.11% / +0.43%** core (`15.48 / 46.17 stmt/s`); Mongo **+0.18% / +1.18%** core (`8.66 / 25.84 query/s`) | Exact `2.98×` linear scaling (`2.3 → 6.9` log counter reads/s) |

**Still not measured:** the JVM heap bytes retained per cached domain state (depends on your aggregate state graph).

## 3. Sustainable rates {#sustainable}

The highest rate with p99 within 200 ms and no error: the best step of closed-loop sweeps on dedicated GCP C3 VMs.

<!-- performance:begin snapshots -->
<!-- Generated by .github/scripts/docs-performance.mjs from the reports' headline.json; regenerate with `pnpm docs:reference`. Do not edit. -->

Each figure is from the build, the JDK and the machine its row names. The scenarios are those of [What was measured](#what-was-measured).

**GCP C3 (Intel Xeon Platinum 8481C), dedicated VMs, Local NVMe SSD, single-zone VPC**: [gcp-snapshot](https://github.com/Ahoo-Wang/Wow/blob/main/test/benchmarks/results/reports/gcp-snapshot.md), build `826f205a09`.

topology: multi-vm, zone: us-central1-a / us-central1-c (single-zone VPC), VMs: load=c3-highcpu-22, app=c3-standard-8, store=c3-standard-8-lssd, bus=c3-standard-8-lssd, VPC RTT: 0.22 ms, storage: Local NVMe SSD (RAID-0, 2x375 GiB), durability: postgres=synchronous_commit=on, full_page_writes=on, fsync=on, mongo=w:majority, j:true, kafka=acks=all, pool: 10, replicas: 1-node store + 1-broker KRaft Kafka

| Store | Nodes | Scenario | Keys | Peak | Sustainable | CPU, JDK, build |
| --- | ---: | --- | --- | --- | --- | --- |
| PostgreSQL | one | E1 | uniform | 28,784.5/s, at 512 clients | 28,784.5/s, at 512 clients, p99 55 ms | Xeon 8481C, JDK 25.0.5.1+2, `826f205a09` |
| PostgreSQL | one | E1 | Zipf | 19,457.7/s, at 512 clients | 19,457.7/s, at 512 clients, p99 142.3 ms | Xeon 8481C, JDK 25.0.5.1+2, `826f205a09` |
| PostgreSQL | one | E1 | one hot account | 15,606.7/s, at 128 clients | 15,606.7/s, at 128 clients, p99 22.8 ms | Xeon 8481C, JDK 25.0.5.1+2, `826f205a09` |
| PostgreSQL | one | E3 | uniform | 8,685.9/s, at 512 clients | 8,685.9/s, at 512 clients, p99 104.4 ms | Xeon 8481C, JDK 25.0.5.1+2, `826f205a09` |
| MongoDB | one | E1 | uniform | 25,997.3/s, at 2,048 clients | 25,997.3/s, at 2,048 clients, p99 170 ms | Xeon 8481C, JDK 25.0.5.1+2, `826f205a09` |
| MongoDB | one | E1 | Zipf | 19,024.4/s, at 512 clients | 19,024.4/s, at 512 clients, p99 142.3 ms | Xeon 8481C, JDK 25.0.5.1+2, `826f205a09` |
| MongoDB | one | E1 | one hot account | 13,440.6/s, at 512 clients | 13,440.6/s, at 512 clients, p99 99.3 ms | Xeon 8481C, JDK 25.0.5.1+2, `826f205a09` |
| MongoDB | one | E3 | uniform | 7,924.2/s, at 512 clients | 7,924.2/s, at 512 clients, p99 118.3 ms | Xeon 8481C, JDK 25.0.5.1+2, `826f205a09` |

Three nodes on dedicated VMs: each Wow node, the store, Kafka and the load generator run on separate VMs over VPC networking, measuring multi-VM cluster throughput and forwarding overhead.

| Store | Nodes | Scenario | Keys | Peak | Sustainable | CPU, JDK, build |
| --- | ---: | --- | --- | --- | --- | --- |
| PostgreSQL | 3 | E1 | uniform | 57,856.7/s, at 2,048 clients | 57,856.7/s, at 2,048 clients, p99 83.5 ms | Xeon 8481C, JDK 25.0.5.1+2, `826f205a09` |
| PostgreSQL | 3 | E3 | uniform | 17,302.4/s, at 2,048 clients | 16,567.8/s, at 1,024 clients, p99 126.5 ms | Xeon 8481C, JDK 25.0.5.1+2, `826f205a09` |
| MongoDB | 3 | E1 | uniform | 30,773.8/s, at 2,048 clients | 30,773.8/s, at 2,048 clients, p99 145.4 ms | Xeon 8481C, JDK 25.0.5.1+2, `826f205a09` |
| MongoDB | 3 | E3 | uniform | 8,291.7/s, at 1,024 clients | 8,291.7/s, at 1,024 clients, p99 199.7 ms | Xeon 8481C, JDK 25.0.5.1+2, `826f205a09` |
<!-- performance:end -->

MongoDB's figures above were measured with its allocator variable set (`GLIBC_TUNABLES=glibc.pthread.rseq=1`, as the deployment manifest runs it). Verified on native Linux x86_64 (`Intel Xeon Platinum 8481C`, historical `fdbd9dd709` calibration), the shipped `mongo:8.0.38` image (`rseq=0`) dropped single-node uniform E1 peak by 45.6% (9,772.0/s vs 17,973.2/s mean) ([#8681](https://github.com/Ahoo-Wang/Wow/issues/8681), [MongoDB 8.0's allocator](./mongodb#mongodb-8-0-s-allocator)).

### Sustainable rates in open loop {#sustainable-open-loop}

Found by open-loop bisection at fixed offered rates (not directly comparable with closed-loop sweeps above):

<!-- performance:begin capacity-sustainable -->
<!-- Generated by .github/scripts/docs-capacity.mjs from the sizing report's headline.json; regenerate with `pnpm docs:reference`. Do not edit. -->

Xeon 8481C, JDK 25.0.5.1+2, build `fdbd9dd709`; dedicated GCP VMs: each Wow node, the store, Kafka and the load generator run on separate VMs over VPC (load c3-highcpu-22, app c3-standard-8, store c3-standard-8-lssd, bus c3-standard-8-lssd, Local NVMe SSD (RAID-0, 2x375 GiB), VPC RTT 0.22 ms, pool 10).
Open loop, by bisection: the highest offered rate with at most 1% errors and p99 within 200 ms. Not comparable with the closed-loop table of E1 and E3.

| Store | Scenario | Sustainable rate | p50 | p99 | CPU per command |
| --- | --- | ---: | ---: | ---: | ---: |
| PostgreSQL | E1 write | 9,650/s | 9.34 ms | 174.08 ms | 0.814 ms |
| PostgreSQL | E2 write, then read | 8,750/s | 8.38 ms | 79.87 ms | 1.016 ms |
| PostgreSQL | E3 saga step | 2,700/s | 7.17 ms | 76.29 ms | 2.172 ms |
| PostgreSQL | E4 point read | 27,500/s | 0.7 ms | 7.97 ms | 0.3 ms |
| MongoDB | E1 write | 9,350/s | 4.58 ms | 72.19 ms | 0.658 ms |
| MongoDB | E2 write, then read | 8,000/s | 16.25 ms | 146.43 ms | 1.081 ms |
| MongoDB | E3 saga step | 2,550/s | 8.89 ms | 123.39 ms | 1.988 ms |
| MongoDB | E4 point read | 38,000/s | 54.78 ms | 176.13 ms | 0.268 ms |
<!-- performance:end -->

## 4. Ceilings {#ceilings}

Limits that more nodes do not raise.

| Ceiling | What was measured | What to do at it |
| --- | --- | --- |
| One aggregate | One hot account on dedicated GCP VMs sustains <!-- perf:gcp-snapshot/sweep.postgres.1.e1-hot-sweep:value -->15,606.7/s<!-- /perf --> on PostgreSQL and <!-- perf:gcp-snapshot/sweep.mongo.1.e1-hot-sweep:value -->13,440.6/s<!-- /perf --> on MongoDB with 0 errors (build <!-- perf:gcp-snapshot/sweep.postgres.1.e1-hot-sweep:commit -->`826f205a09`<!-- /perf -->, <!-- perf:gcp-snapshot/sweep.postgres.1.e1-hot-sweep:cpu -->Xeon 8481C<!-- /perf -->) | Spread the load over aggregates |
| One partition with many aggregates | Not measured | Choose the partition count before the first deployment ([Nodes and partitions](./scaling#nodes-and-partitions)) |
| The database | Its CPU per command ([unit costs](#unit-costs) gives dedicated-VM figures; measure your own hardware and workload) | A bigger or less shared database; MongoDB sharding; another aggregate type's log on another store |
| Connections | Not a measurement: each node's pools, plus one pool, within `max_connections` | [Size the pools](./postgresql#size-the-pools) |
| A sink | ES 9.2.6 and ClickHouse 25.3 sustain 0 lag through 8,000/s (burst 13.8k–15.9k/s) sharing the node's tail read ([Ecosystem](#ecosystem)) | Give the sink store dedicated IOPS/CPU; raise batch sizes if lag grows |
| A subscription that lags | Framework overhead is +10.6 µs/op per projection (`~0` extra DB CPU); watch `wow.subscription.backlog` | A faster handler, or more nodes ([Subscriptions](./scaling#subscriptions)) |

## 5. From inputs to a deployment {#formulas}

- **Nodes** = ⌈Σ rate ÷ (its sustainable rate on one node × 0.6)⌉, so each node runs at about 60% of its sustainable rate, plus one, so a lost node's partitions fit on the others. Take the rate from the [open-loop table](#sustainable-open-loop), whose load arrives at a fixed rate, as a service's does. Not from the closed-loop table above it: for the same scenario on one node that one reads about three times higher, on a later build and with clients that wait for each answer. The formula has no term for forwarding between nodes; [the next section](#round-robin-yield) has what that leaves out.
- **Log storage** = events a day × bytes per event × days kept; **snapshots** = aggregates × bytes per snapshot ([section 2](#storage)'s per-aggregate figures). Count events, not commands or commits: a command writes one event or more, and one commit can hold several commands. In the benchmark's domain a deposit (E1) writes one event; a transfer (E3) writes four, two when prepared, one when entered and one when confirmed; and the Large write five of about 2 KB each, which the bytes per event above, measured on small events, do not cover.
- **Heap** = the hot set × the heap a cached state takes, × 10 while the state cache is a tenth of the heap ([What Wow derives](./configuration#what-wow-derives)), plus the commands in flight.
- **Partitions:** [Nodes and partitions](./scaling#nodes-and-partitions) has the rule.

### What each added node yields {#round-robin-yield}

The node formula counts N nodes as N times one node, and a cluster behind a load balancer carries less. (N − 1) / N of its commands take one more hop to their partition's owner ([Commands go to the owner](./scaling#commands-go-to-the-owner)), and all the nodes share one database. The table has what each measured cluster sustained when its requests were sent round-robin ([gcp-snapshot](https://github.com/Ahoo-Wang/Wow/blob/main/test/benchmarks/results/reports/gcp-snapshot.md), build <!-- perf:gcp-snapshot/sweep.postgres.3.e1-sweep:commit -->`826f205a09`<!-- /perf -->, <!-- perf:gcp-snapshot/sweep.postgres.3.e1-sweep:cpu -->Xeon 8481C<!-- /perf -->, JDK <!-- perf:gcp-snapshot/sweep.postgres.3.e1-sweep:jdk -->25.0.5.1+2<!-- /perf -->), against one node on the same store, connection pool and build, both in closed-loop sweeps:

| Store | Scenario | Nodes | One node | The cluster | Against one node | Per node |
| --- | --- | ---: | ---: | ---: | ---: | ---: |
| PostgreSQL, `pool=10`, 8-vCPU store VM | E1 | 3 | <!-- perf:gcp-snapshot/sweep.postgres.1.e1-sweep:sustainable.value -->28,784.5/s<!-- /perf --> | <!-- perf:gcp-snapshot/sweep.postgres.3.e1-sweep:sustainable.value -->57,856.7/s<!-- /perf --> | 2.01× | 67% |
| PostgreSQL, `pool=10`, 8-vCPU store VM | E3 | 3 | <!-- perf:gcp-snapshot/sweep.postgres.1.e3-sweep:sustainable.value -->8,685.9/s<!-- /perf --> | <!-- perf:gcp-snapshot/sweep.postgres.3.e3-sweep:sustainable.value -->16,567.8/s<!-- /perf --> | 1.91× | 64% |
| PostgreSQL, `pool=32`, 8-vCPU store VM | E1 | 3 | <!-- perf:gcp-snapshot/sweep.postgres.1.e1-pool32:sustainable.value -->47,871/s<!-- /perf --> | <!-- perf:gcp-snapshot/sweep.postgres.3.e1-pool32:sustainable.value -->57,766.9/s<!-- /perf --> | 1.21× | 40% |
| PostgreSQL, `pool=32`, 8-vCPU store VM | E3 | 3 | <!-- perf:gcp-snapshot/sweep.postgres.1.e3-pool32:sustainable.value -->15,773.7/s<!-- /perf --> | <!-- perf:gcp-snapshot/sweep.postgres.3.e3-pool32:sustainable.value -->17,018.5/s<!-- /perf --> | 1.08× | 36% |
| PostgreSQL, `pool=32`, 22-vCPU store VM | E1 | 2 | <!-- perf:gcp-snapshot/scaling.postgres.1.1-node-e1:sustainable.value -->50,259.2/s<!-- /perf --> | <!-- perf:gcp-snapshot/scaling.postgres.2.2-node-e1-rr:sustainable.value -->61,658.3/s<!-- /perf --> | 1.23× | 61% |
| PostgreSQL, `pool=32`, 22-vCPU store VM | E1 | 3 | <!-- perf:gcp-snapshot/scaling.postgres.1.1-node-e1:sustainable.value -->50,259.2/s<!-- /perf --> | <!-- perf:gcp-snapshot/scaling.postgres.3.3-node-e1-rr:sustainable.value -->81,136.2/s<!-- /perf --> | 1.61× | 54% |
| PostgreSQL, `pool=32`, 22-vCPU store VM | E3 | 2 | <!-- perf:gcp-snapshot/scaling.postgres.1.1-node-e3:sustainable.value -->17,484.6/s<!-- /perf --> | <!-- perf:gcp-snapshot/scaling.postgres.2.2-node-e3-rr:sustainable.value -->17,693.5/s<!-- /perf --> | 1.01× | 51% |
| PostgreSQL, `pool=32`, 22-vCPU store VM | E3 | 3 | <!-- perf:gcp-snapshot/scaling.postgres.1.1-node-e3:sustainable.value -->17,484.6/s<!-- /perf --> | <!-- perf:gcp-snapshot/scaling.postgres.3.3-node-e3-rr:sustainable.value -->21,443.7/s<!-- /perf --> | 1.23× | 41% |
| MongoDB, 8-vCPU store VM | E1 | 3 | <!-- perf:gcp-snapshot/sweep.mongo.1.e1-sweep:sustainable.value -->25,997.3/s<!-- /perf --> | <!-- perf:gcp-snapshot/sweep.mongo.3.e1-sweep:sustainable.value -->30,773.8/s<!-- /perf --> | 1.18× | 39% |
| MongoDB, 8-vCPU store VM | E3 | 3 | <!-- perf:gcp-snapshot/sweep.mongo.1.e3-sweep:sustainable.value -->7,924.2/s<!-- /perf --> | <!-- perf:gcp-snapshot/sweep.mongo.3.e3-sweep:sustainable.value -->8,291.7/s<!-- /perf --> | 1.05× | 35% |

- **To keep each node at 60%, divide the formula's node count, before the spare one, by the yield per node** of the row nearest your store, pool, scenario and node count. Where that yield is below 60% and you do not, the formula plans more load than the measured cluster carried.
- **Take the yield and the one-node rate from the same pool.** The `pool=10` rows read high because ten connections hold the one node back, not because three nodes do more: on the 8-vCPU PostgreSQL store, three nodes sustain about the same rate with either pool, that store's ceiling. The [open-loop table](#sustainable-open-loop) was measured with `pool=10`. If you run 32, the starting point for production ([Size the pools](./postgresql#size-the-pools)), measure one node at 32 and use a `pool=32` row.
- **The yield holds the database's share too.** Where the database is the limit ([section 6](#where-it-stops)), more nodes add nothing, whatever the division says.
- **Measure your own cluster before you settle on a count:** no round-robin run was made beyond three nodes, and the yield falls as nodes are added.

## 6. Where it stops scaling {#where-it-stops}

Nodes add throughput until either inter-node forwarding saturates the app CPUs or the database is full.

- **Measured horizontal scaling (`T2-Scale`):** 1, 2, and 3 `c3-standard-8` Wow nodes (`pool=32`) against a 22-vCPU `c3-standard-22-lssd` PostgreSQL 17 store (4×375 GiB Local NVMe RAID-0):

<!-- performance:begin gcp-scaling -->
<!-- Generated by .github/scripts/docs-performance.mjs from the reports' headline.json; regenerate with `pnpm docs:reference`. Do not edit. -->

**GCP C3 (Intel Xeon Platinum 8481C), dedicated VMs, Local NVMe SSD, single-zone VPC**: [gcp-snapshot](https://github.com/Ahoo-Wang/Wow/blob/main/test/benchmarks/results/reports/gcp-snapshot.md), build `826f205a09`.

topology: multi-vm, zone: us-central1-a / us-central1-c (single-zone VPC), VMs: load=c3-highcpu-22, app=c3-standard-8, store=c3-standard-22-lssd, bus=c3-standard-8-lssd, VPC RTT: 0.22 ms, storage: Local NVMe SSD (RAID-0, 4×375 GiB), durability: postgres=synchronous_commit=on, full_page_writes=on, fsync=on, kafka=acks=all, pool: 32, replicas: 1-node store + 1-broker KRaft Kafka

Horizontal scaling across dedicated GCP VMs (1, 2 and 3 Wow nodes against a 22-vCPU PostgreSQL 17 store VM, uniform keys, `pool=32`), comparing blind round-robin forwarding against partition-aware zero-hop routing. The `0-err peak` column reports the highest zero-error closed-loop step (any higher `<=1%` 429 peak is noted in the prose below).

| Store | Nodes | Scenario | Routing | 0-err peak | Sustainable | Speedup | CPU, JDK, build |
| --- | ---: | --- | --- | --- | --- | ---: | --- |
| PostgreSQL | one | E1 | 1-node (0-hop) | 50,259.2/s, at 512 clients | 50,259.2/s, at 512 clients, p99 24.7 ms | 1.00× | Xeon 8481C, JDK 25.0.5.1+2, `826f205a09` |
| PostgreSQL | 2 | E1 | round-robin | 61,658.3/s, at 1,024 clients | 61,658.3/s, at 1,024 clients, p99 53.2 ms | 1.23× | Xeon 8481C, JDK 25.0.5.1+2, `826f205a09` |
| PostgreSQL | 2 | E1 | partition-aware | 93,913.5/s, at 4,096 clients | 93,913.5/s, at 4,096 clients, p99 120.8 ms | 1.87× | Xeon 8481C, JDK 25.0.5.1+2, `826f205a09` |
| PostgreSQL | 3 | E1 | round-robin | 81,136.2/s, at 2,048 clients | 81,136.2/s, at 2,048 clients, p99 63.2 ms | 1.61× | Xeon 8481C, JDK 25.0.5.1+2, `826f205a09` |
| PostgreSQL | 3 | E1 | partition-aware | 132,088.6/s, at 4,096 clients | 132,088.6/s, at 4,096 clients, p99 77.8 ms | 2.63× | Xeon 8481C, JDK 25.0.5.1+2, `826f205a09` |
| PostgreSQL | one | E3 | 1-node (0-hop) | 17,484.6/s, at 2,048 clients | 17,484.6/s, at 2,048 clients, p99 199.7 ms | 1.00× | Xeon 8481C, JDK 25.0.5.1+2, `826f205a09` |
| PostgreSQL | 2 | E3 | round-robin | 17,693.5/s, at 512 clients | 17,693.5/s, at 512 clients, p99 66.6 ms | 1.01× | Xeon 8481C, JDK 25.0.5.1+2, `826f205a09` |
| PostgreSQL | 2 | E3 | partition-aware | 21,446.9/s, at 512 clients | 21,446.9/s, at 512 clients, p99 56.6 ms | 1.23× | Xeon 8481C, JDK 25.0.5.1+2, `826f205a09` |
| PostgreSQL | 3 | E3 | round-robin | 21,443.7/s, at 1,024 clients | 21,443.7/s, at 1,024 clients, p99 151.6 ms | 1.23× | Xeon 8481C, JDK 25.0.5.1+2, `826f205a09` |
| PostgreSQL | 3 | E3 | partition-aware | 31,585.3/s, at 2,048 clients | 31,585.3/s, at 2,048 clients, p99 163.8 ms | 1.81× | Xeon 8481C, JDK 25.0.5.1+2, `826f205a09` |
<!-- performance:end -->

- **Which rows to plan with:** the `round-robin` rows, which are what a deployment behind a load balancer reaches. The `partition-aware` rows are an upper bound, routed by the load generator: it repeats Wow's own partition assignment and sends each client command straight to the node that owns its partition. That leaves E1 nothing to forward, so the “zero-hop routing” in the table's caption is true of E1 only. In E3 the client sends the first command of a transfer; the two its saga derives, the entry on the other account and the confirmation on the first, are still forwarded when another node owns their partition. No component Wow publishes routes this way today, and hashing by aggregate ID at an L7 balancer does not either ([Commands go to the owner](./scaling#commands-go-to-the-owner)).
- **Forwarding, append-merger & partition-balance bound (Wave 5 `#9644`, single commit <!-- perf:gcp-snapshot/scaling.postgres.1.1-node-e1:commit -->`826f205a09`<!-- /perf -->):** Single-partition PostgreSQL `UNNEST` batch appends (`ARRAYS_ABOVE` `64 → 8`), lock-free `LeaderBatches` & `AggregateLanes` optimizations, streaming cluster/transport codecs, direct Reactor Netty `FastCommandHandler` ingress (since removed), UTF-8 state reuse, bounded-load HRW exact partition splits (`64` / `32/32` / `22/21/21`), and adaptive burst mergers (`2 → 8` on `pool=32`) lift 1N PG+Kafka E1 to **<!-- perf:gcp-snapshot/scaling.postgres.1.1-node-e1:value -->50,259.2/s<!-- /perf -->** `0-err peak` (p99 <!-- perf:gcp-snapshot/scaling.postgres.1.1-node-e1:sustainable.p99Ms -->24.7 ms<!-- /perf -->, `0` errors through `c=4,096`, `0 stateRebuilt`) and 1N E3 to **<!-- perf:gcp-snapshot/scaling.postgres.1.1-node-e3:value -->17,484.6/s<!-- /perf -->** `0-err peak` & sustainable (p99 <!-- perf:gcp-snapshot/scaling.postgres.1.1-node-e3:sustainable.p99Ms -->199.7 ms<!-- /perf -->). Two nodes, routed by the load generator, reach **<!-- perf:gcp-snapshot/scaling.postgres.2.2-node-e1-pa:value -->93,913.5/s<!-- /perf -->** E1 (<!-- perf:gcp-snapshot/scaling.postgres.2.2-node-e1-pa:speedup -->1.87×<!-- /perf -->) and **<!-- perf:gcp-snapshot/scaling.postgres.2.2-node-e3-pa:value -->21,446.9/s<!-- /perf -->** E3 (<!-- perf:gcp-snapshot/scaling.postgres.2.2-node-e3-pa:speedup -->1.23×<!-- /perf -->) with 0 errors across all 13 steps. Blind round-robin lifts 3 nodes to **<!-- perf:gcp-snapshot/scaling.postgres.3.3-node-e1-rr:value -->81,136.2/s<!-- /perf -->** `0-err peak` E1 (<!-- perf:gcp-snapshot/scaling.postgres.3.3-node-e1-rr:speedup -->1.61×<!-- /perf -->) and **<!-- perf:gcp-snapshot/scaling.postgres.3.3-node-e3-rr:value -->21,443.7/s<!-- /perf -->** `0-err peak` E3 (<!-- perf:gcp-snapshot/scaling.postgres.3.3-node-e3-rr:speedup -->1.23×<!-- /perf -->; `23,920.4/s` `<=1%` peak at `c=2,048` with `0.06%` 429, `1.37×`), where `(N-1)/N` of the commands (66.7% at 3 nodes) pay an inter-node HTTP hop. With the load generator sending each client command to its partition's owner no E1 command pays it (an E3 transfer's two derived commands still do, when another node owns their partition), and 3 nodes reach the 24-vCPU app ceiling, the upper bound, at **<!-- perf:gcp-snapshot/scaling.postgres.3.3-node-e1-pa:value -->132,088.6/s<!-- /perf -->** `0-err peak` E1 (<!-- perf:gcp-snapshot/scaling.postgres.3.3-node-e1-pa:speedup -->2.63×<!-- /perf -->, p99 <!-- perf:gcp-snapshot/scaling.postgres.3.3-node-e1-pa:sustainable.p99Ms -->77.8 ms<!-- /perf --> at `--http-clients=32`; `131,169.8/s` / `2.61×` at `--http-clients=24`; `85–90%` app CPU / `0.159 ms/op`, PG at `74.2–75.5%` of 22 vCPU / `0.124 ms/op`) and **<!-- perf:gcp-snapshot/scaling.postgres.3.3-node-e3-pa:value -->31,585.3/s<!-- /perf -->** `0-err peak` E3 (<!-- perf:gcp-snapshot/scaling.postgres.3.3-node-e3-pa:speedup -->1.81×<!-- /perf -->, sustainable at p99 <!-- perf:gcp-snapshot/scaling.postgres.3.3-node-e3-pa:sustainable.p99Ms -->163.8 ms<!-- /perf -->, 95% app CPU with PG at `50–56%`, 0 errors through `c=4,096`). In open loop, 3-node partition-aware E1 sustains **25,000/s** with zero errors (`1,125,000` ok / `0` failed, `0.358 ms/op`, `41.0 KiB/op`, `3.03 / 2.92 / 2.99` cores, PG at 24.1% CPU), and runs within `<=1%` admission at **50,000/s** (`49,889.6/s` achieved, `0.22%` / `4,969` `HTTP 429 wow.command.busy` bursts across 2 of 45 seconds, `0` 5xx, `0` generator-overload, `p50 5.28 ms`, `p99 172.03 ms`, `0.230 ms/op`, 47.8% app CPU, PG at 28.1% CPU) and **70,000/s** (`69,619.0/s` achieved, `0.54%` / `17,146` `HTTP 429 wow.command.busy` bursts across 2–3 of 45 seconds, `0` 5xx, `0` generator-overload, `p50 9.60 ms`, `p99 168.96 ms`, `0.190 ms/op`, 55.2% app CPU, PG at 33.1% CPU, `0.49 s` Kafka catch-up) with `0 stateRebuilt` and `0 overflow`.
- **The database bound:** the service's rate ≤ the database's CPU ÷ the database CPU per command, from a run at your own rate. Past it, more nodes add nothing; the next step is a bigger or less shared database.
- **Then a hot aggregate,** at its ceiling ([section 4](#ceilings)) whatever the node count.
- **Then one aggregate type's log on one database:** on PostgreSQL it stays in one ([what to do then](./postgresql#several-databases)); a sharded MongoDB cluster spreads it by partition.

### Single-PostgreSQL scale-out ceiling (4N / 6N / 8N) {#scaleout-ceiling}

Pairing 4, 6, and 8 `c3-standard-8` Wow nodes (`pool=32`, every client command sent to its partition's owner by the load generator, commit <!-- perf:gcp-snapshot/scaleout.postgres.8.8-node-e1-pa:commit -->`826f205a09`<!-- /perf -->) against a single 44-vCPU `c3-standard-44-lssd` PostgreSQL 17 VM (176 GiB RAM, 8×375 GiB Local NVMe RAID-0, `synchronous_commit=on`, `full_page_writes=on`, `fsync=on`) and an `n2-highcpu-64` load generator exposes the exact physical WAL ceiling of an unsharded PostgreSQL 17 primary (kept strictly separate from the `1N / 2N / 3N` `c3-standard-22-lssd` table above). No round-robin run was made at 4 to 8 nodes: size the database with these rows, not the number of nodes behind a load balancer.

<!-- performance:begin gcp-scaleout -->
<!-- Generated by .github/scripts/docs-performance.mjs from the reports' headline.json; regenerate with `pnpm docs:reference`. Do not edit. -->

**GCP C3 (Intel Xeon Platinum 8481C), dedicated VMs, Local NVMe SSD, single-zone VPC**: [gcp-snapshot](https://github.com/Ahoo-Wang/Wow/blob/main/test/benchmarks/results/reports/gcp-snapshot.md), build `826f205a09`.

topology: multi-vm, zone: us-central1-c (collocated single-zone VPC), VMs: load=n2-highcpu-64, app=4/6/8×c3-standard-8, store=c3-standard-44-lssd (44 vCPU, 176 GiB), bus=c3-standard-8-lssd, VPC RTT: 0.2 ms, storage: Local NVMe SSD (RAID-0, 8×375 GiB), durability: postgres=synchronous_commit=on, full_page_writes=on, fsync=on, kafka=acks=all, pool: 32, replicas: 1-node 44-vCPU PG 17 + 1-broker KRaft Kafka

Single-PostgreSQL horizontal scale-out ceiling on dedicated GCP VMs (4, 6 and 8 `c3-standard-8` Wow nodes with partition-aware zero-hop routing against one 44-vCPU PostgreSQL 17 store VM, uniform keys, `pool=32`). Kept strictly separate from the `1N / 2N / 3N` table above because the store VM doubles from 22 to 44 vCPU (`c3-standard-44-lssd`, 8×375 GiB Local NVMe RAID-0); `Speedup` is relative to the same-build 1-node baseline on the 22-vCPU PG store (`50,259.2/s` E1, `17,484.6/s` E3).

| Store | Nodes | Scenario | Routing | 0-err peak | Sustainable (p99≤200ms) | Speedup vs 1N (22-vCPU PG) | CPU, JDK, build |
| --- | ---: | --- | --- | --- | --- | ---: | --- |
| PostgreSQL | 4 | E1 | partition-aware | 165,143.8/s, at 4,096 clients, p99 69.1 ms | 165,143.8/s, at 4,096 clients, p99 69.1 ms | 3.29× | Xeon 8481C, JDK 25.0.5.1+2, `826f205a09` |
| PostgreSQL | 6 | E1 | partition-aware | 223,389.3/s, at 8,192 clients, p99 87 ms | 223,389.3/s, at 8,192 clients, p99 87 ms | 4.44× | Xeon 8481C, JDK 25.0.5.1+2, `826f205a09` |
| PostgreSQL | 8 | E1 | partition-aware | 225,249.7/s, at 8,192 clients, p99 72.7 ms (<=1% peak: 225,420.1/s, at 16,384 clients, 0.52% 429) | 225,249.7/s, at 8,192 clients, p99 72.7 ms | 4.48× | Xeon 8481C, JDK 25.0.5.1+2, `826f205a09` |
| PostgreSQL | 4 | E3 | partition-aware | 39,121.2/s, at 4,096 clients, p99 380.9 ms | 38,873.7/s, at 2,048 clients, p99 115.7 ms | 2.24× | Xeon 8481C, JDK 25.0.5.1+2, `826f205a09` |
| PostgreSQL | 6 | E3 | partition-aware | 55,230.5/s, at 4,096 clients, p99 147.5 ms | 55,230.5/s, at 4,096 clients, p99 147.5 ms | 3.16× | Xeon 8481C, JDK 25.0.5.1+2, `826f205a09` |
| PostgreSQL | 8 | E3 | partition-aware | 66,322.2/s, at 16,384 clients, p99 770 ms | 59,517.7/s, at 4,096 clients, p99 143.4 ms | 3.79× | Xeon 8481C, JDK 25.0.5.1+2, `826f205a09` |

**8-node sustained open-loop (partition-aware E1, 45 s measured after 15 s warm-up)**

Both open-loop runs had `0` 5xx responses and `0` `stateRebuilt`/`overflow`, with 38–39 of 45 measured seconds holding `p99 ≤ 100 ms`; each recorded 2 brief 1-second `HTTP 429 wow.command.busy` admission bursts triggered by load-generator G1 GC send-lag spikes (`maxSendLagMs`).

| Nodes | Scenario | Target | Achieved (OK / 429) | Overall p50 / p95 / p99 | Median-sec p50 / p99 (≤100 ms secs) | Loadgen max send lag |
| ---: | --- | ---: | --- | ---: | ---: | ---: |
| 8 | E1 | 100,000/s | 98,841.4/s (4,447,863 / 52,137 [1.16%]) | 6.62 / 38.4 / 458.75 ms | 6.56 / 30.21 ms (39/45 s) | 73.6 ms |
| 8 | E1 | 150,000/s | 147,981.2/s (6,659,153 / 90,847 [1.35%]) | 14.72 / 57.6 / 184.32 ms | 13.82 / 60.93 ms (38/45 s) | 101.7 ms |
<!-- performance:end -->

- **Single-PG WAL wall sizing guidance:** E1 scales cleanly to 6 nodes (<!-- perf:gcp-snapshot/scaleout.postgres.6.6-node-e1-pa:value -->223,389.3/s<!-- /perf -->) and plateaus at 8 nodes (<!-- perf:gcp-snapshot/scaleout.postgres.8.8-node-e1-pa:value -->225,249.7/s<!-- /perf --> `0-err peak`, p99 <!-- perf:gcp-snapshot/scaleout.postgres.8.8-node-e1-pa:sustainable.p99Ms -->72.7 ms<!-- /perf -->; `<=1%` peak <!-- perf:gcp-snapshot/scaleout.postgres.8.8-node-e1-pa:peakLe1Pct.value -->225,420.1/s<!-- /perf -->) with the 8N app tier **~36% idle** (`63.4%` CPU) and PostgreSQL 17 at `67.2–67.7%` CPU — bounded by WAL serialization (`wal_write_time + wal_sync_time = 173.3 s` over the ~240 s sweep, `635,622` syncs, `17.34 GB` WAL, `appendP90 20–28 ms`). E3 (3 committed event streams / log rows and 4 domain events per Saga) stays app-CPU-bound through 6N and scales all the way to 8N at <!-- perf:gcp-snapshot/scaleout.postgres.8.8-node-e3-pa:value -->66,322.2/s<!-- /perf --> `0-err peak` (<!-- perf:gcp-snapshot/scaleout.postgres.8.8-node-e3-pa:sustainable.value -->59,517.7/s<!-- /perf --> sustainable at `c=4,096`, p99 <!-- perf:gcp-snapshot/scaleout.postgres.8.8-node-e3-pa:sustainable.p99Ms -->143.4 ms<!-- /perf -->), which equals `~199k` committed event streams/s (`~265k` domain events/s) into that same `~200–225k` single-PG committed-stream WAL envelope. In open loop, 8N achieves <!-- perf:gcp-snapshot/scaleout.postgres.8.8-node-e1-open-100k:value -->98,841.4/s<!-- /perf --> at <!-- perf:gcp-snapshot/scaleout.postgres.8.8-node-e1-open-100k:targetRate -->100,000/s<!-- /perf --> and <!-- perf:gcp-snapshot/scaleout.postgres.8.8-node-e1-open-150k:value -->147,981.2/s<!-- /perf --> at <!-- perf:gcp-snapshot/scaleout.postgres.8.8-node-e1-open-150k:targetRate -->150,000/s<!-- /perf --> (`37.6%` / `46.1%` app CPU, `0` 5xx, `0 stateRebuilt`, `1.0–1.1 s` Kafka catch-up; 2 brief 1-second `429` bursts from loadgen GC send lag). **Sizing rule:** plan a single durable PostgreSQL 17 primary (`synchronous_commit=on`, `full_page_writes=on`, Local NVMe RAID-0) up to `~200–225k` committed event streams/s; past that ceiling, adding Wow nodes trims latency slightly but adds no throughput — place other aggregate types on other servers; [one type's log stays in one database](./postgresql#several-databases).

### Distributed HA overhead {#ha-overhead}

When sizing replicated production clusters in a single zone (~0.22 ms VPC RTT), plan for each layer's measured replication cost independently ([`gcp-ha.md`](https://github.com/Ahoo-Wang/Wow/blob/main/test/benchmarks/results/reports/gcp-ha.md)):

<!-- performance:begin gcp-ha -->
<!-- Generated by .github/scripts/docs-performance.mjs from the reports' headline.json; regenerate with `pnpm docs:reference`. Do not edit. -->

**GCP C3 (Intel Xeon Platinum 8481C), dedicated VMs, Local NVMe SSD, single-zone VPC**: [gcp-ha](https://github.com/Ahoo-Wang/Wow/blob/main/test/benchmarks/results/reports/gcp-ha.md), build `fdbd9dd709`.

topology: multi-vm, zone: us-central1-a (single-zone VPC), VMs: load=c3-highcpu-22, app=c3-standard-8 (x3), store=c3-standard-8-lssd (1-3 nodes), bus=c3-standard-8-lssd (1-3 brokers), VPC RTT: 0.22 ms, storage: Local NVMe SSD (RAID-0, 2x375 GiB), durability: postgres=synchronous_commit=on, full_page_writes=on, fsync=on (sync_state=sync on standby), mongo=w:majority, j:true, kafka=acks=all (RF=3, min.ISR=2 on 3-broker), pool: 10, replicas: Decoupled HA axes: 3-broker Kafka RF=3 | 3-member MongoDB RS | PG Primary + Sync Standby

Decoupled distributed HA comparisons on dedicated GCP VMs (single-zone VPC): each section changes one replication layer at a time while holding the others fixed.

**Kafka bus replication (1-broker vs 3-broker KRaft RF=3)**

Fixed store topology; varies only the Kafka broker count and replication factor (`RF=3, min.ISR=2, acks=all`).

| Store | Scenario | Configuration | Durability | Rate / Peak | Sustainable | p50 | p99 |
| --- | --- | --- | --- | --- | --- | ---: | ---: |
| PostgreSQL | E1 | 1-broker KRaft Kafka (RF=1, baseline) | synchronous_commit=on, acks=all | 21,975.3/s, at 256 clients | 21,975.3/s, at 256 clients, p99 45.57 ms | 9.21 ms | 45.57 ms |
| PostgreSQL | E1 | 3-broker KRaft Kafka (RF=3, min.ISR=2) | synchronous_commit=on, acks=all | 23,681.6/s, at 2,048 clients | 20,659.2/s, at 256 clients, p99 47.62 ms | 9.6 ms | 47.62 ms |
| PostgreSQL | E3 | 1-broker KRaft Kafka (RF=1, baseline) | synchronous_commit=on, acks=all | 7,855.4/s, at 512 clients | 7,855.4/s, at 512 clients, p99 193.53 ms | 52.73 ms | 193.53 ms |
| PostgreSQL | E3 | 3-broker KRaft Kafka (RF=3, min.ISR=2) | synchronous_commit=on, acks=all | 7,494/s, at 512 clients | 7,199.3/s, at 256 clients, p99 87.55 ms | 32.26 ms | 87.55 ms |
| PostgreSQL | E1 | 1-broker KRaft Kafka (RF=1, baseline) | synchronous_commit=on, acks=all | 10,000/s, open loop | – | 3.17 ms | 47.97 ms |
| PostgreSQL | E1 | 3-broker KRaft Kafka (RF=3, min.ISR=2) | synchronous_commit=on, acks=all | 10,000/s, open loop | – | 3.05 ms | 27.52 ms |
| PostgreSQL | E3 | 3-broker KRaft Kafka (RF=3, min.ISR=2) | synchronous_commit=on, acks=all | 2,500/s, open loop | – | 5.22 ms | 27.58 ms |

**Store HA (standalone vs replicated)**

Fixed Kafka bus topology; compares standalone storage against 3-member MongoDB RS (`w:majority, j:true`) and PostgreSQL Primary + Sync Standby.

| Store | Scenario | Configuration | Durability | Rate / Peak | Sustainable | p50 | p99 |
| --- | --- | --- | --- | --- | --- | ---: | ---: |
| MongoDB | E1 | 1-member MongoDB 8 RS (baseline) | w:majority, j:true | 21,280.1/s, at 256 clients | 21,280.1/s, at 256 clients, p99 29.44 ms | 10.81 ms | 29.44 ms |
| MongoDB | E1 | 3-member MongoDB 8 RS (w:majority) | w:majority, j:true | 23,264.1/s, at 512 clients | 23,264.1/s, at 512 clients, p99 47.1 ms | 20.86 ms | 47.1 ms |
| MongoDB | E3 | 1-member MongoDB 8 RS (baseline) | w:majority, j:true | 6,551.2/s, at 512 clients | 6,551.2/s, at 512 clients, p99 191.49 ms | 69.63 ms | 191.49 ms |
| MongoDB | E3 | 3-member MongoDB 8 RS (w:majority) | w:majority, j:true | 6,536.2/s, at 256 clients | 6,536.2/s, at 256 clients, p99 74.75 ms | 37.38 ms | 74.75 ms |
| MongoDB | E1 | 3-member MongoDB 8 RS (w:majority) | w:majority, j:true | 4,500/s, open loop | – | 3.82 ms | 10.5 ms |
| MongoDB | E3 | 3-member MongoDB 8 RS (w:majority) | w:majority, j:true | 1,250/s, open loop | – | 7.73 ms | 15.08 ms |
| PostgreSQL | E1 | Single PostgreSQL 17 (baseline) | synchronous_commit=on | 21,975.3/s, at 256 clients | 21,975.3/s, at 256 clients, p99 45.57 ms | 9.21 ms | 45.57 ms |
| PostgreSQL | E1 | PostgreSQL 17 Primary + Sync Standby | synchronous_commit=on, sync_state=sync | 22,732.4/s, at 256 clients | 22,732.4/s, at 256 clients, p99 52.22 ms | 9.73 ms | 52.22 ms |
| PostgreSQL | E3 | Single PostgreSQL 17 (baseline) | synchronous_commit=on | 7,855.4/s, at 512 clients | 7,855.4/s, at 512 clients, p99 193.53 ms | 52.73 ms | 193.53 ms |
| PostgreSQL | E3 | PostgreSQL 17 Primary + Sync Standby | synchronous_commit=on, sync_state=sync | 7,174.9/s, at 512 clients | 6,904.4/s, at 256 clients, p99 98.3 ms | 33.53 ms | 98.3 ms |
| PostgreSQL | E1 | Single PostgreSQL 17 (baseline) | synchronous_commit=on | 10,000/s, open loop | – | 3.17 ms | 47.97 ms |
| PostgreSQL | E1 | PostgreSQL 17 Primary + Sync Standby | synchronous_commit=on, sync_state=sync | 10,000/s, open loop | – | 4.2 ms | 56.7 ms |
| PostgreSQL | E1 | PostgreSQL 17 Primary + Sync Standby | synchronous_commit=on, sync_state=sync | 4,500/s, open loop | – | 2.07 ms | 31.68 ms |
| PostgreSQL | E3 | PostgreSQL 17 Primary + Sync Standby | synchronous_commit=on, sync_state=sync | 1,500/s, open loop | – | 4.61 ms | 43.27 ms |
<!-- performance:end -->

- **Kafka `RF=3, min.ISR=2`:** zero command-path budget penalty; budget ~13× broker CPU (~150% across 3 brokers at 10k/s E1, ~6% per 8-vCPU VM).
- **MongoDB 3-member RS (`w:majority, j:true`):** peak throughput holds parity; budget +~1.0 ms median write latency and ~2.5× aggregate store CPU across the 3 members (primary ~328–346%, secondaries ~207–305% at 4.5k/s E1 / 1.25k/s E3).
- **PostgreSQL Primary + Sync Standby (`sync_state=sync`):** E1 peak holds parity and E3 peak drops ~8.7%; budget +0.3–1.0 ms median write latency and ~24% CPU on the standby for zero-lag WAL replay.

## 7. When the numbers transfer, and how to measure your own {#transfer}

**The figures hold for:**

- dedicated VMs of the stated CPU class (`Intel Xeon Platinum 8481C`: 8 vCPU app and store VMs for standard runs; 22 vCPU `c3-standard-22-lssd` store VM for `T2-Scale` 1N–3N and 44 vCPU `c3-standard-44-lssd` store VM + `n2-highcpu-64` load generator for the 4N–8N single-PG scale-out ceiling in [section 6](#where-it-stops)) over low-latency single-zone VPC (~0.20–0.22 ms RTT);
- PostgreSQL 17 (`synchronous_commit=on`, `full_page_writes=on`, `fsync=on`, `pool=10` unless noted) or MongoDB 8.0.38 (`w:majority, j:true`, `rseq=1`) on Local NVMe SSD (or add the Hyperdisk calibration delta from [section 2](#storage-calibration) for cloud block disks);
- the benchmark's small events and states;
- uniform keys unless named;
- JDK 25, a 4 GB heap (`-Xms4g -Xmx4g`), G1;
- 1-broker KRaft Kafka publishing on (`acks=all`), or add the single-zone replication budgets from [Distributed HA overhead](#ha-overhead) for 3-broker Kafka `RF=3`, 3-member MongoDB RS, or PostgreSQL synchronous standby (cross-zone multi-AZ latency taxes were not measured);
- for the `826f205a09` figures, throughput and latency as well as CPU and allocation per command, commands answered ahead of WebFlux, on a direct Reactor Netty path Wow has since removed: every command now goes through WebFlux. [A paired run](https://github.com/Ahoo-Wang/Wow/pull/10292#issuecomment-7933147961) on one node found no gain in that path; what it was worth at the peaks was not measured, and the figures have not been taken again without it. `wow-cosec`, Spring Security, a `WebFilter` of your own or an active `ObservationRegistry` adds its own cost to each command, which the committed GCP reports do not measure: measure your secured configuration with the harness below before committing to a node count.

**Your own,** on your hardware, from the repository root with Docker and a JDK 25:

```bash
test/benchmarks/harness/bench.sh build
test/benchmarks/harness/bench.sh up --backend=postgres --accounts=100000 --prime
test/benchmarks/harness/bench.sh saturate --reuse --backend=postgres --accounts=100000 --scenario=E1 --sweep
test/benchmarks/harness/bench.sh run --reuse --backend=postgres --accounts=100000 --scenario=E1 --rate=1000
test/benchmarks/harness/bench.sh down
```

The sweep gives section 3's closed-loop figure for your machine. Runs at a fixed rate (`run --rate`), raised until p99 passes 200 ms, give the open-loop rate the node formula takes, and each gives the CPU per command. On GitHub's runners, `gh workflow run bench.yml -f tier=L4 -f head_ref=<tag>`. The [benchmark guide](https://github.com/Ahoo-Wang/Wow/blob/main/test/benchmarks/README.md) explains the harness and every suite, and [`test/benchmarks/results/reports/`](https://github.com/Ahoo-Wang/Wow/tree/main/test/benchmarks/results/reports) keeps the reports these figures come from, each with its structured results.

**Comparing two builds.** A Track A CI comparison runs both builds in turn on one runner, and calls a latency ratio beyond noise only when its whole 95% interval clears the suite's A/A threshold (`test/benchmarks/noise.json`); the [reports README](https://github.com/Ahoo-Wang/Wow/blob/main/test/benchmarks/results/reports/README.md#reading-a-comparison) gives the sizes per metric. On dedicated GCP C3 VMs, A/A p50 noise drops to 1.67–5.00% and node CPU/op noise to 1.19–3.30%.
