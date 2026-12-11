---
title: 容量规划
description: 由单个节点的可持续速率、每个聚合的存储以及不随节点数提升的上限（在一台工作站上测得），把负载换算成部署；每个数字都由已提交的基准报告生成，并注明其构建、CPU 与 JDK。
outline: deep
---

# 容量规划

本页把你的负载换算成部署：需要多少节点、多少数据库能力，以及加节点从哪里开始不再有用。页中每个数字都在构建文档时由已提交的基准报告写入，并注明测量所用的构建、CPU 与 JDK。Wow 怎样处理一条命令、与别的框架相比如何，见[性能](../guide/performance)；节点在负载下做什么，见[伸缩与容量](./scaling)。

- **四项输入、单个节点的可持续速率、每个聚合的存储与上限，然后是公式。**
- **每个数字都来自一台工作站**（Apple M5 Max），数据库、Kafka 与负载生成器和节点在同一台主机上。[数字何时适用](#transfer)说明它们何时对你的环境成立，以及怎样测出你自己的数字。

## 测了什么 {#what-was-measured}

领域是基准测试自己的：账户，以及由 Saga 执行的两个账户之间的转账（[`test/benchmarks/server`](https://github.com/Ahoo-Wang/Wow/tree/main/test/benchmarks/server)）。

| 场景 | 一次操作是什么 | 何时应答 |
| --- | --- | --- |
| E1 写入 | 向一个账户存款 | 它的提交已存储 |
| E3 Saga 一步 | 在一个账户上发起一笔转账 | Saga 在另一个账户上的入账已存储 |
| E2 写入后读取 | 一次存款，然后读取能看到它的账户状态 | 读取看到这次存款 |
| E1，大负载 | 一个账户上五条约 2 KB 的备注，一次提交五个事件 | 它的提交已存储 |
| E4 单点读取 | 按 id 从快照读取一个账户的状态 | 返回状态 |
| 混合 | E1 写入（50%）、E4 单点读取（40%）与十个账户的列表（10%） | 各按其场景 |

在 Apple M5 Max（18 核，64 GB）上，存储运行在同一主机的容器中。

## 1. 你的四项输入 {#inputs}

| 输入 | 要准备什么 |
| --- | --- |
| 速率 | 最忙的一小时里每秒的命令数，按种类分：写入、Saga 步骤、按 id 读取、列表 |
| 聚合 | 共有多少个，一小时内访问多少个（热集） |
| 历史 | 每天的提交数，以及日志保留多久（默认永久） |
| 大小 | 一个状态的大小，以及一条命令的事件大小 |

## 2. 每个聚合的存储 {#storage}

**每个聚合，在 PostgreSQL 上**（[m5max-axon](https://github.com/Ahoo-Wang/Wow/blob/main/test/benchmarks/results/reports/m5max-axon.md) 报告中 `m5max-axon-peak-e1` 套件两次 Wow 会话中的第一次（指南引用的也是这一次）中的 Wow，服务端构建 <!-- perf:m5max-axon/footprint.m5max-axon-peak-e1.wow:commit -->`1e79800e1f`<!-- /perf -->，harness <!-- perf:m5max-axon/footprint.m5max-axon-peak-e1.wow:harness -->`dff7918e2e`<!-- /perf -->，<!-- perf:m5max-axon/footprint.m5max-axon-peak-e1.wow:cpu -->Apple M5 Max<!-- /perf -->）：

- 日志中的一个事件占 <!-- perf:m5max-axon/footprint.m5max-axon-peak-e1.wow:bytesPerEvent.0 -->571<!-- /perf --> 字节，含索引；
- 一个快照，每个聚合一个、原地重写，占 <!-- perf:m5max-axon/footprint.m5max-axon-peak-e1.wow:bytesPerSnapshot.0 -->421<!-- /perf --> 字节。

### 每条命令的单位成本 {#unit-costs}

一条命令在给定速率下的成本：节点、数据库与 Kafka 的 CPU，以及数据库的提交数与 WAL 字节；每行注明它自己的速率。

<!-- performance:begin capacity-costs -->
<!-- 由 .github/scripts/docs-capacity.mjs 依据容量报告的 headline.json 生成；用 `pnpm docs:reference` 重新生成。请勿手改。 -->

Apple M5 Max, 18 cores, 64 GB，JDK 25.0.5+8，构建 `ae85af0c93`；同一台工作站：节点、存储与压测客户端共用它的核心，没有绑定 CPU。
每条命令的 CPU 毫秒数，取测量窗口内的值；每条命令的提交数与 WAL 字节取自存储自身的计数器（PostgreSQL 的 `xact_commit` 与 `wal_bytes`，MongoDB 的 `transactions_committed`；MongoDB 不计日志字节数）。一行有两次读数时给出其范围。这些运行的延迟不引用：同一构建的两次读数之间，给定速率下的 p99 有变动。

| 存储 | 场景 | 速率 | 读数 | 节点 | 数据库 | Kafka | 三者合计 | 提交数 | WAL 字节 |
| --- | --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| PostgreSQL | E1 写入 | 4,020/s | 2 | 0.483–0.503 | 0.182–0.185 | 0.084–0.085 | 0.749–0.773 | 1.17–1.22 | 1,266–1,281 |
| PostgreSQL | E1 写入 | 12,070/s | 2 | 0.245–0.265 | 0.066–0.074 | 0.031–0.032 | 0.342–0.371 | 0.17–0.2 | 1,185–1,190 |
| PostgreSQL | E3 Saga 一步 | 890/s | 2 | 1.443–1.519 | 0.52–0.614 | 0.312–0.343 | 2.275–2.476 | 3.56–4.49 | 4,363–4,468 |
| PostgreSQL | E3 Saga 一步 | 2,680/s | 2 | 0.797–0.966 | 0.26–0.334 | 0.127–0.133 | 1.184–1.433 | 1.02–1.55 | 4,207–4,259 |
| PostgreSQL | E1，大负载 | 2,010/s | 1 | 0.582 | 0.309 | 0.159 | 1.05 | 1.45 | 13,654 |
| PostgreSQL | 混合 | 4,020/s | 1 | 0.346 | 0.147 | 0.081 | 0.574 | 1.4 | 614 |
| MongoDB | E1 写入 | 2,770/s | 2 | 0.421–0.428 | 0.25–0.26 | 0.105–0.107 | 0.783–0.787 | 2.03–2.09 | - |
| MongoDB | E1 写入 | 8,320/s | 2 | 0.25–0.256 | 0.153–0.162 | 0.04–0.041 | 0.443–0.459 | 1.36–1.38 | - |
| MongoDB | E2 写入后读取 | 1,390/s | 2 | 0.735–0.867 | 0.439–0.507 | 0.192–0.204 | 1.446–1.499 | 2.97–3.2 | - |
| MongoDB | E2 写入后读取 | 4,160/s | 2 | 0.559–0.569 | 0.354–0.355 | 0.083 | 0.996–1.006 | 1.68–1.69 | - |
| MongoDB | E3 Saga 一步 | 650/s | 2 | 1.477–1.67 | 0.824–0.842 | 0.395–0.399 | 2.695–2.911 | 6.92–7.6 | - |
| MongoDB | E3 Saga 一步 | 1,950/s | 2 | 0.761–0.798 | 0.436–0.47 | 0.144–0.146 | 1.377–1.378 | 4.47–4.51 | - |
| MongoDB | E1，大负载 | 1,390/s | 2 | 0.719–0.834 | 0.41–0.414 | 0.199–0.203 | 1.337–1.443 | 2.76–2.77 | - |
| MongoDB | E1，大负载 | 4,160/s | 2 | 0.387–0.403 | 0.253–0.26 | 0.089 | 0.729–0.752 | 1.58–1.62 | - |
| MongoDB | 混合 | 2,770/s | 2 | 0.334–0.349 | 0.239–0.25 | 0.101–0.102 | 0.675–0.702 | 1.47–1.54 | - |
| MongoDB | 混合 | 8,320/s | 2 | 0.25–0.265 | 0.16–0.172 | 0.043 | 0.452–0.481 | 0.8–0.83 | - |

被引用的读数中，压测客户端未发出的命令（其在途上限已满）：PostgreSQL E1 写入 12,070/s（482,800 条中 183 条）；MongoDB E1 写入 8,320/s（332,800 条中 155 条）。

未计入的读数（没有被引用读数的行不在表中）：PostgreSQL E1，大负载 2,010/s, 第一次: 其窗口无效；PostgreSQL E1，大负载 6,040/s, 第一次: 压测客户端在 241,600 条中未发出 2,393 条，超过 0.1%, 第二次: 压测客户端在 241,600 条中未发出 1,357 条，超过 0.1%；PostgreSQL 混合 4,020/s, 第二次: 节点拒绝了 6 条命令（准入控制）；PostgreSQL 混合 12,070/s, 第一次: 其窗口无效, 第二次: 节点拒绝了 68 条命令（准入控制）。
<!-- performance:end -->

**未测：** MongoDB 上每个事件与每个快照的字节数；一个缓存状态占用的堆；以及一个订阅的成本。本页不给出算例，也不给出 CPU、提交数或 WAL 的公式：上表给出每个场景在所测速率下的成本，而不是它的模型。

## 3. 单个节点的可持续速率 {#sustainable}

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

### 开环下的可持续速率 {#sustainable-open-loop}

上面的扫描没有覆盖的场景，用固定给定速率的二分查找得出，而不是闭环扫描：

<!-- performance:begin capacity-sustainable -->
<!-- 由 .github/scripts/docs-capacity.mjs 依据容量报告的 headline.json 生成；用 `pnpm docs:reference` 重新生成。请勿手改。 -->

Apple M5 Max, 18 cores, 64 GB，JDK 25.0.5+8，构建 `ae85af0c93`；同一台工作站：节点、存储与压测客户端共用它的核心，没有绑定 CPU。
开环，二分查找：错误不超过 1% 且 p99 不超过 200 ms 的最高给定速率。与 E1、E3 的闭环表不可比较。

| 存储 | 场景 | 可持续速率 | p50 | p99 | 每条命令 CPU |
| --- | --- | ---: | ---: | ---: | ---: |
| PostgreSQL | E4 单点读取 | 24,600.1/s | 6.97 ms | 50.94 ms | 0.21 ms |
| MongoDB | E2 写入后读取 | 9,354.7/s | 19.45 ms | 89.6 ms | 0.749 ms |
| MongoDB | E4 单点读取 | 35,167.7/s | 34.56 ms | 117.25 ms | 0.236 ms |
<!-- performance:end -->

## 4. 上限 {#ceilings}

加节点也提不高的限制。

| 上限 | 测得的情况 | 到达时怎么办 |
| --- | --- | --- |
| 单个聚合 | 工作站上单一热点账户的峰值在 PostgreSQL 上为 <!-- perf:m5max-snapshot/sweep.postgres.1.e1-hot-sweep:value -->11,124.2/s<!-- /perf -->，在 MongoDB 上为 <!-- perf:m5max-snapshot/sweep.mongo.1.e1-hot-sweep:value -->10,332.7/s<!-- /perf -->（构建 <!-- perf:m5max-snapshot/sweep.postgres.1.e1-hot-sweep:commit -->`1e79800e1f`<!-- /perf -->，<!-- perf:m5max-snapshot/sweep.postgres.1.e1-hot-sweep:cpu -->Apple M5 Max<!-- /perf -->） | 把负载分散到多个聚合 |
| 一个分区承载许多聚合 | 未测 | 在首次部署前选定分区数（[节点与分区](./scaling#nodes-and-partitions)） |
| 数据库 | 它在每条命令上消耗的 CPU（[每条命令的单位成本](#unit-costs)给出了单台机器的实测值；请在你自己的硬件与负载上实测） | 更大或更少共享的数据库；MongoDB 分片；把另一种聚合的日志放到另一个存储上 |
| 连接 | 不是测量值：每个节点的连接池，再加一个池，不超过 `max_connections` | [确定连接池大小](./postgresql#size-the-pools) |
| 下游写入（Sink） | 本页未测 | 它给日志所在数据库增加的负载未测 |
| 落后的订阅 | 不是速率：`wow.subscription.backlog` | 更快的处理器，或更多节点（[订阅](./scaling#subscriptions)） |

## 5. 从输入到部署 {#formulas}

- **节点数** = ⌈Σ 速率 ÷（它在[第 3 节](#sustainable)中的可持续速率 × 0.6）⌉，使每个节点运行在其可持续速率的 60% 左右，再加一个，使失去的节点的分区能容纳在其余节点上。
- **日志存储** = 每天的事件数 × 每个事件的字节数 × 保留天数；**快照** = 聚合数 × 每个快照的字节数（[第 2 节](#storage)的每个聚合数字）。按事件计，而不是按命令或提交计：一条命令写一个或多个事件，一次提交可以包含多条命令。在基准测试的领域里，一次存款（E1）写一个事件；一笔转账（E3）写四个，发起时两个，入账时一个，确认时一个；大写入写五个约 2 KB 的事件，上面按小事件测得的每个事件字节数不适用于它。
- **堆** = 热集 × 一个缓存状态占用的堆（未测）× 10（状态缓存为堆的十分之一时，见[Wow 推导的设置](./configuration#what-wow-derives)），再加飞行中的命令。
- **分区：** 规则见[节点与分区](./scaling#nodes-and-partitions)。

## 6. 在哪里不再扩展 {#where-it-stops}

加节点能提高吞吐，直到数据库满载。

- **上界：** 服务的速率 ≤ 数据库的 CPU ÷ 每条命令的数据库 CPU，由按你自己的速率运行一次得出。超过它，再加节点也没有用；下一步是更大或更少共享的数据库。
- **然后是热点聚合**，无论节点多少，都停在它的上限（[第 4 节](#ceilings)）。
- **然后是一种聚合的日志只在一个数据库上；** 拆分它计划在 10.x 中提供。

**没有测量跨多台机器的扩展。** 三节点的运行与数据库共用一台机器，所以它们显示的是集群的开销，而不是它带来的收益。要在你自己的机器上测：用同一个 E1 扫描，分别对 1、2、4 个各在独立主机上的节点和一个数据库运行，看数据库的 CPU 在哪里到达上限。

## 7. 数字何时适用，以及怎样测出你自己的数字 {#transfer}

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

扫描给出你的机器上第 3 节的数字；按你自己的速率运行一次给出每条命令的 CPU。在 GitHub 的 runner 上：`gh workflow run bench.yml -f tier=L4 -f head_ref=<tag>`。[基准测试指南](https://github.com/Ahoo-Wang/Wow/blob/main/test/benchmarks/README.md)说明了测试工具及每个套件；[`test/benchmarks/results/reports/`](https://github.com/Ahoo-Wang/Wow/tree/main/test/benchmarks/results/reports) 保存这些数字所出自的报告，每份都带有其原始结果。

**比较两个构建。** 一次比较在同一台 runner 上轮流运行两个构建，只有当延迟比值的整个 95% 区间越过该套件的 A/A 阈值时，才判为超出噪声。所以一次 L3 运行只能标出大的延迟变化，量级与它自身区间的宽度相当；各指标的具体大小见[报告说明](https://github.com/Ahoo-Wang/Wow/blob/main/test/benchmarks/results/reports/README.md#reading-a-comparison)。10% 到 20% 的变化需要轮数更多的交替运行。每条命令的 CPU 与分配以比值报告，没有阈值：没有任何判定说它们超出噪声。
