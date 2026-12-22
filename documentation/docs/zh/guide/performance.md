---
title: 性能
description: 一个 Wow 节点怎样处理一条命令，GCP C3 独立多机集群上单节点与三节点有多快，在相同硬件上与 Axon Framework 4 相比如何，以及它在哪里到头；每个数字都由已提交的基准报告生成。
outline: deep
---

# 性能

一个 Wow 节点怎样处理一条命令，在独立云端虚拟机上单节点与三节点部署有多快，在相同硬件上与 Axon Framework 4 相比如何，以及它在哪里到头。本页的每张表格与行内核心数字都在构建文档时由已提交的基准报告自动生成（辅助指标同样直接引自这些已提交的报告），并注明测量它的构建、CPU 与 JDK。所有数字均来自 GCP C3 独立虚拟机（`Intel(R) Xeon(R) Platinum 8481C`），压测客户端、每个 Wow 节点、存储与 Kafka 各自独占 VM，通过单可用区 VPC 通信（约 0.22 ms RTT）。

::: tip 一屏看完
- **在 GCP C3 独立虚拟机上（`c3-standard-8` + `c3-standard-8-lssd`）**，单节点在 PostgreSQL（默认 `pool=10`）上以 <!-- perf:gcp-snapshot/sweep.postgres.1.e1-sweep:sustainable.value -->28,784.5/s<!-- /perf --> 持续均匀写入，p99 为 <!-- perf:gcp-snapshot/sweep.postgres.1.e1-sweep:sustainable.p99Ms -->55 ms<!-- /perf -->（`pool=32` 时达 <!-- perf:gcp-snapshot/sweep.postgres.1.e1-pool32:sustainable.value -->47,871/s<!-- /perf -->）；三个独立节点在 PostgreSQL 上持续达 <!-- perf:gcp-snapshot/sweep.postgres.3.e1-sweep:sustainable.value -->57,856.7/s<!-- /perf -->，在 MongoDB 上达 <!-- perf:gcp-snapshot/sweep.mongo.3.e1-sweep:sustainable.value -->30,773.8/s<!-- /perf -->（[部署能走多远](#how-far-a-deployment-goes)）。
- **对接 22 vCPU PostgreSQL 17 存储的水平扩展（`c3-standard-22-lssd`，`pool=32`，开启 Kafka）**：单节点 E1 持续达 <!-- perf:gcp-snapshot/scaling.postgres.1.1-node-e1:value -->50,259.2/s<!-- /perf -->（p99 <!-- perf:gcp-snapshot/scaling.postgres.1.1-node-e1:sustainable.p99Ms -->24.7 ms<!-- /perf -->）；请求按轮询发送（负载均衡器的做法）时，两节点达 <!-- perf:gcp-snapshot/scaling.postgres.2.2-node-e1-rr:value -->61,658.3/s<!-- /perf -->（<!-- perf:gcp-snapshot/scaling.postgres.2.2-node-e1-rr:speedup -->1.23×<!-- /perf -->），三节点达 <!-- perf:gcp-snapshot/scaling.postgres.3.3-node-e1-rr:value -->81,136.2/s<!-- /perf -->（<!-- perf:gcp-snapshot/scaling.postgres.3.3-node-e1-rr:speedup -->1.61×<!-- /perf -->），E3 三节点达 <!-- perf:gcp-snapshot/scaling.postgres.3.3-node-e3-rr:value -->21,443.7/s<!-- /perf -->（<!-- perf:gcp-snapshot/scaling.postgres.3.3-node-e3-rr:speedup -->1.23×<!-- /perf -->）。由压测端自己把每条客户端命令直接发给分区属主时（Wow 发布的组件都不做这件事），上界为：E1 两节点 <!-- perf:gcp-snapshot/scaling.postgres.2.2-node-e1-pa:value -->93,913.5/s<!-- /perf -->（<!-- perf:gcp-snapshot/scaling.postgres.2.2-node-e1-pa:speedup -->1.87×<!-- /perf -->）、三节点 <!-- perf:gcp-snapshot/scaling.postgres.3.3-node-e1-pa:value -->132,088.6/s<!-- /perf -->（<!-- perf:gcp-snapshot/scaling.postgres.3.3-node-e1-pa:speedup -->2.63×<!-- /perf -->，p99 <!-- perf:gcp-snapshot/scaling.postgres.3.3-node-e1-pa:sustainable.p99Ms -->77.8 ms<!-- /perf -->，`c=4,096` 内零错误），E3 三节点 <!-- perf:gcp-snapshot/scaling.postgres.3.3-node-e3-pa:value -->31,585.3/s<!-- /perf -->（<!-- perf:gcp-snapshot/scaling.postgres.3.3-node-e3-pa:speedup -->1.81×<!-- /perf -->，p99 <!-- perf:gcp-snapshot/scaling.postgres.3.3-node-e3-pa:sustainable.p99Ms -->163.8 ms<!-- /perf -->）（[三个节点与水平扩展](#three-nodes-and-a-node-lost)）。对接单台 44 vCPU PostgreSQL 17（`c3-standard-44-lssd`，`8×375 GiB` NVMe RAID-0）时，4→6→8 个节点（只以这种路由测过）触达单库 WAL 同步物理上限：E1 达零错误峰值 <!-- perf:gcp-snapshot/scaleout.postgres.8.8-node-e1-pa:value -->225,249.7/s<!-- /perf -->（`<=1%` 峰值 <!-- perf:gcp-snapshot/scaleout.postgres.8.8-node-e1-pa:peakLe1Pct.value -->225,420.1/s<!-- /perf -->，相对 1N <!-- perf:gcp-snapshot/scaleout.postgres.8.8-node-e1-pa:speedup -->4.48×<!-- /perf -->，8 节点应用尚余 36% 空闲），E3 一路扩展至 8 节点零错误峰值 <!-- perf:gcp-snapshot/scaleout.postgres.8.8-node-e3-pa:value -->66,322.2/s<!-- /perf -->（相对 1N <!-- perf:gcp-snapshot/scaleout.postgres.8.8-node-e3-pa:speedup -->3.79×<!-- /perf -->，约 `199k` 已提交事件流/秒、约 `265k` 领域事件/秒）（[单 PostgreSQL 水平扩展上限](#scaleout-ceiling)）。
- **与 Axon Framework 4 相比**，在独立 PostgreSQL 虚拟机上（关闭总线、W A A W、默认 `pool=10`；Wow 走直连命令路径，Axon 走 WebFlux），Wow 的峰值在写入上是 Axon 的 <!-- perf:gcp-axon/axon.gcp-axon-peak-e1.e1.peak:lo -->2.11<!-- /perf -->～<!-- perf:gcp-axon/axon.gcp-axon-peak-e1.e1.peak:hi -->2.27<!-- /perf --> 倍（`pool=32` 下达 <!-- perf:gcp-axon/axon.gcp-axon-pool-32-e1.e1.peak:lo -->2.28<!-- /perf -->～<!-- perf:gcp-axon/axon.gcp-axon-pool-32-e1.e1.peak:hi -->2.53<!-- /perf --> 倍），在 Saga 链上是 <!-- perf:gcp-axon/axon.gcp-axon-peak-e3.e3.peak:lo -->2.38<!-- /perf -->～<!-- perf:gcp-axon/axon.gcp-axon-peak-e3.e3.peak:hi -->2.40<!-- /perf --> 倍（`pool=32` 下达 <!-- perf:gcp-axon/axon.gcp-axon-pool-32-e3.e3.peak:lo -->3.13<!-- /perf -->～<!-- perf:gcp-axon/axon.gcp-axon-pool-32-e3.e3.peak:hi -->3.21<!-- /perf --> 倍），在单个热点账户上达 ≥ <!-- perf:gcp-axon/axon.gcp-axon-contention-e1-hot.e1-hot.peak:lo -->6.17<!-- /perf -->～<!-- perf:gcp-axon/axon.gcp-axon-contention-e1-hot.e1-hot.peak:hi -->6.50<!-- /perf --> 倍（[与 Axon Framework 4 对比](#against-axon-framework-4)）。

要为部署定规模？见[容量规划](../operate/performance)。
:::

## Wow 怎样处理一条命令，以及为什么它便宜 {#what-wow-does-with-a-command-and-why-that-is-cheap}

一条命令发往拥有其聚合所在分区的节点。正在使用的聚合在其所属节点的缓存里，所以它的命令对着内存做决定，途中不从数据库读任何东西；节点第一次遇到的聚合会加载一次，来自它的快照和其后的事件。

- **一个聚合的命令在它自己的通道里按序执行，不加锁。** 排在一条命令之后的命令与它一起提交，多个分区的追加合并成一条语句，所以一次写入至多一次数据库往返、一次提交，速率越高，命令共用得越多。
- **不在命令的路径上：** 快照、Saga 与 Sink 在提交之后跟随日志。
- **调用方要求什么时候应答，就什么时候应答**（`Wow-Wait`）：写入用 `committed`，读自己的写用 `snapshot`，列表必须看到它时用 `queryable`，或 Saga 的下一步。

**换来的代价。** 每条命令的请求 id 都存在一个唯一键下，所以发了两次的命令只处理一次。因此一个事件在 Wow 的 PostgreSQL 日志里占 <!-- perf:gcp-axon/footprint.gcp-axon-peak-e1.wow:bytesPerEvent.0 -->591<!-- /perf --> 字节（含索引），Axon 的为 <!-- perf:gcp-axon/footprint.gcp-axon-peak-e1.axon:bytesPerEvent.0 -->479<!-- /perf --> 字节。在配置 4 GB 堆（`-Xms4g -Xmx4g`）的 `c3-standard-8` 虚拟机上，`gcp-axon-peak-e1` 会话中 Wow 节点启动后 <!-- perf:gcp-axon/footprint.gcp-axon-peak-e1.wow:readyMs.0 -->4,856 ms<!-- /perf -->–<!-- perf:gcp-axon/footprint.gcp-axon-peak-e1.wow:readyMs.1 -->4,866 ms<!-- /perf --> 就绪（[gcp-axon](https://github.com/Ahoo-Wang/Wow/blob/main/test/benchmarks/results/reports/gcp-axon.md) 全部 18 次会话中位数 4,866 ms），常驻内存 <!-- perf:gcp-axon/footprint.gcp-axon-peak-e1.wow:rssMbAtReady.0 -->540<!-- /perf -->–<!-- perf:gcp-axon/footprint.gcp-axon-peak-e1.wow:rssMbAtReady.1 -->545<!-- /perf --> MB（18 次会话中位数 540.1 MB；构建 <!-- perf:gcp-axon/footprint.gcp-axon-peak-e1.wow:commit -->`826f205a09`<!-- /perf -->，<!-- perf:gcp-axon/footprint.gcp-axon-peak-e1.wow:cpu -->Xeon 8481C<!-- /perf -->，JDK <!-- perf:gcp-axon/footprint.gcp-axon-peak-e1.wow:jdk -->25.0.5.1+2<!-- /perf -->）。

## 怎样测量 {#what-was-measured}

领域是基准测试自己的：账户，以及由 Saga 执行的两个账户之间的转账（[`test/benchmarks/server`](https://github.com/Ahoo-Wang/Wow/tree/main/test/benchmarks/server)）。

| 场景 | 一次操作是什么 | 何时应答 |
| --- | --- | --- |
| E1 写入 | 向一个账户存款 | 它的提交已存储 |
| E3 Saga 链 | 在一个账户上发起一笔转账 | Saga 在另一个账户上的入账已存储 |

- **独立虚拟机与 clean 模式：** 压测客户端（`c3-highcpu-22`；4N–8N 扩展上限测试使用 `n2-highcpu-64`）、Wow 节点（`c3-standard-8`，4 GB 堆）、存储（`c3-standard-8-lssd`，2×375 GiB 本地 NVMe RAID-0；1N–3N 水平扩展使用 `c3-standard-22-lssd` 4×NVMe RAID-0；4N–8N 单库扩展上限使用 `c3-standard-44-lssd` 8×NVMe RAID-0；PostgreSQL 17 开启 `synchronous_commit=on`、`full_page_writes=on`、`fsync=on`，MongoDB 8.0.38 开启 `w:majority, j:true`）与单 Broker KRaft Kafka（`c3-standard-8-lssd`，`acks=all`），全部位于同一 GCP 可用区（VPC RTT 约 0.20–0.22 ms）。全部运行采用 **clean** 模式：全新预热数据库、每档前清空队列且 `anomalies=[]`（区别于长期老化稳态）。
- **峰值：** 失败命令不超过 1% 的最好一级闭环负载（`<=1%` 峰值）；水平扩展表（`T2-Scale`）主列采用更严格的“零错误峰值”（零错误最高闭环档位），更高的 `<=1%` 429 峰值在下文注明。**≥** 表示测量本身无法再往上走的峰值。
- **可持续：** p99 保持在 200 ms 以内且没有错误的最高速率。规划时用它而不是峰值；要算节点数，从[节点数公式](../operate/performance#formulas)所取的[开环速率](../operate/performance#sustainable-open-loop)出发。
- **延迟只算已应答的命令。** 越过峰值后，被拒绝的命令立刻返回，所以要看的是应答速率。
- **每个数字都注明其构建、CPU 与 JDK，没有跨构建计算的数字。** 比较只在相同硬件的同一批测量中进行，两侧交替运行（与 Axon 比较时为 W A A W），让两侧面对同一环境。
- **直连 Reactor Netty 命令入口处于启用状态：** 所有 `826f205a09` 吞吐数字均在公开端口直连 Reactor Netty 命令路径（`FastCommandHandler`，默认由 `wow.http.direct-ingress.enabled=true` 开启）启用时测得。节点启动时，`FastCommandActivation` 会检查实际构建出的 WebFlux `HttpHandler` 处理链：当 `wow.http.direct-ingress.enabled` 为 `false`，或链中存在 Wow 之外的处理组件时会自动关闭直连入口并改走 WebFlux——包括 `wow-cosec`（`CoSecCallerResolver`）、Spring Security 或任意自定义 `WebFilter`、活跃的（非 `NOOP`）`ObservationRegistry`、`spring.webflux.base-path`、`routerFunctionMapping` 上的 CORS 或 API 版本策略、`ForwardedHeaderTransformer`、`HttpHandlerDecoratorFactory`，以及自定义 `HttpHandler`、`WebExceptionHandler`、`RouterFunction`、`HandlerMapping`、`HandlerAdapter` 或 `HandlerResultHandler`（[先于 WebFlux 的命令入口](../reference/http#direct-ingress)）。可在启动 `INFO` 日志中确认节点采用的路径：`Direct Reactor Netty public command ingress enabled (...)` 或 `Direct Reactor Netty public command ingress disabled: <reason>`（需要 `ServerWebExchange` 的自定义 `CallerResolver` 会在运行期打印 `WARN` 并回退到 WebFlux）。关于经由 WebFlux 处理命令时的预期表现，见[数字何时适用](../operate/performance#transfer)。
- 完整方法与结构化数据见[基准报告](https://github.com/Ahoo-Wang/Wow/tree/main/test/benchmarks/results/reports)。

## 部署能走多远 {#how-far-a-deployment-goes}

在 GCP C3 独立虚拟机上做 1 至最多 8,192 个客户端的闭环扫描（单节点与三节点集群，100,000 个已预热账户，PostgreSQL 17 默认 `pool=10` 与 MongoDB 8.0.38 设 `rseq=1`，开启 Kafka 发布）。图为应答速率对 p99，画出了 200 ms 线；空心点是节点拒绝了超过 1% 命令的那一级。

<PerfFigure name="gcp-sweep" />

<!-- performance:begin gcp -->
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

将 PostgreSQL 的 Hikari 连接池从 Spring Boot 默认的 `10` 调至 `32`，单节点均匀 E1 升至 <!-- perf:gcp-snapshot/sweep.postgres.1.e1-pool32:value -->47,871/s<!-- /perf -->（相对上表 `pool=10` 峰值与可持续速率均提升 +66.3%），单节点 E3 升至 <!-- perf:gcp-snapshot/sweep.postgres.1.e3-pool32:value -->16,650.5/s<!-- /perf -->（峰值 +91.7% / 可持续 +81.6%）；三节点 E1 则在 8 vCPU PostgreSQL 存储上限处收敛于 <!-- perf:gcp-snapshot/sweep.postgres.3.e1-pool32:value -->57,766.9/s<!-- /perf -->（与 `pool=10` 三节点合计 30 条连接持平）。

上表 MongoDB 的数值测于设置了分配器变量的镜像（`GLIBC_TUNABLES=glibc.pthread.rseq=1`，与部署清单相同）。在原生 Linux x86_64（`Intel Xeon Platinum 8481C`，历史 `fdbd9dd709` 校准）上实测验证：原样 `mongo:8.0.38` 镜像（`rseq=0`）会使单节点均匀 E1 峰值下降 45.6%（9,772.0/s 对比均值 17,973.2/s），在 `c=4,096` 时下跌 2.9 倍（[#8681](https://github.com/Ahoo-Wang/Wow/issues/8681)，[MongoDB 8.0 的内存分配器](../operate/mongodb#mongodb-8-0-s-allocator)）。

## 一个热点聚合 {#a-hot-aggregate}

一个聚合的命令在它的所有者上一条接一条地执行，所以无论集群多大，一个热点账户都限定了单个聚合能承受的速率。在 GCP 独立虚拟机上，单个热点账户在零错误下持续达到 <!-- perf:gcp-snapshot/sweep.postgres.1.e1-hot-sweep:value -->15,606.7/s<!-- /perf -->（PostgreSQL）与 <!-- perf:gcp-snapshot/sweep.mongo.1.e1-hot-sweep:value -->13,440.6/s<!-- /perf -->（MongoDB）（越过拐点进入 `429` 准入控制后仍可应答 25,126–30,261/s）；按 Zipf 分布取键时达到 <!-- perf:gcp-snapshot/sweep.postgres.1.e1-zipf-sweep:value -->19,457.7/s<!-- /perf --> 与 <!-- perf:gcp-snapshot/sweep.mongo.1.e1-zipf-sweep:value -->19,024.4/s<!-- /perf -->。模型允许时，把负载分散到多个聚合上。

## 越过峰值 {#past-the-peak}

节点拒绝它承受不了的命令，返回 `429 wow.command.busy` 与 `Retry-After`。它不会无限排队：越过峰值后它继续应答，同时立刻拒绝其余命令，上图的空心点就是每一级仍在应答的速率。

仍然存在的限制：Saga 的命令要等一个订阅，而准入看不到订阅的队列。下游订阅滞后时，过载仍可能在 10 s 后表现为 `504`，而不是 `429`。

## 轻负载下 {#at-light-load}

E3 Saga 一步在远低于峰值的固定速率下开环逐档运行：

<!-- performance:begin capacity-light -->
<!-- 由 .github/scripts/docs-capacity.mjs 依据容量报告的 headline.json 生成；用 `pnpm docs:reference` 重新生成。请勿手改。 -->

Xeon 8481C，JDK 25.0.5.1+2，构建 `fdbd9dd709`；GCP 独立虚拟机：每个 Wow 节点、存储、Kafka 与压测客户端各占独立 VM，通过 VPC 网络通信（load c3-highcpu-22, app c3-standard-8, store c3-standard-8-lssd, bus c3-standard-8-lssd，Local NVMe SSD (RAID-0, 2x375 GiB)，VPC RTT 0.22 ms，连接池 10）。
E3 Saga 一步，开环，固定的低速率，每档测量 45 s（15 s 预热后）。

| 存储 | 速率 | p50 | p99 |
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

## 冷缓存 {#a-cold-cache}

一百万个账户，键均匀分布并设定 `--wow.state-cache.capacity=100000`（缓存未命中率 ≥90%），命令需要从存储读出其聚合：

<!-- performance:begin capacity-cold -->
<!-- 由 .github/scripts/docs-capacity.mjs 依据容量报告的 headline.json 生成；用 `pnpm docs:reference` 重新生成。请勿手改。 -->

Xeon 8481C，JDK 25.0.5.1+2，构建 `fdbd9dd709`；GCP 独立虚拟机：每个 Wow 节点、存储、Kafka 与压测客户端各占独立 VM，通过 VPC 网络通信（load c3-highcpu-22, app c3-standard-8, store c3-standard-8-lssd, bus c3-standard-8-lssd，Local NVMe SSD (RAID-0, 2x375 GiB)，VPC RTT 0.22 ms，连接池 10）。
1,000,000 个账户，键均匀分布，缓存未命中率 ≥90%（`state-cache.capacity=100,000`）；开环，固定速率。

| 存储 | 操作 | 速率 | p50 | p99 | 每条命令 CPU |
| --- | --- | ---: | ---: | ---: | ---: |
| PostgreSQL | E1 写入 | 200/s | 1.55 ms | 1.74 ms | 2.808 ms |
| PostgreSQL | E4 单点读取 | 500/s | 0.54 ms | 0.66 ms | 0.376 ms |
| MongoDB | E1 写入 | 200/s | 2.48 ms | 3.71 ms | 4.187 ms |
| MongoDB | E4 单点读取 | 500/s | 0.44 ms | 0.59 ms | 0.388 ms |
<!-- performance:end -->

## 三个节点、水平扩展与失去一个节点 {#three-nodes-and-a-node-lost}

在独立虚拟机上，增加节点可将集群吞吐提升至单节点之上（对 8 vCPU 存储，MongoDB E1 提升 +18.4%，PostgreSQL `pool=10` E1 提升 +101.0%，见[上表](#how-far-a-deployment-goes)）。对接更大的 22 vCPU PostgreSQL 17 存储（`c3-standard-22-lssd`，4×375 GiB 本地 NVMe RAID-0，`pool=32`）时，1→2→3 个 `c3-standard-8` Wow 节点的水平扩展表现如下：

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

**该看哪些行。** “轮询转发”各行是负载均衡器之后的部署所能达到的。“分区感知直连”各行是上界，由压测端路由：它复现 Wow 自己的分区分配，把每条客户端命令直接发给拥有其分区的节点。E1 因此没有命令需要转发，表格说明里的“零转发直连”只对 E1 成立。E3 中客户端只发出一笔转账的第一条命令；Saga 派生的两条（对方账户的入账与本账户的确认）在分区归别的节点时仍要转发。Wow 目前发布的组件都不这样路由，在七层负载均衡器上按聚合 ID 做哈希也做不到（[命令发往属主](../operate/scaling#commands-go-to-the-owner)）。

上表全部 10 项 `1N / 2N / 3N` 结果均测于同一构建（<!-- perf:gcp-snapshot/scaling.postgres.1.1-node-e1:commit -->`826f205a09`<!-- /perf -->，PR #9644 Wave 5，基于 PR #9586、#9603、#9615、#9635 与 #9637：单分区 `UNNEST` 批量追加、无锁 `LeaderBatches` 与 `AggregateLanes` 优化、流式集群/传输编解码、直连 Reactor Netty `FastCommandHandler` 入口、UTF-8 状态 JSON 复用、`PartitionAppendQueue` 自适应突发合并写入、有界负载 HRW 精确 `64` / `32/32` / `22/21/21` 分区均衡、空库并发冷启动 DDL 串行化，以及无上限 `TopicSink` / 按键区分的 `KafkaTopicProducer` 快速路径）。单节点 PG+Kafka 达到 E1 零错误峰值 **<!-- perf:gcp-snapshot/scaling.postgres.1.1-node-e1:value -->50,259.2/s<!-- /perf -->**（p99 <!-- perf:gcp-snapshot/scaling.postgres.1.1-node-e1:sustainable.p99Ms -->24.7 ms<!-- /perf -->，`c=4,096` 内零错误；`15,000/s` 开环下 `4.11` 核 / `0.274 ms/op`、`41.1 KiB/op`、`p99 35.07 ms`、PG `xact/s` `3,595/s`、Kafka 追赶 `0.66 s`、0 `stateRebuilt`）与 E3 零错误峰值及可持续 **<!-- perf:gcp-snapshot/scaling.postgres.1.1-node-e3:value -->17,484.6/s<!-- /perf -->**（p99 <!-- perf:gcp-snapshot/scaling.postgres.1.1-node-e3:sustainable.p99Ms -->199.7 ms<!-- /perf -->；`c=512` 下 `17,403.7/s`、`p99 78.3 ms`）。两节点（`32/32` 租约）由压测端路由，扩展至 E1 **<!-- perf:gcp-snapshot/scaling.postgres.2.2-node-e1-pa:value -->93,913.5/s<!-- /perf -->**（<!-- perf:gcp-snapshot/scaling.postgres.2.2-node-e1-pa:speedup -->1.87×<!-- /perf -->，p99 <!-- perf:gcp-snapshot/scaling.postgres.2.2-node-e1-pa:sustainable.p99Ms -->120.8 ms<!-- /perf -->）与 E3 **<!-- perf:gcp-snapshot/scaling.postgres.2.2-node-e3-pa:value -->21,446.9/s<!-- /perf -->**（<!-- perf:gcp-snapshot/scaling.postgres.2.2-node-e3-pa:speedup -->1.23×<!-- /perf -->，p99 <!-- perf:gcp-snapshot/scaling.postgres.2.2-node-e3-pa:sustainable.p99Ms -->56.6 ms<!-- /perf -->），`c=1..4,096` 全部 13 档零错误。盲目轮询下 3 节点扩展至 E1 零错误峰值 **<!-- perf:gcp-snapshot/scaling.postgres.3.3-node-e1-rr:value -->81,136.2/s<!-- /perf -->**（<!-- perf:gcp-snapshot/scaling.postgres.3.3-node-e1-rr:speedup -->1.61×<!-- /perf -->，p99 <!-- perf:gcp-snapshot/scaling.postgres.3.3-node-e1-rr:sustainable.p99Ms -->63.2 ms<!-- /perf -->，0 `stateRebuilt`，0 `overflow`）与 E3 零错误峰值 **<!-- perf:gcp-snapshot/scaling.postgres.3.3-node-e3-rr:value -->21,443.7/s<!-- /perf -->**（<!-- perf:gcp-snapshot/scaling.postgres.3.3-node-e3-rr:speedup -->1.23×<!-- /perf -->，p99 <!-- perf:gcp-snapshot/scaling.postgres.3.3-node-e3-rr:sustainable.p99Ms -->151.6 ms<!-- /perf -->；`c=2,048` 下 `<=1%` 峰值 `23,920.4/s`，含 `0.06%` 429，`p99 193.5 ms`，`1.37×`）。由压测端把每条客户端命令直接发给分区属主时，E1 没有命令需要转发（E3 一笔转账派生的两条命令在分区归别的节点时仍要转发），3 节点达到上界：E1 零错误峰值 **<!-- perf:gcp-snapshot/scaling.postgres.3.3-node-e1-pa:value -->132,088.6/s<!-- /perf -->**（<!-- perf:gcp-snapshot/scaling.postgres.3.3-node-e1-pa:speedup -->2.63×<!-- /perf -->，p50 <!-- perf:gcp-snapshot/scaling.postgres.3.3-node-e1-pa:sustainable.p50Ms -->28.4 ms<!-- /perf -->，p99 <!-- perf:gcp-snapshot/scaling.postgres.3.3-node-e1-pa:sustainable.p99Ms -->77.8 ms<!-- /perf -->，`--http-clients=32`；`--http-clients=24` 为 `131,169.8/s` / `2.61×`、`p99 86.5 ms`；0 `stateRebuilt`，0 `overflow`）与 E3 零错误峰值 **<!-- perf:gcp-snapshot/scaling.postgres.3.3-node-e3-pa:value -->31,585.3/s<!-- /perf -->**（<!-- perf:gcp-snapshot/scaling.postgres.3.3-node-e3-pa:speedup -->1.81×<!-- /perf -->，峰值即满足 p99 <!-- perf:gcp-snapshot/scaling.postgres.3.3-node-e3-pa:sustainable.p99Ms -->163.8 ms<!-- /perf --> 可持续线，`c=1..4,096` 全部 13 档零错误）。开环下，3 节点分区感知 E1 以零错误持续承载 **25,000/s**（`1,125,000` 次成功 / `0` 失败，`p50 2.70 ms`，`p99 49.15 ms`，`0.358 ms/op`，`41.0 KiB/op`，三节点 `3.03 / 2.92 / 2.99` 核），并在 `<=1%` 准入范围内运行 **50,000/s**（实达 `49,889.6/s`，45 秒中 2 秒出现 `0.22%` / `4,969` 次 `HTTP 429 wow.command.busy` 突发，`0` 次 5xx，`0` 次 generator-overload，`p50 5.28 ms`，`p99 172.03 ms`，`0.230 ms/op`，`38.0 KiB/op`，应用 CPU 47.8%）与 **70,000/s**（实达 `69,619.0/s`，45 秒中 2–3 秒出现 `0.54%` / `17,146` 次 `HTTP 429 wow.command.busy` 突发，`0` 次 5xx，`0` 次 generator-overload，`p50 9.60 ms`，`p99 168.96 ms`，`0.190 ms/op`，`37.0 KiB/op`，应用 CPU 55.2%，Kafka 追赶 `0.49 s`），全程 0 `stateRebuilt`、0 `overflow`。

### 单 PostgreSQL 水平扩展上限（4N / 6N / 8N） {#scaleout-ceiling}

为了探明**单个未分片 PostgreSQL 17 主库**的真实物理上限，我们将 4、6、8 台相同的 `c3-standard-8` Wow 节点（`pool=32`，每条客户端命令由压测端直接发给分区属主，同构建 <!-- perf:gcp-snapshot/scaleout.postgres.8.8-node-e1-pa:commit -->`826f205a09`<!-- /perf -->）对接到一台 44 vCPU `c3-standard-44-lssd` PostgreSQL 17 虚拟机（176 GiB 内存，8×375 GiB 本地 NVMe RAID-0，`synchronous_commit=on`、`full_page_writes=on`、`fsync=on`）与一台 `n2-highcpu-64` 压测端。由于存储 VM 从 22 vCPU 翻倍至 44 vCPU，本表与上方 `1N / 2N / 3N` `T2-Scale` 表严格分列。4 到 8 个节点没有做过轮询测试：这些行说明数据库在哪里到头，而不是同样的节点在负载均衡器之后能承载多少：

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

- **单 PostgreSQL WAL 串行化物理墙在 `~225k/s` E1（8N 应用尚余 36% 空闲）：** E1 从 4N 的 <!-- perf:gcp-snapshot/scaleout.postgres.4.4-node-e1-pa:value -->165,143.8/s<!-- /perf -->（<!-- perf:gcp-snapshot/scaleout.postgres.4.4-node-e1-pa:speedup -->3.29×<!-- /perf -->）攀升至 6N 的 <!-- perf:gcp-snapshot/scaleout.postgres.6.6-node-e1-pa:value -->223,389.3/s<!-- /perf -->（<!-- perf:gcp-snapshot/scaleout.postgres.6.6-node-e1-pa:speedup -->4.44×<!-- /perf -->），并在 8N 平台收敛于零错误峰值 <!-- perf:gcp-snapshot/scaleout.postgres.8.8-node-e1-pa:value -->225,249.7/s<!-- /perf -->（<!-- perf:gcp-snapshot/scaleout.postgres.8.8-node-e1-pa:speedup -->4.48×<!-- /perf -->，p99 <!-- perf:gcp-snapshot/scaleout.postgres.8.8-node-e1-pa:sustainable.p99Ms -->72.7 ms<!-- /perf -->；`<=1%` 峰值 <!-- perf:gcp-snapshot/scaleout.postgres.8.8-node-e1-pa:peakLe1Pct.value -->225,420.1/s<!-- /perf -->，`c=16,384`、`0.52%` 429）。在 8N 峰值时没有任何虚拟机 CPU 打满（应用 CPU `63.4%`、**约 36% 空闲**，PG CPU `67.2–67.7%`，压测端 `71.5–71.6%`，Kafka `15.3–26.5%`）；`pg_stat_wal` 证实瓶颈在于单库 WAL 刷盘串行化：整轮 ~240 s 扫描累计写入 `17.34 GB` WAL、执行 `635,622` 次 sync、`wal_write_time + wal_sync_time = 173.3 s`（`appendP90` 由 4N 的 `7–13 ms` 升至 8N 的 `20–28 ms`）。Wow 应用层已完全跑赢单台 44 vCPU PostgreSQL 17 主库的 WAL 通道。
- **E3 双聚合 Saga 一路扩展至 8N 零错误峰值 <!-- perf:gcp-snapshot/scaleout.postgres.8.8-node-e3-pa:value -->66,322.2/s<!-- /perf -->（约 `199k` 已提交事件流/秒、约 `265k` 领域事件/秒）：** 由于每笔 E3 转账需跨两个聚合追加 3 条已提交事件流（日志行，共 4 个领域事件），E3 从 4N（<!-- perf:gcp-snapshot/scaleout.postgres.4.4-node-e3-pa:value -->39,121.2/s<!-- /perf -->）→ 6N（<!-- perf:gcp-snapshot/scaleout.postgres.6.6-node-e3-pa:value -->55,230.5/s<!-- /perf -->）持续增长到 8N `c=16,384` 零错误峰值 <!-- perf:gcp-snapshot/scaleout.postgres.8.8-node-e3-pa:value -->66,322.2/s<!-- /perf -->（相对 1N <!-- perf:gcp-snapshot/scaleout.postgres.8.8-node-e3-pa:speedup -->3.79×<!-- /perf -->；`c=8,192` 为 `64,255.1/s`、`3.67×`；可持续速率在 `c=4,096` 达 <!-- perf:gcp-snapshot/scaleout.postgres.8.8-node-e3-pa:sustainable.value -->59,517.7/s<!-- /perf -->、p99 <!-- perf:gcp-snapshot/scaleout.postgres.8.8-node-e3-pa:sustainable.p99Ms -->143.4 ms<!-- /perf -->），精准贴近同一 `~200–225k` 单库已提交事件流物理包络线。全部 8 轮扩展测试（6 轮饱和扫描 + 2 轮开环）均保持精确 `wow_lease` 分区切分（`16×4`、`11/10/11/11/10/11`、`8×8`）、0 次空库并发冷启动竞态、0 次 Hikari 连接池等待，以及全部 E1 与 6N/8N E3 轮次 0 `stateRebuilt` / 0 `overflow`。
- **8N 在 <!-- perf:gcp-snapshot/scaleout.postgres.8.8-node-e1-open-100k:targetRate -->100,000/s<!-- /perf --> 与 <!-- perf:gcp-snapshot/scaleout.postgres.8.8-node-e1-open-150k:targetRate -->150,000/s<!-- /perf --> 下的持续开环：** 8N 实达 <!-- perf:gcp-snapshot/scaleout.postgres.8.8-node-e1-open-100k:value -->98,841.4/s<!-- /perf -->（中位秒 p99 <!-- perf:gcp-snapshot/scaleout.postgres.8.8-node-e1-open-100k:medianSecP99Ms -->30.2 ms<!-- /perf -->，39/45 s `≤ 100 ms`，应用 CPU `37.6%`，Kafka 追赶 `1.0 s`）与 <!-- perf:gcp-snapshot/scaleout.postgres.8.8-node-e1-open-150k:value -->147,981.2/s<!-- /perf -->（全局 p99 <!-- perf:gcp-snapshot/scaleout.postgres.8.8-node-e1-open-150k:p99Ms -->184.3 ms<!-- /perf -->，中位秒 p99 <!-- perf:gcp-snapshot/scaleout.postgres.8.8-node-e1-open-150k:medianSecP99Ms -->60.9 ms<!-- /perf -->，38/45 s `≤ 100 ms`，应用 CPU `46.1%`，`37.4 KiB/op`，0 FGC，Kafka 追赶 `1.1 s`），全程 0 次 5xx、0 `stateRebuilt`/`overflow`；两轮均因压测端 G1 GC 停顿（`maxSendLagMs` <!-- perf:gcp-snapshot/scaleout.postgres.8.8-node-e1-open-100k:maxSendLagMs -->73.6 ms<!-- /perf --> / <!-- perf:gcp-snapshot/scaleout.postgres.8.8-node-e1-open-150k:maxSendLagMs -->101.7 ms<!-- /perf -->）引发了 2 次持续 1 秒的 `429` 准入突发（`1.16%` / `1.35%`）。

### 负载下的计划移交 {#handover}

在 3 台独立虚拟机上以低速率与生产速率分别测量稳定运行，以及在负载运行期间优雅停止节点 2（`SIGTERM`）并在 15 s 后重启：

<!-- performance:begin capacity-cluster -->
<!-- 由 .github/scripts/docs-capacity.mjs 依据容量报告的 headline.json 生成；用 `pnpm docs:reference` 重新生成。请勿手改。 -->

Xeon 8481C，JDK 25.0.5.1+2，构建 `fdbd9dd709`；GCP 独立虚拟机：每个 Wow 节点、存储、Kafka 与压测客户端各占独立 VM，通过 VPC 网络通信（load c3-highcpu-22, app c3-standard-8, store c3-standard-8-lssd, bus c3-standard-8-lssd，Local NVMe SSD (RAID-0, 2x375 GiB)，VPC RTT 0.22 ms，连接池 10）。
独立虚拟机上的三个节点，请求轮询分发，每次运行测量 45 s（15 s 预热后）；在移交运行中，节点 2 在测量阶段开始 15 s 后被停止（SIGTERM），它的分区由另外两个节点接管，15 s 后重新启动。一行有两次读数时给出其范围。每个 Wow 节点、存储、Kafka 与压测客户端各占独立 VM，通过 VPC 网络通信。

| 存储 | 场景 | 速率 | 运行 | 读数 | p50 | p99 | 最差一秒的 p99 | 低于半速的秒数 | 失败 |
| --- | --- | ---: | --- | ---: | ---: | ---: | ---: | ---: | ---: |
| PostgreSQL | E1 写入 | 150/s | 稳定 | 2 | 1.77–2.83 ms | 2.33–4.8 ms | 5.25–35.58 ms | 0 | 0 |
| PostgreSQL | E1 写入 | 150/s | 停止并重启节点 2 | 2 | 1.76–1.78 ms | 9.09–9.47 ms | 366.59–491.52 ms | 0 | 0 |
| PostgreSQL | E1 写入 | 3,000/s | 稳定 | 2 | 1.61–1.65 ms | 4.25–8.32 ms | 30.08–38.91 ms | 0 | 0 |
| PostgreSQL | E1 写入 | 3,000/s | 停止并重启节点 2 | 2 | 1.65–1.66 ms | 1,744.89–1,974.27 ms | 2,244.61 ms | 0 | 0–1 |
| PostgreSQL | E3 Saga 一步 | 50/s | 稳定 | 2 | 4.96–5.66 ms | 7.65–9.02 ms | 9.65–31.33 ms | 0 | 0 |
| PostgreSQL | E3 Saga 一步 | 50/s | 停止并重启节点 2 | 2 | 3.66–3.82 ms | 80.89–163.84 ms | 768.71–937.52 ms | 0 | 0 |
| PostgreSQL | E3 Saga 一步 | 1,000/s | 稳定 | 2 | 3.21 ms | 11.46–11.78 ms | 87.55–100.86 ms | 0 | 0 |
| PostgreSQL | E3 Saga 一步 | 1,000/s | 停止并重启节点 2 | 2 | 3.21–3.23 ms | 1,261.57–1,343.49 ms | 1,875.97–2,113.53 ms | 0 | 0–1 |
| MongoDB | E1 写入 | 150/s | 稳定 | 2 | 2.03–2.51 ms | 3.04–4.89 ms | 27.39–33.79 ms | 0 | 0 |
| MongoDB | E1 写入 | 150/s | 停止并重启节点 2 | 2 | 2.14–2.25 ms | 9.6–10.75 ms | 260.1–321.54 ms | 0 | 0 |
| MongoDB | E1 写入 | 2,000/s | 稳定 | 2 | 2.22 ms | 5.34–5.6 ms | 41.22–50.43 ms | 0 | 0 |
| MongoDB | E1 写入 | 2,000/s | 停止并重启节点 2 | 2 | 2.3–2.37 ms | 577.53–794.62 ms | 1,122.3–1,310.72 ms | 0 | 0 |
| MongoDB | E3 Saga 一步 | 50/s | 稳定 | 2 | 5.5–5.89 ms | 9.21–9.41 ms | 47.84–52.42 ms | 0 | 0 |
| MongoDB | E3 Saga 一步 | 50/s | 停止并重启节点 2 | 2 | 4.64–4.74 ms | 84.99–180.22 ms | 616.5–793.51 ms | 0 | 0 |
| MongoDB | E3 Saga 一步 | 750/s | 稳定 | 2 | 4.86 ms | 9.34–10.94 ms | 41.22–80.89 ms | 0 | 0 |
| MongoDB | E3 Saga 一步 | 750/s | 停止并重启节点 2 | 2 | 5.09 ms | 577.53–2,719.74 ms | 1,212.41–3,833.86 ms | 0 | 0–1 |
<!-- performance:end -->

全部 32 轮稳定与移交测试中，Saga 等待超时次数均为零（750–3,000/s 移交重复测试中出现的 3 次单条失败均为被停节点关闭套接字导致的 `EOFException`，成功率 99.997–100%）。

### 分布式高可用 {#ha}

在 3 台独立 Wow 节点（`us-central1-a`，约 0.22 ms VPC RTT，`clean` 模式）上测量三个解耦的单可用区高可用维度，每次仅改变一层复制配置并与 3 节点基线对比：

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

- **Kafka 总线高可用（`RF=3, min.ISR=2, acks=all`）：** 因为 Wow 从已提交事件日志异步发布到 Kafka，命令路径吞吐与延迟零回退；3 台 Broker 的 CPU 总和为 147–153%（每台 8 vCPU VM 约 6%），对比单 Broker 的 11–13%，`PublishedStream` 追赶耗时 0.65–1.66 s。
- **MongoDB 3 成员副本集（`w:majority, j:true`，无仲裁节点）：** 借助 oplog 组提交保持峰值持平（E1 <!-- perf:gcp-ha/ha.store.mongo.mongo-rs3-e1:value -->23,264.1/s<!-- /perf -->，E3 <!-- perf:gcp-ha/ha.store.mongo.mongo-rs3-e3:value -->6,536.2/s<!-- /perf -->）；多数派写确认每次写入增加约 1.0 ms（`wtime 0.99–1.02 ms`），开环 p99 稳定在 9.7–15.2 ms，总存储 CPU 约为单节点的 2.5 倍并分摊到 3 个成员。
- **PostgreSQL 主库 + 同步备库（`sync_state=sync`）：** 借助 WAL 组提交，E1 峰值保持持平（<!-- perf:gcp-ha/ha.store.postgres.pg-sync-e1:value -->22,732.4/s<!-- /perf -->，`c=1 +0.33 ms`，开环 E1@10k/s `p50 +1.03 ms`）；E3 峰值因串行 Saga 提交略降 8.7%（<!-- perf:gcp-ha/ha.store.postgres.pg-sync-e3:value -->7,174.9/s<!-- /perf -->）；同步备库物理 WAL 回放仅消耗 23.1–24.5% CPU 且保持 0 字节 WAL 延迟。

### 集群怎样恢复 {#recovery}

- **失去全部租约的集群**（3 节点 MongoDB 暂停 20.1 s）在存储恢复后 <!-- perf:gcp-recovery/lost-leases.head:lastBackSeconds.1 -->1.4<!-- /perf --> s 内重新取得全部 64 个分区租约（全部 64 个在同一次调和周期内恢复），并在 <!-- perf:gcp-recovery/lost-leases.head:commandRecoveryMs.0 -->1,805 ms<!-- /perf -->–<!-- perf:gcp-recovery/lost-leases.head:commandRecoveryMs.1 -->2,072 ms<!-- /perf -->（1.81–2.07 s）内恢复 100% 实时服务（`500/500 ok/s`）。
- **一次计划内的 `SIGTERM` 移交**在实测构建（<!-- perf:gcp-recovery/handover.postgres.head:commit -->`fdbd9dd709`<!-- /perf -->）上，PostgreSQL 与 MongoDB 各轮均录得零次 Saga 等待超时。

完整方法与每一轮结果见[恢复报告](https://github.com/Ahoo-Wang/Wow/blob/main/test/benchmarks/results/reports/gcp-recovery.md)。

**同时失去全部 64 个租约。** 实时混合流量运行期间将 `store-1` 上的 MongoDB 暂停 20.1 s，使三个节点失去全部 64 个租约，然后恢复：

<!-- performance:begin recovery-leases -->
<!-- 由 .github/scripts/docs-recovery.mjs 依据恢复报告的 headline.json 生成；用 `pnpm docs:reference` 重新生成。请勿手改。 -->

Xeon 8481C，JDK 25.0.5.1+2，GCP 独立虚拟机，MongoDB，3 个节点失去全部 64 个租约；共 3 轮。每个时间从存储恢复起，到重新获得租约为止。

| 构建 | 第一个恢复 | 最后一个恢复 | 每轮结束时已恢复 |
| --- | ---: | ---: | ---: |
| 构建 `fdbd9dd709` | 1.2–1.4 s | 1.2–1.4 s | 64、64、64（共 64） |

*每轮中全部 64 个租约均在同一次调和周期内重新获取（因此“第一个恢复”与“最后一个恢复”相同）。*
<!-- performance:end -->

**一次计划内的交接。** 3 台独立虚拟机以 50/s 运行 E3 Saga 期间，优雅停止节点 2（`SIGTERM`）并重启：

<!-- performance:begin recovery-handover -->
<!-- 由 .github/scripts/docs-recovery.mjs 依据恢复报告的 headline.json 生成；用 `pnpm docs:reference` 重新生成。请勿手改。 -->

Xeon 8481C，JDK 25.0.5.1+2，GCP 独立虚拟机，VPC 下 3 个节点，每轮 2,250 条命令；失败的一条是 saga 的一次等待超时。

| 构建 | 存储 | 每轮失败的等待 | p99，最低到最高的一轮 |
| --- | --- | ---: | ---: |
| 构建 `fdbd9dd709` | PostgreSQL | 0、0 | 81–164 ms |
| 构建 `fdbd9dd709` | MongoDB | 0、0 | 85–180 ms |
<!-- performance:end -->

**追赶大的积压。** 节点追赶大的积压时（例如导入的历史，或一次长时间的停机），同一时间只读取有限个分区，好让实时命令保有存储。这个上限是 `wow.subscription.max-catch-ups`，默认两个许可：落后其头部超过一页的分区要先等到许可才读取；不超过一页的立即读取。分区持有许可，直到它上面受存储所限的订阅（快照、内置订阅、投影、反应器与 Saga）追到头部、暂停，或 30 秒内毫无进展；外部 Sink 订阅（例如传输、ClickHouse 或 Elasticsearch Sink）在受存储所限的订阅追到头部后即释放许可并继续自行追赶，不会挡住其他分区上受存储所限的订阅。当分区只运行外部 Sink，或某个应用处理函数自身被缓慢的外部下游拖慢时，请在存储承受范围内调高 `wow.subscription.max-catch-ups`，并按订阅观察 `wow.subscription.backlog`（[扩缩容与限制](../operate/scaling#subscriptions)）。

## 与 Axon Framework 4 对比 {#against-axon-framework-4}

**这里的“公平”指什么：**

- **两侧使用相同的独立虚拟机硬件（`T4`）：** `c3-highcpu-22` 压测端、`c3-standard-8` 应用端（`-Xms4g -Xmx4g -XX:+UseG1GC`）、`c3-standard-8-lssd` PostgreSQL 17（`synchronous_commit=on`、`full_page_writes=on`、`fsync=on`）、JDK `25.0.5.1+2` 与相同的连接池（Spring Boot 默认 10 个），另单列 `pool=32` 对照组。
- **Axon 4.13.2 按其参考指南在无 Axon Server 时配置生产环境：** JDBC 事件存储与令牌存储、16 段 tracking processor、强引用缓存，以及每 100 个事件一个快照。
- **Wow 关闭发布（`--wow.transport=none`），** 因为 Axon 不发布任何消息；两侧均为 10 s 超时且对称使用 `--http-clients=24`。本对比与整个 [gcp-snapshot](https://github.com/Ahoo-Wang/Wow/blob/main/test/benchmarks/results/reports/gcp-snapshot.md) 报告均运行在同一 Wave 5 构建（<!-- perf:gcp-axon/axon.gcp-axon-peak-e1.e1.peak:commit -->`826f205a09`<!-- /perf -->）上：开启 Kafka 发布对接同一台 8 vCPU `c3-standard-8-lssd` PostgreSQL 存储时，单节点 Wow 达到 E1 <!-- perf:gcp-snapshot/sweep.postgres.1.e1-sweep:value -->28,784.5/s<!-- /perf -->（`pool=10`）、<!-- perf:gcp-snapshot/sweep.postgres.1.e1-pool32:value -->47,871/s<!-- /perf -->（`pool=32`）与 E3 <!-- perf:gcp-snapshot/sweep.postgres.1.e3-sweep:value -->8,685.9/s<!-- /perf -->（`pool=10`）、<!-- perf:gcp-snapshot/sweep.postgres.1.e3-pool32:value -->16,650.5/s<!-- /perf -->（`pool=32`），在 22 vCPU `c3-standard-22-lssd` 存储上进一步升至 E1 <!-- perf:gcp-snapshot/scaling.postgres.1.1-node-e1:value -->50,259.2/s<!-- /perf --> 与 E3 <!-- perf:gcp-snapshot/scaling.postgres.1.1-node-e3:value -->17,484.6/s<!-- /perf -->（[三个节点与水平扩展](#three-nodes-and-a-node-lost)）。
- **仍有两处不同：HTTP 路径与版本。** 只有 Wow 绕过了 WebFlux。它的全部 19 次启动都在直连 Reactor Netty 的路径上应答命令，公开端口上没有别的东西处理命令时这是默认行为（[先于 WebFlux 的命令入口](../reference/http#direct-ingress)）；Axon 的路由走 WebFlux。另外，Axon Framework 4 运行在 Spring Boot 3 上，它的服务端用 3.5.16，Wow 用 4.2.0，两侧的 Spring、Reactor 与 Netty 版本也不同。这两处各自值多少都没有测过，所以这些倍数不能套用到经 WebFlux 处理命令的 Wow 服务，例如启用了 `wow-cosec` 或 Spring Security 的服务。
- **噪声：** 两侧在同一批测量中严格按 W A A W 交替运行；落在一侧自身 A/A 波动之内的差别称为持平。
- **正确性：** 每次开环会话后以 `inspect.sql` 校验余额与事件守恒（8/8 全部通过）。

在 GCP 独立虚拟机上，每个区间是 Wow 的速率除以 Axon 的，画在两侧自身波动的范围之内；空心区间表示非 Wow 胜出（持平、未分胜负或 Axon 更高）：

<PerfFigure name="gcp-axon" />

**开环权衡（`pool=10`，[gcp-axon](https://github.com/Ahoo-Wang/Wow/blob/main/test/benchmarks/results/reports/gcp-axon.md)）：** 在 Axon 自身的较低 `same-rate`（6,700/s E1、1,800/s E3）下，Axon 同步直写路径的 p50 更低（0.64–0.67 ms 对 1.77–1.85 ms E1；1.81–1.82 ms 对 3.62–3.65 ms E3），而 Wow 的 E1 应用 CPU 与 Axon 持平（`0.377–0.399` 对 `0.377–0.419 ms/op`），且每条命令**内存分配低 54%**（E1 `39.4–39.5` 对 `85.6–86.3 KB/op`；E3 `128.0–129.0` 对 `278.9–282.0 KB/op`）。在各自峰值一半的 `own-share` 速率下，Wow 持续承载 **2.19–2.42 倍**吞吐（14.35–15.05k/s E1、4.35k/s E3，全部 16 次开环运行均零失败），同时**应用 CPU/op 低 40%**、**PostgreSQL CPU/op 低 30–48%**、**内存分配低 58%**。在 `E3 Zipf` 下，Wow 的峰值领先（≥ <!-- perf:gcp-axon/axon.gcp-axon-contention-e3-zipf.e3-zipf.peak:lo -->1.05<!-- /perf -->–<!-- perf:gcp-axon/axon.gcp-axon-contention-e3-zipf.e3-zipf.peak:hi -->1.08<!-- /perf -->×），可持续速率落在 A/A 波动范围内与 Axon 持平（<!-- perf:gcp-axon/axon.gcp-axon-contention-e3-zipf.e3-zipf.sustainable:lo -->0.88<!-- /perf -->–<!-- perf:gcp-axon/axon.gcp-axon-contention-e3-zipf.e3-zipf.sustainable:hi -->0.98<!-- /perf -->×）。

没有比较的：调优过的 Axon（Disruptor 命令总线、批处理）、Axon 5 与 Axon Server。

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
| 节点间转发：N 个节点位于负载均衡器之后时，(N − 1) / N 的命令要多走一跳才到分区属主 | 按[实测的每加一个节点的产出](../operate/performance#round-robin-yield)规划；在负载均衡器上按聚合 ID 做哈希省不掉这一跳 |
| 一个热点聚合（[见上](#a-hot-aggregate)） | 建模时让负载分散到多个聚合上 |
| 轻负载延迟取决于磁盘同步 | 使用本地 NVMe SSD 或高 IOPS 块存储（[Hyperdisk 校准](../operate/performance#storage-calibration)） |
| 一个聚合类型的日志在一个数据库上 | 计划在 10.x 中解决 |
| 每个事件的字节数比 Axon 多 | 让发了两次的命令只处理一次的代价 |
| 准入看不到订阅的队列 | 按可持续速率规划，而不是峰值 |

本页全部测量均在单可用区 VPC（`us-central1-a` / `us-central1-c`，约 0.22 ms RTT）内完成，包含上述解耦单可用区高可用维度（[见上](#ha)）；跨可用区多 AZ 延迟代价（`us-central1-{a,b,c}`）尚未测量。
