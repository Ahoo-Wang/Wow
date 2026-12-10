---
title: 容量规划
description: 由实测的每条命令成本、单个节点的可持续速率以及不随节点数提升的上限，把负载换算成部署；每个数字都由已提交的基准报告生成，并注明其构建、CPU 与 JDK。
outline: deep
---

# 容量规划

本页把你的负载换算成部署：需要多少节点、多少数据库能力，以及加节点从哪里开始不再有用。页中每个数字都在构建文档时由已提交的基准报告写入，并注明测量所用的构建、CPU 与 JDK。Wow 怎样处理一条命令、与别的框架相比如何，见[性能](../guide/performance)；节点在负载下做什么，见[伸缩与容量](./scaling)。

- **四项输入、两张表与上限，然后是公式。**
- **每个数字都来自一台工作站**（Apple M5 Max），数据库、Kafka 与负载生成器和节点在同一台主机上。[数字何时适用](#transfer)说明它们何时对你的环境成立，以及怎样测出你自己的数字。

## 测了什么 {#what-was-measured}

领域是基准测试自己的：账户，以及由 Saga 执行的两个账户之间的转账（[`test/benchmarks/server`](https://github.com/Ahoo-Wang/Wow/tree/main/test/benchmarks/server)）。

| 场景 | 一次操作是什么 | 何时应答 |
| --- | --- | --- |
| E1 写入 | 向一个账户存款 | 它的提交已存储 |
| E2 读己之写 | 一次存款，再读该账户的状态 | 读到的版本包含这次存款 |
| E3 Saga 一步 | 在一个账户上发起一笔转账 | Saga 在另一个账户上的入账已存储 |
| E4 读取 | 按 id 读一个账户的状态，或读一页十个账户 | 应答本身 |
| 混合 | 读写混合：一半 E1，其余 E4 | 各按其场景 |
| 大写入 | 每条命令五个约 2 KB 事件的 E1 | 同 E1 |

在 GitHub Actions 上，每个套件独占一台 4 核 runner，其 CPU 型号写在所在行。在 Apple M5 Max（18 核，64 GB）上，存储运行在同一主机的容器中。

## 1. 你的四项输入 {#inputs}

| 输入 | 要准备什么 |
| --- | --- |
| 速率 | 最忙的一小时里每秒的命令数，按种类分：写入、Saga 步骤、按 id 读取、列表 |
| 聚合 | 共有多少个，一小时内访问多少个（热集） |
| 历史 | 每天的提交数，以及日志保留多久（默认永久） |
| 大小 | 一个状态的大小，以及一条命令的事件大小 |

## 2. 每个聚合的存储 {#storage}

**每个聚合，在 PostgreSQL 上**（[m5max-axon](https://github.com/Ahoo-Wang/Wow/blob/main/test/benchmarks/results/reports/m5max-axon.md) 报告中 `m5max-axon-peak-e1` 套件第一次会话中的 Wow，构建 <!-- perf:m5max-axon/footprint.m5max-axon-peak-e1.wow:commit -->`1e79800e1f`<!-- /perf -->，<!-- perf:m5max-axon/footprint.m5max-axon-peak-e1.wow:cpu -->Apple M5 Max<!-- /perf -->）：

- 日志中的一个事件占 <!-- perf:m5max-axon/footprint.m5max-axon-peak-e1.wow:bytesPerEvent.1 -->574<!-- /perf --> 字节，含索引；
- 一个快照，每个聚合一个、原地重写，占 <!-- perf:m5max-axon/footprint.m5max-axon-peak-e1.wow:bytesPerSnapshot.1 -->427<!-- /perf --> 字节。

**未测：** 每条命令的 CPU（节点、数据库与 Kafka 之间的拆分）；MongoDB 上每个事件与每个快照的字节数；一个缓存状态占用的堆；冷缓存（一百万个账户、什么都没缓存）；轻负载、固定速率下的延迟；稳定负载下停掉一个节点（移交期间的延迟）；以及一个订阅的成本。本页只引用工作站的数字，而这些只在云端 runner 上测过。

## 3. 单个节点的可持续速率（T2） {#sustainable}

p99 保持在 200 ms 以内且没有错误的最高速率：工作站上闭环扫描的最佳一步。

<!-- performance:begin snapshots -->
<!-- 由 .github/scripts/docs-performance.mjs 依据各报告的 headline.json 生成；用 `pnpm docs:reference` 重新生成。请勿手改。 -->

每个数字都来自其所在行注明的构建、JDK 与机器。各场景见[测了什么](#what-was-measured)。

**Apple M5 Max，18 核，64 GB，一台主机**：[m5max-snapshot](https://github.com/Ahoo-Wang/Wow/blob/main/test/benchmarks/results/reports/m5max-snapshot.md)，构建 `1e79800e1f`。

| 存储 | 节点 | 场景 | 键 | 峰值 | 可持续 | CPU、JDK、构建 |
| --- | ---: | --- | --- | --- | --- | --- |
| MongoDB | 一个 | E1 | 单个热点账户 | 10,332.7/s，256 个客户端 | 10,332.7/s，256 个客户端，p99 59.1 ms | Apple M5 Max，JDK 25.0.5+8，`1e79800e1f` |
| MongoDB | 一个 | E1 | 均匀 | ≥ 28,764.4/s，4,096 个客户端 | 27,726.5/s，1,024 个客户端，p99 91.1 ms | Apple M5 Max，JDK 25.0.5+8，`1e79800e1f` |
| MongoDB | 一个 | E1 | Zipf | 15,722.9/s，1,024 个客户端 | 14,539/s，256 个客户端，p99 40.4 ms | Apple M5 Max，JDK 25.0.5+8，`1e79800e1f` |
| MongoDB | 一个 | E3 | 均匀 | 9,143.4/s，1,024 个客户端 | 6,496.1/s，256 个客户端，p99 78.3 ms | Apple M5 Max，JDK 25.0.5+8，`1e79800e1f` |
| PostgreSQL | 一个 | E1 | 单个热点账户 | 11,124.2/s，256 个客户端 | 11,124.2/s，256 个客户端，p99 69.1 ms | Apple M5 Max，JDK 25.0.5+8，`1e79800e1f` |
| PostgreSQL | 一个 | E1 | 均匀 | 40,240.4/s，1,024 个客户端 | 40,240.4/s，1,024 个客户端，p99 44 ms | Apple M5 Max，JDK 25.0.5+8，`1e79800e1f` |
| PostgreSQL | 一个 | E1 | Zipf | 18,145/s，1,024 个客户端 | 18,069/s，256 个客户端，p99 31.7 ms | Apple M5 Max，JDK 25.0.5+8，`1e79800e1f` |
| PostgreSQL | 一个 | E3 | 均匀 | 9,023.6/s，1,024 个客户端 | 8,946.7/s，256 个客户端，p99 53.2 ms | Apple M5 Max，JDK 25.0.5+8，`1e79800e1f` |

三个节点在同一台主机上：节点、存储与负载生成器分用同一组 CPU 核，所以这几行显示的是集群的开销（节点之间的转发），不是它带来的收益。跨多台机器的扩展尚未测量。

| 存储 | 节点 | 场景 | 键 | 峰值 | 可持续 | CPU、JDK、构建 |
| --- | ---: | --- | --- | --- | --- | --- |
| MongoDB | 3 | E1 | 均匀 | 18,831.4/s，1,024 个客户端 | 18,831.4/s，1,024 个客户端，p99 127 ms | Apple M5 Max，JDK 25.0.5+8，`1e79800e1f` |
| MongoDB | 3 | E3 | 均匀 | 6,186.8/s，1,024 个客户端 | 5,518.5/s，256 个客户端，p99 89.1 ms | Apple M5 Max，JDK 25.0.5+8，`1e79800e1f` |
| PostgreSQL | 3 | E1 | 均匀 | 23,721.9/s，1,024 个客户端 | 23,721.9/s，1,024 个客户端，p99 95.7 ms | Apple M5 Max，JDK 25.0.5+8，`1e79800e1f` |
| PostgreSQL | 3 | E3 | 均匀 | 8,003.1/s，1,024 个客户端 | 6,971.3/s，256 个客户端，p99 60.4 ms | Apple M5 Max，JDK 25.0.5+8，`1e79800e1f` |
<!-- performance:end -->

上表 MongoDB 的数值测于设置了分配器变量的镜像（`GLIBC_TUNABLES=glibc.pthread.rseq=1`，与部署清单相同）。在原样的 `mongo:8.0.38` 镜像上，同一构建的均匀 E1 在 1,024 个客户端约为 11,400/s（[#8681](https://github.com/Ahoo-Wang/Wow/issues/8681)，[MongoDB 8.0 的内存分配器](./mongodb.md#mongodb-8-0-s-allocator)）。

## 4. 上限（T3） {#ceilings}

加节点也提不高的限制。

| 上限 | 测得的情况 | 到达时怎么办 |
| --- | --- | --- |
| 单个聚合 | 工作站上单一热点账户的峰值在 PostgreSQL 上为 <!-- perf:m5max-snapshot/sweep.postgres.1.e1-hot-sweep:value -->11,124.2/s<!-- /perf -->，在 MongoDB 上为 <!-- perf:m5max-snapshot/sweep.mongo.1.e1-hot-sweep:value -->10,332.7/s<!-- /perf -->（构建 <!-- perf:m5max-snapshot/sweep.postgres.1.e1-hot-sweep:commit -->`1e79800e1f`<!-- /perf -->，<!-- perf:m5max-snapshot/sweep.postgres.1.e1-hot-sweep:cpu -->Apple M5 Max<!-- /perf -->） | 把负载分散到多个聚合 |
| 一个分区承载许多聚合 | 未测 | 在首次部署前选定分区数（[节点与分区](./scaling#nodes-and-partitions)） |
| 数据库 | 它在每条命令上消耗的 CPU，需在你自己的机器上测（本页不给出） | 更大或更少共享的数据库；MongoDB 分片；把另一种聚合的日志放到另一个存储上 |
| 连接 | 不是测量值：每个节点的连接池，再加一个池，不超过 `max_connections` | [确定连接池大小](./postgresql#size-the-pools) |
| 下游写入（Sink） | 本页未测 | 它给日志所在数据库增加的负载未测 |
| 落后的订阅 | 不是速率：`wow.subscription.backlog` | 更快的处理器，或更多节点（[订阅](./scaling#subscriptions)） |

## 5. 从输入到部署 {#formulas}

- **节点数** = 以下两者中较大的一个：
  - ⌈Σ 速率 ÷（它在 T2 中的可持续速率 × 0.6）⌉，使每个节点运行在其可持续速率的 60% 左右；

  再加一个，使失去的节点的分区能容纳在其余节点上。
- **日志存储** = 每天的事件数 × 每个事件的字节数 × 保留天数；**快照** = 聚合数 × 每个快照的字节数（[第 2 节](#storage)的每个聚合数字）。按事件计，而不是按命令或提交计：一条命令写一个或多个事件，一次提交可以包含多条命令。在基准测试的领域里，一次存款（E1）写一个事件；一笔转账（E3）写四个，发起时两个，入账时一个，确认时一个；大写入写五个约 2 KB 的事件，上面按小事件测得的每个事件字节数不适用于它。
- **堆** = 热集 × 一个缓存状态占用的堆（未测）× 10（状态缓存为堆的十分之一时，见[Wow 推导的设置](./configuration#what-wow-derives)），再加飞行中的命令。
- **分区：** 规则见[节点与分区](./scaling#nodes-and-partitions)。

## 7. 在哪里不再扩展 {#where-it-stops}

加节点能提高吞吐，直到数据库满载。

- **上界：** 服务的速率 ≤ 数据库的 CPU ÷ 每条命令的数据库 CPU，由按你自己的速率运行一次得出。超过它，再加节点也没有用；下一步是更大或更少共享的数据库。
- **然后是热点聚合**，无论节点多少，都停在它的上限（T3）。
- **然后是一种聚合的日志只在一个数据库上；** 拆分它计划在 10.x 中提供。

**没有测量跨多台机器的扩展。** 三节点的运行与数据库共用一台机器，所以它们显示的是集群的开销，而不是它带来的收益。要在你自己的机器上测：用同一个 E1 扫描，分别对 1、2、4 个各在独立主机上的节点和一个数据库运行，看数据库的 CPU 在哪里到达上限。

## 8. 数字何时适用，以及怎样测出你自己的数字 {#transfer}

**这些数字适用于：**

- 所注明的那类硬件上的节点，数据库、Kafka 与负载生成器在它旁边；
- 按基准测试工具的方式启动的 PostgreSQL 或 MongoDB（[`compose.yml`](https://github.com/Ahoo-Wang/Wow/blob/main/test/benchmarks/harness/compose.yml)）；
- 基准测试中小的事件与状态；
- 除非注明，键均匀分布；
- JDK 25，1 GB 堆，G1；
- Kafka 发布开启。

**你自己的数字**，在你的硬件上，于仓库根目录，用 Docker 与 JDK 25：

```bash
test/benchmarks/harness/bench.sh build
test/benchmarks/harness/bench.sh up --backend=postgres --accounts=100000 --prime
test/benchmarks/harness/bench.sh saturate --reuse --backend=postgres --accounts=100000 --scenario=E1 --sweep
test/benchmarks/harness/bench.sh run --reuse --backend=postgres --accounts=100000 --scenario=E1 --rate=1000
test/benchmarks/harness/bench.sh down
```

扫描给出你的机器上 T2 的数字；按你自己的速率运行一次给出每条命令的 CPU。在 GitHub 的 runner 上：`gh workflow run bench.yml -f tier=L4 -f head_ref=<tag>`。[基准测试指南](https://github.com/Ahoo-Wang/Wow/blob/main/test/benchmarks/README.md)说明了测试工具及每个套件；[`test/benchmarks/results/reports/`](https://github.com/Ahoo-Wang/Wow/tree/main/test/benchmarks/results/reports) 保存这些数字所出自的报告，每份都带有其原始结果。

**比较两个构建。** 一次比较在同一台 runner 上轮流运行两个构建，只有当延迟比值的整个 95% 区间越过该套件的 A/A 阈值时，才判为超出噪声。所以一次 L3 运行只能标出大的延迟变化，量级与它自身区间的宽度相当；各指标的具体大小见[报告说明](https://github.com/Ahoo-Wang/Wow/blob/main/test/benchmarks/results/reports/README.md#reading-a-comparison)。10% 到 20% 的变化需要轮数更多的交替运行。每条命令的 CPU 与分配以比值报告，没有阈值：没有任何判定说它们超出噪声。
