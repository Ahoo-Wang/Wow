---
title: 开发指南
description: 按任务说明怎样编写 Wow 服务：从领域模型到读侧、跨上下文协作、契约、测试与宿主。
---

# 开发指南

只需编写一次领域模型、访问策略与查询，Wow 即可自动为你提供原子幂等的写入（**写**）、支持单聚合停放的可靠有序投递（**传**），以及零漂移的 REST 接口、OpenAPI、TypeScript 客户端、可查快照、受控数据集与 AI 工具（**用**）——免去大量样板胶水代码。

本指南按具体开发任务组织，代码示例直接取自仓库中可编译验证的示例工程。核心思想见[概念](../concepts/)；详尽的编译器、序列化、兼容性、脱敏与重试契约规范见[参考](../reference/schema-and-serialization)。

## 选择合适的构件 {#choose-the-right-building-block}

| 你的目标 | 选用构件 | 从这里开始 |
| --- | --- | --- |
| 守住业务不变量并记录原子事实 | **聚合**（`@AggregateRoot`） | [编写聚合](./aggregates) |
| 可靠地编排多个聚合或跨上下文流程 | **Saga**（`@Saga`） | [编写 Saga](./sagas) |
| 物化跨聚合或自定义结构的读表 | **投影**（`@Projection`） | [投影与反应器](./projections) |
| 触发外部副作用（发通知、调 Webhook/第三方 API） | **反应器**（`@Reactor`） | [投影与反应器](./projections) |
| 按状态字段筛选、排序、分页或聚合统计（免写投影） | **快照查询** | [查询快照](./queries) |
| 审计聚合历史或按事件类型做统计分析 | **事件查询** | [查询事件流](./event-queries) |
| 基于 ClickHouse/PostgreSQL 开放受控 BI 分析数据集 | **数据集** | [发布数据集](./datasets) |
| 在契约内提供面向页面的读接口或非聚合接口 | **服务路由**（`@ServiceRoute`） | [服务路由](./service-routes) |

## 领域建模 {#model-the-domain}

| 页面 | 说明怎样 |
| --- | --- |
| [编写聚合](./aggregates) | 编写命令、命令函数与状态；注入领域服务；预留唯一键、补偿外部调用和定时命令 |
| [拒绝与错误码](./rejections) | 用声明的错误码拒绝命令，并以调用方、对端、Saga 或测试的身份读取它 |
| [演进事件](./event-evolution) | 用 `@Revision` 和 `@Upgrade` 演进历史事件；重命名与退役事件；演进状态快照 |
| [归属与访问](./ownership) | 选择 `OWNER` 或 `TENANT` 归属，声明 `@Access` 属性，编写并测试全链路生效的 `AccessPolicy` |
| [唯一键](./unique-keys) | 用 `DecideScope.reserve` 原子地保证跨聚合值唯一 |
| [从其他系统导入](./importing) | 从非 Wow 系统按原始发生时间导入历史聚合 |

## 流程 {#processes}

| 页面 | 说明怎样 |
| --- | --- |
| [编写 Saga](./sagas) | 从事件派生确定性命令；处理成功与拒绝回执；同步调用对端服务 |
| [投影与反应器](./projections) | 编写幂等的自定义读模型与外部副作用处理器 |
| [定时命令](./scheduling) | 在决策或 Saga 中定时延迟/Cron 命令；编写 `@OnSchedule` 周期性任务 |
| [失败与重试](./failures) | 配置 `@Retry` 预算、为失败分类，并利用单聚合停放隔离故障 |

## 读侧 {#the-read-side}

| 页面 | 说明怎样 |
| --- | --- |
| [读取状态](./reading-state) | 读取聚合在任意版本或时刻的状态，用 ETag 缓存，以及写后即读 |
| [查询快照](./queries) | 无需手写投影即可用 Kotlin 或 HTTP 查询快照；声明 `@QueryIndex` 与 `@Sensitive` |
| [查询事件流](./event-queries) | 查询已提交的事件日志（每次提交一行）并按事件做聚合分析 |
| [从服务发布数据集](./datasets) | 基于数仓表声明受控数据集，自动继承脱敏与访问策略 |

## 跨上下文 {#across-contexts}

| 页面 | 说明怎样 |
| --- | --- |
| [发布与消费事件流](./published-streams) | 发布自动脱敏的状态事件流，并用强类型视图消费对端上下文的事件流 |
| [调用其他服务](./calling-services) | 用类型化 `CommandClient` 在进程内、经 Kafka 或经 HTTP 发送命令 |
| [从其他服务调用 Wow](./calling-from-other-services) | 从非 Wow JVM 应用（`WowClient`）、其他语言（OpenAPI）或 Kafka 消费者接入 Wow |

## 契约 {#the-contract}

| 页面 | 说明怎样 |
| --- | --- |
| [提供和调用 HTTP API](./http) | 认证调用方、发送命令、选择 `Wow-Wait`、安全重试、SSE 流式读取与解析 RFC 9457 错误 |
| [服务路由](./service-routes) | 用 `@ServiceRoute` 编写纳入契约体系的自定义 HTTP 路由 |
| [Manifest 与兼容](./manifest) | 构建并合并 Manifest、向对端分发契约，以及在 CI 中拦截破坏性变更 |
| [OpenAPI 与 springdoc](./openapi) | 导出 OpenAPI 3.1 文档并无缝合并进 springdoc / Swagger UI |
| [编译器生成什么](./generated-code) | 了解 KSP 生成的模型工厂、处理器、查询字段、绑定索引与 API 契约代码 |

## 测试 {#test}

| 页面 | 说明怎样 |
| --- | --- |
| [测试领域代码](./testing) | 免服务器、纯内存测试聚合、Saga、投影、反应器、定时作业、服务路由与访问策略 |
| [测试服务](./testing-services) | 在 JVM 内、真实 PostgreSQL/MongoDB/Kafka 容器上及对照 Manifest 基线测试整个服务 |

## 宿主、扩展与性能实测 {#host-extensions-and-benchmarks}

| 页面 | 说明怎样 |
| --- | --- |
| [在 Spring Boot 上运行](./spring-boot) | 在 `wow-spring-boot` 上装配存储、双端口、后端与 SPI Bean |
| [Reactor、ID 与内置模型](./extensions) | 可选扩展模块：`wow-reactor`、`wow-cosid` 与 `wow-models` |
| [通过 CoCache 共享状态](./extensions/cocache) | 借助 CoCache 提供高吞吐、自动脱敏的缓存状态视图 |
| [脱离 Spring 使用](./without-spring) | 10.0 中无需 Spring 即可运行的部分（领域模块、领域测试、`WowClient`） |
| [性能实测](./performance) | GCP C3 独立虚拟机实测数据：单节点、3–8 节点扩展、高可用、故障恢复及与 Axon Framework 4 对比 |

## 参考中的契约规范 {#contract-specifications-in-reference}

详尽的构建期与运行时契约规则请参阅：

- [Schema 内省与序列化规则](../reference/schema-and-serialization)
- [Manifest 兼容性规则](../reference/compatibility-rules)
- [脱敏、可见性与访问属性规则](../reference/masking-and-visibility)
- [重试、幂等与失败处理矩阵](../reference/retry-and-idempotency)
- [测试 DSL 参考](../reference/test-dsl)
