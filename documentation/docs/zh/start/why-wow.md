---
title: 为什么选择 Wow
description: Wow 消除哪些样板代码与分布式难题、三大核心保证、实测证据、架构前提，以及何时不该使用 Wow。
---

# 为什么选择 Wow

大多数业务后端把大部分研发成本耗在了领域之外：为每个接口重复编写 Controller、DTO 映射、ORM 迁移脚本、事务外箱表、手动同步的 OpenAPI 与前端客户端、割裂的 BI 管道，以及临时拼凑的 AI 工具包装——随后还要持续修补它们之间的漂移。

Wow 反转了这一成本结构。你只需用纯 Kotlin 编写自己的业务（领域模型、谁能做什么、要看什么），就能得到一套直接可上线、并能安全演进多年的系统：HTTP API、事件溯源持久化、可靠订阅、强类型客户端、交互式数据工作台与安全 AI 工具，全部出自同一份事实来源。

## 使用 Wow 后，哪些工作直接消失 {#what-disappears-when-you-use-wow}

| 传统服务技术栈的负担 | Wow v10 的解法 |
| --- | --- |
| **每个接口重复编写 Controller、DTO、映射器与 OpenAPI 注解** | KSP 将聚合编译为统一的 **Manifest**，自动生成 HTTP 路由、Jakarta 校验、RFC 9457 错误响应、OpenAPI 3.1 以及 Helm / Dockerfile 产物。 |
| **数据库与 Kafka 之间的双写丢失与事务外箱（Outbox）表** | **日志即总线。** 向 PostgreSQL 或 MongoDB 追加日志是唯一的写入；快照、Saga、投影、Kafka 事件流与 ClickHouse 均按检查点跟随日志。 |
| **最终一致性带来的前端轮询与“写完读不到”体验问题** | 调用方直接声明**多跳因果等待 `Wow-Wait` / `WaitPlan`**（支持跨 Saga 与跨上下文的 SSE 进度流），精准等待所需阶段。 |
| **前后端契约持续漂移、上线才发现破坏性变更** | `wow-generator` 直接依据 Manifest 生成强类型 TypeScript 客户端，`checkWowManifest` 在 CI 中自动拦截不兼容变更。 |
| **独立 BI 系统割裂，数据权限与脱敏规则各自维护** | 租户隔离、归属、访问策略与字段脱敏（`DISPLAY` / `CONFIDENTIAL`）只需声明一次，在写入、查询、ClickHouse 数据集与视图工作台中一致生效。 |
| **单条毒丸消息拖垮整个消费分区，或被静默跳过** | 持续失败时仅**停放出错的那一个聚合**并记入失败台账，在 ops 控制台统一处置——绝不静默跳过事件，也不阻塞健康聚合。 |
| **脆弱的 LLM / MCP 工具封装（字段幻觉、超时重复写入）** | `@ahoo-wang/wow-ai-tools` 用实时能力描述约束查询，提供审批门禁，并通过请求 ID 对 `outcome_unknown` 写操作做幂等恢复。 |

## 三大保证：写 · 传 · 用 {#three-guarantees-write-deliver-use}

Wow 中的每一项机制都服务于三条宪法级价值：

1. **写——至多一次的原子事实。** 命令在无锁的单聚合车道中基于最新状态做出决定，以单次原子提交追加至 PostgreSQL 或 MongoDB。携带相同请求 ID 重试多少次，状态都至多变更一次；乐观版本约束无需分布式锁即可消除并发写坏。
2. **传——可靠、可重放的业务后果。** 快照、Saga、投影、反应器、Kafka 事件流、ClickHouse 与 Elasticsearch 全部从各自检查点起按聚合先后至少一次接收所订事实，Saga 重投时派生命令的请求 ID 保持确定不变。节点扩缩容与故障时自动经租约接管分区；失败聚合单独停放不拖垮全局；任何读模型都能随时删掉并从头重建。
3. **用——一份 Manifest，全栈零漂移。** 聚合快照开箱即可在自适应查询舱壁保护下查询。同一份编译期 Manifest 同时产出 OpenAPI、强类型 TypeScript 客户端、用户可配置的 View Engine 工作台、受治理 ClickHouse 数据集与安全 AI 工具。

