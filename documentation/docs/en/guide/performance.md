---
title: Performance
description: What a Wow node does with a command, how fast 1-node and 3-node multi-VM clusters run on dedicated GCP C3 VMs, how Wow compares with Axon Framework 4 on the same hardware, and where it stops; every figure generated from a committed benchmark report.
outline: deep
---

# Performance

What one Wow node does with a command, how fast 1-node and 3-node deployments run on dedicated cloud virtual machines, how Wow compares with Axon Framework 4 on the same hardware, and where it stops. Every table and inline headline figure on this page is generated from committed benchmark reports when the documentation is built (with auxiliary metrics cited directly from those same committed reports), and each names the build, the CPU and the JDK it was measured on. Every figure comes from dedicated GCP C3 VMs (`Intel(R) Xeon(R) Platinum 8481C`), with the load generator, each Wow node, the store and Kafka on separate VMs over a single-zone VPC (~0.22 ms RTT).

::: tip In one screen
- **On dedicated GCP C3 VMs (`c3-standard-8` + `c3-standard-8-lssd`)**, one node sustains uniform writes at <!-- perf:gcp-snapshot/sweep.postgres.1.e1-sweep:sustainable.value -->28,784.5/s<!-- /perf --> on PostgreSQL (`pool=10`, p99 <!-- perf:gcp-snapshot/sweep.postgres.1.e1-sweep:sustainable.p99Ms -->55 ms<!-- /perf -->) — rising to <!-- perf:gcp-snapshot/sweep.postgres.1.e1-pool32:sustainable.value -->47,871/s<!-- /perf --> at `pool=32` — and three dedicated nodes sustain <!-- perf:gcp-snapshot/sweep.postgres.3.e1-sweep:sustainable.value -->57,856.7/s<!-- /perf --> on PostgreSQL and <!-- perf:gcp-snapshot/sweep.mongo.3.e1-sweep:sustainable.value -->30,773.8/s<!-- /perf --> on MongoDB ([How far a deployment goes](#how-far-a-deployment-goes)).
- **Horizontal scaling against a 22-vCPU PostgreSQL 17 store (`c3-standard-22-lssd`, `pool=32`, Kafka on)**: one node sustains <!-- perf:gcp-snapshot/scaling.postgres.1.1-node-e1:value -->50,259.2/s<!-- /perf --> (p99 <!-- perf:gcp-snapshot/scaling.postgres.1.1-node-e1:sustainable.p99Ms -->24.7 ms<!-- /perf -->) on E1; with requests sent round-robin, as a load balancer sends them, two nodes reach <!-- perf:gcp-snapshot/scaling.postgres.2.2-node-e1-rr:value -->61,658.3/s<!-- /perf --> (<!-- perf:gcp-snapshot/scaling.postgres.2.2-node-e1-rr:speedup -->1.23×<!-- /perf -->) and three <!-- perf:gcp-snapshot/scaling.postgres.3.3-node-e1-rr:value -->81,136.2/s<!-- /perf --> (<!-- perf:gcp-snapshot/scaling.postgres.3.3-node-e1-rr:speedup -->1.61×<!-- /perf -->), and on E3 three nodes reach <!-- perf:gcp-snapshot/scaling.postgres.3.3-node-e3-rr:value -->21,443.7/s<!-- /perf --> (<!-- perf:gcp-snapshot/scaling.postgres.3.3-node-e3-rr:speedup -->1.23×<!-- /perf -->). When the load generator itself sends each client command to its partition's owner, which no component Wow publishes does, the upper bound is <!-- perf:gcp-snapshot/scaling.postgres.2.2-node-e1-pa:value -->93,913.5/s<!-- /perf --> (<!-- perf:gcp-snapshot/scaling.postgres.2.2-node-e1-pa:speedup -->1.87×<!-- /perf -->) on two nodes and <!-- perf:gcp-snapshot/scaling.postgres.3.3-node-e1-pa:value -->132,088.6/s<!-- /perf --> (<!-- perf:gcp-snapshot/scaling.postgres.3.3-node-e1-pa:speedup -->2.63×<!-- /perf -->, p99 <!-- perf:gcp-snapshot/scaling.postgres.3.3-node-e1-pa:sustainable.p99Ms -->77.8 ms<!-- /perf -->, 0 errors through `c=4,096`) on three for E1, and <!-- perf:gcp-snapshot/scaling.postgres.3.3-node-e3-pa:value -->31,585.3/s<!-- /perf --> (<!-- perf:gcp-snapshot/scaling.postgres.3.3-node-e3-pa:speedup -->1.81×<!-- /perf -->, p99 <!-- perf:gcp-snapshot/scaling.postgres.3.3-node-e3-pa:sustainable.p99Ms -->163.8 ms<!-- /perf -->) on three for E3 ([Three nodes and horizontal scaling](#three-nodes-and-a-node-lost)). Against a single 44-vCPU PostgreSQL 17 store (`c3-standard-44-lssd`, `8×375 GiB` NVMe RAID-0), 4→6→8 nodes, measured with that routing only, reach the single-PG WAL sync ceiling at <!-- perf:gcp-snapshot/scaleout.postgres.8.8-node-e1-pa:value -->225,249.7/s<!-- /perf --> `0-err peak` (<!-- perf:gcp-snapshot/scaleout.postgres.8.8-node-e1-pa:peakLe1Pct.value -->225,420.1/s<!-- /perf --> `<=1%` peak, <!-- perf:gcp-snapshot/scaleout.postgres.8.8-node-e1-pa:speedup -->4.48×<!-- /perf --> vs 1N, 8N app 36% idle) on E1 and scale through 8 nodes to <!-- perf:gcp-snapshot/scaleout.postgres.8.8-node-e3-pa:value -->66,322.2/s<!-- /perf --> `0-err peak` (<!-- perf:gcp-snapshot/scaleout.postgres.8.8-node-e3-pa:speedup -->3.79×<!-- /perf --> vs 1N, `~199k` committed event streams/s, `~265k` domain events/s) on E3 ([Single-PG scale-out ceiling](#scaleout-ceiling)).
- **Against Axon Framework 4** on dedicated PostgreSQL VMs (`--no-bus`, W A A W, default `pool=10`; Wow on its direct command path, Axon on WebFlux), Wow's peak is <!-- perf:gcp-axon/axon.gcp-axon-peak-e1.e1.peak:lo -->2.11<!-- /perf -->–<!-- perf:gcp-axon/axon.gcp-axon-peak-e1.e1.peak:hi -->2.27<!-- /perf -->× Axon's on writes (<!-- perf:gcp-axon/axon.gcp-axon-pool-32-e1.e1.peak:lo -->2.28<!-- /perf -->–<!-- perf:gcp-axon/axon.gcp-axon-pool-32-e1.e1.peak:hi -->2.53<!-- /perf -->× at `pool=32`), <!-- perf:gcp-axon/axon.gcp-axon-peak-e3.e3.peak:lo -->2.38<!-- /perf -->–<!-- perf:gcp-axon/axon.gcp-axon-peak-e3.e3.peak:hi -->2.40<!-- /perf -->× on the saga chain (<!-- perf:gcp-axon/axon.gcp-axon-pool-32-e3.e3.peak:lo -->3.13<!-- /perf -->–<!-- perf:gcp-axon/axon.gcp-axon-pool-32-e3.e3.peak:hi -->3.21<!-- /perf -->× at `pool=32`), and ≥ <!-- perf:gcp-axon/axon.gcp-axon-contention-e1-hot.e1-hot.peak:lo -->6.17<!-- /perf -->–<!-- perf:gcp-axon/axon.gcp-axon-contention-e1-hot.e1-hot.peak:hi -->6.50<!-- /perf -->× on a single hot account ([Against Axon Framework 4](#against-axon-framework-4)).

Sizing a deployment instead? See [Capacity planning](../operate/performance).
:::

## What Wow does with a command, and why that is cheap

A command goes to the node that owns its aggregate's partition. An aggregate in use is in its owner's cache, so its command is decided against memory and reads nothing from the database on its way; one the node meets for the first time is loaded once, from its snapshot and the events after it.

- **One aggregate's commands run in order in its own lane, with no lock.** Commands queued behind one commit with it, and the appends of several partitions merge into one statement, so a write takes at most one round trip to the database and one commit, and commands share both as the rate rises.
- **Off the command's path:** snapshots, sagas and sinks follow the log after the commit.
- **The answer comes when the caller asks for it** (`Wow-Wait`): `committed` for a write, `snapshot` to read your write, `queryable` when a list must show it, or a saga's next step.

**What it costs in return.** Every command keeps its request id under a unique key, so a command sent twice is handled once. That is why an event takes <!-- perf:gcp-axon/footprint.gcp-axon-peak-e1.wow:bytesPerEvent.0 -->591<!-- /perf --> bytes in Wow's PostgreSQL log (indexes included), against <!-- perf:gcp-axon/footprint.gcp-axon-peak-e1.axon:bytesPerEvent.0 -->479<!-- /perf --> in Axon's. On a `c3-standard-8` VM with a 4 GB heap (`-Xms4g -Xmx4g`), across the `gcp-axon-peak-e1` sessions a Wow node is ready <!-- perf:gcp-axon/footprint.gcp-axon-peak-e1.wow:readyMs.0 -->4,856 ms<!-- /perf -->–<!-- perf:gcp-axon/footprint.gcp-axon-peak-e1.wow:readyMs.1 -->4,866 ms<!-- /perf --> after launch (18-session median 4,866 ms in [gcp-axon](https://github.com/Ahoo-Wang/Wow/blob/main/test/benchmarks/results/reports/gcp-axon.md)), at <!-- perf:gcp-axon/footprint.gcp-axon-peak-e1.wow:rssMbAtReady.0 -->540<!-- /perf -->–<!-- perf:gcp-axon/footprint.gcp-axon-peak-e1.wow:rssMbAtReady.1 -->545<!-- /perf --> MB resident (18-session median 540.1 MB; build <!-- perf:gcp-axon/footprint.gcp-axon-peak-e1.wow:commit -->`826f205a09`<!-- /perf -->, <!-- perf:gcp-axon/footprint.gcp-axon-peak-e1.wow:cpu -->Xeon 8481C<!-- /perf -->, JDK <!-- perf:gcp-axon/footprint.gcp-axon-peak-e1.wow:jdk -->25.0.5.1+2<!-- /perf -->).

## How it was measured {#what-was-measured}

The domain is the benchmark's own: accounts, and a transfer between two of them run by a saga ([`test/benchmarks/server`](https://github.com/Ahoo-Wang/Wow/tree/main/test/benchmarks/server)).

| Scenario | What one operation is | Answered when |
| --- | --- | --- |
| E1 write | A deposit to one account | Its commit is stored |
| E3 saga chain | A transfer prepared on one account | The saga's entry on the other account is stored |

- **Dedicated VMs & clean mode:** load generator (`c3-highcpu-22`; `n2-highcpu-64` for the 4N–8N scale-out ceiling), Wow node(s) (`c3-standard-8`, 4 GB heap), store (`c3-standard-8-lssd`, 2×375 GiB Local NVMe RAID-0; `c3-standard-22-lssd` 4×NVMe RAID-0 for 1N–3N horizontal scaling; `c3-standard-44-lssd` 8×NVMe RAID-0 for the 4N–8N single-PG scale-out ceiling; PostgreSQL 17 with `synchronous_commit=on`, `full_page_writes=on`, `fsync=on`, and MongoDB 8.0.38 with `w:majority, j:true`) and 1-broker KRaft Kafka (`c3-standard-8-lssd`, `acks=all`), all in one GCP zone (~0.20–0.22 ms VPC RTT). All runs use **clean** mode: fresh primed database, settled queues before each step, and `anomalies=[]` (as distinct from long-aged steady state).
- **Peak:** the best closed-loop step with at most 1% of its commands failed (`<=1%` peak); the horizontal scaling table (`T2-Scale`) reports the stricter `0-err peak` (highest closed-loop step with zero errors) with any higher `<=1%` 429 peak noted in prose. **≥** marks a peak where the measurement itself could go no further.
- **Sustainable:** the highest rate whose p99 stays within 200 ms with no error. Plan on it rather than on the peak; to count nodes, start from the [open-loop rates](../operate/performance#sustainable-open-loop) that the [node formula](../operate/performance#formulas) takes.
- **Latencies are of the answered commands.** Past the peak a refused command returns at once, so the answered rate is what counts.
- **Each figure names its build, CPU and JDK, and nothing is computed across builds.** A comparison is made only within one batch on identical hardware, its arms alternating (W A A W against Axon), so that both arms meet the same environment.
- **Direct Reactor Netty command ingress active:** all `826f205a09` throughput figures were measured with the public port's direct Reactor Netty command path (`FastCommandHandler`, enabled by default via `wow.http.direct-ingress.enabled=true`) active. At startup, `FastCommandActivation` inspects the constructed WebFlux `HttpHandler` chain and turns direct ingress off whenever `wow.http.direct-ingress.enabled` is `false` or anything outside Wow's own chain handles commands—including `wow-cosec` (`CoSecCallerResolver`), Spring Security or any custom `WebFilter`, an active (non-`NOOP`) `ObservationRegistry`, `spring.webflux.base-path`, CORS mappings or API versioning on `routerFunctionMapping`, a `ForwardedHeaderTransformer`, an `HttpHandlerDecoratorFactory`, or a custom `HttpHandler`, `WebExceptionHandler`, `RouterFunction`, `HandlerMapping`, `HandlerAdapter`, or `HandlerResultHandler` ([Commands ahead of WebFlux](../reference/http#direct-ingress)). Check the startup `INFO` log to see which path a node took: `Direct Reactor Netty public command ingress enabled (...)` vs `Direct Reactor Netty public command ingress disabled: <reason>` (a custom `CallerResolver` requiring `ServerWebExchange` logs a `WARN` and falls back to WebFlux at runtime). For what to expect on services serving commands through WebFlux, see [When the numbers transfer](../operate/performance#transfer).
- The method in full and the structured data are in the [benchmark reports](https://github.com/Ahoo-Wang/Wow/tree/main/test/benchmarks/results/reports).

## How far a deployment goes {#how-far-a-deployment-goes}

Closed-loop sweeps from 1 up to 8,192 clients on dedicated GCP C3 VMs (1-node and 3-node clusters, 100,000 primed accounts, PostgreSQL 17 with default `pool=10` and MongoDB 8.0.38 with `rseq=1`, Kafka publishing on). The answered rate against p99, the 200 ms line drawn; a hollow point is a step where the node refused more than 1% of its commands.

<PerfFigure name="gcp-sweep" />

<!-- performance:begin gcp -->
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

Raising PostgreSQL's Hikari pool from Spring Boot's default `10` to `32` raises single-node uniform E1 to <!-- perf:gcp-snapshot/sweep.postgres.1.e1-pool32:value -->47,871/s<!-- /perf --> (+66.3% peak and sustainable over `pool=10` above) and single-node E3 to <!-- perf:gcp-snapshot/sweep.postgres.1.e3-pool32:value -->16,650.5/s<!-- /perf --> (+91.7% peak / +81.6% sustainable), while three-node E1 converges at the 8-vCPU PostgreSQL store ceiling at <!-- perf:gcp-snapshot/sweep.postgres.3.e1-pool32:value -->57,766.9/s<!-- /perf --> (matching `pool=10`'s 30 aggregate connections across 3 nodes).

MongoDB's figures above were measured with its allocator variable set (`GLIBC_TUNABLES=glibc.pthread.rseq=1`, as the deployment manifest runs it). Verified on native Linux x86_64 (`Intel Xeon Platinum 8481C`, historical `fdbd9dd709` calibration), the `mongo:8.0.38` image as shipped (`rseq=0`) dropped single-node uniform E1 peak by 45.6% (9,772.0/s vs 17,973.2/s mean) and collapsed `c=4,096` by 2.9× ([#8681](https://github.com/Ahoo-Wang/Wow/issues/8681), [MongoDB 8.0's allocator](../operate/mongodb#mongodb-8-0-s-allocator)).

## A hot aggregate {#a-hot-aggregate}

One aggregate's commands run one after another on its owner, so one hot account bounds what any single aggregate takes, whatever the cluster's size. On dedicated GCP VMs one hot account sustains <!-- perf:gcp-snapshot/sweep.postgres.1.e1-hot-sweep:value -->15,606.7/s<!-- /perf --> on PostgreSQL and <!-- perf:gcp-snapshot/sweep.mongo.1.e1-hot-sweep:value -->13,440.6/s<!-- /perf --> on MongoDB with zero errors (and answers 25,126–30,261/s past the knee under `429` admission); keys drawn from a Zipf distribution reach <!-- perf:gcp-snapshot/sweep.postgres.1.e1-zipf-sweep:value -->19,457.7/s<!-- /perf --> and <!-- perf:gcp-snapshot/sweep.mongo.1.e1-zipf-sweep:value -->19,024.4/s<!-- /perf -->. Spread load over aggregates where the model allows.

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

On dedicated VMs, adding nodes raises cluster throughput over a single node (+18.4% on MongoDB E1 and +101.0% on PostgreSQL `pool=10` E1 against an 8-vCPU store in [the table above](#how-far-a-deployment-goes)). Against a larger 22-vCPU PostgreSQL 17 store (`c3-standard-22-lssd`, 4×375 GiB Local NVMe RAID-0, `pool=32`), 1→2→3 `c3-standard-8` Wow nodes scale as follows:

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

**Which rows to read.** The `round-robin` rows are what a deployment behind a load balancer reaches. The `partition-aware` rows are an upper bound, routed by the load generator: it repeats Wow's own partition assignment and sends each client command straight to the node that owns its partition. That leaves E1 nothing to forward, so the “zero-hop routing” in the table's caption is true of E1 only. In E3 the client sends the first command of a transfer; the two its saga derives, the entry on the other account and the confirmation on the first, are still forwarded when another node owns their partition. No component Wow publishes routes this way today, and hashing by aggregate ID at an L7 balancer does not either ([Commands go to the owner](../operate/scaling#commands-go-to-the-owner)).

All 10 `1N / 2N / 3N` cells above ran on a single build (<!-- perf:gcp-snapshot/scaling.postgres.1.1-node-e1:commit -->`826f205a09`<!-- /perf -->, PR #9644 Wave 5, atop PR #9586, #9603, #9615, #9635, and #9637: single-partition `UNNEST` batch appends, lock-free `LeaderBatches` & `AggregateLanes` optimizations, streaming cluster/transport codecs, direct Reactor Netty `FastCommandHandler` ingress, UTF-8 state JSON reuse, adaptive burst mergers in `PartitionAppendQueue`, bounded-load HRW exact `64` / `32/32` / `22/21/21` lease balance, parallel empty-DB cold-start DDL serialization, and the uncapped `TopicSink` / distinct-key `KafkaTopicProducer` fast path). Single-node PG+Kafka reaches **<!-- perf:gcp-snapshot/scaling.postgres.1.1-node-e1:value -->50,259.2/s<!-- /perf -->** `0-err peak` on E1 (p99 <!-- perf:gcp-snapshot/scaling.postgres.1.1-node-e1:sustainable.p99Ms -->24.7 ms<!-- /perf -->, 0 errors through `c=4,096`; `15,000/s` open-loop at `4.11` cores / `0.274 ms/op`, `41.1 KiB/op`, `p99 35.07 ms`, PG `xact/s` `3,595/s`, `0.66 s` Kafka catch-up, and `0 stateRebuilt`) and **<!-- perf:gcp-snapshot/scaling.postgres.1.1-node-e3:value -->17,484.6/s<!-- /perf -->** `0-err peak` & sustainable on E3 (p99 <!-- perf:gcp-snapshot/scaling.postgres.1.1-node-e3:sustainable.p99Ms -->199.7 ms<!-- /perf -->; `17,403.7/s` at `c=512` with `p99 78.3 ms`). Two nodes (`32/32` leases), routed by the load generator, scale to **<!-- perf:gcp-snapshot/scaling.postgres.2.2-node-e1-pa:value -->93,913.5/s<!-- /perf -->** E1 (<!-- perf:gcp-snapshot/scaling.postgres.2.2-node-e1-pa:speedup -->1.87×<!-- /perf -->, p99 <!-- perf:gcp-snapshot/scaling.postgres.2.2-node-e1-pa:sustainable.p99Ms -->120.8 ms<!-- /perf -->) and **<!-- perf:gcp-snapshot/scaling.postgres.2.2-node-e3-pa:value -->21,446.9/s<!-- /perf -->** E3 (<!-- perf:gcp-snapshot/scaling.postgres.2.2-node-e3-pa:speedup -->1.23×<!-- /perf -->, p99 <!-- perf:gcp-snapshot/scaling.postgres.2.2-node-e3-pa:sustainable.p99Ms -->56.6 ms<!-- /perf -->) with zero errors across all 13 steps (`c=1..4,096`). Blind round-robin scales 3 nodes to **<!-- perf:gcp-snapshot/scaling.postgres.3.3-node-e1-rr:value -->81,136.2/s<!-- /perf -->** `0-err peak` on E1 (<!-- perf:gcp-snapshot/scaling.postgres.3.3-node-e1-rr:speedup -->1.61×<!-- /perf -->, p99 <!-- perf:gcp-snapshot/scaling.postgres.3.3-node-e1-rr:sustainable.p99Ms -->63.2 ms<!-- /perf -->, `0 stateRebuilt`, `0 overflow`) and **<!-- perf:gcp-snapshot/scaling.postgres.3.3-node-e3-rr:value -->21,443.7/s<!-- /perf -->** `0-err peak` on E3 (<!-- perf:gcp-snapshot/scaling.postgres.3.3-node-e3-rr:speedup -->1.23×<!-- /perf -->, p99 <!-- perf:gcp-snapshot/scaling.postgres.3.3-node-e3-rr:sustainable.p99Ms -->151.6 ms<!-- /perf -->; `23,920.4/s` `<=1%` peak at `c=2,048` with `0.06%` 429, `p99 193.5 ms`, `1.37×`). With the load generator sending each client command to its partition's owner, no E1 command is forwarded (an E3 transfer's two derived commands still are, when another node owns their partition), and 3 nodes reach the upper bound of **<!-- perf:gcp-snapshot/scaling.postgres.3.3-node-e1-pa:value -->132,088.6/s<!-- /perf -->** `0-err peak` on E1 (<!-- perf:gcp-snapshot/scaling.postgres.3.3-node-e1-pa:speedup -->2.63×<!-- /perf -->, p50 <!-- perf:gcp-snapshot/scaling.postgres.3.3-node-e1-pa:sustainable.p50Ms -->28.4 ms<!-- /perf -->, p99 <!-- perf:gcp-snapshot/scaling.postgres.3.3-node-e1-pa:sustainable.p99Ms -->77.8 ms<!-- /perf --> at `--http-clients=32`; `131,169.8/s` / `2.61×` at `--http-clients=24` with `p99 86.5 ms`; `0 stateRebuilt`, `0 overflow`) and **<!-- perf:gcp-snapshot/scaling.postgres.3.3-node-e3-pa:value -->31,585.3/s<!-- /perf -->** `0-err peak` on E3 (<!-- perf:gcp-snapshot/scaling.postgres.3.3-node-e3-pa:speedup -->1.81×<!-- /perf -->, sustainable at full peak with p99 <!-- perf:gcp-snapshot/scaling.postgres.3.3-node-e3-pa:sustainable.p99Ms -->163.8 ms<!-- /perf -->, zero errors across all 13 steps through `c=4,096`). In open loop, 3-node partition-aware E1 sustains **25,000/s** with zero errors (`1,125,000` ok / `0` failed, `p50 2.70 ms`, `p99 49.15 ms`, `0.358 ms/op`, `41.0 KiB/op`, `3.03 / 2.92 / 2.99` cores), and runs within `<=1%` admission at **50,000/s** (`49,889.6/s` achieved, `0.22%` / `4,969` `HTTP 429 wow.command.busy` bursts across 2 of 45 seconds, `0` 5xx, `0` generator-overload, `p50 5.28 ms`, `p99 172.03 ms`, `0.230 ms/op`, `38.0 KiB/op`, 47.8% app CPU) and **70,000/s** (`69,619.0/s` achieved, `0.54%` / `17,146` `HTTP 429 wow.command.busy` bursts across 2–3 of 45 seconds, `0` 5xx, `0` generator-overload, `p50 9.60 ms`, `p99 168.96 ms`, `0.190 ms/op`, `37.0 KiB/op`, 55.2% app CPU, `0.49 s` Kafka catch-up) with `0 stateRebuilt` and `0 overflow`.

### Single-PostgreSQL scale-out ceiling (4N / 6N / 8N) {#scaleout-ceiling}

To measure where horizontal scaling against **one unsharded PostgreSQL 17 primary** hits a physical ceiling, we paired 4, 6, and 8 identical `c3-standard-8` Wow nodes (`pool=32`, every client command sent to its partition's owner by the load generator, same commit <!-- perf:gcp-snapshot/scaleout.postgres.8.8-node-e1-pa:commit -->`826f205a09`<!-- /perf -->) against a 44-vCPU `c3-standard-44-lssd` PostgreSQL 17 VM (176 GiB RAM, 8×375 GiB Local NVMe RAID-0, `synchronous_commit=on`, `full_page_writes=on`, `fsync=on`) and an `n2-highcpu-64` load generator. Because the store VM doubles from 22 to 44 vCPU, this table is kept strictly separate from the `1N / 2N / 3N` `T2-Scale` table above. No round-robin run was made at 4 to 8 nodes: these rows show where the database stops, not what the same nodes carry behind a load balancer.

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

- **Single-PG WAL serialization wall at `~225k/s` E1 (8N app 36% idle):** E1 scales from <!-- perf:gcp-snapshot/scaleout.postgres.4.4-node-e1-pa:value -->165,143.8/s<!-- /perf --> (4N, <!-- perf:gcp-snapshot/scaleout.postgres.4.4-node-e1-pa:speedup -->3.29×<!-- /perf -->) to <!-- perf:gcp-snapshot/scaleout.postgres.6.6-node-e1-pa:value -->223,389.3/s<!-- /perf --> (6N, <!-- perf:gcp-snapshot/scaleout.postgres.6.6-node-e1-pa:speedup -->4.44×<!-- /perf -->) and plateaus at <!-- perf:gcp-snapshot/scaleout.postgres.8.8-node-e1-pa:value -->225,249.7/s<!-- /perf --> `0-err peak` (8N, <!-- perf:gcp-snapshot/scaleout.postgres.8.8-node-e1-pa:speedup -->4.48×<!-- /perf -->, p99 <!-- perf:gcp-snapshot/scaleout.postgres.8.8-node-e1-pa:sustainable.p99Ms -->72.7 ms<!-- /perf -->; `<=1%` peak <!-- perf:gcp-snapshot/scaleout.postgres.8.8-node-e1-pa:peakLe1Pct.value -->225,420.1/s<!-- /perf --> at `c=16,384` with `0.52%` 429). At 8N peak, no VM is CPU-pegged (`63.4%` app CPU — **~36% idle**, `67.2–67.7%` PG CPU, `71.5–71.6%` loadgen, `15.3–26.5%` Kafka); instead, `pg_stat_wal` shows `17.34 GB` WAL, `635,622` syncs, and `wal_write_time + wal_sync_time = 173.3 s` across the ~240 s sweep (`appendP90` rising from `7–13 ms` at 4N to `20–28 ms` at 8N). Wow's app tier has outrun a single 44-vCPU PostgreSQL 17 primary's WAL stream.
- **E3 2-aggregate Saga scales through 8N to <!-- perf:gcp-snapshot/scaleout.postgres.8.8-node-e3-pa:value -->66,322.2/s<!-- /perf --> (`~199k` committed event streams/s, `~265k` domain events/s, 0 errors):** because each E3 transfer appends 3 committed event streams (log rows; 4 domain events) across 2 aggregates, E3 climbs from <!-- perf:gcp-snapshot/scaleout.postgres.4.4-node-e3-pa:value -->39,121.2/s<!-- /perf --> (4N) → <!-- perf:gcp-snapshot/scaleout.postgres.6.6-node-e3-pa:value -->55,230.5/s<!-- /perf --> (6N) → <!-- perf:gcp-snapshot/scaleout.postgres.8.8-node-e3-pa:value -->66,322.2/s<!-- /perf --> `0-err peak` at `c=16,384` (<!-- perf:gcp-snapshot/scaleout.postgres.8.8-node-e3-pa:speedup -->3.79×<!-- /perf --> vs 1N; `64,255.1/s` at `c=8,192`, `3.67×`; <!-- perf:gcp-snapshot/scaleout.postgres.8.8-node-e3-pa:sustainable.value -->59,517.7/s<!-- /perf --> sustainable at `c=4,096` with p99 <!-- perf:gcp-snapshot/scaleout.postgres.8.8-node-e3-pa:sustainable.p99Ms -->143.4 ms<!-- /perf -->), hitting the exact same `~200–225k` single-PG committed-stream envelope. All 8 scale-out runs (6 sweeps + 2 open-loop) kept exact `wow_lease` splits (`16×4`, `11/10/11/11/10/11`, `8×8`), `0` DDL cold-start races, `0` Hikari pool waits, and `0 stateRebuilt`/`overflow` on every E1 and 6N/8N E3 run.
- **8N sustained open-loop at <!-- perf:gcp-snapshot/scaleout.postgres.8.8-node-e1-open-100k:targetRate -->100,000/s<!-- /perf --> and <!-- perf:gcp-snapshot/scaleout.postgres.8.8-node-e1-open-150k:targetRate -->150,000/s<!-- /perf -->:** 8N achieves <!-- perf:gcp-snapshot/scaleout.postgres.8.8-node-e1-open-100k:value -->98,841.4/s<!-- /perf --> (median-sec p99 <!-- perf:gcp-snapshot/scaleout.postgres.8.8-node-e1-open-100k:medianSecP99Ms -->30.2 ms<!-- /perf -->, 39/45 s `≤ 100 ms`, `37.6%` app CPU, `1.0 s` Kafka catch-up) and <!-- perf:gcp-snapshot/scaleout.postgres.8.8-node-e1-open-150k:value -->147,981.2/s<!-- /perf --> (overall p99 <!-- perf:gcp-snapshot/scaleout.postgres.8.8-node-e1-open-150k:p99Ms -->184.3 ms<!-- /perf -->, median-sec p99 <!-- perf:gcp-snapshot/scaleout.postgres.8.8-node-e1-open-150k:medianSecP99Ms -->60.9 ms<!-- /perf -->, 38/45 s `≤ 100 ms`, `46.1%` app CPU, `37.4 KiB/op`, `0` FGC, `1.1 s` Kafka catch-up) with `0` 5xx and `0 stateRebuilt`/`overflow`; both runs saw 2 brief 1-second `429` bursts (`1.16%` / `1.35%`) caused by loadgen G1 GC pauses (`maxSendLagMs` <!-- perf:gcp-snapshot/scaleout.postgres.8.8-node-e1-open-100k:maxSendLagMs -->73.6 ms<!-- /perf --> / <!-- perf:gcp-snapshot/scaleout.postgres.8.8-node-e1-open-150k:maxSendLagMs -->101.7 ms<!-- /perf -->).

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
- **A planned `SIGTERM` handover** on the measured build (<!-- perf:gcp-recovery/handover.postgres.head:commit -->`fdbd9dd709`<!-- /perf -->) recorded zero timed-out saga waits on both PostgreSQL and MongoDB across all rounds.

The [recovery report](https://github.com/Ahoo-Wang/Wow/blob/main/test/benchmarks/results/reports/gcp-recovery.md) has the method and every round.

**Losing all 64 leases at once.** MongoDB on `store-1` is paused for 20.1 s under live mixed traffic so all three nodes lose all 64 leases, then unpaused:

<!-- performance:begin recovery-leases -->
<!-- Generated by .github/scripts/docs-recovery.mjs from the recovery report's headline.json; regenerate with `pnpm docs:reference`. Do not edit. -->

Xeon 8481C, JDK 25.0.5.1+2, dedicated GCP VMs, MongoDB, 3 nodes that lose all 64 of their leases; 3 rounds. Each time runs from store unpause to lease re-acquisition.

| Build | First back | Last back | Back at each round's end |
| --- | ---: | ---: | ---: |
| build `fdbd9dd709` | 1.2–1.4 s | 1.2–1.4 s | 64, 64, 64 of 64 |

*All 64 leases were re-acquired in a single reconcile tick in every round (so First back equals Last back).*
<!-- performance:end -->

**A planned hand-over.** Node 2 is stopped gracefully (`SIGTERM`) and restarted while E3 sagas run at 50/s across 3 dedicated VMs:

<!-- performance:begin recovery-handover -->
<!-- Generated by .github/scripts/docs-recovery.mjs from the recovery report's headline.json; regenerate with `pnpm docs:reference`. Do not edit. -->

Xeon 8481C, JDK 25.0.5.1+2, dedicated GCP VMs, 3 nodes over VPC, 2,250 commands a round; a failed one is a saga's timed-out wait.

| Build | Store | Failed waits per round | p99, lowest to highest round |
| --- | --- | ---: | ---: |
| build `fdbd9dd709` | PostgreSQL | 0, 0 | 81–164 ms |
| build `fdbd9dd709` | MongoDB | 0, 0 | 85–180 ms |
<!-- performance:end -->

**Catching up on a large backlog.** A node catching up on a large backlog, such as an imported history or a long stop, reads a bounded number of partitions at a time, so that live commands keep the store. The bound is `wow.subscription.max-catch-ups`, two permits by default: a partition more than a page behind its head waits for a permit before it reads; one a page or less behind reads at once. A partition holds its permit until its store-bound subscriptions (snapshots, built-in subscriptions, projections, reactors and sagas) reach the head, pause, or make no progress for 30 seconds; external sink subscriptions (such as the transport, ClickHouse or Elasticsearch sinks) release the permit once store-bound subscriptions reach the head and continue catching up on their own, so a slow sink does not starve other partitions' store-bound subscriptions. When a partition runs external sinks alone — or an application handler is slow against an external downstream — raise `wow.subscription.max-catch-ups` within what the store can absorb and watch `wow.subscription.backlog` by subscription ([Scaling and Limits](../operate/scaling#subscriptions)).

## Against Axon Framework 4 {#against-axon-framework-4}

**What "fair" means here:**

- **The same dedicated-VM hardware on both sides (`T4`):** `c3-highcpu-22` load generator, `c3-standard-8` app (`-Xms4g -Xmx4g -XX:+UseG1GC`), `c3-standard-8-lssd` PostgreSQL 17 (`synchronous_commit=on`, `full_page_writes=on`, `fsync=on`), JDK `25.0.5.1+2`, and the same connection pool (Spring Boot's 10), with dedicated `pool=32` runs apart.
- **Axon 4.13.2 as its reference guide configures production without Axon Server:** a JDBC event store and token store, a tracking processor of 16 segments, a strong-reference cache, and a snapshot every 100 events.
- **Wow with publishing off (`--wow.transport=none`),** since Axon publishes nothing; the same 10 s timeout and symmetric `--http-clients=24` on both. Both this comparison and the entire [gcp-snapshot](https://github.com/Ahoo-Wang/Wow/blob/main/test/benchmarks/results/reports/gcp-snapshot.md) report ran on the exact same Wave 5 build (<!-- perf:gcp-axon/axon.gcp-axon-peak-e1.e1.peak:commit -->`826f205a09`<!-- /perf -->): with Kafka publishing on against the same 8-vCPU `c3-standard-8-lssd` PostgreSQL store, single-node Wow reaches <!-- perf:gcp-snapshot/sweep.postgres.1.e1-sweep:value -->28,784.5/s<!-- /perf --> E1 (`pool=10`), <!-- perf:gcp-snapshot/sweep.postgres.1.e1-pool32:value -->47,871/s<!-- /perf --> E1 (`pool=32`), <!-- perf:gcp-snapshot/sweep.postgres.1.e3-sweep:value -->8,685.9/s<!-- /perf --> E3 (`pool=10`), and <!-- perf:gcp-snapshot/sweep.postgres.1.e3-pool32:value -->16,650.5/s<!-- /perf --> E3 (`pool=32`), rising to <!-- perf:gcp-snapshot/scaling.postgres.1.1-node-e1:value -->50,259.2/s<!-- /perf --> E1 and <!-- perf:gcp-snapshot/scaling.postgres.1.1-node-e3:value -->17,484.6/s<!-- /perf --> E3 on the 22-vCPU `c3-standard-22-lssd` store ([Three nodes and horizontal scaling](#three-nodes-and-a-node-lost)).
- **Two differences stay, the HTTP path and the versions.** Only Wow bypassed WebFlux. In all 19 of its launches it answered commands on its direct Reactor Netty path, as it does by default when nothing else handles commands on the public port ([Commands ahead of WebFlux](../reference/http#direct-ingress)); Axon's routes ran on WebFlux. And Axon Framework 4 runs on Spring Boot 3, so its server is on 3.5.16 and Wow's on 4.2.0, each with its own Spring, Reactor and Netty versions. What either difference alone is worth was not measured, so the ratios do not carry over to a Wow service that serves its commands through WebFlux, behind `wow-cosec` or Spring Security for example.
- **Noise:** the arms alternate in one batch, W A A W, and a difference within an arm's own A/A spread is called level.
- **Correctness:** `inspect.sql` verifies balance and event conservation after every open-loop session (8 of 8 passed).

On dedicated GCP VMs, each range is Wow's rate divided by Axon's inside the band of the arms' own spread; a hollow range is not a Wow win (level, undetermined, or Axon higher):

<PerfFigure name="gcp-axon" />

**Open-loop trade-offs (`pool=10`, [gcp-axon](https://github.com/Ahoo-Wang/Wow/blob/main/test/benchmarks/results/reports/gcp-axon.md)):** at Axon's low `same-rate` (`6,700/s` E1, `1,800/s` E3), Axon's direct-commit path achieves lower p50 latency (0.64–0.67 ms vs 1.77–1.85 ms E1; 1.81–1.82 ms vs 3.62–3.65 ms E3), while Wow matches Axon's E1 app CPU (`0.377–0.399` vs `0.377–0.419 ms/op`) and allocates **54% less per command** (39.4–39.5 vs 85.6–86.3 KB/op E1; 128.0–129.0 vs 278.9–282.0 KB/op E3). At each framework's `own-share` (~50% of its own peak), Wow sustains **2.19–2.42×** the rate (14.35–15.05k/s E1, 4.35k/s E3, 0 failed across all 16 open-loop runs) with **40% less app CPU/op**, **30–48% less PostgreSQL CPU/op**, and **58% less allocation/op**. On `E3 Zipf`, Wow leads on peak (≥ <!-- perf:gcp-axon/axon.gcp-axon-contention-e3-zipf.e3-zipf.peak:lo -->1.05<!-- /perf -->–<!-- perf:gcp-axon/axon.gcp-axon-contention-e3-zipf.e3-zipf.peak:hi -->1.08<!-- /perf -->×) and is level with Axon within the A/A band on sustainable rate (<!-- perf:gcp-axon/axon.gcp-axon-contention-e3-zipf.e3-zipf.sustainable:lo -->0.88<!-- /perf -->–<!-- perf:gcp-axon/axon.gcp-axon-contention-e3-zipf.e3-zipf.sustainable:hi -->0.98<!-- /perf -->×).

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
| Forwarding between nodes: with N nodes behind a load balancer, (N − 1) / N of the commands take one more hop to their partition's owner | Plan with the [measured yield of each added node](../operate/performance#round-robin-yield); hashing by aggregate ID at the balancer does not remove the hop |
| A hot aggregate ([above](#a-hot-aggregate)) | Model so that the load spreads over aggregates |
| Light-load latency is the disk's sync | Local NVMe SSD or provisioned-IOPS block storage ([Hyperdisk calibration](../operate/performance#storage-calibration)) |
| One aggregate type's log on one database | Planned for 10.x |
| More bytes per event than Axon | The price of handling a command sent twice once |
| Admission does not see subscription queues | Plan on the sustainable rate, not the peak |

All measurements on this page ran in single-zone VPC (`us-central1-a` / `us-central1-c`, ~0.22 ms RTT), including the decoupled single-zone HA replication axes ([above](#ha)); cross-zone multi-AZ latency taxes (`us-central1-{a,b,c}`) were not measured.
