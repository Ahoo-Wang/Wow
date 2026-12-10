---
title: 性能
description: 一个 Wow 节点怎样处理一条命令，在注明的硬件上有多快，在同一套规则下与 Axon Framework 4 相比如何，以及它在哪里到头；每个数字都由已提交的基准报告生成。
outline: deep
---

# 性能

一个 Wow 节点怎样处理一条命令，在注明的硬件上有多快，在同一套规则下与 Axon Framework 4 相比如何，以及它在哪里到头。本页的每个数字都在构建文档时由已提交的基准报告写出，并注明测量它的构建、CPU 与 JDK。所有数字都来自一台工作站（Apple M5 Max），存储与负载生成器在同一台主机上。

::: tip 一屏看完
- **在一台 18 核工作站上**，一个节点在 PostgreSQL 上以 <!-- perf:m5max-snapshot/sweep.postgres.1.e1-sweep:sustainable.value -->40,240.4/s<!-- /perf --> 持续写入，p99 不超过 <!-- perf:m5max-snapshot/sweep.postgres.1.e1-sweep:sustainable.p99Ms -->44 ms<!-- /perf -->，此时有 <!-- perf:m5max-snapshot/sweep.postgres.1.e1-sweep:sustainable.clients -->1,024<!-- /perf --> 个客户端（[一个节点在工作站上能走多远](#how-far-one-node-goes-on-a-workstation)）。
- **与 Axon Framework 4 相比**，同一个 PostgreSQL、同一套规则下，在工作站上，Wow 的峰值在写入上是 Axon 的 <!-- perf:m5max-axon/axon.m5max-axon-peak-e1.e1.peak:lo -->6.4<!-- /perf -->～<!-- perf:m5max-axon/axon.m5max-axon-peak-e1.e1.peak:hi -->6.5<!-- /perf --> 倍，在 Saga 链上是 <!-- perf:m5max-axon/axon.m5max-axon-peak-e3.e3.peak:lo -->5.4<!-- /perf -->～<!-- perf:m5max-axon/axon.m5max-axon-peak-e3.e3.peak:hi -->6.1<!-- /perf --> 倍（[与 Axon Framework 4 对比](#against-axon-framework-4)）。

要为部署定规模？见[容量规划](../operate/performance)。
:::

## Wow 怎样处理一条命令，以及为什么它便宜 {#what-wow-does-with-a-command-and-why-that-is-cheap}

一条命令发往拥有其聚合所在分区的节点。正在使用的聚合在其所属节点的缓存里，所以它的命令对着内存做决定，途中不从数据库读任何东西；节点第一次遇到的聚合会加载一次，来自它的快照和其后的事件。

- **一个聚合的命令在它自己的通道里按序执行，不加锁。** 排在一条命令之后的命令与它一起提交，多个分区的追加合并成一条语句，所以一次写入至多一次数据库往返、一次提交，速率越高，命令共用得越多。
- **不在命令的路径上：** 快照、Saga 与 Sink 在提交之后跟随日志。
- **调用方要求什么时候应答，就什么时候应答**（`Wow-Wait`）：写入用 `committed`，读自己的写用 `snapshot`，列表必须看到它时用 `queryable`，或 Saga 的下一步。

**换来的代价。** 每条命令的请求 id 都存在一个唯一键下，所以发了两次的命令只处理一次。因此一个事件在 Wow 的 PostgreSQL 日志里占 <!-- perf:m5max-axon/footprint.m5max-axon-peak-e1.wow:bytesPerEvent.0 -->571<!-- /perf --> 字节，Axon 的为 <!-- perf:m5max-axon/footprint.m5max-axon-peak-e1.axon:bytesPerEvent.0 -->461<!-- /perf -->，均含索引。工作站上一个节点在启动后 <!-- perf:m5max-axon/footprint.m5max-axon-peak-e1.wow:readyMs.0 -->1,987 ms<!-- /perf --> 就绪，常驻内存 <!-- perf:m5max-axon/footprint.m5max-axon-peak-e1.wow:rssMbAtReady.0 -->504<!-- /perf --> MB（服务端构建 <!-- perf:m5max-axon/footprint.m5max-axon-peak-e1.wow:commit -->`1e79800e1f`<!-- /perf -->，harness <!-- perf:m5max-axon/footprint.m5max-axon-peak-e1.wow:harness -->`dff7918e2e`<!-- /perf -->，<!-- perf:m5max-axon/footprint.m5max-axon-peak-e1.wow:cpu -->Apple M5 Max<!-- /perf -->，JDK <!-- perf:m5max-axon/footprint.m5max-axon-peak-e1.wow:jdk -->25.0.5+8<!-- /perf -->）。

## 怎样测量 {#what-was-measured}

领域是基准测试自己的：账户，以及由 Saga 执行的两个账户之间的转账（[`test/benchmarks/server`](https://github.com/Ahoo-Wang/Wow/tree/main/test/benchmarks/server)）。

| 场景 | 一次操作是什么 | 何时应答 |
| --- | --- | --- |
| E1 写入 | 向一个账户存款 | 它的提交已存储 |
| E3 Saga 链 | 在一个账户上发起一笔转账 | Saga 在另一个账户上的入账已存储 |

- **峰值：** 失败命令不超过 1% 的最好一级闭环负载。**≥** 表示测量本身无法再往上走的峰值。
- **可持续：** p99 保持在 200 ms 以内且没有错误的最高速率。规划时用这个数字。
- **延迟只算已应答的命令。** 越过峰值后，被拒绝的命令立刻返回，所以要看的是应答速率。
- **每个数字都注明其构建、CPU 与 JDK，没有跨构建计算的数字。** 比较只在同一台机器上的同一批测量中进行，两侧交替运行（与 Axon 比较时为 W A A W），让两侧在同一时间面对同一台机器。两次运行的两个数字从不并列成一个差值。
- 完整方法与原始数据见[基准报告](https://github.com/Ahoo-Wang/Wow/tree/main/test/benchmarks/results/reports)。

## 一个节点在工作站上能走多远 {#how-far-one-node-goes-on-a-workstation}

在一台 Apple M5 Max（18 核，64 GB）上做从 1 到 4,096 个客户端的闭环扫描，数据库、Kafka 与负载生成器在同一台机器上，100,000 个账户。图为应答速率对 p99，画出了 200 ms 线；空心点是节点拒绝了超过 1% 命令的那一级。

<PerfFigure name="m5max-sweep" />

<!-- performance:begin m5max -->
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

上表 MongoDB 的数值测于设置了分配器变量的镜像（`GLIBC_TUNABLES=glibc.pthread.rseq=1`，与部署清单相同）。在原样的 `mongo:8.0.38` 镜像上，同一构建的均匀 E1 在 1,024 个客户端约为 11,400/s（[#8681](https://github.com/Ahoo-Wang/Wow/issues/8681)，[MongoDB 8.0 的内存分配器](../operate/mongodb.md#mongodb-8-0-s-allocator)）。

## 一个热点聚合 {#a-hot-aggregate}

一个聚合的命令在它的所有者上一条接一条地执行，所以无论集群多大，一个热点账户都限定了单个聚合能承受的速率。在工作站上，一个热点账户的峰值在 PostgreSQL 上为 <!-- perf:m5max-snapshot/sweep.postgres.1.e1-hot-sweep:value -->11,124.2/s<!-- /perf -->，在 MongoDB 上为 <!-- perf:m5max-snapshot/sweep.mongo.1.e1-hot-sweep:value -->10,332.7/s<!-- /perf -->；按 Zipf 分布取键时峰值为 <!-- perf:m5max-snapshot/sweep.postgres.1.e1-zipf-sweep:value -->18,145/s<!-- /perf --> 与 <!-- perf:m5max-snapshot/sweep.mongo.1.e1-zipf-sweep:value -->15,722.9/s<!-- /perf -->。模型允许时，把负载分散到多个聚合上。

## 越过峰值 {#past-the-peak}

节点拒绝它承受不了的命令，返回 `429 wow.command.busy` 与 `Retry-After`。它不会无限排队：越过峰值后它继续应答，同时立刻拒绝其余命令，上图的空心点就是每一级仍在应答的速率。

仍然存在的限制：Saga 的命令要等一个订阅，而准入看不到订阅的队列。下游订阅滞后时，过载仍可能在 10 s 后表现为 `504`，而不是 `429`。

## 轻负载下 {#at-light-load}

E3 Saga 一步在远低于峰值的固定速率下，逐档运行：

<!-- performance:begin capacity-light -->
<!-- 由 .github/scripts/docs-capacity.mjs 依据容量报告的 headline.json 生成；用 `pnpm docs:reference` 重新生成。请勿手改。 -->

Apple M5 Max, 18 cores, 64 GB，JDK 25.0.5+8，构建 `ae85af0c93`；同一台工作站：节点、存储与压测客户端共用它的核心，没有绑定 CPU。
E3 Saga 一步，开环，固定的低速率，每档 60 s。

| 存储 | 速率 | p50 | p99 |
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

## 冷缓存 {#a-cold-cache}

一百万个账户，键均匀分布，缓存未命中，命令要从存储读出它的聚合：

<!-- performance:begin capacity-cold -->
<!-- 由 .github/scripts/docs-capacity.mjs 依据容量报告的 headline.json 生成；用 `pnpm docs:reference` 重新生成。请勿手改。 -->

Apple M5 Max, 18 cores, 64 GB，JDK 25.0.5+8，构建 `ae85af0c93`；同一台工作站：节点、存储与压测客户端共用它的核心，没有绑定 CPU。
1,000,000 个账户，键均匀分布，缓存全部未命中；开环，固定速率。

| 存储 | 操作 | 速率 | p50 | p99 | 每条命令 CPU |
| --- | --- | ---: | ---: | ---: | ---: |
| PostgreSQL | E1 写入 | 200/s | 3.68 ms | 6.97 ms | 4.381 ms |
| PostgreSQL | E4 单点读取 | 500/s | 0.92 ms | 1.55 ms | 0.888 ms |
| MongoDB | E1 写入 | 200/s | 3.73 ms | 7.78 ms | 4.667 ms |
| MongoDB | E4 单点读取 | 500/s | 1.05 ms | 1.89 ms | 1.228 ms |
<!-- performance:end -->

## 三个节点，以及失去一个节点 {#three-nodes-and-a-node-lost}

工作站上的三个节点见[上表](#how-far-one-node-goes-on-a-workstation)中的三节点行：节点、存储与负载生成器共用它的 CPU 核。集群怎样收回失去的节点的分区，以及一次计划内的移交，也在同一台机器上测量（[见下文](#recovery)）。

在固定的低速率下，稳定运行，以及在负载运行时停掉三个节点中的一个、20 s 后重新启动：

<!-- performance:begin capacity-cluster -->
<!-- 由 .github/scripts/docs-capacity.mjs 依据容量报告的 headline.json 生成；用 `pnpm docs:reference` 重新生成。请勿手改。 -->

Apple M5 Max, 18 cores, 64 GB，JDK 25.0.5+8，构建 `87533e27d1`；同一台工作站：节点、存储与压测客户端共用它的核心，没有绑定 CPU。
同一台主机上的三个节点，请求轮询分发，每次运行测量 90 s；在移交运行中，节点 2 在测量阶段开始 25 s 后被停止（SIGTERM），它的分区由另外两个节点接管，20 s 后重新启动。一行有两次读数时给出其范围。三个节点、存储与压测客户端共用这些核心：这些数字说明的是移交在这里的代价，而不是跨多台机器的集群带来的收益。

| 存储 | 场景 | 速率 | 运行 | 读数 | p50 | p99 | 最差一秒的 p99 | 低于半速的秒数 | 失败 |
| --- | --- | ---: | --- | ---: | ---: | ---: | ---: | ---: | ---: |
| PostgreSQL | E1 写入 | 150/s | 稳定 | 2 | 4.42–4.45 ms | 7.42–7.52 ms | 40.7–40.96 ms | 0 | 0 |
| PostgreSQL | E1 写入 | 150/s | 停止并重启节点 2 | 2 | 5.05–5.09 ms | 9.28–9.34 ms | 147.46–148.48 ms | 0 | 0 |
| PostgreSQL | E3 Saga 一步 | 50/s | 稳定 | 2 | 11.65–11.9 ms | 20.35–20.61 ms | 53.63–56.36 ms | 0 | 0 |
| PostgreSQL | E3 Saga 一步 | 50/s | 停止并重启节点 2 | 2 | 11.97–12.1 ms | 21.25–21.5 ms | 819.06–909.16 ms | 0 | 0 |
| MongoDB | E1 写入 | 150/s | 稳定 | 2 | 5.6–5.66 ms | 11.33–12.48 ms | 29.95–44.03 ms | 0 | 0 |
| MongoDB | E1 写入 | 150/s | 停止并重启节点 2 | 2 | 4.86–5.73 ms | 12.35–12.73 ms | 93.69–144.38 ms | 0 | 0 |
| MongoDB | E3 Saga 一步 | 50/s | 稳定 | 2 | 11.84–14.14 ms | 20.48–24.83 ms | 44.53–44.96 ms | 0 | 0 |
| MongoDB | E3 Saga 一步 | 50/s | 停止并重启节点 2 | 2 | 12.03–14.21 ms | 24.7–28.03 ms | 719.09–781.98 ms | 0 | 0 |
<!-- performance:end -->

- **没有测量：跨多台机器的扩展。** 这些节点与数据库共用一台机器，所以它们显示的是集群的开销，而不是它带来的收益。[容量规划](../operate/performance)给出上限，以及在你自己的机器上要做的测量。

### 集群怎样恢复 {#recovery}

- **一个失去全部租约的节点**，在失去租约后 <!-- perf:m5max-recovery/lost-leases.fix:lastBackSeconds.1 -->3.5<!-- /perf --> s 之内所有分区都已恢复；修复之前，到本轮结束时仍未全部恢复。
- **MongoDB 上一次计划内的交接**，saga 等待超时比修复之前少，p99 也更低。每一轮仍有等待超时，这项工作正在进行；PostgreSQL 上没有超时。

每张表中的构建都在同一台机器上的同一批测量中交替运行；方法与每一次运行见[恢复报告](https://github.com/Ahoo-Wang/Wow/blob/main/test/benchmarks/results/reports/m5max-recovery.md)。

**一个节点同时失去全部租约**（[#6379](https://github.com/Ahoo-Wang/Wow/issues/6379)）。MongoDB 先暂停、再以很慢的速度服务，节点失去了每一个租约。修复之前，它逐个停止失去的分区，每次停止都要等待缓慢的存储，直到最后一个停完才把它们收回。

<!-- performance:begin recovery-leases -->
<!-- 由 .github/scripts/docs-recovery.mjs 依据恢复报告的 headline.json 生成；用 `pnpm docs:reference` 重新生成。请勿手改。 -->

Apple M5 Max, 18 cores, 64 GB，JDK 25.0.5+8，MongoDB，一个节点失去全部 64 个租约；每侧 3 轮，在同一批测量中交替。每个时间从一个分区失去租约起，到它重新获得为止。

| 构建 | 第一个恢复 | 最后一个恢复 | 每轮结束时已恢复 |
| --- | ---: | ---: | ---: |
| 修复 `93f53932fa` | 2.4–2.7 s | 2.4–3.5 s | 64、64、64（共 64） |
| 修复之前 `7f46c8dfb4` | 47.2–47.8 s | 未全部恢复 | 16、28、16（共 64） |
<!-- performance:end -->

**一次计划内的交接**（[#6407](https://github.com/Ahoo-Wang/Wow/issues/6407)）。在 saga 运行期间，平稳地停掉一个节点再重启。修复之前，移来的分区两个一组地排队等待节点的追赶许可；现在，落后其头部不超过一页的分区立即读取。

<!-- performance:begin recovery-handover -->
<!-- 由 .github/scripts/docs-recovery.mjs 依据恢复报告的 headline.json 生成；用 `pnpm docs:reference` 重新生成。请勿手改。 -->

Apple M5 Max, 18 cores, 64 GB，JDK 25.0.5+8，3 个节点，每轮 5,250 条命令；失败的一条是 saga 的一次等待超时。每批测量先交替运行两个 MongoDB 构建，再跑一轮 PostgreSQL。

**第 1 批：**

| 构建 | 存储 | 每轮失败的等待 | p99，最低到最高的一轮 |
| --- | --- | ---: | ---: |
| 修复之前 `e3a4e937aa` | MongoDB | 15、2、2 | 2,851–5,636 ms |
| 第一次修复 `55937a4b2c` | MongoDB | 1、1、2 | 1,581–1,983 ms |
| 第一次修复 `55937a4b2c` | PostgreSQL | 0 | 22 ms |

**第 2 批：**

| 构建 | 存储 | 每轮失败的等待 | p99，最低到最高的一轮 |
| --- | --- | ---: | ---: |
| 第一次修复 `f43a7a75bf` | MongoDB | 1、1、1 | 1,778–1,974 ms |
| 发布的代码 `0249db185b` | MongoDB | 1、1、1 | 1,737–1,901 ms |
| 发布的代码 `0249db185b` | PostgreSQL | 0 | 20 ms |

第 1 批的构建带有日志探针，它们只增加日志行。
<!-- performance:end -->

**仍未解决：** 两次修复之后，MongoDB 的每一轮里仍有等待超时。移来的分区在追赶时，会在旧属主留下的每个未关闭的序列块上等满 MongoDB 的停顿宽限期。这项工作正在进行，其结果尚未测量。

**追赶大的积压。** 节点追赶大的积压时（例如导入的历史，或一次长时间的停机），同一时间只读取有限个分区，好让实时命令保有存储。这个上限是 `wow.subscription.max-catch-ups`，默认两个许可：落后其头部超过一页的分区要先等到许可才读取；不超过一页的立即读取。分区会一直持有许可，直到它上面的每个订阅都追到头部、暂停，或 30 秒内毫无进展；当追赶**受 Sink 所限**时（例如大批量导入之后，一个缓慢但仍在推进的传输 Sink），这个 Sink 会一直占着许可，挡住其他分区上受存储所限的订阅。在受 Sink 所限的首次激活期间，请在存储承受范围内调高 `wow.subscription.max-catch-ups`，并按订阅观察 `wow.subscription.backlog`（[扩缩容与限制](../operate/scaling#subscriptions)）。


[恢复报告](https://github.com/Ahoo-Wang/Wow/blob/main/test/benchmarks/results/reports/m5max-recovery.md#a-nodes-first-activation-on-a-migrated-history-6412-then-6424)中还有一个节点在迁移来的历史上首次激活的测量：发布的代码对比这些修复之前的代码。

## 与 Axon Framework 4 对比 {#against-axon-framework-4}

**这里的"公平"指什么：**

- **两侧同样的设置：** 同样的领域、负载生成器、测试工具和 PostgreSQL，同样的连接池（Spring Boot 的 10 个），另有一组 32 个的测量单列。
- **Axon 4 按其参考指南在没有 Axon Server 时配置生产环境的方式：** JDBC 事件存储与令牌存储、16 段的 tracking processor、一个缓存，每 100 个事件一个快照。
- **Wow 关闭发布**，因为 Axon 不发布任何东西；两侧都是 10 s 超时。
- **噪声：** 两侧在同一批测量中交替运行，W A A W；落在一侧自身 A/A 波动之内的差别称为持平。
- **正确性：** 每次会话之后都检查其数据库；数据有误的一侧不参与比较。

在工作站上，在它自己的一批测量中，每个区间是 Wow 的速率除以 Axon 的，画在两侧自身波动的范围之内；空心区间为持平：

<PerfFigure name="m5max-axon" />

没有比较的：调优过的 Axon（Disruptor 命令总线、批处理）、Axon 5、Axon Server，以及开启 Kafka 的 Wow。

## 自己运行 {#run-it-yourself}

在你自己的机器上，需要 Docker 与 JDK 25：

```bash
test/benchmarks/harness/bench.sh build
test/benchmarks/harness/bench.sh up --backend=postgres --accounts=100000 --prime
test/benchmarks/harness/bench.sh saturate --reuse --backend=postgres --accounts=100000 --scenario=E1 --sweep
test/benchmarks/harness/bench.sh down
```

在 GitHub 的 runner 上：`gh workflow run bench.yml -f tier=L4 -f head_ref=<tag>`。所有选项见[基准测试 README](https://github.com/Ahoo-Wang/Wow/tree/main/test/benchmarks)。

## 限制在哪里 {#where-the-limits-are}

| 限制 | 怎么办 |
| --- | --- |
| 一个数据库承载所有节点 | 更快或更少共享的数据库；MongoDB 分片；聚合类型放在不同的存储上 |
| 一个热点聚合（[见上](#a-hot-aggregate)） | 建模时让负载分散到多个聚合上 |
| 轻负载延迟取决于磁盘同步 | 同步又快又稳的存储 |
| 一个聚合类型的日志在一个数据库上 | 计划在 10.x 中解决 |
| 每个事件的字节数比 Axon 多 | 让发了两次的命令只处理一次的代价 |
| 准入看不到订阅的队列 | 按可持续速率规划，而不是峰值 |

以及测量本身的限制：数据库、负载生成器与节点共用一台机器；工作站的数字都是单次运行；以及没有在多台机器上测量集群。