想进一步了解五平面架构与核心设计约束，请阅读[架构总览](../concepts/)与[从模型到视图、数据集与 AI](../concepts/views-datasets-ai)。

## 用证据说话，而非形容词 {#proof-not-promises}

- **独立云主机实测数据（[性能评测](../guide/performance)）：** 在 GCP C3 独立虚拟机（PostgreSQL 17、`synchronous_commit=on`、`fsync=on`、开启 Kafka、JDK 25）上，单节点配合 22 vCPU PG 存储持续均匀写入达 **50,259/s**（`p99 24.7 ms`，`pool=32`；8 vCPU PG 下为 `47,871/s`），两聚合 Saga 链达 **17,485/s**；三节点经轮询负载均衡持续达 **81,136/s**（`p99 63.2 ms`）；八节点对单台 44 vCPU PG（压测端分区感知路由）触达单库 WAL 同步上限，达 **225,250/s**（E1）与 **66,322/s**（E3）。32 轮稳态与 `SIGTERM` 优雅切换实测记录 **0** 次 Saga 等待超时；遭遇 20.1 秒 MongoDB 暂停后，集群在 **1.2–1.4 秒**内重新拿回全部 64 个分区租约。在同配 GCP C3 上对比 Axon Framework 4（关闭发布），Wow 写入吞吐达 **2.11–2.53×**、Saga 链达 **2.38–3.21×**、单热点账户达 **≥ 6.17–6.50×**，且单命令堆分配减少 **54%**（数据采自 `826f205a09`，该版本使用了后续已移除的直连 Netty 入口，详见[对比方法与说明](../guide/performance#against-axon-framework-4)）。
- **五服务完整参考系统（[eShop](https://github.com/Ahoo-Wang/Wow/tree/main/examples/eshop)）：** 包含商品目录、购物篮、订单、库存与支付五个限界上下文，运行在 PostgreSQL、Kafka、ClickHouse 与自动生成客户端的 React Web UI 之上——涵盖 15 跳 SSE 结账等待、定时超时取消、拒付回调与中途强杀节点测试。
- **在线交互体验（[Storybook](/storybook/)）：** 直接在浏览器里体验视图引擎的表格、筛选、分析图表、仪表盘与操作流。

## Wow 的架构前提 {#what-wow-assumes}

- **同一系统的服务运行在同一集群。** 集群内服务彼此可直接访问内部端口，跨服务等待与节点间命令转发建立于此。内部端口不校验外部令牌，依靠集群网络策略守住边界（[保护部署](../operate/security)）。
- **PostgreSQL 或 MongoDB 作为日志存储，Kafka 负责跨上下文通信。** 每个服务将事件日志保存在 PostgreSQL 或 MongoDB，跨上下文的事件与命令经 Kafka 流转。
- **Kotlin、JDK 21+ 与 Gradle。** 领域绑定与 Manifest 由 KSP 和 Wow Gradle 插件在编译期生成，目前没有 Maven 插件。

## 何时不该选择 Wow {#when-wow-is-not-the-right-tool}

- **几张表的简单 CRUD。** Wow 的回报体现在复杂业务不变式、完整审计历史、多步编排、多租户隔离与统一数据分析场景。若几条数据库唯一约束就足以表达规则，传统 CRUD 更轻便。
- **必须物理抹除的历史事件。** 事件日志只追加不删除，Wow 不提供事件粉碎机制。需按用户请求彻底删除的个人数据应存放在可删除的读模型中，而非事件体里（[事件中的个人数据](../operate/security#personal-data-in-events)）。
- **跨孤立集群部署、彼此无法直连的服务**，或必须使用 PostgreSQL / MongoDB 之外的存储作为事件日志。
- **纯 Maven 构建项目**，或低于 JDK 21 的运行环境。

## 从 9.x 演进而来 {#from-9-x}

Wow 10 是对 9.x 的彻底重构：以统一事件日志取代多总线，以 KSP 编译期绑定取代运行时反射，以单聚合失败台账取代静默确认，以 Manifest 取代 OpenAPI 扩展。9.x 应用只需借助 `wow-migrate` Skill 与 `migrate-data` 工具完成一次平滑迁移（[从 9.x 迁移](../migrate/)）。

下一步：前往[快速开始](./quickstart)，几分钟内跑起你的第一个 Wow 服务。
