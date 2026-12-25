---
title: 容量规划
description: 由 GCP 独立虚拟机上的可持续速率、单位成本、存储占用、磁盘同步校准、生态组件开销与多机水平扩展，把负载换算成部署；每个数字都由已提交的基准报告生成。
outline: deep
---

# 容量规划

::: tip 容量速览（GCP C3 独立虚拟机，全量持久性开启）
- **单节点（`c3-standard-8`，开环可持续速率，`p99 ≤ 200 ms`）：** PostgreSQL 17 可持续承载 **9,650/s** 写入（E1）、**2,700/s** Saga 链（E3）与 **27,500/s** 点查（E4）；MongoDB 8.0 可持续承载 **9,350/s** E1、**2,550/s** E3 与 **38,000/s** E4。闭环单节点峰值可达 PG **28.8k–50.3k/s**、MongoDB **26.0k/s**。
- **多节点与 Sink：** 3 节点在普通轮询负载均衡下 PG E1 持续吞吐达 **57.9k–81.1k/s**；Elasticsearch 与 ClickHouse Sink 在 **8,000/s** 下保持 **0 积压**（突发 13.8k–15.9k/s）；每新增一个投影仅增加 **+10.6 µs/op** 节点 CPU，数据库 CPU 增量近乎为 **0**。
- **估算经验：** 先取[开环可持续速率](#sustainable-open-loop)代入[节点公式](#formulas)（按 60% 利用率 + N+1 冗余），再按[每加一个节点能多得多少](#round-robin-yield)折算多节点轮询转发损耗。
:::

本页把你的负载换算成部署：需要多少节点、多少数据库能力、存储与生态 Sink 的开销，以及加节点从哪里开始不再有用。页中的结果表格与行内核心数字由已提交的基准报告生成，其他指标引自同一批报告；[每加一个节点能多得多少](#round-robin-yield)里的比值由它们算出，文档的测试会逐一核对。每个结果都注明测量所用的构建、CPU 与 JDK。Wow 怎样处理一条命令、与别的框架相比如何，见[性能](../guide/performance)；节点在负载下做什么，见[伸缩与容量](./scaling)。

- **四项输入、每个聚合的存储与单位成本、可持续速率、磁盘与生态校准、上限，然后是公式。**
- **所有数字均来自 GCP C3 独立虚拟机**（`Intel(R) Xeon(R) Platinum 8481C`），每个 Wow 节点、数据库、Kafka、可选 Sink 与压测客户端各占独立 VM，通过单可用区 VPC 通信（约 0.22 ms RTT）。[数字何时适用](#transfer)说明它们何时对你的环境成立，以及怎样测出你自己的数字。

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

标准测试使用 `c3-standard-8`（8 vCPU，31 GiB，`-Xms4g -Xmx4g`）运行每个 Wow 节点，`c3-standard-8-lssd`（2×375 GiB 本地 NVMe RAID-0；PostgreSQL 17 开启 `synchronous_commit=on`、`full_page_writes=on`、`fsync=on`，MongoDB 8.0.38 开启 `w:majority, j:true`）运行存储与 Kafka（`acks=all`），`c3-highcpu-22`（22 vCPU）运行压测客户端，全部采用 **clean** 测量模式（全新预热数据库、每次运行前清空队列且 `anomalies=[]`，区别于长期老化稳态）。

## 1. 你的四项输入 {#inputs}

| 输入 | 要准备什么 |
| --- | --- |
| 速率 | 最忙的一小时里每秒的命令数，按种类分：写入、Saga 步骤、按 id 读取、列表 |
| 聚合 | 共有多少个，一小时内访问多少个（热集） |
| 历史 | 每天的提交数，以及日志保留多久（默认永久） |
| 大小 | 一个状态的大小，以及一条命令的事件大小 |

## 2. 每个聚合的存储与单位成本 {#storage}

**每个聚合，小事件（含索引）：**

- **PostgreSQL 17**（`gcp-axon-peak-e1` 会话，构建 <!-- perf:gcp-axon/footprint.gcp-axon-peak-e1.wow:commit -->`826f205a09`<!-- /perf -->，<!-- perf:gcp-axon/footprint.gcp-axon-peak-e1.wow:cpu -->Xeon 8481C<!-- /perf -->）：日志中的一个事件占 <!-- perf:gcp-axon/footprint.gcp-axon-peak-e1.wow:bytesPerEvent.0 -->591<!-- /perf --> 字节（在 [gcp-capacity](https://github.com/Ahoo-Wang/Wow/blob/main/test/benchmarks/results/reports/gcp-capacity.md) 完整 `cost-1` 混合负载后为 `645.8 B`，其中索引 `160.7 B`）；一个快照（原地重写）占 <!-- perf:gcp-axon/footprint.gcp-axon-peak-e1.wow:bytesPerSnapshot.0 -->385<!-- /perf --> 字节（`gcp-axon` 均值 `385.2 B`；`gcp-capacity` `cost-1` 后 `370.7 B`）。
- **MongoDB 8.0.38**（WiredTiger Snappy 压缩，[gcp-capacity](https://github.com/Ahoo-Wang/Wow/blob/main/test/benchmarks/results/reports/gcp-capacity.md)）：每个事件逻辑大小 **632.4 B** / 落盘 **332.3 B**（含索引）；每个快照逻辑大小 **373.9 B** / 落盘 **220.2 B**。

### 每条命令的单位成本 {#unit-costs}

一条命令在给定速率下的成本：节点、数据库与 Kafka 的 CPU，以及数据库的提交数与 WAL 字节；每行来自两次 clean 重复运行（0 失败，0 丢行）：

<!-- performance:begin capacity-costs -->
<!-- 由 .github/scripts/docs-capacity.mjs 依据容量报告的 headline.json 生成；用 `pnpm docs:reference` 重新生成。请勿手改。 -->

Xeon 8481C，JDK 25.0.5.1+2，构建 `fdbd9dd709`；GCP 独立虚拟机：每个 Wow 节点、存储、Kafka 与压测客户端各占独立 VM，通过 VPC 网络通信（load c3-highcpu-22, app c3-standard-8, store c3-standard-8-lssd, bus c3-standard-8-lssd，Local NVMe SSD (RAID-0, 2x375 GiB)，VPC RTT 0.22 ms，连接池 10）。
每条命令的 CPU 毫秒数，取测量窗口内的值；每条命令的提交数与 WAL 字节取自存储自身的计数器（PostgreSQL 的 `xact_commit` 与 `wal_bytes`，MongoDB 的 `transactions_committed`；MongoDB 不计日志字节数）。一行有两次读数时给出其范围。这些运行的延迟不引用：同一构建的两次读数之间，给定速率下的 p99 有变动。

| 存储 | 场景 | 速率 | 读数 | 节点 | 数据库 | Kafka | 三者合计 | 提交数 | WAL 字节 |
| --- | --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| PostgreSQL | E1 写入 | 4,500/s | 2 | 0.803–0.83 | 0.335–0.343 | 0.014 | 1.16–1.18 | 2.36–2.44 | 1,250–1,257 |
| PostgreSQL | E2 写入后读取 | 4,200/s | 2 | 1.153–1.195 | 0.475–0.481 | 0.013 | 1.648–1.683 | 4.41–4.46 | 1,477–1,480 |
| PostgreSQL | E3 Saga 一步 | 1,350/s | 2 | 2.172–2.385 | 1.079–1.118 | 0.037–0.039 | 3.329–3.501 | 7.55–7.89 | 4,483–4,507 |
| PostgreSQL | E1，大负载 | 1,000/s | 2 | 1.28–1.397 | 0.635–0.688 | 0.045–0.046 | 1.961–2.13 | 4.29–4.3 | 13,820–13,873 |
| PostgreSQL | 混合 | 2,000/s | 2 | 0.759–0.794 | 0.242–0.245 | 0.014–0.016 | 1.02–1.051 | 3.16–3.2 | 657–662 |
| MongoDB | E1 写入 | 4,500/s | 2 | 0.53–0.533 | 0.346–0.348 | 0.012 | 0.889–0.891 | 1.74–1.75 | - |
| MongoDB | E2 写入后读取 | 4,200/s | 2 | 0.891–0.897 | 0.523–0.526 | 0.013 | 1.426–1.436 | 1.78–1.79 | - |
| MongoDB | E3 Saga 一步 | 1,250/s | 2 | 1.432–1.453 | 1.226–1.268 | 0.038–0.04 | 2.698–2.759 | 5.6–5.61 | - |
| MongoDB | E1，大负载 | 1,000/s | 2 | 1.129–1.138 | 0.998–1.026 | 0.04–0.043 | 2.167–2.207 | 3.89–3.93 | - |
| MongoDB | 混合 | 2,000/s | 2 | 0.673–0.686 | 0.51–0.524 | 0.014 | 1.197–1.224 | 1.97–1.98 | - |
<!-- performance:end -->

这些每条命令的提交数与 WAL 字节，当时按压测工具所用的命令数相除，而那个命令数覆盖的时间段长于计数器读数的时间段，所以最多偏高约 11%；下一次测量会更正它们，原始结果里也没有不重测就能更正的数据。

### 存储介质校准：Hyperdisk Balanced 对比本地 NVMe SSD {#storage-calibration}

在 PostgreSQL 17（`synchronous_commit=on`、`full_page_writes=on`、`fsync=on`）配置下，对比挂载云盘 **Hyperdisk Balanced**（`200 GiB、10,000 IOPS、500 MB/s`，`c3-standard-8`）与 **本地 NVMe SSD**（`2×375 GiB RAID-0`，`c3-standard-8-lssd`）：

<!-- performance:begin capacity-hyperdisk -->
<!-- 由 .github/scripts/docs-capacity.mjs 依据容量报告的 headline.json 生成；用 `pnpm docs:reference` 重新生成。请勿手改。 -->

Xeon 8481C，JDK 25.0.5.1+2，构建 `fdbd9dd709`；GCP 独立虚拟机：每个 Wow 节点、存储、Kafka 与压测客户端各占独立 VM，通过 VPC 网络通信（load c3-highcpu-22, app c3-standard-8, store c3-standard-8 / c3-standard-8-lssd, bus c3-standard-8-lssd，Hyperdisk Balanced 对比 本地 NVMe SSD，VPC RTT 0.22 ms，连接池 10）。
相同 C3 虚拟机与持久性配置下对比本地 NVMe SSD 与 Hyperdisk Balanced，单独衡量磁盘延迟与 fsync 代价。

| 存储 | 存储介质 | 场景 | 速率 | 吞吐 | p50 | p99 | 每条命令 CPU | WAL 字节 |
| --- | --- | --- | ---: | ---: | ---: | ---: | ---: | ---: |
| PostgreSQL | Hyperdisk Balanced | E1 写入 | 4,000/s | 4,000/s | 2.7 ms | 8.1 ms | 1.08 ms | 1,251 |
| PostgreSQL | 本地 NVMe SSD | E1 写入 | 4,000/s | 4,000/s | 1.69 ms | 8.64 ms | 1.269 ms | 1,255 |
| PostgreSQL | Hyperdisk Balanced | E3 Saga 一步 | 1,500/s | 1,500/s | 5.73 ms | 19.07 ms | 2.723 ms | 4,471 |
| PostgreSQL | 本地 NVMe SSD | E3 Saga 一步 | 1,500/s | 1,500/s | 3.84 ms | 21.76 ms | 3.039 ms | 4,353 |
<!-- performance:end -->

这些每条命令的 WAL 字节，当时按压测工具所用的命令数相除，而那个命令数覆盖的时间段长于计数器读数的时间段，所以最多偏高约 11%；下一次测量会更正它们，原始结果里也没有不重测就能更正的数据。

平均 `wal_sync` 耗时由 **0.156 ms**（本地 NVMe）升至 **0.645 ms**（Hyperdisk Balanced），使上表 E1 p50 增加 `+1.01 ms`（两轮校准均值 `+0.99 ms`）、E3 p50 增加 `+1.89 ms`（两轮均值 `+1.86 ms`），但凭借组提交仍保持相近的突发峰值（E1 `17,894/s`、E3 `6,307/s`）。

### 订阅、Sink 与空闲存储开销 {#ecosystem}

在 GCP C3 独立虚拟机上实测（构建 <!-- perf:gcp-capacity/light.postgres.50:commit -->`fdbd9dd709`<!-- /perf -->，见 [gcp-capacity](https://github.com/Ahoo-Wang/Wow/blob/main/test/benchmarks/results/reports/gcp-capacity.md) 与 [gcp-idle](https://github.com/Ahoo-Wang/Wow/blob/main/test/benchmarks/results/reports/gcp-idle.md)）：

| 组件 | 负载 | 实测开销 / 上限 | 说明 |
| --- | --- | --- | --- |
| 订阅（`0 → 8` 个投影） | E1 @ 4,000/s | 每增加 1 个投影节点 CPU **+10.6 µs/op**、内存分配 **+3.06 KB/op**；PG CPU 增量 **~0.000 ms/op** | 回文顺序 `0,1,2,4,8,8,4,2,1,0` 验证共享 tail 读取 |
| Elasticsearch 9.2.6 Sink | E1 1k–8k/s + 突发 | 8,000/s 以内 **0 积压**；ES CPU 平稳在 **30.8–35.9%**；突发 **13,802/s**；落盘 **212.2 B/commit** | 自适应 `_bulk` 批处理（`2.70M` 提交占 `573.8 MB`） |
| ClickHouse 25.3 Sink 与数据集 | E1 1k–8k/s + 突发 + ABBA | 8,000/s 以内 **0 积压**；CH CPU **10.5% → 60.5%**；突发 **15,867/s**；**41.2 B/row**（ZSTD+Delta **9.41×** 压缩） | `access-dataset-ch` ABBA（2,400 次查询，0 错误）：dataset 对比 claims `list 2.22×`、`count 4.04×`、`aggregate 3.72×` |
| 空闲节点存储轮询（1N / 3N） | 100 账户，空闲 60 s | PG **+0.11% / +0.43%** 核（`15.48 / 46.17 stmt/s`）；Mongo **+0.18% / +1.18%** 核（`8.66 / 25.84 query/s`） | 精确 `2.98×` 线性增长（日志计数器读 `2.3 → 6.9/s`） |

**仍未测：** 每个缓存的领域状态占用的 JVM 堆字节数（取决于你的聚合状态对象图）。

## 3. 可持续速率 {#sustainable}

p99 保持在 200 ms 以内且没有错误的最高速率：GCP C3 独立虚拟机上闭环扫描的最佳一步。

<!-- performance:begin snapshots -->
<!-- 由 .github/scripts/docs-performance.mjs 依据各报告的 headline.json 生成；用 `pnpm docs:reference` 重新生成。请勿手改。 -->

每个数字都来自其所在行注明的构建、JDK 与机器。各场景见[测了什么](#what-was-measured)。

**GCP C3（Intel Xeon Platinum 8481C），独立虚拟机，本地 NVMe SSD，单可用区 VPC**：[gcp-snapshot](https://github.com/Ahoo-Wang/Wow/blob/main/test/benchmarks/results/reports/gcp-snapshot.md)，构建 `826f205a09`。

拓扑: multi-vm，可用区: us-central1-a / us-central1-c (single-zone VPC)，虚拟机: load=c3-highcpu-22, app=c3-standard-8, store=c3-standard-8-lssd, bus=c3-standard-8-lssd，VPC RTT: 0.22 ms，存储: Local NVMe SSD (RAID-0, 2x375 GiB)，持久性: postgres=synchronous_commit=on, full_page_writes=on, fsync=on, mongo=w:majority, j:true, kafka=acks=all，连接池: 10，副本拓扑: 1-node store + 1-broker KRaft Kafka

| 存储 | 节点 | 场景 | 键 | 峰值 | 可持续 | CPU、JDK、构建 |
| --- | ---: | --- | --- | --- | --- | --- |
| PostgreSQL | 一个 | E1 | 均匀 | 28,784.5/s，512 个客户端 | 28,784.5/s，512 个客户端，p99 55 ms | Xeon 8481C，JDK 25.0.5.1+2，`826f205a09` |
| PostgreSQL | 一个 | E1 | Zipf | 19,457.7/s，512 个客户端 | 19,457.7/s，512 个客户端，p99 142.3 ms | Xeon 8481C，JDK 25.0.5.1+2，`826f205a09` |
| PostgreSQL | 一个 | E1 | 单个热点账户 | 15,606.7/s，128 个客户端 | 15,606.7/s，128 个客户端，p99 22.8 ms | Xeon 8481C，JDK 25.0.5.1+2，`826f205a09` |
| PostgreSQL | 一个 | E3 | 均匀 | 8,685.9/s，512 个客户端 | 8,685.9/s，512 个客户端，p99 104.4 ms | Xeon 8481C，JDK 25.0.5.1+2，`826f205a09` |
| MongoDB | 一个 | E1 | 均匀 | 25,997.3/s，2,048 个客户端 | 25,997.3/s，2,048 个客户端，p99 170 ms | Xeon 8481C，JDK 25.0.5.1+2，`826f205a09` |
| MongoDB | 一个 | E1 | Zipf | 19,024.4/s，512 个客户端 | 19,024.4/s，512 个客户端，p99 142.3 ms | Xeon 8481C，JDK 25.0.5.1+2，`826f205a09` |
| MongoDB | 一个 | E1 | 单个热点账户 | 13,440.6/s，512 个客户端 | 13,440.6/s，512 个客户端，p99 99.3 ms | Xeon 8481C，JDK 25.0.5.1+2，`826f205a09` |
| MongoDB | 一个 | E3 | 均匀 | 7,924.2/s，512 个客户端 | 7,924.2/s，512 个客户端，p99 118.3 ms | Xeon 8481C，JDK 25.0.5.1+2，`826f205a09` |

三个节点运行在独立虚拟机上：每个 Wow 节点、存储、Kafka 与压测客户端各占独立 VM，通过 VPC 网络通信，测量真实多机集群的吞吐与转发开销。

| 存储 | 节点 | 场景 | 键 | 峰值 | 可持续 | CPU、JDK、构建 |
| --- | ---: | --- | --- | --- | --- | --- |
| PostgreSQL | 3 | E1 | 均匀 | 57,856.7/s，2,048 个客户端 | 57,856.7/s，2,048 个客户端，p99 83.5 ms | Xeon 8481C，JDK 25.0.5.1+2，`826f205a09` |
| PostgreSQL | 3 | E3 | 均匀 | 17,302.4/s，2,048 个客户端 | 16,567.8/s，1,024 个客户端，p99 126.5 ms | Xeon 8481C，JDK 25.0.5.1+2，`826f205a09` |
| MongoDB | 3 | E1 | 均匀 | 30,773.8/s，2,048 个客户端 | 30,773.8/s，2,048 个客户端，p99 145.4 ms | Xeon 8481C，JDK 25.0.5.1+2，`826f205a09` |
| MongoDB | 3 | E3 | 均匀 | 8,291.7/s，1,024 个客户端 | 8,291.7/s，1,024 个客户端，p99 199.7 ms | Xeon 8481C，JDK 25.0.5.1+2，`826f205a09` |
<!-- performance:end -->

上表 MongoDB 的数值测于设置了分配器变量的镜像（`GLIBC_TUNABLES=glibc.pthread.rseq=1`，与部署清单相同）。在原生 Linux x86_64（`Intel Xeon Platinum 8481C`，历史 `fdbd9dd709` 校准）上实测验证：原样 `mongo:8.0.38` 镜像（`rseq=0`）会使单节点均匀 E1 峰值下降 45.6%（9,772.0/s 对比均值 17,973.2/s）（[#8681](https://github.com/Ahoo-Wang/Wow/issues/8681)，[MongoDB 8.0 的内存分配器](./mongodb#mongodb-8-0-s-allocator)）。

### 开环下的可持续速率 {#sustainable-open-loop}

用固定给定速率的开环二分查找得出（与上方的闭环扫描不可直接比较）：

<!-- performance:begin capacity-sustainable -->
<!-- 由 .github/scripts/docs-capacity.mjs 依据容量报告的 headline.json 生成；用 `pnpm docs:reference` 重新生成。请勿手改。 -->

Xeon 8481C，JDK 25.0.5.1+2，构建 `fdbd9dd709`；GCP 独立虚拟机：每个 Wow 节点、存储、Kafka 与压测客户端各占独立 VM，通过 VPC 网络通信（load c3-highcpu-22, app c3-standard-8, store c3-standard-8-lssd, bus c3-standard-8-lssd，Local NVMe SSD (RAID-0, 2x375 GiB)，VPC RTT 0.22 ms，连接池 10）。
开环，二分查找：错误不超过 1% 且 p99 不超过 200 ms 的最高给定速率。与 E1、E3 的闭环表不可比较。

| 存储 | 场景 | 可持续速率 | p50 | p99 | 每条命令 CPU |
| --- | --- | ---: | ---: | ---: | ---: |
| PostgreSQL | E1 写入 | 9,650/s | 9.34 ms | 174.08 ms | 0.814 ms |
| PostgreSQL | E2 写入后读取 | 8,750/s | 8.38 ms | 79.87 ms | 1.016 ms |
| PostgreSQL | E3 Saga 一步 | 2,700/s | 7.17 ms | 76.29 ms | 2.172 ms |
| PostgreSQL | E4 单点读取 | 27,500/s | 0.7 ms | 7.97 ms | 0.3 ms |
| MongoDB | E1 写入 | 9,350/s | 4.58 ms | 72.19 ms | 0.658 ms |
| MongoDB | E2 写入后读取 | 8,000/s | 16.25 ms | 146.43 ms | 1.081 ms |
| MongoDB | E3 Saga 一步 | 2,550/s | 8.89 ms | 123.39 ms | 1.988 ms |
| MongoDB | E4 单点读取 | 38,000/s | 54.78 ms | 176.13 ms | 0.268 ms |
<!-- performance:end -->

## 4. 上限 {#ceilings}

加节点也提不高的限制。

| 上限 | 测得的情况 | 到达时怎么办 |
| --- | --- | --- |
| 单个聚合 | GCP 独立虚拟机上单一热点账户零错误持续达 <!-- perf:gcp-snapshot/sweep.postgres.1.e1-hot-sweep:value -->15,606.7/s<!-- /perf -->（PostgreSQL）与 <!-- perf:gcp-snapshot/sweep.mongo.1.e1-hot-sweep:value -->13,440.6/s<!-- /perf -->（MongoDB）（构建 <!-- perf:gcp-snapshot/sweep.postgres.1.e1-hot-sweep:commit -->`826f205a09`<!-- /perf -->，<!-- perf:gcp-snapshot/sweep.postgres.1.e1-hot-sweep:cpu -->Xeon 8481C<!-- /perf -->） | 把负载分散到多个聚合 |
| 一个分区承载许多聚合 | 未测 | 在首次部署前选定分区数（[节点与分区](./scaling#nodes-and-partitions)） |
| 数据库 | 它在每条命令上消耗的 CPU（[每条命令的单位成本](#unit-costs)给出了独立虚拟机的实测值；请在你自己的硬件与负载上实测） | 更大或更少共享的数据库；MongoDB 分片；把另一种聚合的日志放到另一个存储上 |
| 连接 | 不是测量值：每个节点的连接池，再加一个池，不超过 `max_connections` | [确定连接池大小](./postgresql#size-the-pools) |
| 下游写入（Sink） | ES 9.2.6 与 ClickHouse 25.3 在 8,000/s 以内 0 积压（突发 13.8k–15.9k/s），与节点共享 tail 读取（[生态开销](#ecosystem)） | 为 Sink 存储分配独立 IOPS/CPU；积压升高时调大批次 |
| 落后的订阅 | 框架开销为每个投影 +10.6 µs/op（几乎不增数据库 CPU）；观察 `wow.subscription.backlog` | 更快的处理器，或更多节点（[订阅](./scaling#subscriptions)） |

## 5. 从输入到部署 {#formulas}

- **节点数** = ⌈Σ 速率 ÷（它在单节点上的可持续速率 × 0.6）⌉，使每个节点运行在其可持续速率的 60% 左右，再加一个，使失去的节点的分区能容纳在其余节点上。速率取自[开环表](#sustainable-open-loop)：它的负载按固定速率到达，与服务面对的负载一样。不要取它上方的闭环表：同一场景的单节点数字在那里约高三倍，那是在较新的构建上、由等到应答才发下一条的客户端测得的。公式没有节点间转发这一项；[下一节](#round-robin-yield)说明它漏掉了多少。
- **日志存储** = 每天的事件数 × 每个事件的字节数 × 保留天数；**快照** = 聚合数 × 每个快照的字节数（[第 2 节](#storage)的每个聚合数字）。按事件计，而不是按命令或提交计：一条命令写一个或多个事件，一次提交可以包含多条命令。在基准测试的领域里，一次存款（E1）写一个事件；一笔转账（E3）写四个，发起时两个，入账时一个，确认时一个；大写入写五个约 2 KB 的事件，上面按小事件测得的每个事件字节数不适用于它。
- **堆** = 热集 × 一个缓存状态占用的堆 × 10（状态缓存为堆的十分之一时，见[Wow 推导的设置](./configuration#what-wow-derives)），再加飞行中的命令。
- **分区：** 规则见[节点与分区](./scaling#nodes-and-partitions)。

### 每加一个节点能多得多少 {#round-robin-yield}

节点数公式把 N 个节点算作单节点的 N 倍，而负载均衡器之后的集群承载不到这么多：(N − 1) / N 的命令要多走一跳才到分区属主（[命令发往属主](./scaling#commands-go-to-the-owner)），所有节点又共用一个数据库。下表列出请求按轮询发送时测过的每个集群的可持续速率（[gcp-snapshot](https://github.com/Ahoo-Wang/Wow/blob/main/test/benchmarks/results/reports/gcp-snapshot.md)，构建 <!-- perf:gcp-snapshot/sweep.postgres.3.e1-sweep:commit -->`826f205a09`<!-- /perf -->，<!-- perf:gcp-snapshot/sweep.postgres.3.e1-sweep:cpu -->Xeon 8481C<!-- /perf -->，JDK <!-- perf:gcp-snapshot/sweep.postgres.3.e1-sweep:jdk -->25.0.5.1+2<!-- /perf -->），对比相同存储、连接池与构建下的单节点，两者都来自闭环扫描：

| 存储 | 场景 | 节点数 | 单节点 | 集群 | 集群对单节点 | 每节点 |
| --- | --- | ---: | ---: | ---: | ---: | ---: |
| PostgreSQL，`pool=10`，8 vCPU 存储 VM | E1 | 3 | <!-- perf:gcp-snapshot/sweep.postgres.1.e1-sweep:sustainable.value -->28,784.5/s<!-- /perf --> | <!-- perf:gcp-snapshot/sweep.postgres.3.e1-sweep:sustainable.value -->57,856.7/s<!-- /perf --> | 2.01× | 67% |
| PostgreSQL，`pool=10`，8 vCPU 存储 VM | E3 | 3 | <!-- perf:gcp-snapshot/sweep.postgres.1.e3-sweep:sustainable.value -->8,685.9/s<!-- /perf --> | <!-- perf:gcp-snapshot/sweep.postgres.3.e3-sweep:sustainable.value -->16,567.8/s<!-- /perf --> | 1.91× | 64% |
| PostgreSQL，`pool=32`，8 vCPU 存储 VM | E1 | 3 | <!-- perf:gcp-snapshot/sweep.postgres.1.e1-pool32:sustainable.value -->47,871/s<!-- /perf --> | <!-- perf:gcp-snapshot/sweep.postgres.3.e1-pool32:sustainable.value -->57,766.9/s<!-- /perf --> | 1.21× | 40% |
| PostgreSQL，`pool=32`，8 vCPU 存储 VM | E3 | 3 | <!-- perf:gcp-snapshot/sweep.postgres.1.e3-pool32:sustainable.value -->15,773.7/s<!-- /perf --> | <!-- perf:gcp-snapshot/sweep.postgres.3.e3-pool32:sustainable.value -->17,018.5/s<!-- /perf --> | 1.08× | 36% |
| PostgreSQL，`pool=32`，22 vCPU 存储 VM | E1 | 2 | <!-- perf:gcp-snapshot/scaling.postgres.1.1-node-e1:sustainable.value -->50,259.2/s<!-- /perf --> | <!-- perf:gcp-snapshot/scaling.postgres.2.2-node-e1-rr:sustainable.value -->61,658.3/s<!-- /perf --> | 1.23× | 61% |
| PostgreSQL，`pool=32`，22 vCPU 存储 VM | E1 | 3 | <!-- perf:gcp-snapshot/scaling.postgres.1.1-node-e1:sustainable.value -->50,259.2/s<!-- /perf --> | <!-- perf:gcp-snapshot/scaling.postgres.3.3-node-e1-rr:sustainable.value -->81,136.2/s<!-- /perf --> | 1.61× | 54% |
| PostgreSQL，`pool=32`，22 vCPU 存储 VM | E3 | 2 | <!-- perf:gcp-snapshot/scaling.postgres.1.1-node-e3:sustainable.value -->17,484.6/s<!-- /perf --> | <!-- perf:gcp-snapshot/scaling.postgres.2.2-node-e3-rr:sustainable.value -->17,693.5/s<!-- /perf --> | 1.01× | 51% |
| PostgreSQL，`pool=32`，22 vCPU 存储 VM | E3 | 3 | <!-- perf:gcp-snapshot/scaling.postgres.1.1-node-e3:sustainable.value -->17,484.6/s<!-- /perf --> | <!-- perf:gcp-snapshot/scaling.postgres.3.3-node-e3-rr:sustainable.value -->21,443.7/s<!-- /perf --> | 1.23× | 41% |
| MongoDB，8 vCPU 存储 VM | E1 | 3 | <!-- perf:gcp-snapshot/sweep.mongo.1.e1-sweep:sustainable.value -->25,997.3/s<!-- /perf --> | <!-- perf:gcp-snapshot/sweep.mongo.3.e1-sweep:sustainable.value -->30,773.8/s<!-- /perf --> | 1.18× | 39% |
| MongoDB，8 vCPU 存储 VM | E3 | 3 | <!-- perf:gcp-snapshot/sweep.mongo.1.e3-sweep:sustainable.value -->7,924.2/s<!-- /perf --> | <!-- perf:gcp-snapshot/sweep.mongo.3.e3-sweep:sustainable.value -->8,291.7/s<!-- /perf --> | 1.05× | 35% |

- **要让每个节点保持在 60%，把公式得出的节点数（不含多加的那一个）除以每节点产出，** 取与你的存储、连接池、场景和节点数最接近的一行。该产出低于 60% 而又不做这一步时，公式规划的负载高于实测集群的承载。
- **产出与单节点速率要取自同一连接池大小。** `pool=10` 的两行偏高，是因为十个连接限制了单节点，不是因为三个节点做得更多：在 8 vCPU 的 PostgreSQL 存储上，三个节点用哪种连接池都持续在大致相同的速率，那是该存储的上限。[开环表](#sustainable-open-loop)是在 `pool=10` 下测的；如果你用 32，即生产的起点（[确定连接池大小](./postgresql#size-the-pools)），请在 32 下实测一个节点，再用 `pool=32` 的行。
- **产出里也包含数据库的份额。** 数据库是瓶颈时（[第 6 节](#where-it-stops)），无论怎样相除，再加节点也没有用。
- **敲定节点数之前先实测你自己的集群：** 三个节点以上没有做过轮询测试，而且节点越多，每节点产出越低。

## 6. 在哪里不再扩展 {#where-it-stops}

加节点能提高吞吐，直到节点间转发耗尽应用 CPU，或数据库满载。

- **实测水平扩展（`T2-Scale`）：** 1、2、3 个 `c3-standard-8` Wow 节点（`pool=32`）对接一台 22 vCPU `c3-standard-22-lssd` PostgreSQL 17 存储（4×375 GiB 本地 NVMe RAID-0）：

<!-- performance:begin gcp-scaling -->
<!-- 由 .github/scripts/docs-performance.mjs 依据各报告的 headline.json 生成；用 `pnpm docs:reference` 重新生成。请勿手改。 -->

**GCP C3（Intel Xeon Platinum 8481C），独立虚拟机，本地 NVMe SSD，单可用区 VPC**：[gcp-snapshot](https://github.com/Ahoo-Wang/Wow/blob/main/test/benchmarks/results/reports/gcp-snapshot.md)，构建 `826f205a09`。

拓扑: multi-vm，可用区: us-central1-a / us-central1-c (single-zone VPC)，虚拟机: load=c3-highcpu-22, app=c3-standard-8, store=c3-standard-22-lssd, bus=c3-standard-8-lssd，VPC RTT: 0.22 ms，存储: Local NVMe SSD (RAID-0, 4×375 GiB)，持久性: postgres=synchronous_commit=on, full_page_writes=on, fsync=on, kafka=acks=all，连接池: 32，副本拓扑: 1-node store + 1-broker KRaft Kafka

GCP 独立虚拟机上的水平扩展（1、2、3 个 Wow 节点对接 22 vCPU PostgreSQL 17 存储 VM，均匀键，`pool=32`），对比盲目轮询转发与分区感知零转发直连路由。“零错误峰值”列记录最高零错误闭环档位（更高的 `<=1%` 429 峰值在下文说明）。

| 存储 | 节点 | 场景 | 路由 | 零错误峰值 | 可持续 | 加速比 | CPU、JDK、构建 |
| --- | ---: | --- | --- | --- | --- | ---: | --- |
| PostgreSQL | 一个 | E1 | 单节点（零转发） | 50,259.2/s，512 个客户端 | 50,259.2/s，512 个客户端，p99 24.7 ms | 1.00× | Xeon 8481C，JDK 25.0.5.1+2，`826f205a09` |
| PostgreSQL | 2 | E1 | 轮询转发 | 61,658.3/s，1,024 个客户端 | 61,658.3/s，1,024 个客户端，p99 53.2 ms | 1.23× | Xeon 8481C，JDK 25.0.5.1+2，`826f205a09` |
| PostgreSQL | 2 | E1 | 分区感知直连 | 93,913.5/s，4,096 个客户端 | 93,913.5/s，4,096 个客户端，p99 120.8 ms | 1.87× | Xeon 8481C，JDK 25.0.5.1+2，`826f205a09` |
| PostgreSQL | 3 | E1 | 轮询转发 | 81,136.2/s，2,048 个客户端 | 81,136.2/s，2,048 个客户端，p99 63.2 ms | 1.61× | Xeon 8481C，JDK 25.0.5.1+2，`826f205a09` |
| PostgreSQL | 3 | E1 | 分区感知直连 | 132,088.6/s，4,096 个客户端 | 132,088.6/s，4,096 个客户端，p99 77.8 ms | 2.63× | Xeon 8481C，JDK 25.0.5.1+2，`826f205a09` |
| PostgreSQL | 一个 | E3 | 单节点（零转发） | 17,484.6/s，2,048 个客户端 | 17,484.6/s，2,048 个客户端，p99 199.7 ms | 1.00× | Xeon 8481C，JDK 25.0.5.1+2，`826f205a09` |
| PostgreSQL | 2 | E3 | 轮询转发 | 17,693.5/s，512 个客户端 | 17,693.5/s，512 个客户端，p99 66.6 ms | 1.01× | Xeon 8481C，JDK 25.0.5.1+2，`826f205a09` |
| PostgreSQL | 2 | E3 | 分区感知直连 | 21,446.9/s，512 个客户端 | 21,446.9/s，512 个客户端，p99 56.6 ms | 1.23× | Xeon 8481C，JDK 25.0.5.1+2，`826f205a09` |
| PostgreSQL | 3 | E3 | 轮询转发 | 21,443.7/s，1,024 个客户端 | 21,443.7/s，1,024 个客户端，p99 151.6 ms | 1.23× | Xeon 8481C，JDK 25.0.5.1+2，`826f205a09` |
| PostgreSQL | 3 | E3 | 分区感知直连 | 31,585.3/s，2,048 个客户端 | 31,585.3/s，2,048 个客户端，p99 163.8 ms | 1.81× | Xeon 8481C，JDK 25.0.5.1+2，`826f205a09` |
<!-- performance:end -->

- **按哪些行规划：** 按“轮询转发”各行，它们是负载均衡器之后的部署所能达到的。“分区感知直连”各行是上界，由压测端路由：它复现 Wow 自己的分区分配，把每条客户端命令直接发给拥有其分区的节点。E1 因此没有命令需要转发，表格说明里的“零转发直连”只对 E1 成立。E3 中客户端只发出一笔转账的第一条命令；Saga 派生的两条（对方账户的入账与本账户的确认）在分区归别的节点时仍要转发。Wow 目前发布的组件都不这样路由，在七层负载均衡器上按聚合 ID 做哈希也做不到（[命令发往属主](./scaling#commands-go-to-the-owner)）。
- **转发、合并写入与分区均衡上界（Wave 5 `#9644`，统一构建 <!-- perf:gcp-snapshot/scaling.postgres.1.1-node-e1:commit -->`826f205a09`<!-- /perf -->）：** 单分区 PostgreSQL `UNNEST` 批量追加（`ARRAYS_ABOVE` `64 → 8`）、无锁 `LeaderBatches` 与 `AggregateLanes` 优化、流式集群/传输编解码、直连 Reactor Netty `FastCommandHandler` 入口（此后已移除）、UTF-8 状态复用、有界负载 HRW 精确分区（`64` / `32/32` / `22/21/21`）以及 `PartitionAppendQueue` 自适应突发合并写入（`pool=32` 下 `2 → 8`），将单节点 PG+Kafka E1 推升至零错误峰值 **<!-- perf:gcp-snapshot/scaling.postgres.1.1-node-e1:value -->50,259.2/s<!-- /perf -->**（p99 <!-- perf:gcp-snapshot/scaling.postgres.1.1-node-e1:sustainable.p99Ms -->24.7 ms<!-- /perf -->，`c=4,096` 内零错误、0 `stateRebuilt`），单节点 E3 达零错误峰值及可持续 **<!-- perf:gcp-snapshot/scaling.postgres.1.1-node-e3:value -->17,484.6/s<!-- /perf -->**（p99 <!-- perf:gcp-snapshot/scaling.postgres.1.1-node-e3:sustainable.p99Ms -->199.7 ms<!-- /perf -->）。两节点由压测端路由，达 E1 **<!-- perf:gcp-snapshot/scaling.postgres.2.2-node-e1-pa:value -->93,913.5/s<!-- /perf -->**（<!-- perf:gcp-snapshot/scaling.postgres.2.2-node-e1-pa:speedup -->1.87×<!-- /perf -->）与 E3 **<!-- perf:gcp-snapshot/scaling.postgres.2.2-node-e3-pa:value -->21,446.9/s<!-- /perf -->**（<!-- perf:gcp-snapshot/scaling.postgres.2.2-node-e3-pa:speedup -->1.23×<!-- /perf -->），全部 13 档零错误。盲目轮询将 3 节点推至 E1 零错误峰值 **<!-- perf:gcp-snapshot/scaling.postgres.3.3-node-e1-rr:value -->81,136.2/s<!-- /perf -->**（<!-- perf:gcp-snapshot/scaling.postgres.3.3-node-e1-rr:speedup -->1.61×<!-- /perf -->）与 E3 零错误峰值 **<!-- perf:gcp-snapshot/scaling.postgres.3.3-node-e3-rr:value -->21,443.7/s<!-- /perf -->**（<!-- perf:gcp-snapshot/scaling.postgres.3.3-node-e3-rr:speedup -->1.23×<!-- /perf -->；`c=2,048` 下 `<=1%` 峰值 `23,920.4/s`，含 `0.06%` 429，`1.37×`），其中 `(N-1)/N`（3 节点为 66.7%）的命令支付一次跨节点 HTTP 转发。由压测端把每条客户端命令直接发给分区属主时，E1 没有命令支付这一跳（E3 一笔转账派生的两条命令在分区归别的节点时仍要支付），3 节点触达 24 vCPU 应用上限，即上界：E1 零错误峰值 **<!-- perf:gcp-snapshot/scaling.postgres.3.3-node-e1-pa:value -->132,088.6/s<!-- /perf -->**（<!-- perf:gcp-snapshot/scaling.postgres.3.3-node-e1-pa:speedup -->2.63×<!-- /perf -->，p99 <!-- perf:gcp-snapshot/scaling.postgres.3.3-node-e1-pa:sustainable.p99Ms -->77.8 ms<!-- /perf -->，`--http-clients=32`；`--http-clients=24` 为 `131,169.8/s` / `2.61×`；应用 CPU `85–90%` / `0.159 ms/op`，22 vCPU PG 降至 `74.2–75.5%` / `0.124 ms/op`）与 E3 零错误峰值 **<!-- perf:gcp-snapshot/scaling.postgres.3.3-node-e3-pa:value -->31,585.3/s<!-- /perf -->**（<!-- perf:gcp-snapshot/scaling.postgres.3.3-node-e3-pa:speedup -->1.81×<!-- /perf -->，p99 <!-- perf:gcp-snapshot/scaling.postgres.3.3-node-e3-pa:sustainable.p99Ms -->163.8 ms<!-- /perf --> 满足可持续线，应用 CPU 95%、PG 仅占 `50–56%`，`c=4,096` 内零错误）。开环下，3 节点分区感知 E1 以零错误持续承载 **25,000/s**（`1,125,000` 次成功 / `0` 失败，`0.358 ms/op`，`41.0 KiB/op`，`3.03 / 2.92 / 2.99` 核，PG 占 24.1% CPU），并在 `<=1%` 准入范围内运行 **50,000/s**（实达 `49,889.6/s`，45 秒中 2 秒出现 `0.22%` / `4,969` 次 `HTTP 429 wow.command.busy` 突发，`0` 次 5xx，`0` 次 generator-overload，`p50 5.28 ms`，`p99 172.03 ms`，`0.230 ms/op`，应用 CPU 47.8%，PG 占 28.1% CPU）与 **70,000/s**（实达 `69,619.0/s`，45 秒中 2–3 秒出现 `0.54%` / `17,146` 次 `HTTP 429 wow.command.busy` 突发，`0` 次 5xx，`0` 次 generator-overload，`p50 9.60 ms`，`p99 168.96 ms`，`0.190 ms/op`，应用 CPU 55.2%，PG 占 33.1% CPU，Kafka 追赶 `0.49 s`），全程 0 `stateRebuilt`、0 `overflow`。
- **数据库上界：** 服务的速率 ≤ 数据库的 CPU ÷ 每条命令的数据库 CPU，由按你自己的速率运行一次得出。超过它，再加节点也没有用；下一步是更大或更少共享的数据库。
- **然后是热点聚合**，无论节点多少，都停在它的上限（[第 4 节](#ceilings)）。
- **然后是一种聚合的日志只在一个数据库上：** 在 PostgreSQL 上它始终在一个数据库里（[那时怎么办](./postgresql#several-databases)）；分片的 MongoDB 集群按分区分散它。

### 单 PostgreSQL 水平扩展上限（4N / 6N / 8N） {#scaleout-ceiling}

将 4、6、8 台 `c3-standard-8` Wow 节点（`pool=32`，每条客户端命令由压测端直接发给分区属主，构建 <!-- perf:gcp-snapshot/scaleout.postgres.8.8-node-e1-pa:commit -->`826f205a09`<!-- /perf -->）对接到单台 44 vCPU `c3-standard-44-lssd` PostgreSQL 17 虚拟机（176 GiB 内存，8×375 GiB 本地 NVMe RAID-0，`synchronous_commit=on`、`full_page_writes=on`、`fsync=on`）与 `n2-highcpu-64` 压测端，测出了未分片 PostgreSQL 17 单主库的真实物理 WAL 上限（与上方 `1N / 2N / 3N` `c3-standard-22-lssd` 表严格分列）。4 到 8 个节点没有做过轮询测试：用这些行为数据库定规模，不要用它们决定负载均衡器之后的节点数。

<!-- performance:begin gcp-scaleout -->
<!-- 由 .github/scripts/docs-performance.mjs 依据各报告的 headline.json 生成；用 `pnpm docs:reference` 重新生成。请勿手改。 -->

**GCP C3（Intel Xeon Platinum 8481C），独立虚拟机，本地 NVMe SSD，单可用区 VPC**：[gcp-snapshot](https://github.com/Ahoo-Wang/Wow/blob/main/test/benchmarks/results/reports/gcp-snapshot.md)，构建 `826f205a09`。

拓扑: multi-vm，可用区: us-central1-c (collocated single-zone VPC)，虚拟机: load=n2-highcpu-64, app=4/6/8×c3-standard-8, store=c3-standard-44-lssd (44 vCPU, 176 GiB), bus=c3-standard-8-lssd，VPC RTT: 0.2 ms，存储: Local NVMe SSD (RAID-0, 8×375 GiB)，持久性: postgres=synchronous_commit=on, full_page_writes=on, fsync=on, kafka=acks=all，连接池: 32，副本拓扑: 1-node 44-vCPU PG 17 + 1-broker KRaft Kafka

GCP 独立虚拟机上的单 PostgreSQL 水平扩展上限（4、6、8 个 `c3-standard-8` Wow 节点，分区感知零转发直连对接单台 44 vCPU PostgreSQL 17 存储 VM，均匀键，`pool=32`）。因存储 VM 从 22 vCPU 翻倍至 44 vCPU（`c3-standard-44-lssd`，8×375 GiB 本地 NVMe RAID-0），本表与上方 `1N / 2N / 3N` 表严格分列；“加速比”按同构建 22 vCPU PG 单节点基线（E1 `50,259.2/s`、E3 `17,484.6/s`）计算。

| 存储 | 节点 | 场景 | 路由 | 零错误峰值 | 可持续（p99≤200ms） | 相对 1N 加速比（22 vCPU PG） | CPU、JDK、构建 |
| --- | ---: | --- | --- | --- | --- | ---: | --- |
| PostgreSQL | 4 | E1 | 分区感知直连 | 165,143.8/s，4,096 个客户端，p99 69.1 ms | 165,143.8/s，4,096 个客户端，p99 69.1 ms | 3.29× | Xeon 8481C，JDK 25.0.5.1+2，`826f205a09` |
| PostgreSQL | 6 | E1 | 分区感知直连 | 223,389.3/s，8,192 个客户端，p99 87 ms | 223,389.3/s，8,192 个客户端，p99 87 ms | 4.44× | Xeon 8481C，JDK 25.0.5.1+2，`826f205a09` |
| PostgreSQL | 8 | E1 | 分区感知直连 | 225,249.7/s，8,192 个客户端，p99 72.7 ms（<=1% 峰值：225,420.1/s，16,384 个客户端，0.52% 429） | 225,249.7/s，8,192 个客户端，p99 72.7 ms | 4.48× | Xeon 8481C，JDK 25.0.5.1+2，`826f205a09` |
| PostgreSQL | 4 | E3 | 分区感知直连 | 39,121.2/s，4,096 个客户端，p99 380.9 ms | 38,873.7/s，2,048 个客户端，p99 115.7 ms | 2.24× | Xeon 8481C，JDK 25.0.5.1+2，`826f205a09` |
| PostgreSQL | 6 | E3 | 分区感知直连 | 55,230.5/s，4,096 个客户端，p99 147.5 ms | 55,230.5/s，4,096 个客户端，p99 147.5 ms | 3.16× | Xeon 8481C，JDK 25.0.5.1+2，`826f205a09` |
| PostgreSQL | 8 | E3 | 分区感知直连 | 66,322.2/s，16,384 个客户端，p99 770 ms | 59,517.7/s，4,096 个客户端，p99 143.4 ms | 3.79× | Xeon 8481C，JDK 25.0.5.1+2，`826f205a09` |

**8 节点持续开环运行（分区感知直连 E1，15 s 预热后测量 45 s）**

两轮开环均录得 `0` 次 5xx、`0` 次 `stateRebuilt`/`overflow`，45 秒中有 38–39 秒保持 `p99 ≤ 100 ms`；各自因压测端 G1 GC 发送抖动（`maxSendLagMs`）触发了 2 次持续 1 秒的 `HTTP 429 wow.command.busy` 准入突发。

| 节点 | 场景 | 目标速率 | 实达速率（成功 / 429） | 全局 p50 / p95 / p99 | 中位秒 p50 / p99（≤100 ms 秒数） | 压测端最大发送延迟 |
| ---: | --- | ---: | --- | ---: | ---: | ---: |
| 8 | E1 | 100,000/s | 98,841.4/s (4,447,863 / 52,137 [1.16%]) | 6.62 / 38.4 / 458.75 ms | 6.56 / 30.21 ms (39/45 s) | 73.6 ms |
| 8 | E1 | 150,000/s | 147,981.2/s (6,659,153 / 90,847 [1.35%]) | 14.72 / 57.6 / 184.32 ms | 13.82 / 60.93 ms (38/45 s) | 101.7 ms |
<!-- performance:end -->

- **单 PostgreSQL WAL 墙容量规划指引：** E1 在 6 节点前线性扩展至 <!-- perf:gcp-snapshot/scaleout.postgres.6.6-node-e1-pa:value -->223,389.3/s<!-- /perf -->，并在 8 节点收敛于零错误峰值 <!-- perf:gcp-snapshot/scaleout.postgres.8.8-node-e1-pa:value -->225,249.7/s<!-- /perf -->（p99 <!-- perf:gcp-snapshot/scaleout.postgres.8.8-node-e1-pa:sustainable.p99Ms -->72.7 ms<!-- /perf -->；`<=1%` 峰值 <!-- perf:gcp-snapshot/scaleout.postgres.8.8-node-e1-pa:peakLe1Pct.value -->225,420.1/s<!-- /perf -->），此时 8N 应用集群**仍有约 36% 空闲**（CPU `63.4%`），PostgreSQL 17 CPU 仅 `67.2–67.7%`，真正瓶颈是单库 WAL 串行刷盘（~240 s 扫描内 `wal_write_time + wal_sync_time = 173.3 s`、`635,622` 次 sync、`17.34 GB` WAL、`appendP90 20–28 ms`）。E3（每笔 Saga 追加 3 条已提交事件流 / 日志行，共 4 个领域事件）在 6N 前仍受应用 CPU 约束，一路扩展至 8N 零错误峰值 <!-- perf:gcp-snapshot/scaleout.postgres.8.8-node-e3-pa:value -->66,322.2/s<!-- /perf -->（`c=4,096` 可持续 <!-- perf:gcp-snapshot/scaleout.postgres.8.8-node-e3-pa:sustainable.value -->59,517.7/s<!-- /perf -->、p99 <!-- perf:gcp-snapshot/scaleout.postgres.8.8-node-e3-pa:sustainable.p99Ms -->143.4 ms<!-- /perf -->），折合约 `199k` 已提交事件流/秒（约 `265k` 领域事件/秒），恰好贴近同一 `~200–225k` 单库已提交事件流 WAL 包络线。开环下，8N 在 <!-- perf:gcp-snapshot/scaleout.postgres.8.8-node-e1-open-100k:targetRate -->100,000/s<!-- /perf --> 与 <!-- perf:gcp-snapshot/scaleout.postgres.8.8-node-e1-open-150k:targetRate -->150,000/s<!-- /perf --> 目标下分别实达 <!-- perf:gcp-snapshot/scaleout.postgres.8.8-node-e1-open-100k:value -->98,841.4/s<!-- /perf --> 与 <!-- perf:gcp-snapshot/scaleout.postgres.8.8-node-e1-open-150k:value -->147,981.2/s<!-- /perf -->（应用 CPU `37.6%` / `46.1%`，0 次 5xx，0 `stateRebuilt`，Kafka 追赶 `1.0–1.1 s`；各有 2 次因压测端 GC 发送抖动导致的 1 秒 `429` 突发）。**容量规划准则：** 单台高耐久 PostgreSQL 17 主库（`synchronous_commit=on`、`full_page_writes=on`、本地 NVMe RAID-0）按最高 `~200–225k` 已提交事件流/秒规划；越过该上限后，继续加 Wow 节点只会略降延迟而不再增加吞吐，应把其他聚合类型放到别的服务器上；[一个类型的日志只在一个数据库里](./postgresql#several-databases)。

### 分布式高可用开销 {#ha-overhead}

在单可用区（约 0.22 ms VPC RTT）内为高可用生产集群做容量规划时，按各层实测复制开销独立核算（[`gcp-ha.md`](https://github.com/Ahoo-Wang/Wow/blob/main/test/benchmarks/results/reports/gcp-ha.md)）：

<!-- performance:begin gcp-ha -->
<!-- 由 .github/scripts/docs-performance.mjs 依据各报告的 headline.json 生成；用 `pnpm docs:reference` 重新生成。请勿手改。 -->

**GCP C3（Intel Xeon Platinum 8481C），独立虚拟机，本地 NVMe SSD，单可用区 VPC**：[gcp-ha](https://github.com/Ahoo-Wang/Wow/blob/main/test/benchmarks/results/reports/gcp-ha.md)，构建 `fdbd9dd709`。

拓扑: multi-vm，可用区: us-central1-a (single-zone VPC)，虚拟机: load=c3-highcpu-22, app=c3-standard-8 (x3), store=c3-standard-8-lssd (1-3 nodes), bus=c3-standard-8-lssd (1-3 brokers)，VPC RTT: 0.22 ms，存储: Local NVMe SSD (RAID-0, 2x375 GiB)，持久性: postgres=synchronous_commit=on, full_page_writes=on, fsync=on (sync_state=sync on standby), mongo=w:majority, j:true, kafka=acks=all (RF=3, min.ISR=2 on 3-broker)，连接池: 10，副本拓扑: Decoupled HA axes: 3-broker Kafka RF=3 | 3-member MongoDB RS | PG Primary + Sync Standby

GCP 独立虚拟机（单可用区 VPC）上的解耦分布式高可用对比：每节只改变一层复制配置，保持其余层不变。

**Kafka 总线复制（单 Broker 对比 3 Broker KRaft RF=3）**

固定存储拓扑，仅改变 Kafka Broker 数量与副本因子（`RF=3, min.ISR=2, acks=all`）。

| 存储 | 场景 | 配置 | 持久性 | 速率 / 峰值 | 可持续 | p50 | p99 |
| --- | --- | --- | --- | --- | --- | ---: | ---: |
| PostgreSQL | E1 | 1-broker KRaft Kafka (RF=1, baseline) | synchronous_commit=on, acks=all | 21,975.3/s，256 个客户端 | 21,975.3/s，256 个客户端，p99 45.57 ms | 9.21 ms | 45.57 ms |
| PostgreSQL | E1 | 3-broker KRaft Kafka (RF=3, min.ISR=2) | synchronous_commit=on, acks=all | 23,681.6/s，2,048 个客户端 | 20,659.2/s，256 个客户端，p99 47.62 ms | 9.6 ms | 47.62 ms |
| PostgreSQL | E3 | 1-broker KRaft Kafka (RF=1, baseline) | synchronous_commit=on, acks=all | 7,855.4/s，512 个客户端 | 7,855.4/s，512 个客户端，p99 193.53 ms | 52.73 ms | 193.53 ms |
| PostgreSQL | E3 | 3-broker KRaft Kafka (RF=3, min.ISR=2) | synchronous_commit=on, acks=all | 7,494/s，512 个客户端 | 7,199.3/s，256 个客户端，p99 87.55 ms | 32.26 ms | 87.55 ms |
| PostgreSQL | E1 | 1-broker KRaft Kafka (RF=1, baseline) | synchronous_commit=on, acks=all | 10,000/s，开环 | – | 3.17 ms | 47.97 ms |
| PostgreSQL | E1 | 3-broker KRaft Kafka (RF=3, min.ISR=2) | synchronous_commit=on, acks=all | 10,000/s，开环 | – | 3.05 ms | 27.52 ms |
| PostgreSQL | E3 | 3-broker KRaft Kafka (RF=3, min.ISR=2) | synchronous_commit=on, acks=all | 2,500/s，开环 | – | 5.22 ms | 27.58 ms |

**存储高可用（单节点对比高可用复制）**

固定 Kafka 总线拓扑，对比单机存储与 3 成员 MongoDB 副本集（`w:majority, j:true`）及 PostgreSQL 主库 + 同步备库。

| 存储 | 场景 | 配置 | 持久性 | 速率 / 峰值 | 可持续 | p50 | p99 |
| --- | --- | --- | --- | --- | --- | ---: | ---: |
| MongoDB | E1 | 1-member MongoDB 8 RS (baseline) | w:majority, j:true | 21,280.1/s，256 个客户端 | 21,280.1/s，256 个客户端，p99 29.44 ms | 10.81 ms | 29.44 ms |
| MongoDB | E1 | 3-member MongoDB 8 RS (w:majority) | w:majority, j:true | 23,264.1/s，512 个客户端 | 23,264.1/s，512 个客户端，p99 47.1 ms | 20.86 ms | 47.1 ms |
| MongoDB | E3 | 1-member MongoDB 8 RS (baseline) | w:majority, j:true | 6,551.2/s，512 个客户端 | 6,551.2/s，512 个客户端，p99 191.49 ms | 69.63 ms | 191.49 ms |
| MongoDB | E3 | 3-member MongoDB 8 RS (w:majority) | w:majority, j:true | 6,536.2/s，256 个客户端 | 6,536.2/s，256 个客户端，p99 74.75 ms | 37.38 ms | 74.75 ms |
| MongoDB | E1 | 3-member MongoDB 8 RS (w:majority) | w:majority, j:true | 4,500/s，开环 | – | 3.82 ms | 10.5 ms |
| MongoDB | E3 | 3-member MongoDB 8 RS (w:majority) | w:majority, j:true | 1,250/s，开环 | – | 7.73 ms | 15.08 ms |
| PostgreSQL | E1 | Single PostgreSQL 17 (baseline) | synchronous_commit=on | 21,975.3/s，256 个客户端 | 21,975.3/s，256 个客户端，p99 45.57 ms | 9.21 ms | 45.57 ms |
| PostgreSQL | E1 | PostgreSQL 17 Primary + Sync Standby | synchronous_commit=on, sync_state=sync | 22,732.4/s，256 个客户端 | 22,732.4/s，256 个客户端，p99 52.22 ms | 9.73 ms | 52.22 ms |
| PostgreSQL | E3 | Single PostgreSQL 17 (baseline) | synchronous_commit=on | 7,855.4/s，512 个客户端 | 7,855.4/s，512 个客户端，p99 193.53 ms | 52.73 ms | 193.53 ms |
| PostgreSQL | E3 | PostgreSQL 17 Primary + Sync Standby | synchronous_commit=on, sync_state=sync | 7,174.9/s，512 个客户端 | 6,904.4/s，256 个客户端，p99 98.3 ms | 33.53 ms | 98.3 ms |
| PostgreSQL | E1 | Single PostgreSQL 17 (baseline) | synchronous_commit=on | 10,000/s，开环 | – | 3.17 ms | 47.97 ms |
| PostgreSQL | E1 | PostgreSQL 17 Primary + Sync Standby | synchronous_commit=on, sync_state=sync | 10,000/s，开环 | – | 4.2 ms | 56.7 ms |
| PostgreSQL | E1 | PostgreSQL 17 Primary + Sync Standby | synchronous_commit=on, sync_state=sync | 4,500/s，开环 | – | 2.07 ms | 31.68 ms |
| PostgreSQL | E3 | PostgreSQL 17 Primary + Sync Standby | synchronous_commit=on, sync_state=sync | 1,500/s，开环 | – | 4.61 ms | 43.27 ms |
<!-- performance:end -->

- **Kafka `RF=3, min.ISR=2`：** 命令路径吞吐与延迟无损耗；为 Broker 预留约 13 倍总 CPU（10k/s E1 下 3 台合计约 150%，每台 8 vCPU VM 约 6%）。
- **MongoDB 3 成员副本集（`w:majority, j:true`）：** 峰值吞吐持平；预留约 +1.0 ms 写入中位延迟，以及分摊到 3 个成员的约 2.5 倍总存储 CPU（4.5k/s E1 与 1.25k/s E3 下主库 328–346%、从库 207–305%）。
- **PostgreSQL 主库 + 同步备库（`sync_state=sync`）：** E1 峰值持平、E3 峰值约降 8.7%；预留 +0.3–1.0 ms 写入中位延迟，以及同步备库约 24% CPU 以维持零延迟 WAL 回放。

## 7. 数字何时适用，以及怎样测出你自己的数字 {#transfer}

**这些数字适用于：**

- 所注明 CPU 规格的独立虚拟机（`Intel Xeon Platinum 8481C`：标准测试为 8 vCPU 应用与存储 VM，[第 6 节](#where-it-stops)的 `T2-Scale` 1N–3N 扩展测试为 22 vCPU `c3-standard-22-lssd` 存储 VM，4N–8N 单库扩展上限测试为 44 vCPU `c3-standard-44-lssd` 存储 VM 与 `n2-highcpu-64` 压测端），位于低延迟单可用区 VPC 内（约 0.20–0.22 ms RTT）；
- 运行在本地 NVMe SSD 上的 PostgreSQL 17（`synchronous_commit=on`、`full_page_writes=on`、`fsync=on`，未注明时 `pool=10`）或 MongoDB 8.0.38（`w:majority, j:true`，`rseq=1`）；使用云盘时加上[第 2 节](#storage-calibration)中的 Hyperdisk 延迟增量；
- 基准测试中小的事件与状态；
- 除非注明，键均匀分布；
- JDK 25，4 GB 堆（`-Xms4g -Xmx4g`），G1；
- 开启单 Broker KRaft Kafka 发布（`acks=all`）；部署 3 Broker Kafka `RF=3`、3 成员 MongoDB 副本集或 PostgreSQL 同步备库时，参见[分布式高可用开销](#ha-overhead)中的单可用区复制预算（跨可用区多 AZ 延迟代价尚未测量）；
- `826f205a09` 的数字（吞吐与延迟，以及每条命令的 CPU 与分配量）在命令先于 WebFlux 处理时测得，走的是一条直连 Reactor Netty 的路径，Wow 此后已移除它：现在每条命令都经过 WebFlux。单节点的[成对测量](https://github.com/Ahoo-Wang/Wow/pull/10292#issuecomment-7933147961)没有测到这条路径的收益；它在峰值处值多少没有测过，去掉它之后这些数字也没有重测。`wow-cosec`、Spring Security、你自己的 `WebFilter` 或活跃的 `ObservationRegistry` 会给每条命令加上各自的开销，已提交的 GCP 报告没有测过：请在敲定节点数前用下方工具在你的安全配置上实测。

**你自己的数字**，在你的硬件上，于仓库根目录，用 Docker 与 JDK 25：

```bash
test/benchmarks/harness/bench.sh build
test/benchmarks/harness/bench.sh up --backend=postgres --accounts=100000 --prime
test/benchmarks/harness/bench.sh saturate --reuse --backend=postgres --accounts=100000 --scenario=E1 --sweep
test/benchmarks/harness/bench.sh run --reuse --backend=postgres --accounts=100000 --scenario=E1 --rate=1000
test/benchmarks/harness/bench.sh down
```

扫描给出你的机器上第 3 节的闭环数字。按固定速率运行（`run --rate`）并逐次加大，直到 p99 越过 200 ms，得到节点数公式所取的开环速率，每次运行还给出每条命令的 CPU。在 GitHub 的 runner 上：`gh workflow run bench.yml -f tier=L4 -f head_ref=<tag>`。[基准测试指南](https://github.com/Ahoo-Wang/Wow/blob/main/test/benchmarks/README.md)说明了测试工具及每个套件；[`test/benchmarks/results/reports/`](https://github.com/Ahoo-Wang/Wow/tree/main/test/benchmarks/results/reports) 保存这些数字所出自的报告，每份都带有其结构化结果。

**比较两个构建。** Track A CI 比较在同一台 runner 上轮流运行两个构建，只有当延迟比值的整个 95% 区间越过该套件的 A/A 阈值（`test/benchmarks/noise.json`）时，才判为超出噪声；各指标的具体大小见[报告说明](https://github.com/Ahoo-Wang/Wow/blob/main/test/benchmarks/results/reports/README.md#reading-a-comparison)。在 GCP C3 独立虚拟机上，A/A p50 噪声降至 1.67–5.00%，节点 CPU/op 噪声降至 1.19–3.30%。
