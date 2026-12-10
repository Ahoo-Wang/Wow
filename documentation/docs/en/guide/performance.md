---
title: Performance
description: What one Wow node does with a command, how fast on stated hardware, how it compares with Axon Framework 4 under one set of rules, and where it stops; every figure generated from a committed benchmark report.
outline: deep
---

# Performance

What one Wow node does with a command, how fast it does it on stated hardware, how it compares with Axon Framework 4 under one set of rules, and where it stops. Every number on this page is written from a committed benchmark report when the documentation is built, and each names the build, the CPU and the JDK it was measured on. Every figure is one workstation's (an Apple M5 Max), the stores and the load generator on the same host.

::: tip In one screen
- **On an 18-core workstation**, one node sustains writes at <!-- perf:m5max-snapshot/sweep.postgres.1.e1-sweep:sustainable.value -->40,240.4/s<!-- /perf --> on PostgreSQL within a p99 of <!-- perf:m5max-snapshot/sweep.postgres.1.e1-sweep:sustainable.p99Ms -->44 ms<!-- /perf -->, at <!-- perf:m5max-snapshot/sweep.postgres.1.e1-sweep:sustainable.clients -->1,024<!-- /perf --> clients ([How far one node goes](#how-far-one-node-goes-on-a-workstation)).
- **Against Axon Framework 4** on one PostgreSQL, under the same rules, on the workstation, Wow's peak is <!-- perf:m5max-axon/axon.m5max-axon-peak-e1.e1.peak:lo -->6.4<!-- /perf -->–<!-- perf:m5max-axon/axon.m5max-axon-peak-e1.e1.peak:hi -->6.5<!-- /perf --> times Axon's on writes and <!-- perf:m5max-axon/axon.m5max-axon-peak-e3.e3.peak:lo -->5.4<!-- /perf -->–<!-- perf:m5max-axon/axon.m5max-axon-peak-e3.e3.peak:hi -->6.1<!-- /perf --> times on the saga chain ([Against Axon Framework 4](#against-axon-framework-4)).

Sizing a deployment instead? See [Capacity planning](../operate/performance).
:::

## What Wow does with a command, and why that is cheap

A command goes to the node that owns its aggregate's partition. An aggregate in use is in its owner's cache, so its command is decided against memory and reads nothing from the database on its way; one the node meets for the first time is loaded once, from its snapshot and the events after it.

- **One aggregate's commands run in order in its own lane, with no lock.** Commands queued behind one commit with it, and the appends of several partitions merge into one statement, so a write takes at most one round trip to the database and one commit, and commands share both as the rate rises.
- **Off the command's path:** snapshots, sagas and sinks follow the log after the commit.
- **The answer comes when the caller asks for it** (`Wow-Wait`): `committed` for a write, `snapshot` to read your write, `queryable` when a list must show it, or a saga's next step.

**What it costs in return.** Every command keeps its request id under a unique key, so a command sent twice is handled once. That is why an event takes <!-- perf:m5max-axon/footprint.m5max-axon-peak-e1.wow:bytesPerEvent.0 -->571<!-- /perf --> bytes in Wow's PostgreSQL log, against <!-- perf:m5max-axon/footprint.m5max-axon-peak-e1.axon:bytesPerEvent.0 -->461<!-- /perf --> in Axon's, indexes included. A node on the workstation is ready <!-- perf:m5max-axon/footprint.m5max-axon-peak-e1.wow:readyMs.0 -->1,987 ms<!-- /perf --> after launch, at <!-- perf:m5max-axon/footprint.m5max-axon-peak-e1.wow:rssMbAtReady.0 -->504<!-- /perf --> MB resident (servers' build <!-- perf:m5max-axon/footprint.m5max-axon-peak-e1.wow:commit -->`1e79800e1f`<!-- /perf -->, harness <!-- perf:m5max-axon/footprint.m5max-axon-peak-e1.wow:harness -->`dff7918e2e`<!-- /perf -->, <!-- perf:m5max-axon/footprint.m5max-axon-peak-e1.wow:cpu -->Apple M5 Max<!-- /perf -->, JDK <!-- perf:m5max-axon/footprint.m5max-axon-peak-e1.wow:jdk -->25.0.5+8<!-- /perf -->).

## How it was measured {#what-was-measured}

The domain is the benchmark's own: accounts, and a transfer between two of them run by a saga ([`test/benchmarks/server`](https://github.com/Ahoo-Wang/Wow/tree/main/test/benchmarks/server)).

| Scenario | What one operation is | Answered when |
| --- | --- | --- |
| E1 write | A deposit to one account | Its commit is stored |
| E3 saga chain | A transfer prepared on one account | The saga's entry on the other account is stored |

- **Peak:** the best closed-loop step with at most 1% of its commands failed. **≥** marks a peak where the measurement itself could go no further.
- **Sustainable:** the highest rate whose p99 stays within 200 ms with no error. This is the figure to plan on.
- **Latencies are of the answered commands.** Past the peak a refused command returns at once, so the answered rate is what counts.
- **Each figure names its build, CPU and JDK, and nothing is computed across builds.** A comparison is made only within one batch on one machine, its arms alternating (W A A W against Axon), so that both arms meet the same machine at the same time. Two figures from two runs are never set side by side as a difference.
- The method in full and the raw data are in the [benchmark reports](https://github.com/Ahoo-Wang/Wow/tree/main/test/benchmarks/results/reports).

## How far one node goes on a workstation

Closed-loop sweeps from 1 to 4,096 clients on an Apple M5 Max (18 cores, 64 GB), with the database, Kafka and the load generator on the same machine, 100,000 accounts. The answered rate against p99, the 200 ms line drawn; a hollow point is a step where the node refused more than 1% of its commands.

<PerfFigure name="m5max-sweep" />

<!-- performance:begin m5max -->
<!-- Generated by .github/scripts/docs-performance.mjs from the reports' headline.json; regenerate with `pnpm docs:reference`. Do not edit. -->

Each figure is from the build, the JDK and the machine its row names. The scenarios are those of [What was measured](#what-was-measured).

**Apple M5 Max, 18 cores, 64 GB, one host**: [m5max-snapshot](https://github.com/Ahoo-Wang/Wow/blob/main/test/benchmarks/results/reports/m5max-snapshot.md), build `1e79800e1f`.

| Store | Nodes | Scenario | Keys | Peak | Sustainable | CPU, JDK, build |
| --- | ---: | --- | --- | --- | --- | --- |
| MongoDB | one | E1 | one hot account | 10,332.7/s, at 256 clients | 10,332.7/s, at 256 clients, p99 59.1 ms | Apple M5 Max, JDK 25.0.5+8, `1e79800e1f` |
| MongoDB | one | E1 | uniform | ≥ 28,764.4/s, at 4,096 clients | 27,726.5/s, at 1,024 clients, p99 91.1 ms | Apple M5 Max, JDK 25.0.5+8, `1e79800e1f` |
| MongoDB | one | E1 | Zipf | 15,722.9/s, at 1,024 clients | 14,539/s, at 256 clients, p99 40.4 ms | Apple M5 Max, JDK 25.0.5+8, `1e79800e1f` |
| MongoDB | one | E3 | uniform | 9,143.4/s, at 1,024 clients | 6,496.1/s, at 256 clients, p99 78.3 ms | Apple M5 Max, JDK 25.0.5+8, `1e79800e1f` |
| PostgreSQL | one | E1 | one hot account | 11,124.2/s, at 256 clients | 11,124.2/s, at 256 clients, p99 69.1 ms | Apple M5 Max, JDK 25.0.5+8, `1e79800e1f` |
| PostgreSQL | one | E1 | uniform | 40,240.4/s, at 1,024 clients | 40,240.4/s, at 1,024 clients, p99 44 ms | Apple M5 Max, JDK 25.0.5+8, `1e79800e1f` |
| PostgreSQL | one | E1 | Zipf | 18,145/s, at 1,024 clients | 18,069/s, at 256 clients, p99 31.7 ms | Apple M5 Max, JDK 25.0.5+8, `1e79800e1f` |
| PostgreSQL | one | E3 | uniform | 9,023.6/s, at 1,024 clients | 8,946.7/s, at 256 clients, p99 53.2 ms | Apple M5 Max, JDK 25.0.5+8, `1e79800e1f` |

Three nodes on this one host: the nodes, the stores and the load generator divide the same cores, so these rows show what a cluster costs (forwarding between the nodes), not what it gains. Scaling across separate machines has not been measured.

| Store | Nodes | Scenario | Keys | Peak | Sustainable | CPU, JDK, build |
| --- | ---: | --- | --- | --- | --- | --- |
| MongoDB | 3 | E1 | uniform | 18,831.4/s, at 1,024 clients | 18,831.4/s, at 1,024 clients, p99 127 ms | Apple M5 Max, JDK 25.0.5+8, `1e79800e1f` |
| MongoDB | 3 | E3 | uniform | 6,186.8/s, at 1,024 clients | 5,518.5/s, at 256 clients, p99 89.1 ms | Apple M5 Max, JDK 25.0.5+8, `1e79800e1f` |
| PostgreSQL | 3 | E1 | uniform | 23,721.9/s, at 1,024 clients | 23,721.9/s, at 1,024 clients, p99 95.7 ms | Apple M5 Max, JDK 25.0.5+8, `1e79800e1f` |
| PostgreSQL | 3 | E3 | uniform | 8,003.1/s, at 1,024 clients | 6,971.3/s, at 256 clients, p99 60.4 ms | Apple M5 Max, JDK 25.0.5+8, `1e79800e1f` |
<!-- performance:end -->

MongoDB's figures above were measured with its allocator variable set (`GLIBC_TUNABLES=glibc.pthread.rseq=1`, as the deployment manifest runs it). On the `mongo:8.0.38` image as shipped, the same build's uniform E1 ran about 11,400/s at 1,024 clients ([#8681](https://github.com/Ahoo-Wang/Wow/issues/8681), [MongoDB 8.0's allocator](../operate/mongodb.md#mongodb-8-0-s-allocator)).

## A hot aggregate

One aggregate's commands run one after another on its owner, so one hot account bounds what any single aggregate takes, whatever the cluster's size. On the workstation one hot account peaks at <!-- perf:m5max-snapshot/sweep.postgres.1.e1-hot-sweep:value -->11,124.2/s<!-- /perf --> on PostgreSQL and <!-- perf:m5max-snapshot/sweep.mongo.1.e1-hot-sweep:value -->10,332.7/s<!-- /perf --> on MongoDB; keys drawn from a Zipf distribution peak at <!-- perf:m5max-snapshot/sweep.postgres.1.e1-zipf-sweep:value -->18,145/s<!-- /perf --> and <!-- perf:m5max-snapshot/sweep.mongo.1.e1-zipf-sweep:value -->15,722.9/s<!-- /perf -->. Spread load over aggregates where the model allows.

## Past the peak

A node refuses what it cannot take, with `429 wow.command.busy` and `Retry-After`. It does not queue without end: past the peak it goes on answering while it refuses the rest at once, and the hollow points of the figure above show the rate it still answered at each such step.

The limit that remains: a saga's command waits on a subscription, and admission does not see a subscription's queue. When a downstream subscription lags, overload can still show as a `504` after 10 s rather than a `429`.

## At light load

E3 saga steps at fixed rates far below the peak, one rate after another:

<!-- performance:begin capacity-light -->
<!-- Generated by .github/scripts/docs-capacity.mjs from the sizing report's headline.json; regenerate with `pnpm docs:reference`. Do not edit. -->

Apple M5 Max, 18 cores, 64 GB, JDK 25.0.5+8, build `ae85af0c93`; one workstation: the node, the stores and the load generator share its cores, with no CPU pinning.
E3 saga steps in open loop at fixed light rates, 60 s each.

| Store | Rate | p50 | p99 |
| --- | ---: | ---: | ---: |
| PostgreSQL | 50/s | 8.89 ms | 16.06 ms |
| PostgreSQL | 100/s | 5.76 ms | 11.58 ms |
| PostgreSQL | 200/s | 3.5 ms | 17.66 ms |
| PostgreSQL | 300/s | 2.42 ms | 16.06 ms |
| PostgreSQL | 400/s | 2.14 ms | 101.89 ms |
| PostgreSQL | 500/s | 1.95 ms | 34.81 ms |
| MongoDB | 50/s | 10.24 ms | 18.05 ms |
| MongoDB | 100/s | 6.21 ms | 11.78 ms |
| MongoDB | 200/s | 4.99 ms | 95.23 ms |
| MongoDB | 300/s | 4.29 ms | 19.84 ms |
| MongoDB | 400/s | 4.83 ms | 18.69 ms |
| MongoDB | 500/s | 5.34 ms | 20.22 ms |
<!-- performance:end -->

## A cold cache

A million accounts with uniform keys, so the caches miss and a command reads its aggregate from the store:

<!-- performance:begin capacity-cold -->
<!-- Generated by .github/scripts/docs-capacity.mjs from the sizing report's headline.json; regenerate with `pnpm docs:reference`. Do not edit. -->

Apple M5 Max, 18 cores, 64 GB, JDK 25.0.5+8, build `ae85af0c93`; one workstation: the node, the stores and the load generator share its cores, with no CPU pinning.
1,000,000 accounts with uniform keys, so the caches miss; open loop at fixed rates.

| Store | Operation | Rate | p50 | p99 | CPU per command |
| --- | --- | ---: | ---: | ---: | ---: |
| PostgreSQL | E1 write | 200/s | 3.68 ms | 6.97 ms | 4.381 ms |
| PostgreSQL | E4 point read | 500/s | 0.92 ms | 1.55 ms | 0.888 ms |
| MongoDB | E1 write | 200/s | 3.73 ms | 7.78 ms | 4.667 ms |
| MongoDB | E4 point read | 500/s | 1.05 ms | 1.89 ms | 1.228 ms |
<!-- performance:end -->

## Three nodes, and a node lost

Three nodes on the workstation are the three-node rows of [the table above](#how-far-one-node-goes-on-a-workstation): the nodes, the stores and the load generator share its cores. How a cluster takes back a lost node's partitions, and a planned hand-over, were measured on the same machine ([below](#recovery)).

At fixed light rates, steady and with one of the three nodes stopped while the load runs and restarted 20 s later:

<!-- performance:begin capacity-cluster -->
<!-- Generated by .github/scripts/docs-capacity.mjs from the sizing report's headline.json; regenerate with `pnpm docs:reference`. Do not edit. -->

Apple M5 Max, 18 cores, 64 GB, JDK 25.0.5+8, build `87533e27d1`; one workstation: the node, the stores and the load generator share its cores, with no CPU pinning.
Three nodes on this one host, requests round-robin, 90 s measured a run; in the hand-over run node 2 is stopped (SIGTERM) 25 s into the measured phase, its partitions taken over by the other two, and restarted 20 s later. A row with two readings gives their range. The three nodes, the stores and the load generator share the cores: the figures say what a hand-over costs here, not what a cluster on separate machines gains.

| Store | Scenario | Rate | Run | Readings | p50 | p99 | Worst second's p99 | Seconds below half the rate | Failed |
| --- | --- | ---: | --- | ---: | ---: | ---: | ---: | ---: | ---: |
| PostgreSQL | E1 write | 150/s | steady | 2 | 4.42–4.45 ms | 7.42–7.52 ms | 40.7–40.96 ms | 0 | 0 |
| PostgreSQL | E1 write | 150/s | node 2 stopped and restarted | 2 | 5.05–5.09 ms | 9.28–9.34 ms | 147.46–148.48 ms | 0 | 0 |
| PostgreSQL | E3 saga step | 50/s | steady | 2 | 11.65–11.9 ms | 20.35–20.61 ms | 53.63–56.36 ms | 0 | 0 |
| PostgreSQL | E3 saga step | 50/s | node 2 stopped and restarted | 2 | 11.97–12.1 ms | 21.25–21.5 ms | 819.06–909.16 ms | 0 | 0 |
| MongoDB | E1 write | 150/s | steady | 2 | 5.6–5.66 ms | 11.33–12.48 ms | 29.95–44.03 ms | 0 | 0 |
| MongoDB | E1 write | 150/s | node 2 stopped and restarted | 2 | 4.86–5.73 ms | 12.35–12.73 ms | 93.69–144.38 ms | 0 | 0 |
| MongoDB | E3 saga step | 50/s | steady | 2 | 11.84–14.14 ms | 20.48–24.83 ms | 44.53–44.96 ms | 0 | 0 |
| MongoDB | E3 saga step | 50/s | node 2 stopped and restarted | 2 | 12.03–14.21 ms | 24.7–28.03 ms | 719.09–781.98 ms | 0 | 0 |
<!-- performance:end -->

- **Not measured: scaling across separate machines.** These nodes share one machine with the database, so they show what a cluster costs, not what it gains. [Capacity planning](../operate/performance) gives the bound, and the run to make on your own machines.

### How a cluster recovers {#recovery}

- **A node that loses every lease** has all its partitions back within <!-- perf:m5max-recovery/lost-leases.fix:lastBackSeconds.1 -->3.5<!-- /perf --> s of the loss; before the fix, not all were back when the round ended.
- **A planned hand-over on MongoDB** times out fewer saga waits, at a lower p99, than before the fix. A timed-out wait remains in each round and is being worked on; PostgreSQL had none.

Each table's builds ran in one batch on one machine, alternating; the [recovery report](https://github.com/Ahoo-Wang/Wow/blob/main/test/benchmarks/results/reports/m5max-recovery.md) has the method and every run.

**A node that loses all its leases at once** ([#6379](https://github.com/Ahoo-Wang/Wow/issues/6379)). MongoDB is paused and then served slowly, and the node loses every lease. Before the fix, it stopped the lost partitions one after another, each stop waiting on the slow store, and took them back only after the last.

<!-- performance:begin recovery-leases -->
<!-- Generated by .github/scripts/docs-recovery.mjs from the recovery report's headline.json; regenerate with `pnpm docs:reference`. Do not edit. -->

Apple M5 Max, 18 cores, 64 GB, JDK 25.0.5+8, MongoDB, one node that loses all 64 of its leases; 3 rounds a side, alternating in one batch. Each time runs from a partition's loss to its acquisition.

| Build | First back | Last back | Back at each round's end |
| --- | ---: | ---: | ---: |
| fix `93f53932fa` | 2.4–2.7 s | 2.4–3.5 s | 64, 64, 64 of 64 |
| before the fix `7f46c8dfb4` | 47.2–47.8 s | not all back | 16, 28, 16 of 64 |
<!-- performance:end -->

**A planned hand-over** ([#6407](https://github.com/Ahoo-Wang/Wow/issues/6407)). A node is stopped gracefully and restarted while sagas run. Before the fix, the moved partitions queued two at a time for the node's catch-up permits; now a partition a page or less behind its head reads at once.

<!-- performance:begin recovery-handover -->
<!-- Generated by .github/scripts/docs-recovery.mjs from the recovery report's headline.json; regenerate with `pnpm docs:reference`. Do not edit. -->

Apple M5 Max, 18 cores, 64 GB, JDK 25.0.5+8, 3 nodes, 5,250 commands a round; a failed one is a saga's timed-out wait. Each batch alternated its two MongoDB builds, then ran one PostgreSQL round.

**Batch 1:**

| Build | Store | Failed waits per round | p99, lowest to highest round |
| --- | --- | ---: | ---: |
| before the fix `e3a4e937aa` | MongoDB | 15, 2, 2 | 2,851–5,636 ms |
| first fix `55937a4b2c` | MongoDB | 1, 1, 2 | 1,581–1,983 ms |
| first fix `55937a4b2c` | PostgreSQL | 0 | 22 ms |

**Batch 2:**

| Build | Store | Failed waits per round | p99, lowest to highest round |
| --- | --- | ---: | ---: |
| first fix `f43a7a75bf` | MongoDB | 1, 1, 1 | 1,778–1,974 ms |
| the code that ships `0249db185b` | MongoDB | 1, 1, 1 | 1,737–1,901 ms |
| the code that ships `0249db185b` | PostgreSQL | 0 | 20 ms |

Batch 1's builds carried log probes, which add log lines only.
<!-- performance:end -->

**Still open:** after both fixes, a wait still timed out in every MongoDB round. A moved partition's catch-up waits out MongoDB's stall grace at each sequence block the old owner left open. This is being worked on, and its result has not been measured.

**Catching up on a large backlog.** A node catching up on a large backlog, such as an imported history or a long stop, reads a bounded number of partitions at a time, so that live commands keep the store. The bound is `wow.subscription.max-catch-ups`, two permits by default: a partition more than a page behind its head waits for a permit before it reads; one a page or less behind reads at once. A partition holds its permit until every subscription on it reaches the head, pauses, or makes no progress for 30 seconds; when catch-up is **sink-bound** (for example, a slow transport sink still advancing after a large import), that sink keeps the permit and holds back other partitions' store-bound subscriptions. For a sink-bound first activation, raise `wow.subscription.max-catch-ups` within what the store can absorb and watch `wow.subscription.backlog` by subscription ([Scaling and Limits](../operate/scaling#subscriptions)).


The [recovery report](https://github.com/Ahoo-Wang/Wow/blob/main/test/benchmarks/results/reports/m5max-recovery.md#a-nodes-first-activation-on-a-migrated-history-6412-then-6424) also has a node's first activation on a migrated history, the code that ships against the code before these fixes.

## Against Axon Framework 4

**What "fair" means here:**

- **The same setup on both sides:** the same domain, load generator, harness and PostgreSQL, and the same connection pool (Spring Boot's 10), with a run at 32 apart.
- **Axon 4 as its reference guide configures production without Axon Server:** a JDBC event store and token store, a tracking processor of 16 segments, a cache, and a snapshot every 100 events.
- **Wow with publishing off,** since Axon publishes nothing; the same 10 s timeout on both.
- **Noise:** the arms alternate in one batch, W A A W, and a difference within an arm's own A/A spread is called level.
- **Correctness:** each session's database is checked afterwards; an arm whose data is wrong is not compared.

On the workstation, in a batch of its own, each range Wow's rate divided by Axon's inside the band of the arms' own spread; a hollow range is level:

<PerfFigure name="m5max-axon" />

Not compared: a tuned Axon (a Disruptor command bus, batching), Axon 5, Axon Server, and Wow with Kafka.

## Run it yourself

On your own machine, with Docker and JDK 25:

```bash
test/benchmarks/harness/bench.sh build
test/benchmarks/harness/bench.sh up --backend=postgres --accounts=100000 --prime
test/benchmarks/harness/bench.sh saturate --reuse --backend=postgres --accounts=100000 --scenario=E1 --sweep
test/benchmarks/harness/bench.sh down
```

On GitHub's runners: `gh workflow run bench.yml -f tier=L4 -f head_ref=<tag>`. The [benchmark README](https://github.com/Ahoo-Wang/Wow/tree/main/test/benchmarks) has every option.

## Where the limits are

| Limit | What to do |
| --- | --- |
| One database carries every node | A faster or less shared database; MongoDB sharding; aggregate types on separate stores |
| A hot aggregate ([above](#a-hot-aggregate)) | Model so that the load spreads over aggregates |
| Light-load latency is the disk's sync | Storage with fast, steady syncs |
| One aggregate type's log on one database | Planned for 10.x |
| More bytes per event than Axon | The price of handling a command sent twice once |
| Admission does not see subscription queues | Plan on the sustainable rate, not the peak |

And the measurement's own limits: the database, the load generator and the node share a machine; the workstation's figures are single runs; and no cluster was measured on separate machines.
