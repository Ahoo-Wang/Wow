---
title: Performance
description: What a Wow node does with a command, how fast 1-node and 3-node multi-VM clusters run on dedicated GCP C3 VMs, how Wow compares with Axon Framework 4 under one set of rules, and where it stops; every figure generated from a committed benchmark report.
outline: deep
---

# Performance

What one Wow node does with a command, how fast 1-node and 3-node deployments run on dedicated cloud virtual machines, how Wow compares with Axon Framework 4 under one set of rules, and where it stops. Every table and inline headline figure on this page is generated from committed benchmark reports when the documentation is built (with auxiliary metrics cited directly from those same committed reports), and each names the build, the CPU and the JDK it was measured on. Every figure comes from dedicated GCP C3 VMs (`Intel(R) Xeon(R) Platinum 8481C`), with the load generator, each Wow node, the store and Kafka on separate VMs over a single-zone VPC (~0.22 ms RTT).

::: tip In one screen
- **On dedicated GCP C3 VMs (`c3-standard-8` + `c3-standard-8-lssd`)**, one node sustains uniform writes at <!-- perf:gcp-snapshot/sweep.postgres.1.e1-sweep:sustainable.value -->16,242.2/s<!-- /perf --> on PostgreSQL (`pool=10`, p99 <!-- perf:gcp-snapshot/sweep.postgres.1.e1-sweep:sustainable.p99Ms -->139.3 ms<!-- /perf -->) — rising to <!-- perf:gcp-snapshot/sweep.postgres.1.e1-pool32:sustainable.value -->20,134.7/s<!-- /perf --> at `pool=32` — and three dedicated nodes sustain <!-- perf:gcp-snapshot/sweep.postgres.3.e1-sweep:sustainable.value -->21,975.3/s<!-- /perf --> on PostgreSQL and <!-- perf:gcp-snapshot/sweep.mongo.3.e1-sweep:sustainable.value -->21,280.1/s<!-- /perf --> on MongoDB ([How far a deployment goes](#how-far-a-deployment-goes)).
- **Horizontal scaling against a 22-vCPU PostgreSQL 17 store (`c3-standard-22-lssd`, `pool=32`, Kafka on)**: one node sustains <!-- perf:gcp-snapshot/scaling.postgres.1.1-node-e1:value -->39,935.7/s<!-- /perf --> on E1, and three nodes scale to <!-- perf:gcp-snapshot/scaling.postgres.3.3-node-e1-rr:value -->73,471/s<!-- /perf --> (<!-- perf:gcp-snapshot/scaling.postgres.3.3-node-e1-rr:speedup -->1.84×<!-- /perf -->) under blind round-robin and <!-- perf:gcp-snapshot/scaling.postgres.3.3-node-e1-pa:value -->115,009/s<!-- /perf --> `0-err peak` (<!-- perf:gcp-snapshot/scaling.postgres.3.3-node-e1-pa:speedup -->2.88×<!-- /perf -->, p99 <!-- perf:gcp-snapshot/scaling.postgres.3.3-node-e1-pa:sustainable.p99Ms -->91.6 ms<!-- /perf -->, 0 errors through `c=4,096`, `115,714.5/s` `<=1%` peak) on E1 and <!-- perf:gcp-snapshot/scaling.postgres.3.3-node-e3-pa:value -->26,920.9/s<!-- /perf --> `0-err peak` (<!-- perf:gcp-snapshot/scaling.postgres.3.3-node-e3-pa:speedup -->1.90×<!-- /perf -->, p99 <!-- perf:gcp-snapshot/scaling.postgres.3.3-node-e3-pa:sustainable.p99Ms -->190.5 ms<!-- /perf -->) on E3 with partition-aware zero-hop routing ([Three nodes and horizontal scaling](#three-nodes-and-a-node-lost)).
- **Against Axon Framework 4** on dedicated PostgreSQL VMs (`--no-bus`, W A A W, default `pool=10`), Wow's peak is <!-- perf:gcp-axon/axon.gcp-axon-peak-e1.e1.peak:lo -->2.02<!-- /perf -->–<!-- perf:gcp-axon/axon.gcp-axon-peak-e1.e1.peak:hi -->2.09<!-- /perf -->× Axon's on writes, <!-- perf:gcp-axon/axon.gcp-axon-peak-e3.e3.peak:lo -->2.15<!-- /perf -->–<!-- perf:gcp-axon/axon.gcp-axon-peak-e3.e3.peak:hi -->2.22<!-- /perf -->× on the saga chain, and ≥ <!-- perf:gcp-axon/axon.gcp-axon-contention-e1-hot.e1-hot.peak:lo -->4.90<!-- /perf -->–<!-- perf:gcp-axon/axon.gcp-axon-contention-e1-hot.e1-hot.peak:hi -->5.02<!-- /perf -->× on a single hot account ([Against Axon Framework 4](#against-axon-framework-4)).

Sizing a deployment instead? See [Capacity planning](../operate/performance).
:::

## What Wow does with a command, and why that is cheap

A command goes to the node that owns its aggregate's partition. An aggregate in use is in its owner's cache, so its command is decided against memory and reads nothing from the database on its way; one the node meets for the first time is loaded once, from its snapshot and the events after it.

- **One aggregate's commands run in order in its own lane, with no lock.** Commands queued behind one commit with it, and the appends of several partitions merge into one statement, so a write takes at most one round trip to the database and one commit, and commands share both as the rate rises.
- **Off the command's path:** snapshots, sagas and sinks follow the log after the commit.
- **The answer comes when the caller asks for it** (`Wow-Wait`): `committed` for a write, `snapshot` to read your write, `queryable` when a list must show it, or a saga's next step.

**What it costs in return.** Every command keeps its request id under a unique key, so a command sent twice is handled once. That is why an event takes <!-- perf:gcp-axon/footprint.gcp-axon-peak-e1.wow:bytesPerEvent.0 -->583<!-- /perf --> bytes in Wow's PostgreSQL log (indexes included), against <!-- perf:gcp-axon/footprint.gcp-axon-peak-e1.axon:bytesPerEvent.0 -->486<!-- /perf --> in Axon's. On a `c3-standard-8` VM with a 4 GB heap (`-Xms4g -Xmx4g`), across the `gcp-axon-peak-e1` sessions a Wow node is ready <!-- perf:gcp-axon/footprint.gcp-axon-peak-e1.wow:readyMs.0 -->4,869 ms<!-- /perf -->–<!-- perf:gcp-axon/footprint.gcp-axon-peak-e1.wow:readyMs.1 -->4,873 ms<!-- /perf --> after launch (18-session median 4,769 ms in [gcp-axon](https://github.com/Ahoo-Wang/Wow/blob/main/test/benchmarks/results/reports/gcp-axon.md)), at <!-- perf:gcp-axon/footprint.gcp-axon-peak-e1.wow:rssMbAtReady.0 -->528<!-- /perf -->–<!-- perf:gcp-axon/footprint.gcp-axon-peak-e1.wow:rssMbAtReady.1 -->555<!-- /perf --> MB resident (18-session median 542.8 MB; build <!-- perf:gcp-axon/footprint.gcp-axon-peak-e1.wow:commit -->`fdbd9dd709`<!-- /perf -->, <!-- perf:gcp-axon/footprint.gcp-axon-peak-e1.wow:cpu -->Xeon 8481C<!-- /perf -->, JDK <!-- perf:gcp-axon/footprint.gcp-axon-peak-e1.wow:jdk -->25.0.5.1+2<!-- /perf -->).

## How it was measured {#what-was-measured}

The domain is the benchmark's own: accounts, and a transfer between two of them run by a saga ([`test/benchmarks/server`](https://github.com/Ahoo-Wang/Wow/tree/main/test/benchmarks/server)).

| Scenario | What one operation is | Answered when |
| --- | --- | --- |
| E1 write | A deposit to one account | Its commit is stored |
| E3 saga chain | A transfer prepared on one account | The saga's entry on the other account is stored |

- **Dedicated VMs & clean mode:** load generator (`c3-highcpu-22`), Wow node(s) (`c3-standard-8`, 4 GB heap), store (`c3-standard-8-lssd`, 2×375 GiB Local NVMe RAID-0; `c3-standard-22-lssd` 4×NVMe RAID-0 for horizontal scaling; PostgreSQL 17 with `synchronous_commit=on`, `full_page_writes=on`, `fsync=on`, and MongoDB 8.0.38 with `w:majority, j:true`) and 1-broker KRaft Kafka (`c3-standard-8-lssd`, `acks=all`), all in one GCP zone (~0.22 ms VPC RTT). All runs use **clean** mode: fresh primed database, settled queues before each step, and `anomalies=[]` (as distinct from long-aged steady state).
- **Peak:** the best closed-loop step with at most 1% of its commands failed (`<=1%` peak); the horizontal scaling table (`T2-Scale`) reports the stricter `0-err peak` (highest closed-loop step with zero errors) with any higher `<=1%` 429 peak noted in prose. **≥** marks a peak where the measurement itself could go no further.
- **Sustainable:** the highest rate whose p99 stays within 200 ms with no error. This is the figure to plan on.
- **Latencies are of the answered commands.** Past the peak a refused command returns at once, so the answered rate is what counts.
- **Each figure names its build, CPU and JDK, and nothing is computed across builds.** A comparison is made only within one batch on identical hardware, its arms alternating (W A A W against Axon), so that both arms meet the same environment.
- The method in full and the structured data are in the [benchmark reports](https://github.com/Ahoo-Wang/Wow/tree/main/test/benchmarks/results/reports).

## How far a deployment goes {#how-far-a-deployment-goes}

Closed-loop sweeps from 1 up to 8,192 clients on dedicated GCP C3 VMs (1-node and 3-node clusters, 100,000 primed accounts, PostgreSQL 17 with default `pool=10` and MongoDB 8.0.38 with `rseq=1`, Kafka publishing on). The answered rate against p99, the 200 ms line drawn; a hollow point is a step where the node refused more than 1% of its commands.

<PerfFigure name="gcp-sweep" />

<!-- performance:begin gcp -->
<!-- Generated by .github/scripts/docs-performance.mjs from the reports' headline.json; regenerate with `pnpm docs:reference`. Do not edit. -->

Each figure is from the build, the JDK and the machine its row names. The scenarios are those of [What was measured](#what-was-measured).

**GCP C3 (Intel Xeon Platinum 8481C), dedicated VMs, Local NVMe SSD, single-zone VPC**: [gcp-snapshot](https://github.com/Ahoo-Wang/Wow/blob/main/test/benchmarks/results/reports/gcp-snapshot.md), build `fdbd9dd709`.

topology: multi-vm, zone: us-central1-a / us-central1-c (single-zone VPC), VMs: load=c3-highcpu-22, app=c3-standard-8, store=c3-standard-8-lssd, bus=c3-standard-8-lssd, VPC RTT: 0.22 ms, storage: Local NVMe SSD (RAID-0, 2x375 GiB), durability: postgres=synchronous_commit=on, full_page_writes=on, fsync=on, mongo=w:majority, j:true, kafka=acks=all, pool: 10, replicas: 1-node store + 1-broker KRaft Kafka

| Store | Nodes | Scenario | Keys | Peak | Sustainable | CPU, JDK, build |
| --- | ---: | --- | --- | --- | --- | --- |
| PostgreSQL | one | E1 | uniform | 17,374.8/s, at 2,048 clients | 16,242.2/s, at 1,024 clients, p99 139.3 ms | Xeon 8481C, JDK 25.0.5.1+2, `fdbd9dd709` |
| PostgreSQL | one | E1 | Zipf | 18,264.7/s, at 512 clients | 18,264.7/s, at 512 clients, p99 129 ms | Xeon 8481C, JDK 25.0.5.1+2, `fdbd9dd709` |
| PostgreSQL | one | E1 | one hot account | 13,095.9/s, at 256 clients | 13,095.9/s, at 256 clients, p99 56.3 ms | Xeon 8481C, JDK 25.0.5.1+2, `fdbd9dd709` |
| PostgreSQL | one | E3 | uniform | 6,460.5/s, at 512 clients | 6,460.5/s, at 512 clients, p99 142.3 ms | Xeon 8481C, JDK 25.0.5.1+2, `fdbd9dd709` |
| MongoDB | one | E1 | uniform | 18,203.6/s, at 4,096 clients | 15,083.1/s, at 512 clients, p99 99.3 ms | Xeon 8481C, JDK 25.0.5.1+2, `fdbd9dd709` |
| MongoDB | one | E1 | Zipf | 20,843.5/s, at 1,024 clients | 20,464.4/s, at 512 clients, p99 115.2 ms | Xeon 8481C, JDK 25.0.5.1+2, `fdbd9dd709` |
| MongoDB | one | E1 | one hot account | 13,251.7/s, at 128 clients | 13,251.7/s, at 128 clients, p99 25.1 ms | Xeon 8481C, JDK 25.0.5.1+2, `fdbd9dd709` |
| MongoDB | one | E3 | uniform | 6,738/s, at 1,024 clients | 6,678.1/s, at 512 clients, p99 152.6 ms | Xeon 8481C, JDK 25.0.5.1+2, `fdbd9dd709` |

Three nodes on dedicated VMs: each Wow node, the store, Kafka and the load generator run on separate VMs over VPC networking, measuring multi-VM cluster throughput and forwarding overhead.

| Store | Nodes | Scenario | Keys | Peak | Sustainable | CPU, JDK, build |
| --- | ---: | --- | --- | --- | --- | --- |
| PostgreSQL | 3 | E1 | uniform | 21,975.3/s, at 256 clients | 21,975.3/s, at 256 clients, p99 45.6 ms | Xeon 8481C, JDK 25.0.5.1+2, `fdbd9dd709` |
| PostgreSQL | 3 | E3 | uniform | 7,855.4/s, at 512 clients | 7,855.4/s, at 512 clients, p99 193.5 ms | Xeon 8481C, JDK 25.0.5.1+2, `fdbd9dd709` |
| MongoDB | 3 | E1 | uniform | 21,280.1/s, at 256 clients | 21,280.1/s, at 256 clients, p99 29.4 ms | Xeon 8481C, JDK 25.0.5.1+2, `fdbd9dd709` |
| MongoDB | 3 | E3 | uniform | 6,551.2/s, at 512 clients | 6,551.2/s, at 512 clients, p99 191.5 ms | Xeon 8481C, JDK 25.0.5.1+2, `fdbd9dd709` |
<!-- performance:end -->

Raising PostgreSQL's Hikari pool from Spring Boot's default `10` to `32` raises single-node uniform E1 to <!-- perf:gcp-snapshot/sweep.postgres.1.e1-pool32:value -->20,134.7/s<!-- /perf --> (+15.9% peak / +24.0% sustainable over `r1` above; +18% across the 2-repeat mean peak, 17,008 → 20,054/s) and three-node E1 to <!-- perf:gcp-snapshot/sweep.postgres.3.e1-pool32:value -->24,339.5/s<!-- /perf -->.

MongoDB's figures above were measured with its allocator variable set (`GLIBC_TUNABLES=glibc.pthread.rseq=1`, as the deployment manifest runs it). Verified on native Linux x86_64 (`Intel Xeon Platinum 8481C`), the `mongo:8.0.38` image as shipped (`rseq=0`) dropped single-node uniform E1 peak by 45.6% (9,772.0/s vs 17,973.2/s mean) and collapsed `c=4,096` by 2.9× ([#8681](https://github.com/Ahoo-Wang/Wow/issues/8681), [MongoDB 8.0's allocator](../operate/mongodb#mongodb-8-0-s-allocator)).

## A hot aggregate {#a-hot-aggregate}

One aggregate's commands run one after another on its owner, so one hot account bounds what any single aggregate takes, whatever the cluster's size. On dedicated GCP VMs one hot account sustains <!-- perf:gcp-snapshot/sweep.postgres.1.e1-hot-sweep:value -->13,095.9/s<!-- /perf --> on PostgreSQL and <!-- perf:gcp-snapshot/sweep.mongo.1.e1-hot-sweep:value -->13,251.7/s<!-- /perf --> on MongoDB with zero errors (and answers 17,460–18,954/s past the knee under `429` admission); keys drawn from a Zipf distribution reach <!-- perf:gcp-snapshot/sweep.postgres.1.e1-zipf-sweep:value -->18,264.7/s<!-- /perf --> and <!-- perf:gcp-snapshot/sweep.mongo.1.e1-zipf-sweep:value -->20,843.5/s<!-- /perf -->. Spread load over aggregates where the model allows.

## Past the peak {#past-the-peak}

A node refuses what it cannot take, with `429 wow.command.busy` and `Retry-After`. It does not queue without end: past the peak it goes on answering while it refuses the rest at once, and the hollow points of the figure above show the rate it still answered at each such step.

The limit that remains: a saga's command waits on a subscription, and admission does not see a subscription's queue. When a downstream subscription lags, overload can still show as a `504` after 10 s rather than a `429`.

## At light load {#at-light-load}

E3 saga steps in open loop at fixed rates far below the peak, one rate after another:

<!-- performance:begin capacity-light -->
<!-- Generated by .github/scripts/docs-capacity.mjs from the sizing report's headline.json; regenerate with `pnpm docs:reference`. Do not edit. -->

Xeon 8481C, JDK 25.0.5.1+2, build `fdbd9dd709`; dedicated GCP VMs: each Wow node, the store, Kafka and the load generator run on separate VMs over VPC (load c3-highcpu-22, app c3-standard-8, store c3-standard-8-lssd, bus c3-standard-8-lssd, Local NVMe SSD (RAID-0, 2x375 GiB), VPC RTT 0.22 ms, pool 10).
E3 saga steps in open loop at fixed light rates, 45 s measured (after 15 s warm-up).

| Store | Rate | p50 | p99 |
| --- | ---: | ---: | ---: |
| PostgreSQL | 50/s | 2.29 ms | 2.64 ms |
| PostgreSQL | 100/s | 1.98 ms | 2.33 ms |
| PostgreSQL | 200/s | 1.9 ms | 2.11 ms |
| PostgreSQL | 350/s | 1.87 ms | 2.27 ms |
| PostgreSQL | 500/s | 1.81 ms | 2.21 ms |
| MongoDB | 50/s | 3.1 ms | 4.64 ms |
| MongoDB | 100/s | 3.04 ms | 4.38 ms |
| MongoDB | 200/s | 2.72 ms | 4.19 ms |
| MongoDB | 350/s | 2.77 ms | 5.09 ms |
| MongoDB | 500/s | 2.81 ms | 7.04 ms |
<!-- performance:end -->

## A cold cache {#a-cold-cache}

A million accounts with uniform keys and `--wow.state-cache.capacity=100000` (≥90% cache misses), so commands read their aggregates from the store:

<!-- performance:begin capacity-cold -->
<!-- Generated by .github/scripts/docs-capacity.mjs from the sizing report's headline.json; regenerate with `pnpm docs:reference`. Do not edit. -->

Xeon 8481C, JDK 25.0.5.1+2, build `fdbd9dd709`; dedicated GCP VMs: each Wow node, the store, Kafka and the load generator run on separate VMs over VPC (load c3-highcpu-22, app c3-standard-8, store c3-standard-8-lssd, bus c3-standard-8-lssd, Local NVMe SSD (RAID-0, 2x375 GiB), VPC RTT 0.22 ms, pool 10).
1,000,000 accounts with uniform keys, ≥90% cache misses (`state-cache.capacity=100,000`); open loop at fixed rates.

| Store | Operation | Rate | p50 | p99 | CPU per command |
| --- | --- | ---: | ---: | ---: | ---: |
| PostgreSQL | E1 write | 200/s | 1.55 ms | 1.74 ms | 2.808 ms |
| PostgreSQL | E4 point read | 500/s | 0.54 ms | 0.66 ms | 0.376 ms |
| MongoDB | E1 write | 200/s | 2.48 ms | 3.71 ms | 4.187 ms |
| MongoDB | E4 point read | 500/s | 0.44 ms | 0.59 ms | 0.388 ms |
<!-- performance:end -->

## Three nodes, horizontal scaling, and a node lost {#three-nodes-and-a-node-lost}

On dedicated VMs, adding nodes raises cluster throughput over a single node (+20% to +31% on an 8-vCPU store in [the table above](#how-far-a-deployment-goes)). Against a larger 22-vCPU PostgreSQL 17 store (`c3-standard-22-lssd`, 4×375 GiB Local NVMe RAID-0, `pool=32`), 1→2→3 `c3-standard-8` Wow nodes scale as follows:

<!-- performance:begin gcp-scaling -->
<!-- Generated by .github/scripts/docs-performance.mjs from the reports' headline.json; regenerate with `pnpm docs:reference`. Do not edit. -->

**GCP C3 (Intel Xeon Platinum 8481C), dedicated VMs, Local NVMe SSD, single-zone VPC**: [gcp-snapshot](https://github.com/Ahoo-Wang/Wow/blob/main/test/benchmarks/results/reports/gcp-snapshot.md), builds `69fa8a295d`, `f086f37694`.

topology: multi-vm, zone: us-central1-a / us-central1-c (single-zone VPC), VMs: load=c3-highcpu-22, app=c3-standard-8, store=c3-standard-22-lssd, bus=c3-standard-8-lssd, VPC RTT: 0.22 ms, storage: Local NVMe SSD (RAID-0, 4×375 GiB), durability: postgres=synchronous_commit=on, full_page_writes=on, fsync=on, kafka=acks=all, pool: 32, replicas: 1-node store + 1-broker KRaft Kafka

Horizontal scaling across dedicated GCP VMs (1, 2 and 3 Wow nodes against a 22-vCPU PostgreSQL 17 store VM, uniform keys, `pool=32`), comparing blind round-robin forwarding against partition-aware zero-hop routing. The `0-err peak` column reports the highest zero-error closed-loop step (any higher `<=1%` 429 peak is noted in the prose below).

| Store | Nodes | Scenario | Routing | 0-err peak | Sustainable | Speedup | CPU, JDK, build |
| --- | ---: | --- | --- | --- | --- | ---: | --- |
| PostgreSQL | one | E1 | 1-node (0-hop) | 39,935.7/s, at 2,048 clients | 39,935.7/s, at 2,048 clients, p99 104.4 ms | 1.00× | Xeon 8481C, JDK 25.0.5.1+2, `69fa8a295d` |
| PostgreSQL | 2 | E1 | round-robin | 25,397.9/s, at 2,048 clients | 24,769/s, at 1,024 clients, p99 103.9 ms | 1.10× | Xeon 8481C, JDK 25.0.5.1+2, `f086f37694` |
| PostgreSQL | 2 | E1 | partition-aware | 37,528.3/s, at 2,048 clients | 37,528.3/s, at 2,048 clients, p99 135.2 ms | 1.63× | Xeon 8481C, JDK 25.0.5.1+2, `f086f37694` |
| PostgreSQL | 3 | E1 | round-robin | 73,471/s, at 2,048 clients | 73,471/s, at 2,048 clients, p99 62 ms | 1.84× | Xeon 8481C, JDK 25.0.5.1+2, `69fa8a295d` |
| PostgreSQL | 3 | E1 | partition-aware | 115,009/s, at 4,096 clients | 115,009/s, at 4,096 clients, p99 91.6 ms | 2.88× | Xeon 8481C, JDK 25.0.5.1+2, `69fa8a295d` |
| PostgreSQL | one | E3 | 1-node (0-hop) | 14,201.3/s, at 2,048 clients | 13,667.9/s, at 1,024 clients, p99 135.2 ms | 1.00× | Xeon 8481C, JDK 25.0.5.1+2, `69fa8a295d` |
| PostgreSQL | 2 | E3 | round-robin | 9,820.1/s, at 1,024 clients | 8,914.7/s, at 512 clients, p99 118.8 ms | 1.28× | Xeon 8481C, JDK 25.0.5.1+2, `f086f37694` |
| PostgreSQL | 2 | E3 | partition-aware | 11,517.3/s, at 1,024 clients | 10,074.9/s, at 512 clients, p99 109.6 ms | 1.51× | Xeon 8481C, JDK 25.0.5.1+2, `f086f37694` |
| PostgreSQL | 3 | E3 | round-robin | 18,621.8/s, at 1,024 clients | 18,621.8/s, at 1,024 clients, p99 100.9 ms | 1.31× | Xeon 8481C, JDK 25.0.5.1+2, `69fa8a295d` |
| PostgreSQL | 3 | E3 | partition-aware | 26,920.9/s, at 2,048 clients | 26,920.9/s, at 2,048 clients, p99 190.5 ms | 1.90× | Xeon 8481C, JDK 25.0.5.1+2, `69fa8a295d` |

*Note: Rows span multiple builds (`69fa8a295d`, `f086f37694`). Each row's speedup is relative to its own build's 1-node baseline; absolute rates from different builds are not directly comparable.*
<!-- performance:end -->

With PR #9635 + PR #9637 (<!-- perf:gcp-snapshot/scaling.postgres.1.1-node-e1:commit -->`69fa8a295d`<!-- /perf -->, atop PR #9586, #9603, and #9615: direct Reactor Netty `FastCommandHandler` public command ingress, UTF-8 state JSON reuse, adaptive burst mergers in `PartitionAppendQueue`, bounded-load HRW `22/21/21` lease balance, parallel empty-DB cold-start DDL serialization, and the uncapped `TopicSink` / distinct-key `KafkaTopicProducer` fast path), single-node PG+Kafka reaches **<!-- perf:gcp-snapshot/scaling.postgres.1.1-node-e1:value -->39,935.7/s<!-- /perf -->** `0-err peak` on E1 (p99 <!-- perf:gcp-snapshot/scaling.postgres.1.1-node-e1:sustainable.p99Ms -->104.4 ms<!-- /perf -->, `38,168.8/s` at `c=512` with `p99 32.3 ms`; `15,000/s` open-loop at `4.95` cores / `0.330 ms/op`, `46.9 KiB/op`, `0.64 s` Kafka catch-up, and `0 stateRebuilt`) and **<!-- perf:gcp-snapshot/scaling.postgres.1.1-node-e3:value -->14,201.3/s<!-- /perf -->** `0-err peak` on E3 (sustainable **<!-- perf:gcp-snapshot/scaling.postgres.1.1-node-e3:sustainable.value -->13,667.9/s<!-- /perf -->** at p99 <!-- perf:gcp-snapshot/scaling.postgres.1.1-node-e3:sustainable.p99Ms -->135.2 ms<!-- /perf -->). Blind round-robin scales 3 nodes to **<!-- perf:gcp-snapshot/scaling.postgres.3.3-node-e1-rr:value -->73,471/s<!-- /perf -->** `0-err peak` on E1 (<!-- perf:gcp-snapshot/scaling.postgres.3.3-node-e1-rr:speedup -->1.84×<!-- /perf -->, p99 <!-- perf:gcp-snapshot/scaling.postgres.3.3-node-e1-rr:sustainable.p99Ms -->62 ms<!-- /perf -->, `0 stateRebuilt`, `0 overflow`) and **<!-- perf:gcp-snapshot/scaling.postgres.3.3-node-e3-rr:value -->18,621.8/s<!-- /perf -->** `0-err peak` on E3 (<!-- perf:gcp-snapshot/scaling.postgres.3.3-node-e3-rr:speedup -->1.31×<!-- /perf -->, p99 <!-- perf:gcp-snapshot/scaling.postgres.3.3-node-e3-rr:sustainable.p99Ms -->100.9 ms<!-- /perf -->; `20,102.4/s` `<=1%` peak at `c=2,048` with `0.11%` 429), while open-loop `10,000/s` runs at `p50 1.46 ms`, `p99 19.84 ms`, `79.7 KiB/op`, and balanced `3.06 / 3.01 / 3.01` cores (`0.05 c` spread). Partition-aware zero-hop routing (consistent hashing by aggregate ID) eliminates the remaining forwarding hop, scaling 3 nodes to **<!-- perf:gcp-snapshot/scaling.postgres.3.3-node-e1-pa:value -->115,009/s<!-- /perf -->** `0-err peak` on E1 (<!-- perf:gcp-snapshot/scaling.postgres.3.3-node-e1-pa:speedup -->2.88×<!-- /perf -->, p50 <!-- perf:gcp-snapshot/scaling.postgres.3.3-node-e1-pa:sustainable.p50Ms -->31.9 ms<!-- /perf -->, p99 <!-- perf:gcp-snapshot/scaling.postgres.3.3-node-e1-pa:sustainable.p99Ms -->91.6 ms<!-- /perf -->, `108,682.0/s` at `c=2,048` with `p99 49.7 ms`, `115,714.5/s` `<=1%` peak at `c=8,192` with `0.59%` 429, `0 stateRebuilt`, `0 overflow`) and **<!-- perf:gcp-snapshot/scaling.postgres.3.3-node-e3-pa:value -->26,920.9/s<!-- /perf -->** `0-err peak` on E3 (<!-- perf:gcp-snapshot/scaling.postgres.3.3-node-e3-pa:speedup -->1.90×<!-- /perf -->, sustainable at full peak with p99 <!-- perf:gcp-snapshot/scaling.postgres.3.3-node-e3-pa:sustainable.p99Ms -->190.5 ms<!-- /perf -->, zero errors across all 13 steps through `c=4,096`). In open loop, 3-node partition-aware E1 sustains **25,000/s** with zero errors (`1,125,000` ok / `0` failed, `p50 2.69 ms`, `p99 59.14 ms`, `0.374 ms/op`, `44.8 KiB/op`, `3.16 / 3.10 / 3.10` cores), and runs within `<=1%` admission at **50,000/s** (`49,892.6/s` achieved, `0.21%` / `4,834` `HTTP 429 wow.command.busy` bursts across 2–3 of 45 seconds, `0` 5xx, `0` generator-overload, `p50 5.47 ms`, `p99 190.46 ms`, `0.245 ms/op`, `42.0 KiB/op`, 50.8% app CPU) and **70,000/s** (`69,496.0/s` achieved, `0.72%` / `22,679` `HTTP 429 wow.command.busy` bursts across 2–3 of 45 seconds, `0` 5xx, `0` generator-overload, `p50 9.09 ms`, `p99 150.53 ms`, `0.208 ms/op`, `41.5 KiB/op`, 60.3% app CPU) with `0 stateRebuilt` and `0 overflow`. The 2-node rows remain on <!-- perf:gcp-snapshot/scaling.postgres.2.2-node-e1-rr:commit -->`f086f37694`<!-- /perf --> (speedups computed against `f086f37694`'s 1-node baseline of `23,038.2/s` E1 and `7,645.5/s` E3).

### Planned handover under load {#handover}

At both light and production rates on 3 dedicated VMs, steady and with node 2 gracefully stopped (`SIGTERM`) while the load runs and restarted 15 s later:

<!-- performance:begin capacity-cluster -->
<!-- Generated by .github/scripts/docs-capacity.mjs from the sizing report's headline.json; regenerate with `pnpm docs:reference`. Do not edit. -->

Xeon 8481C, JDK 25.0.5.1+2, build `fdbd9dd709`; dedicated GCP VMs: each Wow node, the store, Kafka and the load generator run on separate VMs over VPC (load c3-highcpu-22, app c3-standard-8, store c3-standard-8-lssd, bus c3-standard-8-lssd, Local NVMe SSD (RAID-0, 2x375 GiB), VPC RTT 0.22 ms, pool 10).
Three nodes on dedicated VMs, requests round-robin, 45 s measured a run (after 15 s warm-up); in the hand-over run node 2 is stopped (SIGTERM) 15 s into the measured phase, its partitions taken over by the other two, and restarted 15 s later. A row with two readings gives their range. Each Wow node, the store, Kafka and the load generator run on separate VMs over VPC.

| Store | Scenario | Rate | Run | Readings | p50 | p99 | Worst second's p99 | Seconds below half the rate | Failed |
| --- | --- | ---: | --- | ---: | ---: | ---: | ---: | ---: | ---: |
| PostgreSQL | E1 write | 150/s | steady | 2 | 1.77–2.83 ms | 2.33–4.8 ms | 5.25–35.58 ms | 0 | 0 |
| PostgreSQL | E1 write | 150/s | node 2 stopped and restarted | 2 | 1.76–1.78 ms | 9.09–9.47 ms | 366.59–491.52 ms | 0 | 0 |
| PostgreSQL | E1 write | 3,000/s | steady | 2 | 1.61–1.65 ms | 4.25–8.32 ms | 30.08–38.91 ms | 0 | 0 |
| PostgreSQL | E1 write | 3,000/s | node 2 stopped and restarted | 2 | 1.65–1.66 ms | 1,744.89–1,974.27 ms | 2,244.61 ms | 0 | 0–1 |
| PostgreSQL | E3 saga step | 50/s | steady | 2 | 4.96–5.66 ms | 7.65–9.02 ms | 9.65–31.33 ms | 0 | 0 |
| PostgreSQL | E3 saga step | 50/s | node 2 stopped and restarted | 2 | 3.66–3.82 ms | 80.89–163.84 ms | 768.71–937.52 ms | 0 | 0 |
| PostgreSQL | E3 saga step | 1,000/s | steady | 2 | 3.21 ms | 11.46–11.78 ms | 87.55–100.86 ms | 0 | 0 |
| PostgreSQL | E3 saga step | 1,000/s | node 2 stopped and restarted | 2 | 3.21–3.23 ms | 1,261.57–1,343.49 ms | 1,875.97–2,113.53 ms | 0 | 0–1 |
| MongoDB | E1 write | 150/s | steady | 2 | 2.03–2.51 ms | 3.04–4.89 ms | 27.39–33.79 ms | 0 | 0 |
| MongoDB | E1 write | 150/s | node 2 stopped and restarted | 2 | 2.14–2.25 ms | 9.6–10.75 ms | 260.1–321.54 ms | 0 | 0 |
| MongoDB | E1 write | 2,000/s | steady | 2 | 2.22 ms | 5.34–5.6 ms | 41.22–50.43 ms | 0 | 0 |
| MongoDB | E1 write | 2,000/s | node 2 stopped and restarted | 2 | 2.3–2.37 ms | 577.53–794.62 ms | 1,122.3–1,310.72 ms | 0 | 0 |
| MongoDB | E3 saga step | 50/s | steady | 2 | 5.5–5.89 ms | 9.21–9.41 ms | 47.84–52.42 ms | 0 | 0 |
| MongoDB | E3 saga step | 50/s | node 2 stopped and restarted | 2 | 4.64–4.74 ms | 84.99–180.22 ms | 616.5–793.51 ms | 0 | 0 |
| MongoDB | E3 saga step | 750/s | steady | 2 | 4.86 ms | 9.34–10.94 ms | 41.22–80.89 ms | 0 | 0 |
| MongoDB | E3 saga step | 750/s | node 2 stopped and restarted | 2 | 5.09 ms | 577.53–2,719.74 ms | 1,212.41–3,833.86 ms | 0 | 0–1 |
<!-- performance:end -->

Across all 32 steady and handover runs, zero saga waits timed out (the single failure on three of the 750–3,000/s handover repeats was an `EOFException` on the closing socket of the stopped node: 99.997–100% succeeded).

### Distributed high availability {#ha}

Three decoupled single-zone HA axes on 3 dedicated Wow nodes (`us-central1-a`, ~0.22 ms VPC RTT, `clean` mode), each varying one replication layer at a time against the 3-node baselines:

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

- **Kafka bus HA (`RF=3, min.ISR=2, acks=all`):** zero throughput or latency regression on the command path because Wow publishes asynchronously from the committed event log; 3-broker CPU sums to 147–153% (~6% per 8-vCPU VM) vs 11–13% for 1 broker, with `PublishedStream` catch-up in 0.65–1.66 s.
- **MongoDB 3-member RS (`w:majority, j:true`, no arbiter):** full peak parity via oplog group commit (<!-- perf:gcp-ha/ha.store.mongo.mongo-rs3-e1:value -->23,264.1/s<!-- /perf --> E1, <!-- perf:gcp-ha/ha.store.mongo.mongo-rs3-e3:value -->6,536.2/s<!-- /perf --> E3); majority write-concern waits add ~1.0 ms per write (`wtime 0.99–1.02 ms`), with tight open-loop p99 (9.7–15.2 ms) and ~2.5× total store CPU spread across the 3 members.
- **PostgreSQL Primary + Sync Standby (`sync_state=sync`):** E1 peak holds parity (<!-- perf:gcp-ha/ha.store.postgres.pg-sync-e1:value -->22,732.4/s<!-- /perf -->) via WAL group commit (`c=1 +0.33 ms`, open-loop E1@10k/s `p50 +1.03 ms`), E3 peak trims by 8.7% (<!-- perf:gcp-ha/ha.store.postgres.pg-sync-e3:value -->7,174.9/s<!-- /perf -->) due to sequential saga commits, and physical WAL replay on the standby uses only 23.1–24.5% CPU with 0-byte WAL lag.

### How a cluster recovers {#recovery}

- **A cluster that loses every lease** (a 20.1 s MongoDB pause across 3 nodes) re-acquires all 64 partitions within <!-- perf:gcp-recovery/lost-leases.head:lastBackSeconds.1 -->1.4<!-- /perf --> s of the store returning (all 64 in one reconcile tick), and resumes 100% live serving (`500/500 ok/s`) within <!-- perf:gcp-recovery/lost-leases.head:commandRecoveryMs.0 -->1,805 ms<!-- /perf -->–<!-- perf:gcp-recovery/lost-leases.head:commandRecoveryMs.1 -->2,072 ms<!-- /perf --> (1.81–2.07 s).
- **A planned `SIGTERM` handover** on current HEAD (<!-- perf:gcp-recovery/handover.postgres.head:commit -->`fdbd9dd709`<!-- /perf -->) recorded zero timed-out saga waits on both PostgreSQL and MongoDB across all rounds.

The [recovery report](https://github.com/Ahoo-Wang/Wow/blob/main/test/benchmarks/results/reports/gcp-recovery.md) has the method and every round.

**Losing all 64 leases at once.** MongoDB on `store-1` is paused for 20.1 s under live mixed traffic so all three nodes lose all 64 leases, then unpaused:

<!-- performance:begin recovery-leases -->
<!-- Generated by .github/scripts/docs-recovery.mjs from the recovery report's headline.json; regenerate with `pnpm docs:reference`. Do not edit. -->

Xeon 8481C, JDK 25.0.5.1+2, dedicated GCP VMs, MongoDB, 3 nodes that lose all 64 of their leases; 3 rounds. Each time runs from store unpause to lease re-acquisition.

| Build | First back | Last back | Back at each round's end |
| --- | ---: | ---: | ---: |
| current build `fdbd9dd709` | 1.2–1.4 s | 1.2–1.4 s | 64, 64, 64 of 64 |

*All 64 leases were re-acquired in a single reconcile tick in every round (so First back equals Last back).*
<!-- performance:end -->

**A planned hand-over.** Node 2 is stopped gracefully (`SIGTERM`) and restarted while E3 sagas run at 50/s across 3 dedicated VMs:

<!-- performance:begin recovery-handover -->
<!-- Generated by .github/scripts/docs-recovery.mjs from the recovery report's headline.json; regenerate with `pnpm docs:reference`. Do not edit. -->

Xeon 8481C, JDK 25.0.5.1+2, dedicated GCP VMs, 3 nodes over VPC, 2,250 commands a round; a failed one is a saga's timed-out wait.

| Build | Store | Failed waits per round | p99, lowest to highest round |
| --- | --- | ---: | ---: |
| current build `fdbd9dd709` | PostgreSQL | 0, 0 | 81–164 ms |
| current build `fdbd9dd709` | MongoDB | 0, 0 | 85–180 ms |
<!-- performance:end -->

**Catching up on a large backlog.** A node catching up on a large backlog, such as an imported history or a long stop, reads a bounded number of partitions at a time, so that live commands keep the store. The bound is `wow.subscription.max-catch-ups`, two permits by default: a partition more than a page behind its head waits for a permit before it reads; one a page or less behind reads at once. A partition holds its permit until its store-bound subscriptions (snapshots, built-in subscriptions, projections, reactors and sagas) reach the head, pause, or make no progress for 30 seconds; external sink subscriptions (such as the transport, ClickHouse or Elasticsearch sinks) release the permit once store-bound subscriptions reach the head and continue catching up on their own, so a slow sink does not starve other partitions' store-bound subscriptions. When a partition runs external sinks alone — or an application handler is slow against an external downstream — raise `wow.subscription.max-catch-ups` within what the store can absorb and watch `wow.subscription.backlog` by subscription ([Scaling and Limits](../operate/scaling#subscriptions)).

## Against Axon Framework 4 {#against-axon-framework-4}

**What "fair" means here:**

- **The same dedicated-VM hardware on both sides (`T4`):** `c3-highcpu-22` load generator, `c3-standard-8` app (`-Xms4g -Xmx4g -XX:+UseG1GC`), `c3-standard-8-lssd` PostgreSQL 17 (`synchronous_commit=on`, `full_page_writes=on`, `fsync=on`), JDK `25.0.5.1+2`, and the same connection pool (Spring Boot's 10), with dedicated `pool=32` runs apart.
- **Axon 4.13.2 as its reference guide configures production without Axon Server:** a JDBC event store and token store, a tracking processor of 16 segments, a strong-reference cache, and a snapshot every 100 events.
- **Wow with publishing off (`--wow.transport=none`),** since Axon publishes nothing; the same 10 s timeout on both. For reference on the same hardware and commit (<!-- perf:gcp-axon/axon.gcp-axon-peak-e1.e1.peak:commit -->`fdbd9dd709`<!-- /perf -->) with Kafka publishing enabled, Wow reaches 16,642–17,375/s on E1 (`pool=10`, 19,973–20,135/s at `pool=32`) and 6,461–6,601/s on E3. (The higher <!-- perf:gcp-snapshot/scaling.postgres.1.1-node-e1:value -->39,935.7/s<!-- /perf --> single-node PG+Kafka figure in [Three nodes and horizontal scaling](#three-nodes-and-a-node-lost) ran on a 22-vCPU `c3-standard-22-lssd` PostgreSQL VM with `pool=32` and newer build <!-- perf:gcp-snapshot/scaling.postgres.1.1-node-e1:commit -->`69fa8a295d`<!-- /perf -->, not on this 8-vCPU `fdbd9dd709` `T4` baseline.)
- **Noise:** the arms alternate in one batch, W A A W, and a difference within an arm's own A/A spread is called level.
- **Correctness:** `inspect.sql` verifies balance and event conservation after every open-loop session (8 of 8 passed).

On dedicated GCP VMs, each range is Wow's rate divided by Axon's inside the band of the arms' own spread; a hollow range is not a Wow win (undetermined or Axon higher):

<PerfFigure name="gcp-axon" />

**Open-loop trade-offs (`pool=10`, [gcp-axon](https://github.com/Ahoo-Wang/Wow/blob/main/test/benchmarks/results/reports/gcp-axon.md)):** at Axon's low `same-rate` (`6,650/s` E1, `1,750/s` E3), Axon's direct-commit path achieves lower p50 latency (0.70 ms vs 2.35 ms E1; 1.88 ms vs 4.22 ms E3), while Wow allocates less per command (-8% E1, -22% E3). At each framework's `own-share` (~50% of its own peak), Wow sustains **2.08–2.18×** the rate (13.7–13.9k/s E1, 3.85–3.90k/s E3) with **37–47% less PostgreSQL CPU/op** and **19–36% less allocation/op**. On `E3 Zipf`, Axon's sustainable rate is higher (<!-- perf:gcp-axon/axon.gcp-axon-contention-e3-zipf.e3-zipf.sustainable:lo -->0.82<!-- /perf -->–<!-- perf:gcp-axon/axon.gcp-axon-contention-e3-zipf.e3-zipf.sustainable:hi -->0.83<!-- /perf -->×).

Not compared: a tuned Axon (a Disruptor command bus, batching), Axon 5, and Axon Server.

## Run it yourself {#run-it-yourself}

On your own machine, with Docker and JDK 25:

```bash
test/benchmarks/harness/bench.sh build
test/benchmarks/harness/bench.sh up --backend=postgres --accounts=100000 --prime
test/benchmarks/harness/bench.sh saturate --reuse --backend=postgres --accounts=100000 --scenario=E1 --sweep
test/benchmarks/harness/bench.sh down
```

On GitHub's runners: `gh workflow run bench.yml -f tier=L4 -f head_ref=<tag>`. The [benchmark README](https://github.com/Ahoo-Wang/Wow/tree/main/test/benchmarks) has every option.

## Where the limits are {#where-the-limits-are}

| Limit | What to do |
| --- | --- |
| One database carries every node | A faster or less shared database; MongoDB sharding; aggregate types on separate stores |
| Blind round-robin forwarding at 3+ nodes | Route commands by aggregate ID (consistent-hash ingress) to hit the partition owner directly |
| A hot aggregate ([above](#a-hot-aggregate)) | Model so that the load spreads over aggregates |
| Light-load latency is the disk's sync | Local NVMe SSD or provisioned-IOPS block storage ([Hyperdisk calibration](../operate/performance#storage-calibration)) |
| One aggregate type's log on one database | Planned for 10.x |
| More bytes per event than Axon | The price of handling a command sent twice once |
| Admission does not see subscription queues | Plan on the sustainable rate, not the peak |

All measurements on this page ran in single-zone VPC (`us-central1-a` / `us-central1-c`, ~0.22 ms RTT), including the decoupled single-zone HA replication axes ([above](#ha)); cross-zone multi-AZ latency taxes (`us-central1-{a,b,c}`) were not measured.
